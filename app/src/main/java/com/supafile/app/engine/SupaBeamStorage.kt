package com.supafile.app.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import com.supafile.app.engine.SupaBeamHttpIo.jsonEsc
import com.supafile.app.engine.WifiTransferServer.Posture
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Posture-jailed virtual filesystem (`vol0`, `drop`, `scoped`, `sel`), JSON response builders,
 * hardware-decoded `3 MB` thumbnail LRU cache, and `450ms` debounced async directory indexer.
 */
internal object SupaBeamStorage {

    private data class VolumeEntry(
        val id: String,
        val label: String,
        val icon: String,
        val dir: File
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingIndexDirs = ConcurrentHashMap.newKeySet<File>()
    private val indexScheduled = AtomicBoolean(false)

    private val thumbCache = object : LruCache<String, ByteArray>(3 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }
    private val thumbSemaphore = Semaphore(2)

    fun clearThumbCache() {
        thumbCache.evictAll()
    }

    fun currentScopeSig(
        posture: Posture,
        folderScopeDir: File?,
        stagedCount: Int
    ): String = "${posture.name}|${folderScopeDir?.absolutePath.orEmpty()}|$stagedCount"

    fun portalModeString(posture: Posture): String = when (posture) {
        Posture.BEAM -> "beam"
        Posture.FOLDER, Posture.FULL_DRIVE -> "drive"
    }

    private fun buildVolumes(
        ctx: Context?,
        posture: Posture,
        folderScopeDir: File?,
        stagedCount: Int,
        dropDir: File,
        onInvalidFolderFallback: () -> Unit
    ): List<VolumeEntry> {
        return when (posture) {
            Posture.BEAM -> listOf(
                VolumeEntry("sel", "Beamed ($stagedCount)", "beam", FileUtils.internalRoot())
            )
            Posture.FOLDER -> {
                val dir = folderScopeDir?.takeIf { it.isDirectory }
                if (dir == null) {
                    onInvalidFolderFallback()
                    return buildVolumes(ctx, Posture.FULL_DRIVE, null, stagedCount, dropDir, onInvalidFolderFallback)
                }
                val remVol = (if (ctx != null) FileUtils.refreshStorageVolumes(ctx) else FileUtils.storageRoots())
                    .firstOrNull { it.isRemovable && it.path.trimEnd('/') == dir.absolutePath.trimEnd('/') }
                val label = if (remVol != null) {
                    remVol.label.takeIf { it.isNotBlank() && it != "SD / USB drive" }?.let { "External · $it" }
                        ?: "External Storage"
                } else {
                    FileUtils.displayName(dir)
                }
                listOf(VolumeEntry("scoped", label, if (remVol != null) "usb" else "folder", dir))
            }
            Posture.FULL_DRIVE -> listOf(
                VolumeEntry("vol0", "Internal Storage", "phone", FileUtils.internalRoot())
            )
        }
    }

    private fun isAllowedFile(f: File, prefs: AppPrefs?, allowHiddenFolders: Boolean = false): Boolean {
        val name = f.name
        if (FileOps.isTrashDirName(name) || FileOps.isPendingOrTrashedName(name)) return false
        val abs = f.absolutePath
        if (!allowHiddenFolders && prefs != null && (prefs.isFolderLocked(abs) || prefs.isPathInsideLockedFolder(abs))) {
            return false
        }
        if (prefs != null && !prefs.showHidden && name.startsWith('.') && name.length > 1) return false
        return true
    }

    fun resolveReadFile(
        ctx: Context?,
        prefs: AppPrefs?,
        posture: Posture,
        folderScopeDir: File?,
        stagedMap: Map<String, File>?,
        dropDir: File,
        vpathRaw: String,
        onInvalidFolderFallback: () -> Unit
    ): File? {
        val clean = vpathRaw.replace('\\', '/').trim('/')
        if (clean.isEmpty()) return null
        val rootId = clean.substringBefore('/')
        val rem = clean.substringAfter('/', "")

        if (rootId == "sel") {
            if (posture != Posture.BEAM && posture != Posture.FULL_DRIVE) return null
            val map = stagedMap ?: return null
            if (rem.isEmpty()) return null
            val topKey = rem.substringBefore('/')
            val subRem = rem.substringAfter('/', "")
            val topFile = map[topKey] ?: return null
            val baseCanon = runCatching { topFile.canonicalFile }.getOrNull() ?: return null
            val target = if (subRem.isEmpty()) baseCanon else {
                if (!baseCanon.isDirectory) return null
                runCatching { File(baseCanon, subRem).canonicalFile }.getOrNull() ?: return null
            }
            if (target.path != baseCanon.path && !target.path.startsWith("${baseCanon.path}/")) return null
            return target.takeIf { it.exists() && isAllowedFile(target, prefs, allowHiddenFolders = true) }
        }

        if (posture == Posture.BEAM) return null
        val vols = buildVolumes(ctx, posture, folderScopeDir, stagedMap?.size ?: 0, dropDir, onInvalidFolderFallback)
        val vol = vols.firstOrNull { it.id == rootId && it.id != "sel" } ?: return null
        val baseCanon = runCatching { vol.dir.canonicalFile }.getOrNull() ?: return null
        val target = if (rem.isEmpty()) baseCanon else {
            runCatching { File(baseCanon, rem).canonicalFile }.getOrNull() ?: return null
        }
        if (target.path != baseCanon.path && !target.path.startsWith("${baseCanon.path}/")) return null
        if (!target.exists()) return null
        if (rem.isNotEmpty() && !isAllowedFile(target, prefs)) return null
        return target
    }

    fun resolveWritableDirectory(
        ctx: Context?,
        prefs: AppPrefs?,
        posture: Posture,
        folderScopeDir: File?,
        stagedMap: Map<String, File>?,
        dropDir: File,
        vpathRaw: String,
        onInvalidFolderFallback: () -> Unit
    ): File? {
        if (posture == Posture.BEAM) return null
        val clean = vpathRaw.replace('\\', '/').trim('/')
        if (clean.startsWith("sel")) return null
        if (clean == "drop" || clean == "vol0/Download/SupaBeam") {
            if (posture == Posture.FULL_DRIVE) {
                dropDir.mkdirs()
                return dropDir.takeIf { it.isDirectory && it.canWrite() }
            }
        }
        if (clean == "scoped/SupaBeam" && posture == Posture.FOLDER) {
            val extRoot = folderScopeDir?.takeIf { it.isDirectory }
            if (extRoot != null) {
                val extDrop = File(extRoot, "SupaBeam").apply { mkdirs() }
                if (extDrop.isDirectory && extDrop.canWrite()) return extDrop
            }
        }
        val dir = resolveReadFile(ctx, prefs, posture, folderScopeDir, stagedMap, dropDir, clean, onInvalidFolderFallback)
            ?: return null
        return dir.takeIf { it.isDirectory && it.canWrite() }
    }

    private fun toVirtualPath(vols: List<VolumeEntry>, file: File): String? {
        val canon = runCatching { file.canonicalFile }.getOrNull() ?: return null
        for (vol in vols) {
            if (vol.id == "sel" || vol.id == "drop") continue
            val rootCanon = runCatching { vol.dir.canonicalFile }.getOrNull() ?: continue
            if (canon.path == rootCanon.path) return vol.id
            if (canon.path.startsWith("${rootCanon.path}/")) {
                return "${vol.id}/${canon.path.substring(rootCanon.path.length + 1)}"
            }
        }
        return null
    }

    private fun kindOf(f: File): String {
        if (f.isDirectory) return "dir"
        val ext = f.extension.lowercase(Locale.ROOT)
        if (ext == "pdf") return "pdf"
        return when (FileUtils.categoryOfExtension(ext)) {
            Category.IMAGES -> "img"
            Category.VIDEOS -> "vid"
            Category.AUDIO -> "aud"
            Category.ARCHIVES -> "arc"
            Category.APKS -> "apk"
            Category.DOCUMENTS -> "doc"
            else -> "bin"
        }
    }

    private fun kindOfItem(it: FileItem): String {
        if (it.isDirectory) return "dir"
        val ext = FileItem.extensionOf(it.name).lowercase(Locale.ROOT)
        if (ext == "pdf") return "pdf"
        return when (FileUtils.categoryOfExtension(ext)) {
            Category.IMAGES -> "img"
            Category.VIDEOS -> "vid"
            Category.AUDIO -> "aud"
            Category.ARCHIVES -> "arc"
            Category.APKS -> "apk"
            Category.DOCUMENTS -> "doc"
            else -> "bin"
        }
    }

    fun buildBootstrapJson(
        ctx: Context?,
        deviceLabel: String,
        posture: Posture,
        folderScopeDir: File?,
        stagedMap: Map<String, File>?,
        stagedTotalBytes: Long,
        sessionSecret: String,
        writable: Boolean,
        dropDir: File,
        onInvalidFolderFallback: () -> Unit
    ): String {
        val stagedCount = stagedMap?.size ?: 0
        val vols = buildVolumes(ctx, posture, folderScopeDir, stagedCount, dropDir, onInvalidFolderFallback)
        val defaultPath = vols.firstOrNull()?.id ?: "vol0"

        val uploadVpath = when (posture) {
            Posture.BEAM -> ""
            Posture.FOLDER -> "scoped/SupaBeam"
            Posture.FULL_DRIVE -> "vol0/Download/SupaBeam"
        }

        return buildString(480) {
            append('{')
            append("\"mode\":\"").append(portalModeString(posture)).append("\",")
            append("\"scopeSig\":\"").append(jsonEsc(currentScopeSig(posture, folderScopeDir, stagedCount))).append("\",")
            append("\"tok\":\"").append(jsonEsc(sessionSecret)).append("\",")
            append("\"device\":\"").append(jsonEsc(deviceLabel)).append("\",")
            append("\"writable\":").append(writable).append(',')
            append("\"lockedToScope\":").append(posture != Posture.FULL_DRIVE).append(',')
            append("\"beamedCount\":").append(stagedCount).append(',')
            append("\"beamedBytes\":").append(stagedTotalBytes).append(',')
            append("\"defaultPath\":\"").append(jsonEsc(defaultPath)).append("\",")
            append("\"uploadPath\":\"").append(jsonEsc(uploadVpath)).append("\",")
            append("\"roots\":[")
            vols.forEachIndexed { idx, v ->
                if (idx > 0) append(',')
                append("{\"id\":\"").append(jsonEsc(v.id))
                    .append("\",\"label\":\"").append(jsonEsc(v.label))
                    .append("\",\"icon\":\"").append(jsonEsc(v.icon)).append("\"}")
            }
            append("]}")
        }
    }

    fun buildFolderListJson(
        ctx: Context?,
        prefs: AppPrefs?,
        posture: Posture,
        folderScopeDir: File?,
        stagedMap: Map<String, File>?,
        writable: Boolean,
        dropDir: File,
        vpathRaw: String,
        onInvalidFolderFallback: () -> Unit
    ): String {
        val stagedCount = stagedMap?.size ?: 0
        val vols = buildVolumes(ctx, posture, folderScopeDir, stagedCount, dropDir, onInvalidFolderFallback)
        val defId = vols.firstOrNull()?.id ?: "vol0"
        val clean = vpathRaw.replace('\\', '/').trim('/').let { raw ->
            if (raw.isEmpty()) defId
            else if (posture == Posture.BEAM && !raw.startsWith("sel")) "sel"
            else if (posture == Posture.FOLDER && !raw.startsWith("scoped")) "scoped"
            else raw
        }
        val rootId = clean.substringBefore('/')
        val rem = clean.substringAfter('/', "")

        val crumbs = ArrayList<Pair<String, String>>()
        val rows = StringBuilder(2048).append('[')
        var first = true

        fun appendFileObj(vp: String, name: String, isDir: Boolean, size: Long, mtime: Long, kind: String) {
            if (!first) rows.append(',')
            first = false
            rows.append("{\"p\":\"").append(jsonEsc(vp))
                .append("\",\"name\":\"").append(jsonEsc(name))
                .append("\",\"isDir\":").append(isDir)
                .append(",\"size\":").append(if (isDir) 0L else size)
                .append(",\"mtime\":").append(mtime)
                .append(",\"kind\":\"").append(kind).append("\"}")
        }

        if (rootId == "sel") {
            val map = stagedMap.orEmpty()
            val rootLbl = if (posture == Posture.BEAM) "Beamed Items" else "Selected (${map.size})"
            crumbs.add(rootLbl to if (rem.isEmpty()) "" else "sel")
            if (rem.isEmpty()) {
                for ((key, f) in map) {
                    if (!f.exists() || !isAllowedFile(f, prefs, allowHiddenFolders = true)) continue
                    appendFileObj("sel/$key", key, f.isDirectory, f.length(), f.lastModified(), kindOf(f))
                }
            } else {
                val segs = rem.split('/').filter { it.isNotEmpty() }
                var acc = "sel"
                segs.forEachIndexed { i, seg ->
                    acc = "$acc/$seg"
                    crumbs.add(seg to if (i == segs.lastIndex) "" else acc)
                }
                val dir = resolveReadFile(ctx, prefs, posture, folderScopeDir, stagedMap, dropDir, clean, onInvalidFolderFallback)
                dir?.listFiles()?.forEach { child ->
                    if (!isAllowedFile(child, prefs, allowHiddenFolders = true)) return@forEach
                    appendFileObj("$clean/${child.name}", child.name, child.isDirectory, child.length(), child.lastModified(), kindOf(child))
                }
            }
        } else {
            val vol = vols.firstOrNull { it.id == rootId } ?: vols.firstOrNull()
            if (vol != null) {
                val vRoot = vol.id
                crumbs.add(vol.label to if (rem.isEmpty()) "" else vRoot)
                if (rem.isNotEmpty()) {
                    val segs = rem.split('/').filter { it.isNotEmpty() }
                    var acc = vRoot
                    segs.forEachIndexed { i, seg ->
                        acc = "$acc/$seg"
                        crumbs.add(seg to if (i == segs.lastIndex) "" else acc)
                    }
                }
                val resolvedPath = if (rem.isEmpty()) vRoot else "$vRoot/$rem"
                val targetDir = resolveReadFile(ctx, prefs, posture, folderScopeDir, stagedMap, dropDir, resolvedPath, onInvalidFolderFallback)
                targetDir?.listFiles()?.forEach { child ->
                    if (!isAllowedFile(child, prefs)) return@forEach
                    val childVp = if (rem.isEmpty()) "$vRoot/${child.name}" else "$vRoot/$rem/${child.name}"
                    appendFileObj(childVp, child.name, child.isDirectory, child.length(), child.lastModified(), kindOf(child))
                }
            }
        }
        rows.append(']')

        val canWriteHere = writable && rootId != "sel"
        return buildString(rows.length + 220) {
            append("{\"mode\":\"").append(portalModeString(posture)).append("\",")
            append("\"scopeSig\":\"").append(jsonEsc(currentScopeSig(posture, folderScopeDir, stagedCount))).append("\",")
            append("\"writable\":").append(canWriteHere)
            append(",\"crumbs\":[")
            crumbs.forEachIndexed { idx, (lbl, p) ->
                if (idx > 0) append(',')
                append("{\"label\":\"").append(jsonEsc(lbl)).append("\",\"p\":\"").append(jsonEsc(p)).append("\"}")
            }
            append("],\"items\":").append(rows).append('}')
        }
    }

    fun buildSearchJson(
        ctx: Context?,
        prefs: AppPrefs?,
        posture: Posture,
        folderScopeDir: File?,
        stagedMap: Map<String, File>?,
        dropDir: File,
        query: String,
        onInvalidFolderFallback: () -> Unit
    ): String {
        if (query.isEmpty() || ctx == null) return "{\"items\":[]}"
        if (posture != Posture.FULL_DRIVE) {
            val qLower = query.lowercase(Locale.ROOT)
            val roots: List<Pair<String, File>> = when (posture) {
                Posture.BEAM -> stagedMap.orEmpty().map { "sel/${it.key}" to it.value }
                Posture.FOLDER -> listOf("scoped" to (folderScopeDir ?: dropDir))
                Posture.FULL_DRIVE -> emptyList()
            }
            val sb = StringBuilder(1024).append("{\"items\":[")
            var first = true
            var count = 0
            fun walk(vp: String, f: File, isTopRoot: Boolean) {
                if (count >= 220) return
                if (!isTopRoot && !isAllowedFile(f, prefs, allowHiddenFolders = posture == Posture.BEAM)) return
                if (!isTopRoot && f.name.lowercase(Locale.ROOT).contains(qLower)) {
                    if (!first) sb.append(',')
                    first = false
                    count++
                    sb.append("{\"p\":\"").append(jsonEsc(vp))
                        .append("\",\"name\":\"").append(jsonEsc(f.name))
                        .append("\",\"isDir\":").append(f.isDirectory)
                        .append(",\"size\":").append(if (f.isDirectory) 0L else f.length())
                        .append(",\"mtime\":").append(f.lastModified())
                        .append(",\"kind\":\"").append(kindOf(f)).append("\"}")
                }
                if (f.isDirectory && count < 220) {
                    f.listFiles()?.forEach { walk("$vp/${it.name}", it, false) }
                }
            }
            for ((vp, rf) in roots) {
                if (!rf.exists()) continue
                if (posture == Posture.BEAM) walk(vp, rf, false) else walk(vp, rf, true)
            }
            sb.append("]}")
            return sb.toString()
        }

        val vols = buildVolumes(ctx, posture, folderScopeDir, stagedMap?.size ?: 0, dropDir, onInvalidFolderFallback)
        val found = Repo.search(ctx, query, showHidden = prefs?.showHidden == true, limit = 250)
        val sb = StringBuilder(found.size * 110 + 64).append("{\"items\":[")
        var first = true
        for (it in found) {
            val f = File(it.path)
            if (!isAllowedFile(f, prefs)) continue
            val vp = toVirtualPath(vols, f) ?: continue
            if (!first) sb.append(',')
            first = false
            sb.append("{\"p\":\"").append(jsonEsc(vp))
                .append("\",\"name\":\"").append(jsonEsc(it.name))
                .append("\",\"isDir\":").append(it.isDirectory)
                .append(",\"size\":").append(if (it.isDirectory) 0L else it.size)
                .append(",\"mtime\":").append(it.lastModified)
                .append(",\"kind\":\"").append(kindOfItem(it)).append("\"}")
        }
        sb.append("]}")
        return sb.toString()
    }

    fun buildRecursiveManifestJson(
        ctx: Context?,
        prefs: AppPrefs?,
        posture: Posture,
        folderScopeDir: File?,
        stagedMap: Map<String, File>?,
        dropDir: File,
        vpaths: List<String>,
        onInvalidFolderFallback: () -> Unit
    ): String {
        val sb = StringBuilder(2048).append("{\"files\":[")
        var first = true
        var count = 0
        val usedTopNames = HashSet<String>()

        fun emitFile(vp: String, relPath: String, f: File) {
            if (count >= 25_000) return
            if (!first) sb.append(',')
            first = false
            count++
            sb.append("{\"p\":\"").append(jsonEsc(vp))
                .append("\",\"rel\":\"").append(jsonEsc(relPath))
                .append("\",\"size\":").append(f.length().coerceAtLeast(0L))
                .append(",\"mtime\":").append(f.lastModified())
                .append('}')
        }

        fun walkTree(vp: String, relPrefix: String, cur: File) {
            if (count >= 25_000 || !isAllowedFile(cur, prefs, allowHiddenFolders = vp.startsWith("sel/") || posture == Posture.BEAM)) return
            if (cur.isFile) {
                emitFile(vp, relPrefix, cur)
            } else if (cur.isDirectory) {
                cur.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) }?.forEach { child ->
                    walkTree("$vp/${child.name}", "$relPrefix/${child.name}", child)
                }
            }
        }

        fun uniqueTop(raw: String): String {
            var nm = raw.ifBlank { "Files" }
            if (!usedTopNames.add(nm)) {
                var i = 2
                while (!usedTopNames.add("$nm ($i)")) i++
                nm = "$nm ($i)"
            }
            return nm
        }

        for (rawVp in vpaths) {
            val clean = rawVp.replace('\\', '/').trim('/')
            if (clean == "sel") {
                for ((k, f) in stagedMap.orEmpty()) {
                    if (f.exists()) walkTree("sel/$k", uniqueTop(k), f)
                }
            } else {
                val f = resolveReadFile(ctx, prefs, posture, folderScopeDir, stagedMap, dropDir, clean, onInvalidFolderFallback)
                    ?: continue
                walkTree(clean, uniqueTop(f.name), f)
            }
        }
        sb.append("]}")
        return sb.toString()
    }

    fun obtainThumbnailJpeg(file: File): ByteArray? {
        val cacheKey = "${file.absolutePath}|${file.lastModified()}|${file.length()}"
        thumbCache.get(cacheKey)?.let { return it }

        val ext = file.extension.lowercase(Locale.ROOT)
        val cat = FileUtils.categoryOfExtension(ext)
        if (cat != Category.IMAGES && cat != Category.VIDEOS) return null

        thumbSemaphore.acquire()
        try {
            thumbCache.get(cacheKey)?.let { return it }
            val size = Size(192, 192)
            val bmp: Bitmap = runCatching {
                if (cat == Category.VIDEOS) {
                    ThumbnailUtils.createVideoThumbnail(file, size, null)
                } else {
                    ThumbnailUtils.createImageThumbnail(file, size, null)
                }
            }.getOrNull() ?: return null
            val out = ByteArrayOutputStream(10_240)
            bmp.compress(Bitmap.CompressFormat.JPEG, 75, out)
            bmp.recycle()
            val bytes = out.toByteArray()
            if (bytes.isNotEmpty()) thumbCache.put(cacheKey, bytes)
            return bytes.takeIf { it.isNotEmpty() }
        } finally {
            thumbSemaphore.release()
        }
    }

    fun scheduleIndexFiles(ctx: Context?, files: List<File>) {
        if (ctx == null || files.isEmpty()) return
        val app = ctx.applicationContext
        val paths = Array(files.size) { i ->
            val f = files[i]
            f.parentFile?.let { pendingIndexDirs.add(it) }
            f.absolutePath
        }
        runCatching { MediaScannerConnection.scanFile(app, paths, null, null) }
        if (indexScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed({
                AppExecutors.io {
                    indexScheduled.set(false)
                    val snap = ArrayList<File>(pendingIndexDirs)
                    pendingIndexDirs.removeAll(snap.toSet())
                    for (dir in snap) {
                        runCatching { Repo.indexDirectory(app, dir) }
                    }
                }
            }, 450L)
        }
    }
}

