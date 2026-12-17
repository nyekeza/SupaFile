package com.supafile.app.engine

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale

/**
 * Headless radio, interface-sandboxing, Wi-Fi Direct 5 GHz Group Owner (`DIRECT-SupaBeam`),
 * legacy `LocalOnlyHotspot` fallback, and pre-association Bonjour Air Radar broadcaster (`_supabeam._tcp`).
 */
internal object SupaBeamHotspot {

    private const val DIRECT_SSID = "DIRECT-SupaBeam"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null
    private var p2pReceiverContext: Context? = null

    @Volatile var p2pGroupActive: Boolean = false
        private set
    @Volatile var p2pConnectedClientCount: Int = 0
        private set
    @Volatile private var lastAdvertisedRadarSig: String = ""

    @Volatile var hotspotStarting: Boolean = false
        private set
    @Volatile var localHotspotCredentials: Pair<String, String?>? = null
        private set

    fun isLocalHotspotActive(): Boolean = hotspotReservation != null || p2pGroupActive

    fun isBlockedIfaceName(context: Context?, lowerName: String): Boolean {
        if (lowerName.startsWith("rmnet") ||
            lowerName.startsWith("v4-") ||
            lowerName.startsWith("rev_rmnet") ||
            lowerName.startsWith("ccmni") ||
            lowerName.startsWith("seth") ||
            lowerName.startsWith("umts") ||
            lowerName.startsWith("vsnet") ||
            lowerName.startsWith("cdma") ||
            lowerName.startsWith("qmi") ||
            lowerName.startsWith("ipa") ||
            lowerName.startsWith("pdp") ||
            lowerName.startsWith("wwan") ||
            lowerName.startsWith("clat") ||
            lowerName.startsWith("tun") ||
            lowerName.startsWith("ppp") ||
            lowerName.startsWith("epdg") ||
            lowerName.startsWith("ipsec") ||
            lowerName.startsWith("dummy")
        ) return true

        val ctx = context ?: return false
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching false
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    val lpName = cm.getLinkProperties(net)?.interfaceName?.lowercase(Locale.ROOT)
                    if (lpName == lowerName || "v4-$lpName" == lowerName) return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    fun isHotspotIfaceName(lowerName: String, staIface: String? = null, context: Context? = null): Boolean =
        SupaBeamLinkPolicy.isHotspot(lowerName, staIface, wifiApState(context),
            isLocalHotspotActive(), p2pGroupActive)

    private fun wifiApState(context: Context?): Int {
        val ctx = context ?: return -1
        return runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return@runCatching -1
            (wm.javaClass.getMethod("getWifiApState").invoke(wm) as? Int) ?: -1
        }.getOrDefault(-1)
    }

    private fun isSystemHotspotDisabling(context: Context?): Boolean = wifiApState(context) == 10

    fun isSystemHotspotActive(context: Context?): Boolean {
        if (isLocalHotspotActive()) return false
        val apState = wifiApState(context)
        if (apState == 13) return true
        return findLocalEndpoint(context)?.isHotspotIface == true
    }

    private fun activeWifiStaIfaceName(context: Context?): String? {
        val ctx = context ?: return null
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching null
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    val link = cm.getLinkProperties(net) ?: continue
                    if (link.linkAddresses.none { isPrivateLocalIpv4(it.address) }) continue
                    link.interfaceName?.lowercase(Locale.ROOT)?.let { return@runCatching it }
                }
            }
            null
        }.getOrNull()
    }

    fun isPrivateLocalIpv4(addr: InetAddress?): Boolean {
        val v4 = addr as? Inet4Address ?: return false
        if (v4.isLoopbackAddress) return false
        return v4.isSiteLocalAddress || v4.isLinkLocalAddress
    }

    fun findLocalEndpoint(context: Context?): WifiTransferServer.LocalEndpoint? = runCatching {
        val staIface = activeWifiStaIfaceName(context)
        var bestScore = -1
        var best: WifiTransferServer.LocalEndpoint? = null
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        while (ifaces.hasMoreElements()) {
            val nif = ifaces.nextElement()
            if (!nif.isUp || nif.isLoopback) continue
            val name = nif.name.lowercase(Locale.ROOT)
            if (isBlockedIfaceName(context, name)) continue
            val isAp = isHotspotIfaceName(name, staIface, context)
            if (!SupaBeamLinkPolicy.isUsable(name, staIface, isAp)) continue
            val score = when {
                p2pGroupActive && (name.startsWith("p2p") || name.contains("p2p-")) -> 5
                isAp -> 4
                name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm") -> 3
                name.startsWith("wlan") || name.startsWith("wifi") ||
                    name.startsWith("eth") || name.startsWith("p2p") || name.startsWith("br") -> 2
                else -> 1
            }
            val addrs = nif.inetAddresses
            while (addrs.hasMoreElements()) {
                val a = addrs.nextElement()
                if (isPrivateLocalIpv4(a) && score > bestScore) {
                    if (isAp && !isLocalHotspotActive() && wifiApState(context) < 0 && !a.isSiteLocalAddress) continue
                    val host = a.hostAddress ?: continue
                    bestScore = score
                    best = WifiTransferServer.LocalEndpoint(host, isAp)
                }
            }
        }
        best
    }.getOrNull()

    fun isDirectHotspotOrUsbLocalAddr(context: Context?, addr: InetAddress?): Boolean = runCatching {
        val v4 = addr as? Inet4Address ?: return@runCatching false
        val nif = NetworkInterface.getByInetAddress(v4) ?: return@runCatching false
        val name = nif.name.lowercase(Locale.ROOT)
        isHotspotIfaceName(name, activeWifiStaIfaceName(context), context) ||
            name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm")
    }.getOrDefault(false)

    fun isWifiRadioEnabled(context: Context): Boolean = runCatching {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.isWifiEnabled == true
    }.getOrDefault(false)

    fun isWifiRadioEnabling(context: Context): Boolean = runCatching {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.wifiState == WifiManager.WIFI_STATE_ENABLING
    }.getOrDefault(false)

    private fun supports5Ghz(context: Context): Boolean = runCatching {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.is5GHzBandSupported == true
    }.getOrDefault(false)

    fun hotspotWifiQrPayload(): String? {
        val (ssid, pass) = localHotspotCredentials ?: return null
        if (ssid.isBlank()) return null
        fun escWifi(s: String): String = s
            .replace("\\", "\\\\")
            .replace(";", "\\;")
            .replace(",", "\\,")
            .replace(":", "\\:")
            .replace("\"", "\\\"")
        return if (pass.isNullOrBlank()) {
            "WIFI:T:nopass;S:${escWifi(ssid)};;"
        } else {
            "WIFI:T:WPA;S:${escWifi(ssid)};P:${escWifi(pass)};;"
        }
    }

    private fun obtainOrCreateHotspotKey(context: Context): String {
        val sp = context.applicationContext.getSharedPreferences("supabeam_prefs", Context.MODE_PRIVATE)
        val saved = sp.getString("p2p_key", null)
        if (saved != null && saved.length in 8..63) return saved
        val generated = buildString(8) {
            val rnd = SecureRandom()
            repeat(8) { append(rnd.nextInt(10)) }
        }
        sp.edit().putString("p2p_key", generated).apply()
        return generated
    }

    @SuppressLint("MissingPermission")
    fun pollHotspotPeers(onClientCountChanged: () -> Unit) {
        if (!p2pGroupActive) return
        val mgr = p2pManager ?: return
        val ch = p2pChannel ?: return
        runCatching {
            mgr.requestGroupInfo(ch) { group ->
                if (group != null && group.isGroupOwner) {
                    val cnt = group.clientList?.size ?: 0
                    if (cnt != p2pConnectedClientCount) {
                        p2pConnectedClientCount = cnt
                        SupaBeamMdns.announceNow()
                        onClientCountChanged()
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun syncAirRadarAdvertisement(
        context: Context?,
        serverRunning: Boolean,
        boundPort: Int,
        mode: String,
        writable: Boolean,
        beamedCount: Int,
        beamedBytes: Long,
        token: String,
        deviceLabel: String
    ) {
        val ctx = context ?: return
        val creds = localHotspotCredentials ?: return
        if (!serverRunning) return
        var mgr = p2pManager
        var ch = p2pChannel
        if (mgr == null || ch == null) {
            mgr = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
            ch = runCatching { mgr.initialize(ctx, Looper.getMainLooper(), null) }.getOrNull() ?: return
            p2pManager = mgr
            p2pChannel = ch
        }
        val (ssid, pass) = creds
        val txt = LinkedHashMap<String, String>(9).apply {
            put("d", deviceLabel.take(28))
            put("s", ssid)
            put("k", pass.orEmpty())
            put("p", boundPort.toString())
            put("m", mode)
            put("w", if (writable) "1" else "0")
            put("c", beamedCount.toString())
            put("b", beamedBytes.toString())
            put("t", token)
        }
        val sig = txt.entries.joinToString("|") { "${it.key}=${it.value}" }
        if (sig == lastAdvertisedRadarSig) return
        lastAdvertisedRadarSig = sig
        val activeMgr = mgr
        val activeCh = ch
        runCatching {
            val svc = WifiP2pDnsSdServiceInfo.newInstance("SupaBeam", "_supabeam._tcp", txt)
            activeMgr.clearLocalServices(activeCh, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    runCatching { activeMgr.addLocalService(activeCh, svc, null) }
                }
                override fun onFailure(reason: Int) {
                    runCatching { activeMgr.addLocalService(activeCh, svc, null) }
                }
            })
        }
    }

    private fun registerP2pReceiver(app: Context, onStateChanged: () -> Unit) {
        unregisterP2pReceiver()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                    pollHotspotPeers(onStateChanged)
                    mainHandler.postDelayed({
                        SupaBeamMdns.announceNow()
                        onStateChanged()
                    }, 220L)
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                app,
                rx,
                IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION),
                ContextCompat.RECEIVER_EXPORTED
            )
            p2pReceiver = rx
            p2pReceiverContext = app
        }
    }

    private fun unregisterP2pReceiver() {
        val rx = p2pReceiver ?: return
        val ctx = p2pReceiverContext
        p2pReceiver = null
        p2pReceiverContext = null
        if (ctx != null) {
            runCatching { ctx.unregisterReceiver(rx) }
        }
    }

    @SuppressLint("MissingPermission")
    fun startLocalHotspot(
        context: Context,
        onClearHotspotPeers: () -> Unit,
        ensureServerStarted: (Context) -> Unit,
        onStateChanged: () -> Unit,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (isLocalHotspotActive()) {
            onResult(true, null)
            return
        }
        SupaBeamRadar.stopAirRadar()
        val app = context.applicationContext
        hotspotStarting = true
        onStateChanged()

        fun proceedWhenRadioSettled(attempt: Int) {
            if (!hotspotStarting) return
            when {
                isWifiRadioEnabled(app) -> {
                    startDirectSupaBeamGroup(app, onClearHotspotPeers, ensureServerStarted, onStateChanged, onResult)
                }
                (isWifiRadioEnabling(app) || isSystemHotspotDisabling(app)) && attempt < 15 -> {
                    mainHandler.postDelayed({ proceedWhenRadioSettled(attempt + 1) }, 200L)
                }
                else -> {
                    startLegacyLocalOnlyHotspot(app, onClearHotspotPeers, ensureServerStarted, onStateChanged, onResult)
                }
            }
        }
        proceedWhenRadioSettled(0)
    }

    @SuppressLint("MissingPermission")
    private fun startDirectSupaBeamGroup(
        app: Context,
        onClearHotspotPeers: () -> Unit,
        ensureServerStarted: (Context) -> Unit,
        onStateChanged: () -> Unit,
        onResult: (Boolean, String?) -> Unit
    ) {
        val mgr = app.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        val ch = runCatching { mgr?.initialize(app, Looper.getMainLooper(), null) }.getOrNull()
        if (mgr == null || ch == null) {
            startLegacyLocalOnlyHotspot(app, onClearHotspotPeers, ensureServerStarted, onStateChanged, onResult)
            return
        }
        p2pManager = mgr
        p2pChannel = ch
        val pass = obtainOrCreateHotspotKey(app)

        runCatching { mgr.stopPeerDiscovery(ch, null) }
        runCatching { mgr.clearServiceRequests(ch, null) }

        fun pollGroupReady(attempt: Int) {
            if (!hotspotStarting && !p2pGroupActive) return
            runCatching {
                mgr.requestGroupInfo(ch) { group ->
                    if (group != null && group.isGroupOwner) {
                        val actualSsid = group.networkName?.takeIf { it.isNotBlank() } ?: DIRECT_SSID
                        val actualPass = group.passphrase?.takeIf { it.isNotBlank() } ?: pass
                        p2pGroupActive = true
                        p2pConnectedClientCount = group.clientList?.size ?: 0
                        localHotspotCredentials = actualSsid to actualPass
                        lastAdvertisedRadarSig = ""
                        onClearHotspotPeers()
                        hotspotStarting = false
                        registerP2pReceiver(app, onStateChanged)
                        ensureServerStarted(app)
                        SupaBeamMdns.announceNow()
                        onStateChanged()
                        mainHandler.postDelayed({
                            SupaBeamMdns.announceNow()
                            onStateChanged()
                        }, 260L)
                        mainHandler.postDelayed({
                            SupaBeamMdns.announceNow()
                            onStateChanged()
                        }, 700L)
                        onResult(true, null)
                    } else if (attempt < 30) {
                        mainHandler.postDelayed({ pollGroupReady(attempt + 1) }, 120L)
                    } else {
                        runCatching { mgr.removeGroup(ch, null) }
                        startLegacyLocalOnlyHotspot(app, onClearHotspotPeers, ensureServerStarted, onStateChanged, onResult)
                    }
                }
            }.onFailure {
                startLegacyLocalOnlyHotspot(app, onClearHotspotPeers, ensureServerStarted, onStateChanged, onResult)
            }
        }

        fun createWithBand(band: Int, allowAutoFallback: Boolean, retriesLeft: Int = 4) {
            if (!hotspotStarting) return
            runCatching {
                val cfg = WifiP2pConfig.Builder()
                    .setNetworkName(DIRECT_SSID)
                    .setPassphrase(pass)
                    .enablePersistentMode(false)
                    .setGroupOperatingBand(band)
                    .build()
                mgr.createGroup(ch, cfg, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        pollGroupReady(0)
                    }
                    override fun onFailure(reason: Int) {
                        if (!hotspotStarting) return
                        when {
                            reason == WifiP2pManager.BUSY && retriesLeft > 0 -> {
                                runCatching { mgr.stopPeerDiscovery(ch, null) }
                                mainHandler.postDelayed({
                                    createWithBand(band, allowAutoFallback, retriesLeft - 1)
                                }, 260L)
                            }
                            allowAutoFallback && band != WifiP2pConfig.GROUP_OWNER_BAND_AUTO -> {
                                mainHandler.postDelayed({
                                    createWithBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO, allowAutoFallback = false, retriesLeft = 4)
                                }, 220L)
                            }
                            retriesLeft > 2 -> {
                                runCatching { mgr.stopPeerDiscovery(ch, null) }
                                mainHandler.postDelayed({
                                    createWithBand(band, allowAutoFallback = false, retriesLeft = retriesLeft - 1)
                                }, 280L)
                            }
                            else -> {
                                startLegacyLocalOnlyHotspot(app, onClearHotspotPeers, ensureServerStarted, onStateChanged, onResult)
                            }
                        }
                    }
                })
            }.onFailure {
                startLegacyLocalOnlyHotspot(app, onClearHotspotPeers, ensureServerStarted, onStateChanged, onResult)
            }
        }

        val prefer5Ghz = supports5Ghz(app)
        val initialBand = if (prefer5Ghz) {
            WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
        } else {
            WifiP2pConfig.GROUP_OWNER_BAND_AUTO
        }

        runCatching {
            mgr.requestGroupInfo(ch) { existing ->
                when {
                    existing != null && existing.isGroupOwner && existing.networkName == DIRECT_SSID -> {
                        pollGroupReady(0)
                    }
                    existing != null -> {
                        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                mainHandler.postDelayed({ createWithBand(initialBand, prefer5Ghz) }, 200L)
                            }
                            override fun onFailure(reason: Int) {
                                mainHandler.postDelayed({ createWithBand(initialBand, prefer5Ghz) }, 200L)
                            }
                        })
                    }
                    else -> {
                        mainHandler.postDelayed({ createWithBand(initialBand, prefer5Ghz) }, 100L)
                    }
                }
            }
        }.onFailure {
            mainHandler.postDelayed({ createWithBand(initialBand, prefer5Ghz) }, 100L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLegacyLocalOnlyHotspot(
        context: Context,
        onClearHotspotPeers: () -> Unit,
        ensureServerStarted: (Context) -> Unit,
        onStateChanged: () -> Unit,
        onResult: (Boolean, String?) -> Unit
    ) {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            hotspotStarting = false
            onStateChanged()
            onResult(false, "Wi-Fi hardware unavailable")
            return
        }
        runCatching {
            wm.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) {
                        hotspotStarting = false
                        if (reservation == null) {
                            onResult(false, "Could not start Offline Hotspot")
                            onStateChanged()
                            return
                        }
                        hotspotReservation = reservation
                        var ssid: String? = null
                        var pass: String? = null
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val cfg = reservation.softApConfiguration
                            ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                cfg.wifiSsid?.toString()?.trim('"') ?: @Suppress("DEPRECATION") cfg.ssid
                            } else {
                                @Suppress("DEPRECATION") cfg.ssid
                            }
                            pass = cfg.passphrase
                        } else {
                            @Suppress("DEPRECATION")
                            val cfg = reservation.wifiConfiguration
                            @Suppress("DEPRECATION")
                            ssid = cfg?.SSID?.trim('"')
                            @Suppress("DEPRECATION")
                            pass = cfg?.preSharedKey?.trim('"')
                        }
                        localHotspotCredentials = (ssid?.takeIf { it.isNotBlank() } ?: "SupaBeam_AP") to pass
                        lastAdvertisedRadarSig = ""
                        onClearHotspotPeers()
                        ensureServerStarted(context)
                        SupaBeamMdns.announceNow()
                        onStateChanged()
                        onResult(true, null)
                    }

                    override fun onStopped() {
                        hotspotStarting = false
                        hotspotReservation = null
                        if (!p2pGroupActive) localHotspotCredentials = null
                        onClearHotspotPeers()
                        onStateChanged()
                    }

                    override fun onFailed(reason: Int) {
                        hotspotStarting = false
                        hotspotReservation = null
                        if (!p2pGroupActive) localHotspotCredentials = null
                        onClearHotspotPeers()
                        val msg = when (reason) {
                            ERROR_TETHERING_DISALLOWED -> "Hotspot disabled by device policy"
                            ERROR_INCOMPATIBLE_MODE -> "Turn off system Hotspot or tethering first"
                            ERROR_NO_CHANNEL -> "No Wi-Fi channel available right now"
                            else -> "Could not start Offline Hotspot"
                        }
                        onStateChanged()
                        onResult(false, msg)
                    }
                },
                mainHandler
            )
        }.onFailure { err ->
            hotspotStarting = false
            onStateChanged()
            onResult(false, err.message ?: "Could not start Offline Hotspot")
        }
    }

    fun stopLocalHotspot(onClearHotspotPeers: () -> Unit, onStateChanged: () -> Unit) {
        hotspotStarting = false
        lastAdvertisedRadarSig = ""
        unregisterP2pReceiver()
        val mgr = p2pManager
        val ch = p2pChannel
        p2pGroupActive = false
        p2pConnectedClientCount = 0
        p2pChannel = null
        p2pManager = null
        if (mgr != null && ch != null) {
            runCatching { mgr.clearLocalServices(ch, null) }
            runCatching { mgr.removeGroup(ch, null) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }
        runCatching { hotspotReservation?.close() }
        hotspotReservation = null
        localHotspotCredentials = null
        onClearHotspotPeers()
        onStateChanged()
    }
}

