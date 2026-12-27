package com.supafile.app.engine

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import java.io.File

/**
 * Trash subsystem extracted from the [FileOps] god file: native `.trashed-<expiry>-<name>`
 * convention, manifest-backed origin bookkeeping, restore/purge/empty operations, and the
 * MediaStore/filesystem discovery pass. [FileOps] re-exports every public entry point so
 * existing callers keep working unchanged.
 */
object TrashStore {

    private val NATIVE_TRASH_REGEX = Regex("^\\.trashed-(\\d+)-(.+)$", RegexOption.IGNORE_CASE)
    private val SKIP_WALK_DIRS = setOf(
        "node_modules", "__pycache__", ".git", ".gradle", "build", "caches", "cache", "code_cache"
    )

    fun isTrashDirName(name: String): Boolean =
        name.equals(FileOps.SHARED_TRASH_NAME, ignoreCase = true) ||
            name.equals(FileOps.LEGACY_TRASH_NAME, ignoreCase = true)

    /** Matches Android's native `.trashed-<expiryEpochSec>-<originalName>` convention. */
    fun isNativeTrashName(name: String): Boolean = NATIVE_TRASH_REGEX.matches(name)

    /** Matches Android MediaProvider `.trashed-*` or `.pending-*` entries. */
    fun isPendingOrTrashedName(name: String): Boolean =
        name.startsWith(".trashed-", ignoreCase = true) ||
            name.startsWith(".pending-", ignoreCase = true)

    /** Extracts `(expiryEpochSec, originalName)` from a `.trashed-<ts>-<name>` filename. */
    fun parseNativeTrashName(name: String): Pair<Long, String>? {
        val m = NATIVE_TRASH_REGEX.matchEntire(name) ?: return null
        val expSec = m.groupValues[1].toLongOrNull() ?: return null
        val origName = m.groupValues[2].takeIf { it.isNotEmpty() } ?: return null
        return expSec to origName
    }

    private fun allocateNativeTrashTarget(dir: File, originalName: String, baseExpirySec: Long): File {
        var exp = baseExpirySec
        var candidate = File(dir, ".trashed-$exp-$originalName")
        var guard = 0
        while (candidate.exists() && guard < 1000) {
            exp++
            guard++
            candidate = File(dir, ".trashed-$exp-$originalName")
        }
        return candidate
    }

    private fun notifyMediaScanner(context: Context, vararg paths: String) {
        val valid = paths.filter { it.isNotBlank() }.distinct().toTypedArray()
        if (valid.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(context.applicationContext, valid, null, null)
        }
    }

    // ---- trash bookkeeping ---------------------------------------------------
    // Items live in their actual folder as `.trashed-<expiryEpochSec>-<name>` (matching
    // Files by Google, Gallery & Android MediaStore). Manifest keys by full trashed path.

    /** One item waiting in the trash, plus everything we remember about it. */
    data class Trashed(
        val item: FileItem,
        val originalPath: String,
        val deletedAt: Long,
        val bytes: Long
    ) {
        /** "Documents", "DCIM/Camera", "Internal storage" — a place, never a date. */
        fun originLabel(): String {
            val refPath = originalPath.ifEmpty { item.path }
            return FileUtils.folderLabel(refPath).orEmpty()
        }
    }

    private data class Origin(val originalPath: String, val deletedAt: Long, val bytes: Long)

    private val trashLock = Any()
    private var originsCache: MutableMap<String, Origin>? = null
    @Volatile private var cachedTrashSnapshot: List<Trashed>? = null
    @Volatile private var lastDeepTrashReconcileUptime: Long = 0L

    private val SKIP_DEEP_TRASH_DIRS = setOf(
        "android", "node_modules", "build", "dist", "target", ".git", ".gradle",
        "codeonthegoprojects", "androidideprojects", "cache", "caches", "thumbnails"
    )

    /** Returns the warm in-memory Trash list in 0 ms when available. */
    fun peekCachedTrash(): List<Trashed>? = cachedTrashSnapshot

    private fun readOrigins(context: Context): MutableMap<String, Origin> {
        synchronized(trashLock) {
            originsCache?.let { return HashMap(it) }
            val out = HashMap<String, Origin>()
            val raw = AppPrefs(context).trashManifest
            if (raw.isNotEmpty()) {
                for (line in raw.split('\n')) {
                    if (line.isBlank()) continue
                    val parts = line.split('\t')
                    if (parts.size < 4) continue
                    out[parts[0]] = Origin(
                        originalPath = parts[1],
                        deletedAt = parts[2].toLongOrNull() ?: 0L,
                        bytes = parts[3].toLongOrNull() ?: 0L
                    )
                }
            }
            originsCache = out
            return HashMap(out)
        }
    }

    private fun writeOrigins(context: Context, entries: Map<String, Origin>) {
        synchronized(trashLock) {
            originsCache = HashMap(entries)
            val raw = entries.entries.joinToString("\n") { (key, o) ->
                val cleanKey = key.replace('\t', ' ').replace('\n', ' ')
                val cleanPath = o.originalPath.replace('\t', ' ').replace('\n', ' ')
                "$cleanKey\t$cleanPath\t${o.deletedAt}\t${o.bytes}"
            }
            AppPrefs(context).trashManifest = raw
        }
    }

    /**
     * Moves [item] to Trash IN PLACE inside its actual parent folder using Android's
     * native `.trashed-<expiryEpochSec>-<originalName>` convention (shared with
     * Files by Google, Google Photos, Samsung My Files, and MediaStore).
     */
    fun moveToTrash(context: Context, item: FileItem, notifyMedia: Boolean = true): File? {
        val src = File(item.path)
        if (!src.exists()) return null
        if (isNativeTrashName(src.name)) return src

        val isDir = src.isDirectory
        val bytes = if (isDir) {
            Repo.folderSize(context, src).takeIf { it > 0L } ?: folderBytesBounded(src, maxFiles = 1500)
        } else {
            item.size.takeIf { it > 0L } ?: src.length()
        }
        val nowMs = System.currentTimeMillis()
        val expirySec = (nowMs / 1000L) + AppPrefs.TRASH_RETENTION_DAYS.toLong() * 86_400L

        val sameParent = src.parentFile
        var dest: File? = null
        var ok = false

        if (sameParent != null && sameParent.canWrite()) {
            val candidate = allocateNativeTrashTarget(sameParent, src.name, expirySec)
            if (src.renameTo(candidate)) {
                dest = candidate
                ok = true
            }
        }
        if (!ok) {
            val fallbackDir = File(FileUtils.internalRoot(), "Download").takeIf { FileUtils.ensureDir(it) }
                ?: FileUtils.internalRoot()
            val candidate = allocateNativeTrashTarget(fallbackDir, src.name, expirySec)
            ok = src.renameTo(candidate) || run {
                try {
                    if (isDir) FileOps.copyDir(src, candidate, null) else FileOps.copyFile(src, candidate, null)
                    FileOps.deleteRecursively(src)
                } catch (_: Exception) {
                    false
                }
            }
            if (ok) dest = candidate
        }

        val finalDest = dest ?: return null
        val destAbs = finalDest.absolutePath
        synchronized(trashLock) {
            val origins = readOrigins(context)
            origins[destAbs] = Origin(src.absolutePath, nowMs, bytes)
            writeOrigins(context, origins)
            cachedTrashSnapshot?.let { prev ->
                val uiItem = FileItem(
                    name = src.name,
                    path = destAbs,
                    isDirectory = isDir,
                    size = if (isDir) 0L else bytes,
                    lastModified = nowMs,
                    extension = if (isDir) "" else FileItem.extensionOf(src.name)
                )
                val entry = Trashed(uiItem, src.absolutePath, nowMs, bytes)
                cachedTrashSnapshot = listOf(entry) + prev.filter { it.item.path != destAbs }
            }
        }
        if (notifyMedia) {
            notifyMediaScanner(context, src.absolutePath, destAbs)
        }
        return finalDest
    }

    /** Notifies MediaStore in a single batch after multi-file trash operations. */
    fun notifyTrashBatch(context: Context, paths: Collection<String>) {
        if (paths.isNotEmpty()) {
            notifyMediaScanner(context, *paths.toTypedArray())
        }
    }

    /** Queries Android MediaStore (API 30+) for system-trashed files (`.trashed-*`). */
    private fun queryMediaStoreTrashedPaths(context: Context): Set<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptySet()
        val out = HashSet<String>()
        try {
            val uri = MediaStore.Files.getContentUri("external")
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            }
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                args,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0)
                    if (!p.isNullOrBlank()) out.add(p)
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /**
     * Lightweight, zero-stat String-first scan over shallow user directories to catch any
     * `.trashed-<ts>-<name>` folder renamed outside MediaStore. Never blocks first paint.
     */
    private fun discoverFilesystemTrashedPaths(): Set<String> {
        val out = HashSet<String>()
        val roots = FileUtils.storageRoots().map { File(it.path) }.ifEmpty { listOf(FileUtils.internalRoot()) }
        val stack = ArrayDeque<Pair<File, Int>>()
        for (r in roots) {
            if (r.isDirectory && r.canRead()) stack.add(r to 0)
        }
        var dirsVisited = 0
        while (stack.isNotEmpty() && dirsVisited < 220) {
            val (dir, depth) = stack.removeFirst()
            if (depth > 3) continue
            dirsVisited++
            val names = try {
                dir.list()
            } catch (_: Exception) {
                null
            } ?: continue
            val parentAbs = dir.absolutePath.trimEnd('/')
            for (name in names) {
                if (name.startsWith(".trashed-", ignoreCase = true) && isNativeTrashName(name)) {
                    out.add("$parentAbs/$name")
                    continue
                }
                if (depth >= 3) continue
                if (name.startsWith(".")) continue
                val lower = name.lowercase()
                if (lower in SKIP_DEEP_TRASH_DIRS || lower in SKIP_WALK_DIRS) continue
                val childPath = "$parentAbs/$name"
                if (Excluder.isAndroidPrivatePath(childPath)) continue
                val child = File(childPath)
                if (child.isDirectory) {
                    stack.add(child to (depth + 1))
                }
            }
        }
        return out
    }

    private fun buildTrashEntriesFromPaths(context: Context, candidatePaths: Set<String>): List<Trashed> {
        val originsSnapshot = synchronized(trashLock) { readOrigins(context) }
        if (candidatePaths.isEmpty()) {
            synchronized(trashLock) {
                if (originsSnapshot.isNotEmpty()) writeOrigins(context, emptyMap())
                cachedTrashSnapshot = emptyList()
            }
            return emptyList()
        }

        val validFiles = ArrayList<File>(candidatePaths.size)
        val validPathSet = HashSet<String>(candidatePaths.size)
        for (p in candidatePaths) {
            val f = File(p)
            if (f.exists() && validPathSet.add(f.absolutePath)) {
                validFiles.add(f)
            }
        }

        val nowMs = System.currentTimeMillis()
        val out = ArrayList<Trashed>(validFiles.size)

        synchronized(trashLock) {
            val origins = readOrigins(context)
            var dirty = false
            if (origins.keys.retainAll(validPathSet)) {
                dirty = true
            }
            for (f in validFiles) {
                val path = f.absolutePath
                val parsed = parseNativeTrashName(f.name)
                val existing = origins[path]
                val cleanDisplayName = when {
                    parsed != null -> parsed.second
                    existing != null && existing.originalPath.isNotEmpty() -> File(existing.originalPath).name.ifEmpty { f.name }
                    else -> f.name
                }
                val origPath = existing?.originalPath?.takeIf { it.isNotEmpty() }
                    ?: File(f.parentFile ?: FileUtils.internalRoot(), cleanDisplayName).absolutePath

                val inferredDeletedAt = when {
                    existing != null && existing.deletedAt > 0L -> existing.deletedAt
                    parsed != null -> {
                        val fromExpiry = (parsed.first - FileOps.DEFAULT_TRASH_DAYS * 86_400L) * 1000L
                        val mtime = f.lastModified()
                        if (mtime in 946684800000L..nowMs) mtime else fromExpiry.coerceIn(0L, nowMs)
                    }
                    else -> f.lastModified().coerceAtMost(nowMs)
                }
                val isDir = f.isDirectory
                val bytes = existing?.bytes?.takeIf { it > 0L }
                    ?: if (isDir) {
                        Repo.folderSize(context, f).takeIf { it > 0L } ?: folderBytesBounded(f, maxFiles = 800)
                    } else {
                        f.length()
                    }

                if (existing == null) {
                    origins[path] = Origin(origPath, inferredDeletedAt, bytes)
                    dirty = true
                }

                val uiItem = FileItem(
                    name = cleanDisplayName,
                    path = path,
                    isDirectory = isDir,
                    size = if (isDir) 0L else bytes,
                    lastModified = inferredDeletedAt,
                    extension = if (isDir) "" else FileItem.extensionOf(cleanDisplayName)
                )
                out.add(
                    Trashed(
                        item = uiItem,
                        originalPath = origPath,
                        deletedAt = inferredDeletedAt,
                        bytes = bytes
                    )
                )
            }
            if (dirty) writeOrigins(context, origins)
            val sorted = out.sortedByDescending { it.deletedAt }
            cachedTrashSnapshot = sorted
            return sorted
        }
    }

    /**
     * Instant (< 4 ms) Trash snapshot backed by in-memory manifest + Android MediaStore
     * trashed index, with zero recursive directory walks.
     */
    fun trashEntriesFast(context: Context): List<Trashed> {
        val discoveredPaths = LinkedHashSet<String>()
        val originsSnapshot = synchronized(trashLock) { readOrigins(context) }
        for (key in originsSnapshot.keys) {
            if (key.startsWith("/")) discoveredPaths.add(key)
        }
        discoveredPaths.addAll(queryMediaStoreTrashedPaths(context))
        return buildTrashEntriesFromPaths(context, discoveredPaths)
    }

    /**
     * Optional background pass (throttled to once every 90s) catching any external
     * `.trashed-*` folder not reported by MediaStore. Returns non-null ONLY when a
     * previously unknown trashed path was actually discovered.
     */
    fun reconcileFilesystemTrashIfNeeded(context: Context, force: Boolean = false): List<Trashed>? {
        val now = android.os.SystemClock.uptimeMillis()
        if (!force && lastDeepTrashReconcileUptime > 0L && now - lastDeepTrashReconcileUptime < 90_000L) {
            return null
        }
        lastDeepTrashReconcileUptime = now
        val fsPaths = discoverFilesystemTrashedPaths()
        if (fsPaths.isEmpty()) return null
        val known = cachedTrashSnapshot?.mapTo(HashSet()) { it.item.path } ?: emptySet()
        if (fsPaths.all { it in known }) return null

        val merged = LinkedHashSet<String>(known.size + fsPaths.size)
        merged.addAll(known)
        val originsSnapshot = synchronized(trashLock) { readOrigins(context) }
        for (key in originsSnapshot.keys) {
            if (key.startsWith("/")) merged.add(key)
        }
        merged.addAll(queryMediaStoreTrashedPaths(context))
        merged.addAll(fsPaths)
        return buildTrashEntriesFromPaths(context, merged)
    }

    /** Where a restore landed, and whether the name had to change to get there. */
    data class RestoreResult(val dest: File, val renamed: Boolean)

    /** Resolves an item to its top-level Trash entry, including descendants. */
    fun trashEntryContaining(context: Context, file: File): Trashed? {
        val entries = peekCachedTrash() ?: trashEntriesFast(context)
        val child = runCatching { file.canonicalFile }.getOrNull() ?: return null
        return entries.filter { entry ->
            val root = runCatching { File(entry.item.path).canonicalFile }.getOrNull() ?: return@filter false
            child == root || (root.isDirectory && child.path.startsWith(root.path.trimEnd('/') + "/"))
        }.maxByOrNull { it.item.path.length }
    }

    /**
     * Restores [item] into [destDir], or right back in place inside its original folder
     * when [destDir] is null, stripping the `.trashed-<timestamp>-` prefix cleanly.
     */
    fun restoreTo(context: Context, item: FileItem, destDir: File?): RestoreResult? {
        val src = File(item.path)
        if (!src.exists()) return null

        val owner = trashEntryContaining(context, src)
        if (owner != null && src.absolutePath != owner.item.path) {
            if (destDir != null || owner.originalPath.isBlank()) return null
            val root = File(owner.item.path)
            val originalRoot = File(owner.originalPath)
            val original = TrashPathRules.originalPath(root, originalRoot, src) ?: return null
            val parent = original.parentFile ?: return null
            if ((!parent.isDirectory && !parent.mkdirs()) || !parent.canWrite()) return null
            if (TrashPathRules.originalPath(root, originalRoot, src) != original) return null
            val dest = FileUtils.uniqueFile(original)
            // Refuse unsafe cross-volume fallback; the original stays in Trash on failure.
            if (!src.renameTo(dest)) return null
            notifyMediaScanner(context, src.absolutePath, dest.absolutePath)
            return RestoreResult(dest, dest.name != original.name)
        }

        val recordedOrigin = synchronized(trashLock) {
            readOrigins(context)[src.absolutePath]?.originalPath.orEmpty()
        }
        val cleanName = parseNativeTrashName(src.name)?.second
            ?: recordedOrigin.takeIf { it.isNotEmpty() }?.let { File(it).name }
            ?: item.name.takeIf { !isNativeTrashName(it) }
            ?: src.name

        val target = if (destDir != null) {
            destDir
        } else {
            val sameDir = src.parentFile
            val origParent = if (recordedOrigin.isNotEmpty()) File(recordedOrigin).parentFile else sameDir
            when {
                origParent != null && (origParent.exists() || origParent.mkdirs()) && origParent.canWrite() -> origParent
                sameDir != null && sameDir.exists() && sameDir.canWrite() -> sameDir
                else -> FileUtils.internalRoot()
            }
        }
        FileUtils.ensureDir(target)
        val original = File(target, cleanName)
        if (destDir == null && src.isDirectory && !java.nio.file.Files.isSymbolicLink(src.toPath()) &&
            original.isDirectory && !java.nio.file.Files.isSymbolicLink(original.toPath())) {
            val merged = try {
                TrashFolderMerge.merge(src, original, FileUtils::uniqueFile)
            } catch (_: Exception) {
                return null
            }
            forgetTrashEntry(context, src.absolutePath)
            notifyMediaScanner(context, src.absolutePath, original.absolutePath)
            return RestoreResult(original, merged.renamedConflicts)
        }
        val dest = FileUtils.uniqueFile(original)
        val ok = src.renameTo(dest) || run {
            try {
                if (src.isDirectory) FileOps.copyDir(src, dest, null) else FileOps.copyFile(src, dest, null)
                FileOps.deleteRecursively(src)
            } catch (_: Exception) {
                false
            }
        }
        if (!ok) return null
        forgetTrashEntry(context, src.absolutePath)
        notifyMediaScanner(context, src.absolutePath, dest.absolutePath)
        return RestoreResult(dest, dest.name != cleanName)
    }

    fun forgetTrashEntry(context: Context, trashPathOrName: String) {
        synchronized(trashLock) {
            val origins = readOrigins(context)
            var changed = origins.remove(trashPathOrName) != null
            val baseName = File(trashPathOrName).name
            if (origins.remove(baseName) != null) changed = true
            if (changed) writeOrigins(context, origins)
            cachedTrashSnapshot?.let { prev ->
                cachedTrashSnapshot = prev.filter {
                    it.item.path != trashPathOrName && File(it.item.path).name != baseName
                }
            }
        }
    }

    private fun deleteTrashTree(target: File): Boolean {
        if (java.nio.file.Files.isSymbolicLink(target.toPath())) return target.delete()
        if (target.isDirectory) {
            val children = target.listFiles() ?: return false
            for (child in children) if (!deleteTrashTree(child)) return false
        }
        return target.delete()
    }

    fun deleteForever(context: Context, item: FileItem): Boolean {
        val f = File(item.path)
        val path = f.absolutePath
        val owner = trashEntryContaining(context, f)
        val ok = deleteTrashTree(f)
        if (ok) {
            if (owner == null || owner.item.path == path) forgetTrashEntry(context, path)
            notifyMediaScanner(context, path)
        }
        return ok
    }

    /** Empty the whole trash. Returns (items removed, bytes freed). */
    fun emptyTrash(context: Context): Pair<Int, Long> {
        var n = 0
        var freed = 0L
        val deletedPaths = ArrayList<String>()
        val current = cachedTrashSnapshot ?: trashEntriesFast(context)
        for (t in current) {
            val f = File(t.item.path)
            val p = f.absolutePath
            val ok = deleteTrashTree(f)
            if (ok) {
                n++
                freed += t.bytes
                deletedPaths.add(p)
                forgetTrashEntry(context, p)
            }
        }
        if (deletedPaths.isNotEmpty()) {
            notifyMediaScanner(context, *deletedPaths.toTypedArray())
        }
        return Pair(n, freed)
    }

    @Volatile private var purging = false

    /**
     * Auto-empty: drop anything trashed more than [days] days ago (or past its
     * `.trashed-<expirySec>-` timestamp when retention is active).
     */
    fun purgeExpiredTrash(context: Context, days: Int = AppPrefs.TRASH_RETENTION_DAYS): Pair<Int, Long> {
        if (days <= 0 || purging) return Pair(0, 0L)
        purging = true
        try {
            val nowMs = System.currentTimeMillis()
            val cutoff = nowMs - days.toLong() * 24L * 60L * 60L * 1000L
            val nowSec = nowMs / 1000L
            var n = 0
            var freed = 0L
            val purgedPaths = ArrayList<String>()
            val snapshot = cachedTrashSnapshot ?: trashEntriesFast(context)
            for (t in snapshot) {
                val f = File(t.item.path)
                val parsedExp = parseNativeTrashName(f.name)?.first ?: Long.MAX_VALUE
                val expiredByAge = t.deletedAt in 1..cutoff
                val expiredByFileStamp = parsedExp <= nowSec
                if (!expiredByAge && !expiredByFileStamp) continue
                val p = f.absolutePath
                val ok = deleteTrashTree(f)
                if (ok) {
                    n++
                    freed += t.bytes
                    forgetTrashEntry(context, p)
                    purgedPaths.add(p)
                }
            }
            if (purgedPaths.isNotEmpty()) {
                notifyMediaScanner(context, *purgedPaths.toTypedArray())
            }
            return Pair(n, freed)
        } finally {
            purging = false
        }
    }

    /** Bounded byte scan so an unindexed folder in Trash never blocks for seconds. */
    private fun folderBytesBounded(dir: File, maxFiles: Int): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty() && visited < maxFiles) {
            val cur = stack.removeFirst()
            val kids = try { cur.listFiles() } catch (_: Exception) { null } ?: continue
            for (k in kids) {
                visited++
                if (k.isDirectory) stack.add(k)
                else total += k.length().coerceAtLeast(0L)
                if (visited >= maxFiles) break
            }
        }
        return total
    }

}
