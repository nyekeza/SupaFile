package com.supafile.app.engine

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.webkit.MimeTypeMap
import com.supafile.app.engine.SupaBeamHttpIo.describeUserAgent
import com.supafile.app.engine.SupaBeamHttpIo.drainSmallBody
import com.supafile.app.engine.SupaBeamHttpIo.jsonEsc
import com.supafile.app.engine.SupaBeamHttpIo.parseQuery
import com.supafile.app.engine.SupaBeamHttpIo.randomHex
import com.supafile.app.engine.SupaBeamHttpIo.readAsciiLine
import com.supafile.app.engine.SupaBeamHttpIo.readSmallBody
import com.supafile.app.engine.SupaBeamHttpIo.sendBytes
import com.supafile.app.engine.SupaBeamHttpIo.sendHtml
import com.supafile.app.engine.SupaBeamHttpIo.sendJson
import com.supafile.app.engine.SupaBeamHttpIo.sendText
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Headless SupaBeam HTTP/1.1 Keep-Alive Transfer Server & Session Coordinator.
 *
 * Delegates radio/Wi-Fi Direct (`DIRECT-SupaBeam` + Air Radar Bonjour) to [SupaBeamHotspot],
 * posture-jailed virtual paths/JSON/thumbnails to [SupaBeamStorage], and HTTP framing to [SupaBeamHttpIo].
 */
object WifiTransferServer {

    private const val SOCKET_BUF_BYTES = 1024 * 1024
    private const val STREAM_CHUNK_BYTES = 512 * 1024
    private const val SOCKET_SLICE_BYTES = 128 * 1024
    private const val PROGRESS_TICK_NS = 65_000_000L
    private const val KEEP_ALIVE_MAX_REQS = 300
    private const val MAX_CLIENT_WORKERS = 24
    const val IDLE_TIMEOUT_MS = 10 * 60_000L

    enum class Posture { BEAM, FOLDER, FULL_DRIVE }
    enum class AuthDecision { PENDING, APPROVED, DECLINED }

    class PendingClientAuth(
        val id: String = randomHex(6),
        val clientIp: String,
        val clientLabel: String
    ) {
        @Volatile var state: AuthDecision = AuthDecision.PENDING
    }

    data class TransferProgress(
        val fileName: String,
        val doneBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long,
        val incoming: Boolean,
        val cancelFlag: AtomicBoolean
    )

    data class LocalEndpoint(
        val ip: String,
        val isHotspotIface: Boolean
    )

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var appContext: Context? = null
    @Volatile var boundPort: Int = 8080
        private set
    @Volatile private var sessionSecret: String = randomHex(16)
    @Volatile var lastActivityElapsedMs: Long = SystemClock.elapsedRealtime()
        private set

    @Volatile var posture: Posture = Posture.FULL_DRIVE
        private set
    @Volatile var folderScopeDir: File? = null
        private set
    @Volatile private var stagedMap: LinkedHashMap<String, File>? = null
    @Volatile var stagedSourceItems: List<FileItem>? = null
        private set
    @Volatile var stagedTotalBytes: Long = 0L
        private set

    val receivedCount = AtomicInteger(0)
    @Volatile var lastReceivedDir: File? = null
        private set
    private val receivedNoticeLock = Any()
    private var pendingReceivedBatchCount = 0
    private var pendingReceivedBatchDir: File? = null
    private var readyReceivedNotice: Pair<Int, File>? = null
    private val flushReceivedNoticeRunnable = object : Runnable {
        override fun run() {
            if (activeStreamCount.get() > 0) {
                mainHandler.postDelayed(this, 450L)
                return
            }
            var emitted = false
            synchronized(receivedNoticeLock) {
                val cnt = pendingReceivedBatchCount
                val dir = pendingReceivedBatchDir
                if (cnt > 0 && dir != null) {
                    readyReceivedNotice = cnt to dir
                    pendingReceivedBatchCount = 0
                    pendingReceivedBatchDir = null
                    emitted = true
                }
            }
            if (emitted) notifyStateChanged()
        }
    }

    fun consumeReadyReceivedNotice(): Pair<Int, File>? = synchronized(receivedNoticeLock) {
        val out = readyReceivedNotice
        readyReceivedNotice = null
        out
    }

    val activeStreamCount = AtomicInteger(0)
    val liveSpeedBytesPerSec = AtomicLong(0L)
    @Volatile var activeTransferStatus: String? = null
        private set
    @Volatile var activeProgress: TransferProgress? = null
        private set
    @Volatile var currentClientAuth: PendingClientAuth? = null
        private set

    private val approvedClientIps = ConcurrentHashMap.newKeySet<String>()
    private val pendingByReqId = ConcurrentHashMap<String, PendingClientAuth>()
    private val connectedClients = ConcurrentHashMap<String, Long>()
    private val hotspotPeers = ConcurrentHashMap<String, Long>()

    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()
    private val progressListeners = CopyOnWriteArrayList<() -> Unit>()

    val hotspotStarting: Boolean get() = SupaBeamHotspot.hotspotStarting
    val localHotspotCredentials: Pair<String, String?>? get() = SupaBeamHotspot.localHotspotCredentials

    fun isRunning(): Boolean = running.get()
    fun isLocalHotspotActive(): Boolean = SupaBeamHotspot.isLocalHotspotActive()

    fun supaBeamDropDir(): File =
        File(FileUtils.internalRoot(), "Download/SupaBeam").apply { mkdirs() }

    fun describeLocalSaveDir(context: Context?, dir: File): String {
        val abs = dir.absolutePath.trimEnd('/')
        val internalPath = FileUtils.internalRoot().absolutePath.trimEnd('/')
        if (abs.startsWith("$internalPath/")) return abs.removePrefix("$internalPath/")
        val vols = if (context != null) FileUtils.refreshStorageVolumes(context) else FileUtils.storageRoots()
        for (vol in vols) {
            if (!vol.isRemovable) continue
            val vp = vol.path.trimEnd('/')
            val vName = vol.label.takeIf { it.isNotBlank() && it != "SD / USB drive" } ?: "External Storage"
            if (abs == vp) return vName
            if (abs.startsWith("$vp/")) return "$vName/${abs.removePrefix("$vp/")}"
        }
        return dir.name.ifBlank { "Download/SupaBeam" }
    }

    private fun touchActivity() {
        lastActivityElapsedMs = SystemClock.elapsedRealtime()
    }

    fun checkIdleAutoStop(): Boolean {
        if (!running.get()) return false
        if (activeStreamCount.get() > 0 || hotspotStarting) {
            touchActivity()
            return false
        }
        if (currentClientAuth?.state == AuthDecision.PENDING) return false
        if (SystemClock.elapsedRealtime() - lastActivityElapsedMs >= IDLE_TIMEOUT_MS) {
            stop()
            return true
        }
        return false
    }

    fun addStateListener(l: () -> Unit) { stateListeners.add(l) }
    fun removeStateListener(l: () -> Unit) { stateListeners.remove(l) }
    fun addProgressListener(l: () -> Unit) { progressListeners.add(l) }
    fun removeProgressListener(l: () -> Unit) { progressListeners.remove(l) }

    private fun notifyStateChanged() {
        if (running.get() && localHotspotCredentials != null) {
            val ctx = appContext
            mainHandler.post {
                SupaBeamHotspot.syncAirRadarAdvertisement(
                    context = ctx,
                    serverRunning = running.get(),
                    boundPort = boundPort,
                    mode = SupaBeamStorage.portalModeString(posture),
                    writable = posture != Posture.BEAM,
                    beamedCount = stagedMap?.size ?: 0,
                    beamedBytes = stagedTotalBytes,
                    token = sessionSecret,
                    deviceLabel = if (ctx != null) deviceName(ctx) else "Android"
                )
            }
        }
        stateListeners.forEach { runCatching { it() } }
    }

    private fun notifyProgressChanged() {
        progressListeners.forEach { runCatching { it() } }
    }

    fun activeClientCount(): Int {
        val cutoff = System.currentTimeMillis() - 90_000L
        connectedClients.entries.removeIf { it.value < cutoff }
        return connectedClients.size
    }

    fun hotspotPeerCount(): Int {
        val cutoff = System.currentTimeMillis() - 180_000L
        hotspotPeers.entries.removeIf { it.value < cutoff }
        return maxOf(SupaBeamHotspot.p2pConnectedClientCount, hotspotPeers.size)
    }

    private fun recordHotspotPeer(ip: String) {
        touchActivity()
        if (hotspotPeers.put(ip, System.currentTimeMillis()) == null) notifyStateChanged()
    }

    // ---- Radio & Network Facade (delegated to SupaBeamHotspot) ---------------
    internal fun isBlockedIfaceName(lowerName: String): Boolean =
        SupaBeamHotspot.isBlockedIfaceName(appContext, lowerName)

    internal fun isHotspotIfaceName(lowerName: String, staIface: String? = null): Boolean =
        SupaBeamHotspot.isHotspotIfaceName(lowerName, staIface, appContext)

    fun findLocalEndpoint(): LocalEndpoint? = SupaBeamHotspot.findLocalEndpoint(appContext)
    fun findLanIpv4(): String? = findLocalEndpoint()?.ip
    fun isWifiRadioEnabled(context: Context): Boolean = SupaBeamHotspot.isWifiRadioEnabled(context)
    fun isWifiRadioEnabling(context: Context): Boolean = SupaBeamHotspot.isWifiRadioEnabling(context)
    fun isSystemHotspotActive(context: Context): Boolean = SupaBeamHotspot.isSystemHotspotActive(context)
    private fun hasActiveHotspotInterface(): Boolean = isLocalHotspotActive() || findLocalEndpoint()?.isHotspotIface == true
    fun hasConnectedLocalLink(): Boolean = hasActiveHotspotInterface() || findLocalEndpoint() != null
    fun isNetworkReady(context: Context): Boolean = isWifiRadioEnabled(context) || hasConnectedLocalLink()
    fun serverUrl(): String? = findLanIpv4()?.let { "http://$it:$boundPort" }

    /** Human-friendly address using the mDNS hostname, so it is easy to type on the other device. */
    fun serverDisplayUrl(): String? =
        if (SupaBeamMdns.isActive()) "http://${SupaBeamMdns.HOSTNAME}:$boundPort" else serverUrl()
    fun hotspotWifiQrPayload(): String? = SupaBeamHotspot.hotspotWifiQrPayload()

    fun pollHotspotPeers() {
        SupaBeamHotspot.pollHotspotPeers {
            touchActivity()
            notifyStateChanged()
        }
    }

    fun startLocalHotspot(context: Context, onResult: (Boolean, String?) -> Unit) {
        touchActivity()
        val app = context.applicationContext
        appContext = app
        SupaBeamHotspot.startLocalHotspot(
            context = app,
            onClearHotspotPeers = { hotspotPeers.clear() },
            ensureServerStarted = { ctx -> if (!running.get()) start(ctx) },
            onStateChanged = ::notifyStateChanged,
            onResult = onResult
        )
    }

    fun stopLocalHotspot() {
        SupaBeamHotspot.stopLocalHotspot(
            onClearHotspotPeers = { hotspotPeers.clear() },
            onStateChanged = ::notifyStateChanged
        )
    }

    // ---- Device Identity & Storage Postures ----------------------------------
    fun deviceName(context: Context): String {
        val sysName = runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()?.trim()
        if (!sysName.isNullOrEmpty()) return sysName
        val mfr = Build.MANUFACTURER.orEmpty().trim()
        val mod = Build.MODEL.orEmpty().trim()
        val combined = if (mod.startsWith(mfr, ignoreCase = true)) mod else "$mfr $mod".trim()
        return combined.ifEmpty { "Android" }
    }

    fun describeItems(items: List<FileItem>): String = when {
        items.isEmpty() -> ""
        items.size == 1 -> items[0].name
        else -> "${items.size} items"
    }

    fun setStagedFiles(items: List<FileItem>?) {
        touchActivity()
        if (items.isNullOrEmpty()) {
            stagedMap = null
            stagedSourceItems = null
            stagedTotalBytes = 0L
            if (posture == Posture.BEAM) {
                posture = Posture.FULL_DRIVE
                folderScopeDir = null
            }
            notifyStateChanged()
            return
        }
        val clean = ArrayList<FileItem>(items.size)
        val map = LinkedHashMap<String, File>()
        for (item in items) {
            val f = File(item.path)
            if (!f.exists()) continue
            var key = f.name.ifBlank { "item" }
            if (map.containsKey(key)) {
                val dot = key.lastIndexOf('.')
                val stem = if (dot > 0 && !f.isDirectory) key.substring(0, dot) else key
                val ext = if (dot > 0 && !f.isDirectory) key.substring(dot) else ""
                var idx = 2
                while (map.containsKey("$stem ($idx)$ext")) idx++
                key = "$stem ($idx)$ext"
            }
            map[key] = f
            clean.add(item)
        }
        if (map.isEmpty()) return
        stagedMap = map
        stagedSourceItems = clean
        folderScopeDir = null
        posture = Posture.BEAM
        stagedTotalBytes = clean.sumOf { if (it.isDirectory) 0L else it.size.coerceAtLeast(0L) }

        val snapshot = map.values.toList()
        Thread({
            var total = 0L
            for (f in snapshot) total += FileOps.sizeOf(f)
            if (stagedMap === map) {
                stagedTotalBytes = total
                notifyStateChanged()
            }
        }, "SupaBeam-SizeCalc").apply { isDaemon = true; start() }

        notifyStateChanged()
    }

    fun switchToBeamPosture() {
        if (stagedMap.isNullOrEmpty()) return
        touchActivity()
        posture = Posture.BEAM
        folderScopeDir = null
        notifyStateChanged()
    }

    fun switchToFolderPosture(dir: File) {
        if (!dir.isDirectory) return
        touchActivity()
        posture = Posture.FOLDER
        folderScopeDir = dir
        notifyStateChanged()
    }

    fun switchToFullDrivePosture() {
        touchActivity()
        posture = Posture.FULL_DRIVE
        folderScopeDir = null
        notifyStateChanged()
    }

    private fun fallbackInvalidFolderToFullDrive() {
        posture = Posture.FULL_DRIVE
        folderScopeDir = null
    }

    fun resolveClientAuth(id: String, approve: Boolean) {
        touchActivity()
        val req = pendingByReqId[id] ?: currentClientAuth?.takeIf { it.id == id } ?: return
        req.state = if (approve) AuthDecision.APPROVED else AuthDecision.DECLINED
        if (approve) approvedClientIps.add(req.clientIp)
        if (currentClientAuth?.id == id) currentClientAuth = null
        notifyStateChanged()
    }

    // ---- Server Lifecycle ----------------------------------------------------
    fun start(
        context: Context,
        folderScope: File? = null,
        selection: List<FileItem>? = null
    ): Boolean {
        val app = context.applicationContext
        appContext = app
        touchActivity()

        when {
            !selection.isNullOrEmpty() -> setStagedFiles(selection)
            folderScope != null && folderScope.isDirectory -> switchToFolderPosture(folderScope)
            !running.get() && stagedMap.isNullOrEmpty() && folderScopeDir == null -> {
                posture = Posture.FULL_DRIVE
                folderScopeDir = null
            }
        }

        if (running.get()) {
            SupaBeamService.start(app)
            notifyStateChanged()
            return true
        }

        val candidates = intArrayOf(8080, 8088, 8888, 9090, 0)
        var bound: ServerSocket? = null
        for (p in candidates) {
            bound = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = SOCKET_BUF_BYTES
                    bind(InetSocketAddress("0.0.0.0", p), 128)
                }
            }.getOrNull()
            if (bound != null) break
        }
        val server = bound ?: return false

        serverSocket = server
        boundPort = server.localPort
        sessionSecret = randomHex(16)
        approvedClientIps.clear()
        pendingByReqId.clear()
        connectedClients.clear()
        hotspotPeers.clear()
        currentClientAuth = null
        receivedCount.set(0)
        lastReceivedDir = null
        synchronized(receivedNoticeLock) {
            pendingReceivedBatchCount = 0
            pendingReceivedBatchDir = null
            readyReceivedNotice = null
        }
        activeStreamCount.set(0)
        liveSpeedBytesPerSec.set(0L)
        activeTransferStatus = null
        activeProgress = null
        running.set(true)

        // Keep slow or idle peers from growing an unbounded number of threads.
        val pool = ThreadPoolExecutor(
            0, MAX_CLIENT_WORKERS, 60L, TimeUnit.SECONDS, SynchronousQueue(),
            { r -> Thread(r, "SupaBeam-Worker").apply { isDaemon = true } }
        )
        workerPool = pool
        SupaBeamService.start(app)
        SupaBeamMdns.start(::recordHotspotPeer)

        Thread({
            try {
                while (running.get() && !server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    if (!SupaBeamHotspot.isPrivateLocalIpv4(client.inetAddress)) {
                        runCatching { client.close() }
                        continue
                    }
                    try {
                        pool.execute { handleKeepAliveConnection(client) }
                    } catch (_: RejectedExecutionException) {
                        // At capacity or shutting down: close only this connection.
                        runCatching { client.close() }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                running.set(false)
                notifyStateChanged()
            }
        }, "SupaBeam-Accept").apply { isDaemon = true; start() }

        notifyStateChanged()
        return true
    }

    fun stop() {
        val ctx = appContext
        running.set(false)
        SupaBeamMdns.stop()
        activeProgress?.cancelFlag?.set(true)
        activeProgress = null
        currentClientAuth = null
        pendingByReqId.clear()
        approvedClientIps.clear()
        connectedClients.clear()
        hotspotPeers.clear()
        activeTransferStatus = null
        liveSpeedBytesPerSec.set(0L)
        activeStreamCount.set(0)
        receivedCount.set(0)
        lastReceivedDir = null
        mainHandler.removeCallbacks(flushReceivedNoticeRunnable)
        synchronized(receivedNoticeLock) {
            pendingReceivedBatchCount = 0
            pendingReceivedBatchDir = null
            readyReceivedNotice = null
        }
        stagedMap = null
        stagedSourceItems = null
        stagedTotalBytes = 0L
        posture = Posture.FULL_DRIVE
        folderScopeDir = null
        SupaBeamStorage.clearThumbCache()

        stopLocalHotspot()
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        ctx?.let { SupaBeamService.stop(it) }
        notifyStateChanged()
    }

    // ---- Persistent HTTP/1.1 Keep-Alive Router -------------------------------
    private fun isClientAuthorized(clientIp: String, headers: Map<String, String>): Boolean {
        if (isLocalHotspotActive()) return true
        if (approvedClientIps.contains(clientIp)) return true
        if (headers["x-supabeam-token"]?.trim() == sessionSecret) {
            approvedClientIps.add(clientIp)
            return true
        }
        for (part in headers["cookie"].orEmpty().split(';')) {
            val kv = part.trim()
            if (kv.startsWith("sb_sess=") && kv.substringAfter("sb_sess=").trim() == sessionSecret) {
                approvedClientIps.add(clientIp)
                return true
            }
        }
        return false
    }

    private fun handleKeepAliveConnection(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.tcpNoDelay = true
                runCatching { s.sendBufferSize = SOCKET_BUF_BYTES }
                runCatching { s.receiveBufferSize = SOCKET_BUF_BYTES }
                s.soTimeout = 30_000

                val clientIp = (s.inetAddress as? Inet4Address)?.hostAddress ?: return
                if (isOwnSocketAddress(s) || SupaBeamHotspot.isDirectHotspotOrUsbLocalAddr(appContext, s.localAddress)) {
                    approvedClientIps.add(clientIp)
                }
                val rawIn = BufferedInputStream(s.getInputStream(), 64 * 1024)
                val rawOut = s.getOutputStream()
                val ioBuf = ByteArray(STREAM_CHUNK_BYTES)

                var reqCount = 0
                while (running.get() && reqCount < KEEP_ALIVE_MAX_REQS) {
                    val reqLine = readAsciiLine(rawIn) ?: break
                    if (reqLine.isEmpty()) continue
                    val parts = reqLine.split(' ')
                    if (parts.size < 2) break
                    val method = parts[0].uppercase(Locale.ROOT)
                    val rawTarget = parts[1]

                    val headers = HashMap<String, String>(12)
                    while (true) {
                        val hLine = readAsciiLine(rawIn) ?: break
                        if (hLine.isEmpty()) break
                        val colon = hLine.indexOf(':')
                        if (colon > 0) {
                            headers[hLine.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                                hLine.substring(colon + 1).trim()
                        }
                    }

                    touchActivity()
                    reqCount++
                    val clientWantsClose = headers["connection"]?.equals("close", ignoreCase = true) == true
                    val keepAlive = !clientWantsClose && reqCount < KEEP_ALIVE_MAX_REQS

                    val shouldContinue = dispatchRequest(
                        s = s,
                        clientIp = clientIp,
                        method = method,
                        rawTarget = rawTarget,
                        headers = headers,
                        rawIn = rawIn,
                        out = rawOut,
                        ioBuf = ioBuf,
                        keepAlive = keepAlive
                    )
                    if (!shouldContinue || !keepAlive) break
                    s.soTimeout = 30_000
                }
            }
        }
    }

    private fun dispatchRequest(
        s: Socket,
        clientIp: String,
        method: String,
        rawTarget: String,
        headers: Map<String, String>,
        rawIn: InputStream,
        out: OutputStream,
        ioBuf: ByteArray,
        keepAlive: Boolean
    ): Boolean {
        val qIdx = rawTarget.indexOf('?')
        val urlPath = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = parseQuery(if (qIdx >= 0) rawTarget.substring(qIdx + 1) else "")
        val ctx = appContext
        val prefs = if (ctx != null) AppPrefs(ctx) else null
        val devName = if (ctx != null) deviceName(ctx) else "Android"
        val contentLen = headers["content-length"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val dropDir = supaBeamDropDir()

        if (method == "POST" && urlPath == "/api/auth-request") {
            drainSmallBody(rawIn, contentLen)
            if (isClientAuthorized(clientIp, headers)) {
                sendBytes(out, 204, "text/plain", ByteArray(0), keepAlive)
                return true
            }
            val existing = pendingByReqId.values.firstOrNull {
                it.clientIp == clientIp && it.state == AuthDecision.PENDING
            }
            val req = existing ?: PendingClientAuth(
                clientIp = clientIp,
                clientLabel = describeUserAgent(headers["user-agent"])
            ).also {
                pendingByReqId[it.id] = it
                currentClientAuth = it
                notifyStateChanged()
            }
            sendText(out, 200, req.id, keepAlive)
            return true
        }

        if (method == "GET" && urlPath == "/api/auth-poll") {
            val req = pendingByReqId[query["req"].orEmpty()]
            if (isClientAuthorized(clientIp, headers) || req?.state == AuthDecision.APPROVED) {
                approvedClientIps.add(clientIp)
                recordConnectedClient(s, clientIp)
                sendBytes(
                    out, 200, "text/plain; charset=UTF-8", "APPROVED".toByteArray(Charsets.UTF_8), keepAlive,
                    extraHeaders = "Set-Cookie: sb_sess=$sessionSecret; Path=/; HttpOnly; SameSite=Lax\r\n"
                )
                return true
            }
            if (req?.state == AuthDecision.DECLINED) {
                sendText(out, 403, "DECLINED", keepAlive)
                return true
            }
            sendText(out, 202, "PENDING", keepAlive)
            return true
        }

        if (method == "GET" && (urlPath == "/" || urlPath == "/index.html")) {
            return if (isClientAuthorized(clientIp, headers)) {
                recordConnectedClient(s, clientIp)
                sendHtml(
                    out,
                    SupaBeamPortal.buildWorkspaceHtml(devName),
                    keepAlive,
                    extraHeaders = "Set-Cookie: sb_sess=$sessionSecret; Path=/; HttpOnly; SameSite=Lax\r\n"
                )
                true
            } else {
                sendHtml(out, SupaBeamPortal.buildAuthHtml(devName, clientIp), keepAlive)
                true
            }
        }

        if (!isClientAuthorized(clientIp, headers)) {
            if (contentLen in 1L..65536L) drainSmallBody(rawIn, contentLen)
            sendText(out, 401, "Unauthorized", keepAlive = false)
            return false
        }
        recordConnectedClient(s, clientIp)

        if (method == "GET" && urlPath == "/api/ping") {
            val sig = SupaBeamStorage.currentScopeSig(posture, folderScopeDir, stagedMap?.size ?: 0)
            sendJson(out, "{\"scopeSig\":\"${jsonEsc(sig)}\"}", keepAlive)
            return true
        }

        if (method == "GET" && urlPath == "/api/bootstrap") {
            sendJson(
                out,
                SupaBeamStorage.buildBootstrapJson(
                    ctx = ctx,
                    deviceLabel = devName,
                    posture = posture,
                    folderScopeDir = folderScopeDir,
                    stagedMap = stagedMap,
                    stagedTotalBytes = stagedTotalBytes,
                    sessionSecret = sessionSecret,
                    writable = posture != Posture.BEAM,
                    dropDir = dropDir,
                    onInvalidFolderFallback = ::fallbackInvalidFolderToFullDrive
                ),
                keepAlive
            )
            return true
        }

        if (method == "GET" && urlPath == "/api/list") {
            sendJson(
                out,
                SupaBeamStorage.buildFolderListJson(
                    ctx = ctx,
                    prefs = prefs,
                    posture = posture,
                    folderScopeDir = folderScopeDir,
                    stagedMap = stagedMap,
                    writable = posture != Posture.BEAM,
                    dropDir = dropDir,
                    vpathRaw = query["p"].orEmpty(),
                    onInvalidFolderFallback = ::fallbackInvalidFolderToFullDrive
                ),
                keepAlive
            )
            return true
        }

        if (method == "GET" && urlPath == "/api/search") {
            sendJson(
                out,
                SupaBeamStorage.buildSearchJson(
                    ctx = ctx,
                    prefs = prefs,
                    posture = posture,
                    folderScopeDir = folderScopeDir,
                    stagedMap = stagedMap,
                    dropDir = dropDir,
                    query = query["q"].orEmpty().trim(),
                    onInvalidFolderFallback = ::fallbackInvalidFolderToFullDrive
                ),
                keepAlive
            )
            return true
        }

        if (method == "POST" && urlPath == "/api/manifest") {
            val vpaths = readSmallBody(rawIn, contentLen, 512_000)
                .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            sendJson(
                out,
                SupaBeamStorage.buildRecursiveManifestJson(
                    ctx = ctx,
                    prefs = prefs,
                    posture = posture,
                    folderScopeDir = folderScopeDir,
                    stagedMap = stagedMap,
                    dropDir = dropDir,
                    vpaths = vpaths,
                    onInvalidFolderFallback = ::fallbackInvalidFolderToFullDrive
                ),
                keepAlive
            )
            return true
        }

        if (method == "GET" && urlPath == "/api/thumb") {
            val target = SupaBeamStorage.resolveReadFile(
                ctx, prefs, posture, folderScopeDir, stagedMap, dropDir, query["p"].orEmpty(), ::fallbackInvalidFolderToFullDrive
            )
            if (target == null || !target.isFile) {
                sendText(out, 404, "Not found", keepAlive)
                return true
            }
            val etag = "\"th-${target.lastModified()}-${target.length()}\""
            if (headers["if-none-match"] == etag) {
                sendBytes(
                    out, 304, "image/jpeg", ByteArray(0), keepAlive,
                    extraHeaders = "ETag: $etag\r\nCache-Control: private, max-age=3600\r\n"
                )
                return true
            }
            val jpeg = SupaBeamStorage.obtainThumbnailJpeg(target)
            if (jpeg == null) {
                sendText(out, 404, "No thumbnail", keepAlive)
                return true
            }
            sendBytes(
                out, 200, "image/jpeg", jpeg, keepAlive,
                extraHeaders = "ETag: $etag\r\nCache-Control: private, max-age=3600\r\n"
            )
            return true
        }

        if (method == "GET" && urlPath == "/api/raw") {
            val target = SupaBeamStorage.resolveReadFile(
                ctx, prefs, posture, folderScopeDir, stagedMap, dropDir, query["p"].orEmpty(), ::fallbackInvalidFolderToFullDrive
            )
            if (target == null || !target.isFile) {
                sendText(out, 404, "Not found", keepAlive)
                return true
            }
            val customDlName = query["name"]?.let { FileOps.sanitizeName(it.trim()) }?.takeIf { it.isNotEmpty() }
            activeStreamCount.incrementAndGet()
            notifyStateChanged()
            val completedCleanly = try {
                s.soTimeout = 60_000
                serveFileStream(
                    out = out,
                    ioBuf = ioBuf,
                    file = target,
                    rangeHeader = headers["range"],
                    ifNoneMatch = headers["if-none-match"],
                    forceDownload = query["dl"] == "1",
                    keepAlive = keepAlive,
                    downloadNameOverride = customDlName
                )
            } finally {
                touchActivity()
                activeStreamCount.decrementAndGet()
                if (activeStreamCount.get() <= 0) {
                    liveSpeedBytesPerSec.set(0L)
                    activeTransferStatus = null
                    activeProgress = null
                }
                notifyProgressChanged()
                notifyStateChanged()
            }
            if (headers["range"] == null || headers["range"]?.startsWith("bytes=0-") == true) {
                notifyStateChanged()
            }
            return completedCleanly
        }

        if (posture == Posture.BEAM) {
            if (contentLen in 1L..65536L) drainSmallBody(rawIn, contentLen)
            sendText(out, 403, "Read-only mode", keepAlive = false)
            return false
        }

        if (method == "PUT" && urlPath == "/api/upload") {
            val baseDir = SupaBeamStorage.resolveWritableDirectory(
                ctx, prefs, posture, folderScopeDir, stagedMap, dropDir, query["dir"].orEmpty(), ::fallbackInvalidFolderToFullDrive
            ) ?: dropDir
            val cleanSub = query["sub"].orEmpty().replace('\\', '/')
                .split('/')
                .map { FileOps.sanitizeName(it.trim()) }
                .filter { it.isNotEmpty() && it != "." && it != ".." }
                .joinToString("/")
            val targetDir = if (cleanSub.isEmpty()) baseDir else File(baseDir, cleanSub).apply { mkdirs() }
            val canonTargetDir = runCatching { targetDir.canonicalFile }.getOrNull()
            val canonBaseDir = runCatching { baseDir.canonicalFile }.getOrNull()
            if (canonTargetDir == null || canonBaseDir == null ||
                (canonTargetDir.path != canonBaseDir.path && !canonTargetDir.path.startsWith("${canonBaseDir.path}/"))
            ) {
                sendText(out, 403, "Invalid target", keepAlive = false)
                return false
            }
            if (!headers.containsKey("content-length")) {
                sendText(out, 411, "Content-Length required", keepAlive = false)
                return false
            }
            val usable = runCatching { canonTargetDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
            if (contentLen > 0L && usable in 1L until (contentLen + 8L * 1024L * 1024L)) {
                if (contentLen <= 65536L) drainSmallBody(rawIn, contentLen)
                sendText(out, 507, "Not enough free storage on phone", keepAlive = false)
                return false
            }
            s.soTimeout = 0
            val rawName = FileOps.sanitizeName(query["name"].orEmpty()).ifEmpty { "upload.bin" }
            val saved = receiveHttpUpload(rawIn, ioBuf, File(canonTargetDir, rawName), contentLen)
            if (saved == null) {
                sendText(out, 499, "Upload interrupted", keepAlive = false)
                return false
            }
            query["mtime"]?.toLongOrNull()?.takeIf { it > 0L }?.let {
                runCatching { saved.setLastModified(it) }
            }
            SupaBeamStorage.scheduleIndexFiles(ctx, listOf(saved))
            receivedCount.incrementAndGet()
            lastReceivedDir = canonBaseDir
            synchronized(receivedNoticeLock) {
                pendingReceivedBatchCount++
                pendingReceivedBatchDir = canonBaseDir
            }
            mainHandler.removeCallbacks(flushReceivedNoticeRunnable)
            mainHandler.postDelayed(flushReceivedNoticeRunnable, 750L)
            notifyStateChanged()
            sendText(out, 200, "OK", keepAlive)
            return true
        }

        sendText(out, 404, "Not found", keepAlive)
        return true
    }

    private fun isOwnSocketAddress(s: Socket): Boolean {
        val remote = s.inetAddress ?: return true
        if (remote.isLoopbackAddress || remote == s.localAddress) return true
        return runCatching { NetworkInterface.getByInetAddress(remote) != null }.getOrDefault(false)
    }

    private fun recordConnectedClient(s: Socket, ip: String) {
        if (isOwnSocketAddress(s)) return
        if (connectedClients.put(ip, System.currentTimeMillis()) == null) notifyStateChanged()
    }

    // ---- Zero-Double-Copy 512 KB Streaming I/O -------------------------------
    private fun serveFileStream(
        out: OutputStream,
        ioBuf: ByteArray,
        file: File,
        rangeHeader: String?,
        ifNoneMatch: String?,
        forceDownload: Boolean,
        keepAlive: Boolean,
        downloadNameOverride: String? = null
    ): Boolean {
        val total = file.length().coerceAtLeast(0L)
        val etag = "\"f-${file.lastModified()}-$total\""
        if (rangeHeader == null && ifNoneMatch == etag) {
            sendBytes(out, 304, "application/octet-stream", ByteArray(0), keepAlive, extraHeaders = "ETag: $etag\r\n")
            return true
        }

        val ext = file.extension.lowercase(Locale.ROOT)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: FileUtils.mimeTypeOf(ext).takeIf { it != "*/*" }
            ?: "application/octet-stream"
        val dispType = if (forceDownload) "attachment" else "inline"
        val effectiveName = if (forceDownload && !downloadNameOverride.isNullOrBlank()) downloadNameOverride else file.name
        val safeAscii = effectiveName.replace("\"", "_").replace("\r", "").replace("\n", "")
        val encodedUtf8 = URLEncoder.encode(effectiveName, "UTF-8").replace("+", "%20")

        var start = 0L
        var end = (total - 1L).coerceAtLeast(0L)
        var partial = false
        if (total > 0L && rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val sPart = spec.substring(0, dash).trim()
                val ePart = spec.substring(dash + 1).trim()
                if (sPart.isEmpty()) {
                    val suffix = ePart.toLongOrNull() ?: 0L
                    if (suffix > 0L) {
                        start = (total - suffix).coerceAtLeast(0L)
                        partial = true
                    }
                } else {
                    val sVal = sPart.toLongOrNull()
                    val eVal = if (ePart.isEmpty()) total - 1L else ePart.toLongOrNull()
                    if (sVal != null && eVal != null && sVal in 0 until total) {
                        start = sVal
                        end = eVal.coerceAtMost(total - 1L)
                        if (start <= end) partial = true
                    }
                }
            }
        }

        val sendLen = if (total == 0L) 0L else (end - start + 1L)
        val status = if (partial) "206 Partial Content" else "200 OK"
        val connHdr = if (keepAlive) "keep-alive\r\nKeep-Alive: timeout=30, max=300" else "close"
        val hdr = buildString(340) {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(mime).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("ETag: ").append(etag).append("\r\n")
            append("Content-Length: ").append(sendLen).append("\r\n")
            if (partial) append("Content-Range: bytes $start-$end/$total\r\n")
            append("Content-Disposition: $dispType; filename=\"$safeAscii\"; filename*=UTF-8''$encodedUtf8\r\n")
            append("Connection: ").append(connHdr).append("\r\n\r\n")
        }
        out.write(hdr.toByteArray(Charsets.UTF_8))

        if (sendLen > 0L) {
            val trackUi = forceDownload || sendLen >= 64 * 1024L
            val cancelFlag = AtomicBoolean(false)
            val startNs = System.nanoTime()
            var lastTickNs = startNs
            var lastBytes = 0L
            var emaBps = 0.0
            var moved = 0L

            if (trackUi) {
                activeTransferStatus = "Sending ${file.name}…"
                activeProgress = TransferProgress(
                    fileName = file.name,
                    doneBytes = 0L,
                    totalBytes = sendLen,
                    speedBytesPerSec = liveSpeedBytesPerSec.get(),
                    incoming = false,
                    cancelFlag = cancelFlag
                )
                notifyProgressChanged()
            }

            FileInputStream(file).use { fis ->
                if (start > 0L) fis.channel.position(start)
                var rem = sendLen
                while (rem > 0L) {
                    if (cancelFlag.get()) return false
                    val n = fis.read(ioBuf, 0, minOf(ioBuf.size.toLong(), rem).toInt())
                    if (n <= 0) return false
                    var off = 0
                    while (off < n) {
                        if (cancelFlag.get()) return false
                        val step = minOf(SOCKET_SLICE_BYTES, n - off)
                        out.write(ioBuf, off, step)
                        off += step
                        rem -= step
                        moved += step

                        val now = System.nanoTime()
                        if (trackUi && now - lastTickNs >= PROGRESS_TICK_NS) {
                            touchActivity()
                            val dtSec = ((now - lastTickNs) / 1_000_000_000.0).coerceAtLeast(0.025)
                            val inst = (moved - lastBytes) / dtSec
                            emaBps = if (emaBps > 0.0) (emaBps * 0.68 + inst * 0.32) else inst
                            lastTickNs = now
                            lastBytes = moved
                            val speed = emaBps.toLong()
                            val pct = ((moved * 100L) / sendLen).toInt().coerceIn(0, 100)
                            liveSpeedBytesPerSec.set(speed)
                            activeTransferStatus = "Sending ${file.name} · ${FileUtils.formatSize(speed)}/s ($pct%)"
                            activeProgress = TransferProgress(
                                fileName = file.name,
                                doneBytes = moved,
                                totalBytes = sendLen,
                                speedBytesPerSec = speed,
                                incoming = false,
                                cancelFlag = cancelFlag
                            )
                            notifyProgressChanged()
                        }
                    }
                }
            }

            if (trackUi) {
                val totalSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.02)
                val finalSpeed = if (emaBps > 0.0) emaBps.toLong() else (sendLen / totalSec).toLong()
                liveSpeedBytesPerSec.set(finalSpeed)
                activeTransferStatus = "Sending ${file.name} · 100%"
                activeProgress = TransferProgress(
                    fileName = file.name,
                    doneBytes = sendLen,
                    totalBytes = sendLen,
                    speedBytesPerSec = finalSpeed,
                    incoming = false,
                    cancelFlag = cancelFlag
                )
                notifyProgressChanged()
            }
        }
        out.flush()
        return true
    }

    private fun receiveHttpUpload(
        rawIn: InputStream,
        ioBuf: ByteArray,
        requestedDest: File,
        contentLen: Long
    ): File? {
        val cancelFlag = AtomicBoolean(false)
        val parentDir = requestedDest.parentFile ?: supaBeamDropDir()
        parentDir.mkdirs()
        val tmpFile = File(parentDir, ".${requestedDest.name}.${randomHex(3)}.part")
        activeStreamCount.incrementAndGet()
        notifyStateChanged()
        var savedFile: File? = null
        try {
            activeProgress = TransferProgress(
                fileName = requestedDest.name,
                doneBytes = 0L,
                totalBytes = contentLen,
                speedBytesPerSec = 0L,
                incoming = true,
                cancelFlag = cancelFlag
            )
            notifyProgressChanged()
            FileOutputStream(tmpFile).use { fos ->
                var rem = contentLen
                var moved = 0L
                var lastTickNs = System.nanoTime()
                var lastBytes = 0L
                var emaBps = 0.0
                while (rem > 0L) {
                    if (cancelFlag.get()) throw IllegalStateException("Cancelled")
                    val n = rawIn.read(ioBuf, 0, minOf(ioBuf.size.toLong(), rem).toInt())
                    if (n <= 0) break
                    fos.write(ioBuf, 0, n)
                    rem -= n
                    moved += n
                    val now = System.nanoTime()
                    if (now - lastTickNs >= PROGRESS_TICK_NS) {
                        touchActivity()
                        val dtSec = ((now - lastTickNs) / 1_000_000_000.0).coerceAtLeast(0.04)
                        val inst = (moved - lastBytes) / dtSec
                        emaBps = if (emaBps > 0.0) (emaBps * 0.72 + inst * 0.28) else inst
                        lastTickNs = now
                        lastBytes = moved
                        val speed = emaBps.toLong()
                        val pct = if (contentLen > 0L) ((moved * 100L) / contentLen).toInt().coerceIn(0, 100) else 100
                        liveSpeedBytesPerSec.set(speed)
                        activeTransferStatus = "Receiving ${requestedDest.name} · ${FileUtils.formatSize(speed)}/s ($pct%)"
                        activeProgress = TransferProgress(
                            fileName = requestedDest.name,
                            doneBytes = moved,
                            totalBytes = contentLen,
                            speedBytesPerSec = speed,
                            incoming = true,
                            cancelFlag = cancelFlag
                        )
                        notifyProgressChanged()
                    }
                }
                if (rem > 0L) throw IllegalStateException("Incomplete upload")
                fos.flush()
                if (contentLen >= 8L * 1024L * 1024L) {
                    runCatching { fos.fd.sync() }
                }
                if (!cancelFlag.get()) {
                    val finalSpeed = emaBps.toLong().takeIf { it > 0L } ?: liveSpeedBytesPerSec.get()
                    activeProgress = TransferProgress(
                        fileName = requestedDest.name,
                        doneBytes = contentLen,
                        totalBytes = contentLen,
                        speedBytesPerSec = finalSpeed,
                        incoming = true,
                        cancelFlag = cancelFlag
                    )
                    notifyProgressChanged()
                }
            }
            if (!cancelFlag.get() && tmpFile.length() == contentLen) {
                val finalDest = FileUtils.uniqueFile(requestedDest)
                val movedOk = tmpFile.renameTo(finalDest) || runCatching {
                    tmpFile.copyTo(finalDest, overwrite = true)
                    tmpFile.delete()
                    true
                }.getOrDefault(false)
                if (movedOk) savedFile = finalDest
            }
        } catch (_: Throwable) {
            savedFile = null
        } finally {
            touchActivity()
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
            activeStreamCount.decrementAndGet()
            if (activeStreamCount.get() <= 0) {
                liveSpeedBytesPerSec.set(0L)
                activeTransferStatus = null
                activeProgress = null
            }
            notifyProgressChanged()
            notifyStateChanged()
        }
        return savedFile
    }
}

