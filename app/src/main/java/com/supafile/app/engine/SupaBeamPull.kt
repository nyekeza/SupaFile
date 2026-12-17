package com.supafile.app.engine

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.WindowManager
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.model.FileUtils
import com.supafile.app.ui.DirSnapshotCache
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.Notify
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.Socket
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Headless SupaBeam Multi-Lane Transfer Engine (`0` Android View/Widget imports):
 *  - **3-Lane Persistent HTTP/1.1 Keep-Alive Pull Engine** (`pullToSupaFile`) with byte-accurate
 *    `HTTP 206 Range` `.sbpart` resume.
 *  - **Bi-Directional 3-Lane Keep-Alive Push Engine** (`pushUrisToPeer`) into writable peer folders.
 */
object SupaBeamPull {

    private const val LANE_IO_BUF = 256 * 1024

    typealias PeerInfo = SupaBeamRadar.PeerInfo

    data class PullProgress(
        val currentFile: String,
        val doneFiles: Int,
        val totalFiles: Int,
        val doneBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long = 0L,
        val incoming: Boolean = true
    )

    private data class ManifestEntry(
        val vpath: String,
        val relPath: String,
        val size: Long,
        val mtime: Long
    )

    private data class OutgoingItem(
        val uri: Uri,
        val localFile: File?,
        val stagedTemp: File?,
        val name: String,
        val size: Long,
        val mtime: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeJob = AtomicBoolean(false)
    private val progressListeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile private var cancelFlag = false
    @Volatile var currentProgress: PullProgress? = null
        private set

    fun cancel() { cancelFlag = true }

    fun addProgressListener(l: () -> Unit) { progressListeners.add(l) }
    fun removeProgressListener(l: () -> Unit) { progressListeners.remove(l) }

    private fun updateGlobalProgress(next: PullProgress?) {
        currentProgress = next
        mainHandler.post { progressListeners.forEach { runCatching { it() } } }
    }

    fun progressPercent(prog: PullProgress): Int =
        if (prog.totalBytes > 0L) {
            ((prog.doneBytes * 100L) / prog.totalBytes).toInt().coerceIn(0, 100)
        } else {
            ((prog.doneFiles * 100) / prog.totalFiles.coerceAtLeast(1)).coerceIn(0, 100)
        }

    fun formatPullSummary(prog: PullProgress): Pair<String, String> {
        val pct = progressPercent(prog)
        val pctSuffix = if (prog.totalBytes > 0L || prog.doneFiles > 0) " ($pct%)" else ""
        val verb = if (prog.incoming) "Receiving" else "Sending"
        val spd = if (prog.speedBytesPerSec > 0L) " · ${FileUtils.formatSize(prog.speedBytesPerSec)}/s" else ""
        return "$verb ${prog.doneFiles + 1}/${prog.totalFiles}$pctSuffix" to "${prog.currentFile}$spd"
    }

    fun releasePeerNetworkIfIdle(context: Context) =
        SupaBeamRadar.releasePeerNetworkIfIdle(context, activeJob.get())

    private class ProgressTracker(
        private val totalFiles: Int,
        private val totalBytes: Long,
        private val incoming: Boolean,
        private val onProgressUi: ((PullProgress?) -> Unit)?
    ) {
        val doneBytes = AtomicLong(0L)
        val doneFiles = AtomicInteger(0)
        private val lastUiTickNs = AtomicLong(0L)
        private val jobStartNs = System.nanoTime()

        fun emit(fileName: String, force: Boolean) {
            val now = System.nanoTime()
            val prev = lastUiTickNs.get()
            if (!force && (now - prev < 70_000_000L || !lastUiTickNs.compareAndSet(prev, now))) return
            val curDone = doneBytes.get().coerceIn(0L, totalBytes.coerceAtLeast(1L))
            val dtSec = ((now - jobStartNs) / 1_000_000_000.0).coerceAtLeast(0.12)
            val spd = if (curDone > 65536L) (curDone / dtSec).toLong() else 0L
            val snap = PullProgress(fileName, doneFiles.get(), totalFiles, curDone, totalBytes, spd, incoming)
            updateGlobalProgress(snap)
            if (onProgressUi != null) mainHandler.post { onProgressUi.invoke(snap) }
        }
    }

    private fun runKeepAlivePool(
        laneCount: Int,
        threadPrefix: String,
        appCtx: Context,
        host: String,
        port: Int,
        token: String,
        work: (KeepAliveLane) -> Unit
    ) {
        val workers = Array(laneCount) { idx ->
            Thread({
                KeepAliveLane(appCtx, host, port, token).use(work)
            }, "$threadPrefix-$idx").apply { start() }
        }
        for (w in workers) runCatching { w.join() }
    }

    /** Connects via `WifiNetworkSpecifier` if discovered over Air Radar, then pulls `vpaths`. */
    fun receiveFromPeer(
        activity: MainActivity,
        peer: PeerInfo,
        vpaths: List<String> = listOf("sel"),
        destDir: File? = null,
        onProgressUi: ((PullProgress?) -> Unit)? = null,
        onDone: ((File?) -> Unit)? = null
    ) {
        if (peer.viaAirRadar && peer.ssid.isNotEmpty()) SupaBeamRadar.stopAirRadar()
        pullToSupaFile(
            activity = activity,
            host = peer.host,
            port = peer.port,
            token = peer.token,
            vpaths = vpaths,
            destDir = destDir,
            connectSsid = if (peer.viaAirRadar) peer.ssid else "",
            connectPass = if (peer.viaAirRadar) peer.pass else "",
            onProgressUi = onProgressUi,
            onDone = onDone
        )
    }

    /**
     * Pulls `vpaths` (`sel` or specific folders/files) into [destDir] (or `Download/SupaBeam/`)
     * over up to `3` persistent HTTP/1.1 Keep-Alive lanes with byte-accurate `HTTP 206 Range` `.sbpart` resume.
     */
    fun pullToSupaFile(
        activity: MainActivity,
        host: String,
        port: Int,
        token: String,
        vpaths: List<String>,
        destDir: File? = null,
        connectSsid: String = "",
        connectPass: String = "",
        onProgressUi: ((PullProgress?) -> Unit)? = null,
        onDone: ((File?) -> Unit)? = null
    ) {
        if (!activeJob.compareAndSet(false, true)) {
            Notify.show(activity, "Transfer already in progress", iconRes = R.drawable.ic_supabeam)
            return
        }
        cancelFlag = false
        val appCtx = activity.applicationContext
        val targetRoot = destDir ?: WifiTransferServer.supaBeamDropDir()
        val destLabel = WifiTransferServer.describeLocalSaveDir(appCtx, targetRoot)
        runCatching { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        Notify.show(
            activity,
            if (connectSsid.isNotEmpty() && SupaBeamRadar.specifierNetwork == null) "Connecting to $connectSsid…"
            else "Receiving into $destLabel…",
            iconRes = R.drawable.ic_supabeam
        )

        AppExecutors.io {
            var openedTarget: File? = null
            val savedCount = AtomicInteger(0)
            var errMsg: String? = null
            try {
                var activeHost = host
                if (connectSsid.isNotEmpty() && SupaBeamRadar.specifierNetwork == null) {
                    val conn = SupaBeamRadar.connectPeerNetworkBlocking(appCtx, connectSsid, connectPass)
                    if (conn == null) {
                        errMsg = "Could not connect to $connectSsid"
                    } else {
                        activeHost = conn.second
                    }
                }

                if (errMsg == null) {
                    var activeTok = token
                    val bodyBytes = vpaths.joinToString("\n").toByteArray(Charsets.UTF_8)
                    var mfResp = SupaBeamRadar.httpRequestText(
                        appCtx, activeHost, port, "POST", "/api/manifest", activeTok, bodyBytes, 4_500
                    )
                    if (mfResp.first == 401) {
                        activeTok = SupaBeamRadar.requestApprovalBlocking(appCtx, activeHost, port) { cancelFlag } ?: ""
                        if (activeTok.isNotEmpty()) {
                            mfResp = SupaBeamRadar.httpRequestText(
                                appCtx, activeHost, port, "POST", "/api/manifest", activeTok, bodyBytes, 4_500
                            )
                        }
                    }
                    if (mfResp.first != 200) {
                        errMsg = if (mfResp.first == 401) "Approval declined on sender phone" else "Could not reach sender phone"
                    } else {
                        val entries = parseManifest(mfResp.second)
                        if (entries.isEmpty()) {
                            errMsg = "Nothing to receive"
                        } else {
                            val dropRoot = targetRoot.apply { mkdirs() }
                            val totalBytes = entries.sumOf { it.size.coerceAtLeast(0L) }
                            val usable = runCatching { dropRoot.usableSpace }.getOrDefault(Long.MAX_VALUE)
                            if (totalBytes > 0L && usable in 1L until (totalBytes + 16L * 1024L * 1024L)) {
                                errMsg = "Not enough storage space (${FileUtils.formatSize(totalBytes)} needed)"
                            } else {
                                val topNames = LinkedHashSet<String>()
                                val topDirRemap = HashMap<String, String>()
                                val planned = ArrayList<Pair<ManifestEntry, File>>(entries.size)
                                for (entry in entries) {
                                    val cleanSegs = entry.relPath.replace('\\', '/')
                                        .split('/')
                                        .map { FileOps.sanitizeName(it.trim()) }
                                        .filter { it.isNotEmpty() && it != "." && it != ".." }
                                    if (cleanSegs.isEmpty()) continue
                                    val destFile: File = if (cleanSegs.size == 1) {
                                        FileUtils.uniqueFile(File(dropRoot, cleanSegs[0])).also { topNames.add(it.name) }
                                    } else {
                                        val rawTop = cleanSegs[0]
                                        val mappedTop = topDirRemap.getOrPut(rawTop) {
                                            var cand = rawTop
                                            var n = 2
                                            while (File(dropRoot, cand).exists() && !File(dropRoot, cand).isDirectory) {
                                                cand = "$rawTop ($n)"; n++
                                            }
                                            cand
                                        }
                                        topNames.add(mappedTop)
                                        var dir = File(dropRoot, mappedTop)
                                        for (s in 1 until cleanSegs.lastIndex) dir = File(dir, cleanSegs[s])
                                        dir.mkdirs()
                                        FileUtils.uniqueFile(File(dir, cleanSegs.last()))
                                    }
                                    planned.add(entry to destFile)
                                }

                                val totalCount = planned.size
                                val tracker = ProgressTracker(totalCount, totalBytes, incoming = true, onProgressUi = onProgressUi)
                                val savedPaths = ConcurrentLinkedQueue<String>()
                                val workQueue = ConcurrentLinkedQueue(planned)
                                val laneCount = if (totalCount >= 3 && (totalBytes / totalCount) < 32L * 1024L * 1024L) 3 else 1

                                if (planned.isNotEmpty()) tracker.emit(planned[0].second.name, force = true)

                                runKeepAlivePool(laneCount, "SupaBeam-Pull", appCtx, activeHost, port, activeTok) { lane ->
                                    while (!cancelFlag) {
                                        val (entry, destFile) = workQueue.poll() ?: break
                                        val partFile = File(destFile.parentFile, ".${destFile.name}.sbpart")
                                        var fileCreditedBytes = 0L
                                        var ok = false
                                        tracker.emit(destFile.name, force = false)

                                        for (tryIdx in 0..2) {
                                            if (cancelFlag) break
                                            val resumeOffset = if (tryIdx > 0 && partFile.exists()) partFile.length().coerceAtLeast(0L) else 0L
                                            ok = lane.downloadFileResumable(
                                                vpath = entry.vpath,
                                                dest = destFile,
                                                partFile = partFile,
                                                resumeFrom = resumeOffset,
                                                totalExpected = entry.size,
                                                onServerAcceptedOffset = { acceptedOffset ->
                                                    val diff = acceptedOffset - fileCreditedBytes
                                                    if (diff != 0L) {
                                                        fileCreditedBytes = acceptedOffset
                                                        tracker.doneBytes.addAndGet(diff)
                                                    }
                                                },
                                                onBytesDelta = { delta ->
                                                    fileCreditedBytes += delta
                                                    tracker.doneBytes.addAndGet(delta)
                                                    tracker.emit(destFile.name, force = false)
                                                }
                                            )
                                            if (ok) break
                                            lane.resetConnection()
                                            if (!cancelFlag) runCatching { Thread.sleep(220L) }
                                        }

                                        if (ok) {
                                            if (entry.mtime > 0L) runCatching { destFile.setLastModified(entry.mtime) }
                                            savedPaths.add(destFile.absolutePath)
                                            savedCount.incrementAndGet()
                                            tracker.doneFiles.incrementAndGet()
                                            tracker.emit(destFile.name, force = true)
                                        } else {
                                            if (fileCreditedBytes > 0L) tracker.doneBytes.addAndGet(-fileCreditedBytes)
                                            if (partFile.exists()) runCatching { partFile.delete() }
                                        }
                                    }
                                }

                                if (savedPaths.isNotEmpty()) {
                                    runCatching { MediaScannerConnection.scanFile(appCtx, savedPaths.toTypedArray(), null, null) }
                                    DirSnapshotCache.invalidate()
                                    runCatching { Repo.indexDirectory(appCtx, dropRoot) }
                                    openedTarget = if (topNames.size == 1) {
                                        File(dropRoot, topNames.first()).takeIf { it.isDirectory } ?: dropRoot
                                    } else dropRoot
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                if (!cancelFlag && savedCount.get() == 0 && errMsg == null) errMsg = "Connection interrupted"
            } finally {
                updateGlobalProgress(null)
                activeJob.set(false)
                SupaBeamRadar.releasePeerNetworkIfIdle(appCtx, false)
            }

            val finalTarget = openedTarget
            val finalErr = errMsg
            val wasCancelled = cancelFlag
            val finalCount = savedCount.get()
            mainHandler.post {
                runCatching { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                onProgressUi?.invoke(null)
                onDone?.invoke(finalTarget)
                if (activity.isFinishing || activity.isDestroyed) return@post
                when {
                    wasCancelled -> Notify.show(activity, "Transfer cancelled", iconRes = R.drawable.ic_supabeam)
                    finalErr != null -> Notify.show(activity, finalErr, error = true)
                    finalTarget != null -> {
                        activity.refreshCurrent()
                        val label = if (finalCount == 1) "1 file" else "$finalCount files"
                        val destLbl = WifiTransferServer.describeLocalSaveDir(appCtx, finalTarget)
                        Notify.show(
                            context = activity,
                            message = "Saved $label to $destLbl",
                            actionLabel = "Open",
                            iconRes = R.drawable.ic_supabeam
                        ) {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                activity.openPathInBrowser(finalTarget.absolutePath)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Bi-directional peer push: streams selected local URIs directly into `remoteDirVpath` on the
     * connected SupaBeam peer over up to `3` persistent Keep-Alive lanes.
     */
    fun pushUrisToPeer(
        activity: MainActivity,
        host: String,
        port: Int,
        token: String,
        remoteDirVpath: String,
        uris: List<Uri>,
        peerDevice: String = "",
        onProgressUi: ((PullProgress?) -> Unit)? = null,
        onDone: ((Int) -> Unit)? = null
    ) {
        if (uris.isEmpty()) return
        if (!activeJob.compareAndSet(false, true)) {
            Notify.show(activity, "Transfer already in progress", iconRes = R.drawable.ic_supabeam)
            return
        }
        cancelFlag = false
        val appCtx = activity.applicationContext
        val prefs = AppPrefs(appCtx)
        runCatching { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        AppExecutors.io {
            val sentCount = AtomicInteger(0)
            var diskFull = false
            var batchTempDir: File? = null
            val resolved = ArrayList<OutgoingItem>(uris.size)
            try {
                for (uri in uris) {
                    if (cancelFlag) break
                    val direct = ExternalOpen.tryResolveReadableLocalFile(appCtx, uri, prefs)?.takeIf { it.isFile }
                    if (direct != null) {
                        resolved.add(OutgoingItem(uri, direct, null, direct.name, direct.length().coerceAtLeast(0L), direct.lastModified()))
                        continue
                    }
                    val meta = queryUriNameAndSize(appCtx, uri)
                    if (meta != null && meta.second >= 0L) {
                        resolved.add(OutgoingItem(uri, null, null, meta.first, meta.second, System.currentTimeMillis()))
                        continue
                    }
                    val dir = batchTempDir ?: ExternalOpen.createBatchCacheDir(appCtx).also { batchTempDir = it }
                    val staged = ExternalOpen.stageUriToDir(appCtx, uri, null, dir, uniqueIfExists = true)?.takeIf { it.isFile }
                    if (staged != null) {
                        resolved.add(OutgoingItem(uri, staged, staged, staged.name, staged.length().coerceAtLeast(0L), staged.lastModified()))
                    }
                }

                if (resolved.isNotEmpty() && !cancelFlag) {
                    val totalCount = resolved.size
                    val totalBytes = resolved.sumOf { it.size.coerceAtLeast(0L) }
                    val tracker = ProgressTracker(totalCount, totalBytes, incoming = false, onProgressUi = onProgressUi)
                    val workQueue = ConcurrentLinkedQueue(resolved)
                    val laneCount = if (totalCount >= 3 && (totalBytes / totalCount) < 24L * 1024L * 1024L) 3 else 1

                    tracker.emit(resolved[0].name, force = true)

                    runKeepAlivePool(laneCount, "SupaBeam-Push", appCtx, host, port, token) { lane ->
                        while (!cancelFlag && !diskFull) {
                            val item = workQueue.poll() ?: break
                            tracker.emit(item.name, force = false)
                            var sentStatus = 0
                            for (tryIdx in 0..1) {
                                if (cancelFlag || diskFull) break
                                var attemptBytes = 0L
                                sentStatus = lane.uploadItem(remoteDirVpath, item) { delta ->
                                    attemptBytes += delta
                                    tracker.doneBytes.addAndGet(delta)
                                    tracker.emit(item.name, force = false)
                                }
                                if (sentStatus in 200..299) break
                                if (attemptBytes > 0L) tracker.doneBytes.addAndGet(-attemptBytes)
                                if (sentStatus == 507) {
                                    diskFull = true
                                    break
                                }
                                lane.resetConnection()
                                if (!cancelFlag) runCatching { Thread.sleep(180L) }
                            }
                            if (sentStatus in 200..299) {
                                sentCount.incrementAndGet()
                                tracker.doneFiles.incrementAndGet()
                                tracker.emit(item.name, force = true)
                            }
                        }
                    }
                }
            } finally {
                for (it in resolved) it.stagedTemp?.let { f -> runCatching { f.delete() } }
                batchTempDir?.let { d -> runCatching { d.deleteRecursively() } }
                updateGlobalProgress(null)
                activeJob.set(false)
                SupaBeamRadar.releasePeerNetworkIfIdle(appCtx, false)
            }

            val finalSent = sentCount.get()
            val wasCancelled = cancelFlag
            val wasFull = diskFull
            mainHandler.post {
                runCatching { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                onProgressUi?.invoke(null)
                onDone?.invoke(finalSent)
                if (activity.isFinishing || activity.isDestroyed) return@post
                when {
                    wasCancelled -> Notify.show(activity, "Send cancelled", iconRes = R.drawable.ic_supabeam)
                    wasFull -> Notify.show(activity, "Not enough free storage on receiver phone", error = true)
                    finalSent > 0 -> {
                        val lbl = if (finalSent == 1) "1 file" else "$finalSent files"
                        val destFolder = when {
                            remoteDirVpath == "scoped" -> "External Storage"
                            remoteDirVpath.contains('/') -> remoteDirVpath.substringAfter('/')
                            else -> "Download/SupaBeam"
                        }
                        val where = if (peerDevice.isNotBlank()) " to $peerDevice › $destFolder" else " to $destFolder"
                        Notify.show(activity, "Sent $lbl$where", iconRes = R.drawable.ic_supabeam)
                    }
                    else -> Notify.show(activity, "Could not send files", error = true)
                }
            }
        }
    }

    private fun queryUriNameAndSize(context: Context, uri: Uri): Pair<String, Long>? {
        var name = ""
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni).orEmpty()
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        if (size < 0L) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0L) size = afd.length
                }
            }
        }
        val cleanName = FileOps.sanitizeName(name.ifBlank { uri.lastPathSegment ?: "file" }).ifBlank { "file" }
        return if (size >= 0L) cleanName to size else null
    }

    /** Persistent HTTP/1.1 Keep-Alive lane supporting both Resumable GET (`206`) and Streaming PUT. */
    private class KeepAliveLane(
        private val context: Context,
        private val host: String,
        private val port: Int,
        private val token: String
    ) : Closeable {
        private var sock: Socket? = null
        private var inp: BufferedInputStream? = null
        private val ioBuf = ByteArray(LANE_IO_BUF)
        private var reqsOnSock = 0

        private fun ensureOpen(): Socket {
            val cur = sock
            if (cur != null && !cur.isClosed && cur.isConnected && reqsOnSock < 240) return cur
            resetConnection()
            val fresh = SupaBeamRadar.openWifiSocket(context, host, port, 4_500)
            fresh.soTimeout = 60_000
            sock = fresh
            inp = BufferedInputStream(fresh.getInputStream(), 128 * 1024)
            reqsOnSock = 0
            return fresh
        }

        fun resetConnection() {
            runCatching { sock?.close() }
            sock = null
            inp = null
            reqsOnSock = 0
        }

        private fun appendAuthHeaders(sb: StringBuilder) {
            if (token.isNotEmpty() && token != "ok") {
                sb.append("X-SupaBeam-Token: ").append(token).append("\r\n")
                sb.append("Cookie: sb_sess=").append(token).append("\r\n")
            }
        }

        private fun readResponseHead(streamIn: BufferedInputStream): Triple<Int, Long, Boolean>? {
            val statusLine = SupaBeamRadar.readLineAscii(streamIn) ?: return null
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            var contentLen = -1L
            var peerClosing = false
            while (true) {
                val line = SupaBeamRadar.readLineAscii(streamIn) ?: break
                if (line.isEmpty()) break
                val low = line.lowercase(Locale.ROOT)
                if (low.startsWith("content-length:")) {
                    contentLen = line.substringAfter(':').trim().toLongOrNull() ?: -1L
                } else if (low.startsWith("connection:") && low.contains("close")) {
                    peerClosing = true
                }
            }
            return Triple(status, contentLen, peerClosing)
        }

        fun downloadFileResumable(
            vpath: String,
            dest: File,
            partFile: File,
            resumeFrom: Long,
            totalExpected: Long,
            onServerAcceptedOffset: (Long) -> Unit,
            onBytesDelta: (Long) -> Unit
        ): Boolean {
            val encP = URLEncoder.encode(vpath, "UTF-8")
            val validResume = if (resumeFrom > 0L && (totalExpected <= 0L || resumeFrom < totalExpected)) resumeFrom else 0L
            try {
                val s = ensureOpen()
                val streamIn = inp ?: return false
                val hdr = buildString(260) {
                    append("GET /api/raw?p=").append(encP).append("&dl=1 HTTP/1.1\r\n")
                    append("Host: ").append(host).append(':').append(port).append("\r\n")
                    if (validResume > 0L) append("Range: bytes=").append(validResume).append("-\r\n")
                    appendAuthHeaders(this)
                    append("Connection: keep-alive\r\n\r\n")
                }
                s.getOutputStream().apply {
                    write(hdr.toByteArray(Charsets.US_ASCII))
                    flush()
                }
                reqsOnSock++

                val (status, expectedBodyLen, closeHdr) = readResponseHead(streamIn) ?: run {
                    resetConnection()
                    return false
                }
                if (status != 200 && status != 206) {
                    resetConnection()
                    return false
                }

                val appending = (status == 206 && validResume > 0L)
                onServerAcceptedOffset(if (appending) validResume else 0L)
                val peerClosing = closeHdr || expectedBodyLen < 0L

                partFile.parentFile?.mkdirs()
                var ok = false
                FileOutputStream(partFile, appending).use { fos ->
                    var written = 0L
                    var lastReport = 0L
                    while (!cancelFlag && (expectedBodyLen < 0L || written < expectedBodyLen)) {
                        val toRead = if (expectedBodyLen >= 0L) {
                            minOf(ioBuf.size.toLong(), expectedBodyLen - written).toInt()
                        } else ioBuf.size
                        val n = streamIn.read(ioBuf, 0, toRead)
                        if (n <= 0) break
                        fos.write(ioBuf, 0, n)
                        written += n
                        if (written - lastReport >= 256 * 1024L) {
                            onBytesDelta(written - lastReport)
                            lastReport = written
                        }
                    }
                    if (written > lastReport) onBytesDelta(written - lastReport)
                    fos.flush()
                    ok = !cancelFlag && (expectedBodyLen < 0L || written == expectedBodyLen)
                }

                if (peerClosing || !ok) resetConnection()
                if (!ok) return false
                if (dest.exists()) dest.delete()
                if (!partFile.renameTo(dest)) {
                    partFile.copyTo(dest, overwrite = true)
                    partFile.delete()
                }
                return true
            } catch (_: Throwable) {
                resetConnection()
                return false
            }
        }

        fun uploadItem(
            remoteDirVpath: String,
            item: OutgoingItem,
            onBytesDelta: (Long) -> Unit
        ): Int {
            val encDir = URLEncoder.encode(remoteDirVpath, "UTF-8")
            val encName = URLEncoder.encode(item.name, "UTF-8")
            try {
                val s = ensureOpen()
                val streamIn = inp ?: return 0
                val out = s.getOutputStream()
                val hdr = buildString(280) {
                    append("PUT /api/upload?dir=").append(encDir)
                        .append("&sub=&name=").append(encName)
                        .append("&mtime=").append(item.mtime)
                        .append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append(':').append(port).append("\r\n")
                    append("Content-Length: ").append(item.size).append("\r\n")
                    appendAuthHeaders(this)
                    append("Connection: keep-alive\r\n\r\n")
                }
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                reqsOnSock++

                val srcStream: InputStream = if (item.localFile != null) {
                    FileInputStream(item.localFile)
                } else {
                    context.contentResolver.openInputStream(item.uri) ?: run {
                        resetConnection()
                        return 0
                    }
                }

                var sent = 0L
                var lastReport = 0L
                srcStream.use { fis ->
                    while (!cancelFlag && sent < item.size) {
                        val toRead = minOf(ioBuf.size.toLong(), item.size - sent).toInt()
                        val n = fis.read(ioBuf, 0, toRead)
                        if (n <= 0) break
                        out.write(ioBuf, 0, n)
                        sent += n
                        if (sent - lastReport >= 256 * 1024L) {
                            onBytesDelta(sent - lastReport)
                            lastReport = sent
                        }
                    }
                }
                if (sent > lastReport) onBytesDelta(sent - lastReport)
                if (cancelFlag || sent != item.size) {
                    resetConnection()
                    return 0
                }
                out.flush()

                val (status, respLen, peerClosing) = readResponseHead(streamIn) ?: run {
                    resetConnection()
                    return 0
                }
                var rem = respLen.coerceAtLeast(0L).toInt()
                while (rem > 0) {
                    val n = streamIn.read(ioBuf, 0, minOf(ioBuf.size, rem))
                    if (n <= 0) break
                    rem -= n
                }
                if (peerClosing || status !in 200..299) resetConnection()
                return status
            } catch (_: Throwable) {
                resetConnection()
                return 0
            }
        }

        override fun close() = resetConnection()
    }

    private fun parseManifest(jsonText: String): List<ManifestEntry> {
        val arr = JSONObject(jsonText).optJSONArray("files") ?: return emptyList()
        val out = ArrayList<ManifestEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val vp = o.optString("p", "")
            val rel = o.optString("rel", "")
            if (vp.isNotEmpty() && rel.isNotEmpty()) {
                out.add(ManifestEntry(vp, rel, o.optLong("size", 0L), o.optLong("mtime", 0L)))
            }
        }
        return out
    }
}

