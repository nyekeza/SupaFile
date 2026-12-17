package com.supafile.app.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.supafile.app.util.AppExecutors
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Headless SupaBeam Client Discovery & Local Peer Link Bootstrapper (`0` UI imports):
 *  - **Over-The-Air Wi-Fi Direct Bonjour Radar (`_supabeam._tcp`)**: Discovers nearby SupaFile
 *    senders before associating to Wi-Fi, shared cleanly across Home Banner and SupaBeam Sheet.
 *  - **Zero-Internet-Drop Peer Join (`WifiNetworkSpecifier`)**: Connects directly to the sender's
 *    5 GHz group while keeping `5G`/`LTE` mobile data active and restoring home Wi-Fi when idle.
 */
object SupaBeamRadar {

    const val SOCKET_IO_BUF_BYTES = 1024 * 1024

    data class PeerInfo(
        val baseUrl: String,
        val host: String,
        val port: Int,
        val device: String,
        val mode: String,
        val writable: Boolean,
        val beamedCount: Int,
        val beamedBytes: Long,
        val token: String,
        val ssid: String = "",
        val pass: String = "",
        val viaAirRadar: Boolean = false
    )

    internal class RawHttpResp(val status: Int, val body: String, val cookieSess: String)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val radarListeners = CopyOnWriteArrayList<(PeerInfo?) -> Unit>()

    private var radarMgr: WifiP2pManager? = null
    private var radarChannel: WifiP2pManager.Channel? = null
    private var radarRunning = false
    @Volatile private var airRadarPeer: PeerInfo? = null
    @Volatile private var airRadarSeenAtMs: Long = 0L

    @Volatile var specifierNetwork: Network? = null
        private set
    @Volatile private var specifierCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var specifierSsid: String = ""
    @Volatile var browseSessionActive: Boolean = false

    private val radarTick = object : Runnable {
        @SuppressLint("MissingPermission")
        override fun run() {
            if (!radarRunning) return
            if (WifiTransferServer.isRunning() || radarListeners.isEmpty()) {
                stopAirRadar()
                return
            }
            val mgr = radarMgr
            val ch = radarChannel
            if (mgr != null && ch != null) {
                runCatching { mgr.discoverServices(ch, null) }
            }
            if (airRadarPeer != null && System.currentTimeMillis() - airRadarSeenAtMs > 22_000L) {
                airRadarPeer = null
                notifyRadarListeners(null)
            }
            mainHandler.postDelayed(this, 5_500L)
        }
    }

    private fun notifyRadarListeners(peer: PeerInfo?) {
        radarListeners.forEach { runCatching { it(peer) } }
    }

    private fun currentCachedPeer(): PeerInfo? {
        if (WifiTransferServer.isRunning()) return null
        return airRadarPeer?.takeIf { System.currentTimeMillis() - airRadarSeenAtMs <= 22_000L }
    }

    fun hasNearbyWifiPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        }
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val locOn = runCatching {
            (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabled ?: true
        }.getOrDefault(true)
        return fine && locOn
    }

    @SuppressLint("MissingPermission")
    fun addRadarListener(context: Context, listener: (PeerInfo?) -> Unit) {
        if (!radarListeners.contains(listener)) {
            radarListeners.add(listener)
        }
        currentCachedPeer()?.let { listener(it) }
        ensureAirRadarRunning(context)
    }

    fun removeRadarListener(listener: (PeerInfo?) -> Unit) {
        radarListeners.remove(listener)
        if (radarListeners.isEmpty()) {
            stopAirRadar()
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureAirRadarRunning(context: Context) {
        if (WifiTransferServer.isRunning() || !hasNearbyWifiPermission(context) || radarListeners.isEmpty()) return
        if (radarRunning) return
        val app = context.applicationContext
        val mgr = app.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
        val ch = runCatching { mgr.initialize(app, Looper.getMainLooper(), null) }.getOrNull() ?: return
        radarMgr = mgr
        radarChannel = ch
        radarRunning = true

        runCatching {
            mgr.setDnsSdResponseListeners(
                ch,
                { _, _, _ -> },
                { fullDomain, record, srcDevice ->
                    if (!radarRunning || WifiTransferServer.isRunning()) return@setDnsSdResponseListeners
                    val ssid = record["s"]?.trim().orEmpty()
                    val tok = record["t"]?.trim().orEmpty()
                    if (!fullDomain.contains("_supabeam", ignoreCase = true) && ssid.isEmpty()) {
                        return@setDnsSdResponseListeners
                    }
                    if (ssid.isEmpty()) return@setDnsSdResponseListeners
                    val port = record["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8080
                    val dev = record["d"]?.takeIf { it.isNotBlank() }
                        ?: srcDevice?.deviceName?.takeIf { it.isNotBlank() }
                        ?: "Nearby Phone"
                    val mode = record["m"]?.takeIf { it.isNotBlank() } ?: "drive"
                    val writable = record["w"]?.let { it == "1" } ?: (mode != "beam")
                    val cnt = record["c"]?.toIntOrNull() ?: 0
                    val bytes = record["b"]?.toLongOrNull() ?: 0L
                    val pass = record["k"].orEmpty()
                    val found = PeerInfo(
                        baseUrl = "http://192.168.49.1:$port",
                        host = "192.168.49.1",
                        port = port,
                        device = dev,
                        mode = mode,
                        writable = writable,
                        beamedCount = cnt,
                        beamedBytes = bytes,
                        token = tok,
                        ssid = ssid,
                        pass = pass,
                        viaAirRadar = true
                    )
                    airRadarPeer = found
                    airRadarSeenAtMs = System.currentTimeMillis()
                    mainHandler.post { notifyRadarListeners(found) }
                }
            )
            val req = WifiP2pDnsSdServiceRequest.newInstance()
            mgr.clearServiceRequests(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mgr.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            runCatching { mgr.discoverServices(ch, null) }
                        }
                        override fun onFailure(reason: Int) {}
                    })
                }
                override fun onFailure(reason: Int) {
                    mgr.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            runCatching { mgr.discoverServices(ch, null) }
                        }
                        override fun onFailure(r: Int) {}
                    })
                }
            })
        }
        mainHandler.removeCallbacks(radarTick)
        mainHandler.postDelayed(radarTick, 5_500L)
    }

    fun stopAirRadar() {
        radarRunning = false
        mainHandler.removeCallbacks(radarTick)
        val mgr = radarMgr
        val ch = radarChannel
        radarMgr = null
        radarChannel = null
        if (mgr != null && ch != null) {
            runCatching { mgr.clearServiceRequests(ch, null) }
            runCatching { mgr.stopPeerDiscovery(ch, null) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }
    }

    private fun findWifiNetwork(context: Context): Network? {
        specifierNetwork?.let { return it }
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching null
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
        }.getOrNull()
    }

    fun openWifiSocket(context: Context, host: String, port: Int, timeoutMs: Int): Socket {
        val wifiNet = findWifiNetwork(context)
        if (wifiNet != null) {
            runCatching {
                val addr = wifiNet.getAllByName(host).firstOrNull { it is Inet4Address }
                    ?: wifiNet.getAllByName(host).firstOrNull()
                if (addr != null) {
                    val s = wifiNet.socketFactory.createSocket()
                    runCatching { s.tcpNoDelay = true }
                    runCatching { s.receiveBufferSize = SOCKET_IO_BUF_BYTES }
                    runCatching { s.sendBufferSize = SOCKET_IO_BUF_BYTES }
                    s.connect(InetSocketAddress(addr, port), timeoutMs)
                    s.soTimeout = 30_000
                    return s
                }
            }
        }
        if (!WifiTransferServer.hasConnectedLocalLink()) {
            throw java.io.IOException("No local Wi-Fi link")
        }
        val s = Socket()
        runCatching { s.tcpNoDelay = true }
        runCatching { s.receiveBufferSize = SOCKET_IO_BUF_BYTES }
        runCatching { s.sendBufferSize = SOCKET_IO_BUF_BYTES }
        s.connect(InetSocketAddress(host, port), timeoutMs)
        s.soTimeout = 30_000
        return s
    }

    fun connectPeerNetworkBlocking(context: Context, ssid: String, pass: String): Pair<Network, String>? {
        val app = context.applicationContext
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val existing = specifierNetwork
        if (existing != null && specifierSsid == ssid) {
            return existing to resolveGatewayHost(cm, existing)
        }
        releasePeerNetwork(app)

        val latch = CountDownLatch(1)
        var connectedNet: Network? = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                connectedNet = network
                specifierNetwork = network
                specifierSsid = ssid
                latch.countDown()
            }
            override fun onUnavailable() {
                latch.countDown()
            }
            override fun onLost(network: Network) {
                if (specifierNetwork == network) {
                    specifierNetwork = null
                    specifierSsid = ""
                }
            }
        }
        specifierCallback = cb
        val started = runCatching {
            val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            if (pass.length in 8..63) specBuilder.setWpa2Passphrase(pass)
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specBuilder.build())
                .build()
            cm.requestNetwork(req, cb, 25_000)
            true
        }.getOrDefault(false)
        if (!started) {
            releasePeerNetwork(app)
            return null
        }
        latch.await(27, TimeUnit.SECONDS)
        val net = connectedNet
        if (net == null) {
            releasePeerNetwork(app)
            return null
        }
        Thread.sleep(180L)
        return net to resolveGatewayHost(cm, net)
    }

    private fun resolveGatewayHost(cm: ConnectivityManager, net: Network): String {
        runCatching {
            val lp = cm.getLinkProperties(net)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val dhcp = lp?.dhcpServerAddress
                if (dhcp != null && !dhcp.isLoopbackAddress) {
                    dhcp.hostAddress?.takeIf { it.isNotBlank() && it != "0.0.0.0" }?.let { return it }
                }
            }
            lp?.routes?.forEach { r ->
                val gw = r.gateway
                if (gw is Inet4Address && !gw.isLoopbackAddress) {
                    val ip = gw.hostAddress.orEmpty()
                    if (ip.isNotEmpty() && ip != "0.0.0.0") return ip
                }
            }
            lp?.linkAddresses?.forEach { la ->
                val a = la.address
                if (a is Inet4Address && !a.isLoopbackAddress) {
                    val parts = a.hostAddress.orEmpty().split('.')
                    if (parts.size == 4 && parts[3] != "1") {
                        return "${parts[0]}.${parts[1]}.${parts[2]}.1"
                    }
                }
            }
        }
        return "192.168.49.1"
    }

    fun releasePeerNetworkIfIdle(context: Context, transferActive: Boolean) {
        if (!transferActive && !browseSessionActive) {
            releasePeerNetwork(context)
        }
    }

    private fun releasePeerNetwork(context: Context) {
        val cb = specifierCallback
        specifierCallback = null
        specifierNetwork = null
        specifierSsid = ""
        if (cb != null) {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
    }

    fun probePeerAsync(context: Context, onResult: (PeerInfo?) -> Unit) {
        val appCtx = context.applicationContext
        AppExecutors.io {
            val lanPeer = probePeerBlocking(appCtx)
            val result = lanPeer ?: currentCachedPeer()
            mainHandler.post { onResult(result) }
        }
    }

    private fun probePeerBlocking(context: Context): PeerInfo? {
        if (WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting || WifiTransferServer.isLocalHotspotActive()) return null
        val wifiNet = findWifiNetwork(context) ?: return null
        val candidates = LinkedHashSet<String>()
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(wifiNet)
            if (cm != null && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) {
                candidates.add(resolveGatewayHost(cm, wifiNet))
                candidates.add("192.168.49.1")
            }
        }
        candidates.add(SupaBeamMdns.HOSTNAME)

        for (host in candidates) {
            if (WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting || WifiTransferServer.isLocalHotspotActive()) return null
            val localIp = WifiTransferServer.findLocalEndpoint()?.ip
            if (host == localIp) continue
            val resp = runCatching {
                httpRequestText(context, host, 8080, "GET", "/api/bootstrap", "", null, 500)
            }.getOrNull() ?: continue
            if (WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting || WifiTransferServer.isLocalHotspotActive()) return null
            if (resp.first != 200) continue
            val info = runCatching {
                val j = JSONObject(resp.second)
                val mode = j.optString("mode", "drive")
                PeerInfo(
                    baseUrl = "http://$host:8080",
                    host = host,
                    port = 8080,
                    device = j.optString("device", "Phone"),
                    mode = mode,
                    writable = j.optBoolean("writable", mode != "beam"),
                    beamedCount = j.optInt("beamedCount", 0),
                    beamedBytes = j.optLong("beamedBytes", 0L),
                    token = j.optString("tok", ""),
                    viaAirRadar = false
                )
            }.getOrNull()
            if (info != null) return info
        }
        return null
    }

    internal fun requestApprovalBlocking(
        context: Context,
        host: String,
        port: Int,
        isCancelled: () -> Boolean
    ): String? {
        val req = runCatching {
            httpRequestText(context, host, port, "POST", "/api/auth-request", "", ByteArray(0), 2_500)
        }.getOrNull() ?: return null
        if (req.first == 204) return "ok"
        if (req.first != 200) return null
        val reqId = req.second.trim()
        if (reqId.isEmpty()) return null
        val encId = URLEncoder.encode(reqId, "UTF-8")
        for (attempt in 0 until 35) {
            if (isCancelled()) return null
            Thread.sleep(850L)
            val poll = runCatching {
                httpRequestRaw(context, host, port, "GET", "/api/auth-poll?req=$encId", "", null, 2_500)
            }.getOrNull() ?: continue
            if (poll.status == 200) return poll.cookieSess.ifEmpty { "ok" }
            if (poll.status == 403) return null
        }
        return null
    }

    internal fun httpRequestText(
        context: Context,
        host: String,
        port: Int,
        method: String,
        path: String,
        token: String,
        body: ByteArray?,
        connectTimeoutMs: Int
    ): Pair<Int, String> {
        val r = httpRequestRaw(context, host, port, method, path, token, body, connectTimeoutMs)
        return r.status to r.body
    }

    internal fun httpRequestRaw(
        context: Context,
        host: String,
        port: Int,
        method: String,
        path: String,
        token: String,
        body: ByteArray?,
        connectTimeoutMs: Int
    ): RawHttpResp {
        openWifiSocket(context, host, port, connectTimeoutMs).use { s ->
            val out = s.getOutputStream()
            val hdr = buildString(256) {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append(':').append(port).append("\r\n")
                if (token.isNotEmpty() && token != "ok") {
                    append("X-SupaBeam-Token: ").append(token).append("\r\n")
                    append("Cookie: sb_sess=").append(token).append("\r\n")
                }
                if (body != null) {
                    append("Content-Type: text/plain; charset=UTF-8\r\n")
                    append("Content-Length: ").append(body.size).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            if (body != null && body.isNotEmpty()) out.write(body)
            out.flush()

            val inp = BufferedInputStream(s.getInputStream(), 16 * 1024)
            val statusLine = readLineAscii(inp) ?: return RawHttpResp(0, "", "")
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            var contentLen = -1
            var sess = ""
            while (true) {
                val line = readLineAscii(inp) ?: break
                if (line.isEmpty()) break
                val low = line.lowercase(Locale.ROOT)
                if (low.startsWith("content-length:")) {
                    contentLen = line.substringAfter(':').trim().toIntOrNull() ?: -1
                } else if (low.startsWith("set-cookie:")) {
                    val after = line.substringAfter("sb_sess=", "")
                    if (after.isNotEmpty()) sess = after.substringBefore(';').trim()
                }
            }
            val baos = ByteArrayOutputStream(if (contentLen in 1..65536) contentLen else 1024)
            val buf = ByteArray(8192)
            var rem = contentLen
            while (rem != 0) {
                val toRead = if (rem > 0) minOf(buf.size, rem) else buf.size
                val n = inp.read(buf, 0, toRead)
                if (n <= 0) break
                baos.write(buf, 0, n)
                if (rem > 0) rem -= n
            }
            return RawHttpResp(status, baos.toString("UTF-8"), sess)
        }
    }

    internal fun readLineAscii(inp: InputStream): String? {
        val sb = StringBuilder(96)
        var got = false
        while (true) {
            val b = inp.read()
            if (b < 0) return if (got) sb.toString() else null
            got = true
            if (b == '\n'.code) break
            if (b != '\r'.code && sb.length < 8192) sb.append(b.toChar())
        }
        return sb.toString()
    }
}

