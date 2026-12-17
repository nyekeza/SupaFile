package com.supafile.app.engine

import android.content.Context
import com.supafile.app.model.Category
import com.supafile.app.model.DuplicateGroup
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

/**
 * On-demand storage analyzer: category breakdown, safe temp/obsolete APK cleanup,
 * recursive folder sizes, SHA-256 duplicate detection, and uninstalled-app leftover scan.
 */
object StorageAnalyzerEngine {

    data class StorageBreakdown(
        val totalBytes: Long,
        val usedBytes: Long,
        val freeBytes: Long,
        val videoBytes: Long,
        val imageBytes: Long,
        val audioBytes: Long,
        val docAndArchiveBytes: Long,
        val apkBytes: Long,
        val otherBytes: Long
    )

    data class SafeCleanEntry(
        val title: String,
        val subtitle: String,
        val path: String,
        val bytes: Long,
        val isDirectory: Boolean,
        val safeAutoSelect: Boolean = true
    )

    data class FolderMapNode(
        val title: String,
        val subtitle: String,
        val path: String,
        val bytes: Long,
        val isDirectory: Boolean,
        val selectable: Boolean
    )

    data class OverviewSummary(
        val breakdown: StorageBreakdown,
        val safeCleanItems: List<SafeCleanEntry>,
        val safeCleanBytes: Long,
        val topFolderSummary: String,
        val duplicateHint: String,
        val largeAndOldHint: String
    )

    private val PROTECTED_ROOT_DIRS = setOf(
        "android", "dcim", "pictures", "download", "downloads",
        "documents", "music", "movies", "podcasts", "ringtones",
        "alarms", "notifications", "audiobooks", "recordings"
    )

    private val PACKAGE_NAME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+){2,}$""")

    // --------------------------------------------------------- 0. Session Cache (On-Demand Only)

    @Volatile var cachedOverview: OverviewSummary? = null
        private set
    @Volatile var cachedLargeFiles: List<FileItem>? = null
        private set
    @Volatile var cachedOldFiles: List<FileItem>? = null
        private set
    @Volatile var cachedDuplicates: List<DuplicateGroup>? = null
        private set

    private val cachedFolderMaps = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<FolderMapNode>>>()

    fun invalidateCache() {
        cachedOverview = null
        cachedLargeFiles = null
        cachedOldFiles = null
        cachedDuplicates = null
        cachedFolderMaps.clear()
    }

    fun getCachedFolderMap(dirPath: String, showHidden: Boolean): Pair<Long, List<FolderMapNode>>? =
        cachedFolderMaps["$dirPath|$showHidden"]

    // --------------------------------------------------------- 1. Breakdown & Overview

    fun computeBreakdown(context: Context): StorageBreakdown {
        val app = context.applicationContext
        val stats = FileUtils.storageStats()
        val total = stats.totalBytes.coerceAtLeast(1L)
        val used = stats.usedBytes.coerceIn(0L, total)
        val free = stats.freeBytes.coerceIn(0L, total)

        val showHidden = AppPrefs(app).showHidden
        val catTotals = Repo.index(app).categoryTotals(showHidden)

        val videos = catTotals[Category.VIDEOS.ordinal]?.second ?: 0L
        val images = catTotals[Category.IMAGES.ordinal]?.second ?: 0L
        val audio = catTotals[Category.AUDIO.ordinal]?.second ?: 0L
        val docs = (catTotals[Category.DOCUMENTS.ordinal]?.second ?: 0L) +
            (catTotals[Category.ARCHIVES.ordinal]?.second ?: 0L)
        val apks = catTotals[Category.APKS.ordinal]?.second ?: 0L
        val indexedKnown = videos + images + audio + docs + apks
        val other = (used - indexedKnown).coerceAtLeast(0L)

        return StorageBreakdown(
            totalBytes = total,
            usedBytes = used,
            freeBytes = free,
            videoBytes = videos,
            imageBytes = images,
            audioBytes = audio,
            docAndArchiveBytes = docs,
            apkBytes = apks,
            otherBytes = other
        )
    }

    fun loadOverviewSummary(context: Context, cancelled: AtomicBoolean? = null): OverviewSummary {
        val app = context.applicationContext
        val idx = Repo.index(app)
        if (idx.indexedCount() == 0) {
            Repo.ensureIndexed(app, force = false)
        }
        val prefs = AppPrefs(app)
        val showHidden = prefs.showHidden

        val breakdown = computeBreakdown(app)
        val safeItems = scanSafeClean(app, cancelled)
        val safeAutoBytes = safeItems.filter { it.safeAutoSelect }.sumOf { it.bytes }

        // Top recursive folder at internal root
        val rootPath = FileUtils.internalRoot().absolutePath
        val rootStats = idx.childFolderStats(rootPath, showHidden)
        val topFolder = rootStats.entries.maxByOrNull { it.value.second }
        val topFolderSummary = if (topFolder != null && topFolder.value.second > 0L) {
            "Top: ${topFolder.key} · ${FileUtils.formatSize(topFolder.value.second)}"
        } else {
            "Tap to explore storage tree"
        }

        // Duplicate candidates hint (fast SQLite size-group check)
        val dupSizes = idx.duplicateSizeCandidatesAtLeast(4096L, 120)
        val duplicateHint = if (dupSizes.isNotEmpty()) {
            "${dupSizes.size} candidate sets · Tap to verify"
        } else {
            "No duplicate candidates"
        }

        // Large files (> 50 MB)
        val largeFiles = idx.largest(50L * 1024 * 1024, 200)
        val largeBytes = largeFiles.sumOf { it.size }
        val largeAndOldHint = if (largeFiles.isNotEmpty()) {
            val unit = if (largeFiles.size == 1) "file" else "files"
            "${largeFiles.size} $unit · ${FileUtils.formatSize(largeBytes)}"
        } else {
            "No files over 50 MB"
        }

        val summary = OverviewSummary(
            breakdown = breakdown,
            safeCleanItems = safeItems,
            safeCleanBytes = safeAutoBytes,
            topFolderSummary = topFolderSummary,
            duplicateHint = duplicateHint,
            largeAndOldHint = largeAndOldHint
        )
        if (cancelled?.get() != true) {
            cachedOverview = summary
            cachedLargeFiles = largeFiles.filter { File(it.path).exists() }
            cachedOldFiles = idx.oldest(365, 200).filter { File(it.path).exists() }
        }
        return summary
    }

    // --------------------------------------------------------- 2. Safe Clean & Smart APK

    fun scanSafeClean(context: Context, cancelled: AtomicBoolean? = null): List<SafeCleanEntry> {
        val app = context.applicationContext
        val prefs = AppPrefs(app)
        val out = ArrayList<SafeCleanEntry>()
        val seen = HashSet<String>()

        // 1. Temp, log, cache, backup & partial download files (single direct pass)
        for (f in Repo.index(app).junk()) {
            if (cancelled?.get() == true) return out
            if (prefs.isPathInsideLockedFolder(f.path)) continue
            val disk = File(f.path)
            if (!disk.exists() || !disk.isFile) continue
            if (!seen.add(f.path)) continue
            val lowerName = f.name.lowercase(Locale.ROOT)
            val isBackupFile = lowerName.endsWith(".bak") || lowerName.endsWith(".old")
            val reason = classifyTempFileReason(f)
            val where = FileUtils.folderLabel(f.path)?.takeIf { it.isNotBlank() }
            out.add(
                SafeCleanEntry(
                    title = f.name,
                    subtitle = listOfNotNull(reason, where).joinToString(" · "),
                    path = f.path,
                    bytes = f.size,
                    isDirectory = false,
                    safeAutoSelect = !isBackupFile
                )
            )
        }

        // 2. Bottom-up maximal empty folder trees (removes whole empty chains in one pass)
        for ((dirFile, nestedCount) in scanEmptyFolderTrees(app)) {
            if (cancelled?.get() == true) return out
            if (!seen.add(dirFile.absolutePath)) continue
            val where = FileUtils.folderLabel(dirFile.absolutePath)?.takeIf { it.isNotBlank() }
            val treeNote = if (nestedCount > 1) {
                "Empty folder tree ($nestedCount nested)"
            } else {
                "Empty folder"
            }
            out.add(
                SafeCleanEntry(
                    title = dirFile.name,
                    subtitle = listOfNotNull(treeNote, where).joinToString(" · "),
                    path = dirFile.absolutePath,
                    bytes = 0L,
                    isDirectory = true,
                    safeAutoSelect = true
                )
            )
        }

        // 3. Uninstalled app corpse folders, Messenger caches/media, and Smart APK verdicts
        for (extra in scanLeftoversAndApks(app, cancelled)) {
            if (cancelled?.get() == true) return out
            if (!seen.add(extra.path)) continue
            out.add(extra)
        }

        return out.sortedWith(
            compareByDescending<SafeCleanEntry> { it.safeAutoSelect }
                .thenByDescending { it.bytes }
        )
    }

    private fun classifyTempFileReason(item: FileItem): String {
        val p = item.path.lowercase(Locale.ROOT)
        val n = item.name.lowercase(Locale.ROOT)
        return when {
            p.contains("/.thumbnails/") || p.contains("/thumbnails/") || n == "thumbs.db" -> "Thumbnail cache"
            p.contains("/cache/") || p.contains("/caches/") -> "App cache file"
            n.endsWith(".crdownload") || n.endsWith(".part") || n.endsWith(".download") -> "Incomplete download"
            n.endsWith(".log") -> "Diagnostic log"
            n.endsWith(".bak") || n.endsWith(".old") -> "Old backup copy"
            else -> "Temporary file"
        }
    }

    /**
     * Computes maximal empty directory roots so deleting one root removes its
     * entire empty subfolder chain cleanly in a single pass.
     */
    fun scanEmptyFolderTrees(context: Context): List<Pair<File, Int>> {
        val app = context.applicationContext
        val prefs = AppPrefs(app)
        val idx = Repo.index(app)
        val rootPath = FileUtils.internalRoot().absolutePath

        val allDirs = idx.allFolderPaths(showHidden = false)
            .map { it.first }
            .filter { path ->
                if (path == rootPath) return@filter false
                if (prefs.isPathInsideLockedFolder(path)) return@filter false
                val rel = path.removePrefix("$rootPath/")
                val topSeg = rel.substringBefore('/').lowercase(Locale.ROOT)
                // Never delete top-level standard Android directories themselves
                !( !rel.contains('/') && topSeg in PROTECTED_ROOT_DIRS ) &&
                    !Excluder.isAndroidPrivatePath(path)
            }
        if (allDirs.isEmpty()) return emptyList()

        // Collect all ancestor directories that contain at least one real file (pure SQL, ~1 ms)
        val nonEmptyDirs = HashSet<String>(allDirs.size)
        for (directParent in idx.distinctFileParents()) {
            var p = directParent
            while (p.length > rootPath.length && nonEmptyDirs.add(p)) {
                p = FileIndex.parentOf(p)
            }
        }

        // Candidate dirs that have zero indexed files anywhere beneath them, verified live on disk
        val emptySet = HashSet<String>()
        // Check deepest first so parent emptiness can rely on child verification
        for (dirPath in allDirs.sortedByDescending { it.length }) {
            if (dirPath in nonEmptyDirs) continue
            val d = File(dirPath)
            if (!d.isDirectory) continue
            val kids = try {
                d.listFiles()
            } catch (_: Exception) {
                null
            } ?: continue
            val trulyEmpty = kids.all { child ->
                child.isDirectory && emptySet.contains(child.absolutePath)
            }
            if (trulyEmpty) {
                emptySet.add(dirPath)
            }
        }

        if (emptySet.isEmpty()) return emptyList()

        // Keep only maximal roots (whose parent is NOT in emptySet)
        val countUnder = HashMap<String, Int>()
        for (ep in emptySet) {
            var cur = ep
            while (cur in emptySet) {
                countUnder[cur] = (countUnder[cur] ?: 0) + 1
                cur = FileIndex.parentOf(cur)
            }
        }

        val maximalRoots = emptySet.filter { FileIndex.parentOf(it) !in emptySet }
            .sorted()
            .take(250)
            .map { path -> File(path) to (countUnder[path] ?: 1) }

        return maximalRoots
    }

    private data class ApkVerdict(
        val title: String,
        val subtitle: String,
        val path: String,
        val bytes: Long,
        val safeAutoSelect: Boolean
    )

    @Suppress("DEPRECATION")
    private fun inspectApkFiles(context: Context): List<ApkVerdict> {
        val app = context.applicationContext
        val pm = app.packageManager
        val apks = Repo.index(app).ofCategory(Category.APKS.ordinal, 300, showHidden = false)
        val out = ArrayList<ApkVerdict>()

        for (item in apks) {
            if (!item.extension.equals("apk", ignoreCase = true)) continue
            val f = File(item.path)
            if (!f.isFile) continue
            val isUserBackupDir = f.absolutePath.replace('\\', '/').contains("/SupaFile_APKs/", ignoreCase = true)

            val archiveInfo = runCatching { pm.getPackageArchiveInfo(f.absolutePath, 0) }.getOrNull()
            if (archiveInfo == null) {
                out.add(
                    ApkVerdict(
                        title = item.name,
                        subtitle = "Corrupted or unreadable APK",
                        path = item.path,
                        bytes = item.size,
                        safeAutoSelect = !isUserBackupDir
                    )
                )
                continue
            }

            archiveInfo.applicationInfo?.apply {
                sourceDir = f.absolutePath
                publicSourceDir = f.absolutePath
            }
            val appLabel = runCatching {
                archiveInfo.applicationInfo?.let { pm.getApplicationLabel(it).toString() }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: item.name

            val pkgName = archiveInfo.packageName.orEmpty()
            val apkVerCode = archiveInfo.longVersionCode
            val apkVerName = archiveInfo.versionName ?: apkVerCode.toString()

            val installedInfo = runCatching {
                if (pkgName.isNotEmpty()) pm.getPackageInfo(pkgName, 0) else null
            }.getOrNull()

            if (installedInfo != null) {
                val instCode = installedInfo.longVersionCode
                val instName = installedInfo.versionName ?: instCode.toString()
                when {
                    apkVerCode < instCode -> out.add(
                        ApkVerdict(
                            title = item.name,
                            subtitle = "$appLabel · Older APK (v$apkVerName, installed v$instName)",
                            path = item.path,
                            bytes = item.size,
                            safeAutoSelect = !isUserBackupDir
                        )
                    )
                    apkVerCode == instCode -> out.add(
                        ApkVerdict(
                            title = item.name,
                            subtitle = "$appLabel · Already installed (v$apkVerName)",
                            path = item.path,
                            bytes = item.size,
                            safeAutoSelect = false
                        )
                    )
                    else -> out.add(
                        ApkVerdict(
                            title = item.name,
                            subtitle = "$appLabel · Newer update (v$apkVerName > v$instName)",
                            path = item.path,
                            bytes = item.size,
                            safeAutoSelect = false
                        )
                    )
                }
            } else {
                out.add(
                    ApkVerdict(
                        title = item.name,
                        subtitle = "$appLabel (v$apkVerName) · Not installed",
                        path = item.path,
                        bytes = item.size,
                        safeAutoSelect = false
                    )
                )
            }
        }
        return out.sortedByDescending { it.bytes }
    }

    // --------------------------------------------------------- 3. Recursive Folder Map

    fun scanFolderMap(
        context: Context,
        dir: File,
        blocksPath: (String) -> Boolean
    ): Pair<Long, List<FolderMapNode>> {
        val app = context.applicationContext
        val prefs = AppPrefs(app)
        val showHidden = prefs.showHidden
        val idx = Repo.index(app)
        val dirPath = dir.absolutePath

        val indexedSubStats = idx.childFolderStats(dirPath, showHidden)
        val liveChildren = FileUtils.listChildren(dir, showHidden)
            .filter {
                !FileOps.isTrashDirName(it.name) &&
                    !FileOps.isPendingOrTrashedName(it.name) &&
                    !blocksPath(it.path) &&
                    !prefs.isPathInsideLockedFolder(it.path)
            }

        val rawNodes = ArrayList<Triple<FileItem, Long, Int>>()

        for (child in liveChildren) {
            if (child.isDirectory) {
                val indexed = indexedSubStats[child.name]
                val needsLiveWalk = mayContainUnindexedSubtrees(child)
                val (fileCount, bytes) = if (!needsLiveWalk) {
                    indexed ?: (0 to 0L)
                } else {
                    val live = measureSubtreeCapped(
                        File(child.path),
                        showHidden = showHidden || child.name.equals("Android", ignoreCase = true) ||
                            child.name.equals("WhatsApp", ignoreCase = true),
                        maxFiles = 4000
                    )
                    if (indexed != null) {
                        maxOf(indexed.first, live.first) to maxOf(indexed.second, live.second)
                    } else {
                        live
                    }
                }
                rawNodes.add(Triple(child, bytes, fileCount))
            } else {
                rawNodes.add(Triple(child, child.size, 1))
            }
        }

        val sorted = rawNodes.sortedWith(
            compareByDescending<Triple<FileItem, Long, Int>> { it.second }
                .thenBy { !it.first.isDirectory }
                .thenBy { it.first.name.lowercase(Locale.ROOT) }
        )

        val nodes = sorted.map { (item, bytes, count) ->
            val sub = if (item.isDirectory) {
                val countLabel = if (count == 1) "1 file" else "$count files"
                if (bytes > 0L) "$countLabel · Tap to drill down" else "Empty folder"
            } else {
                item.formattedDate().ifBlank { "File" }
            }
            FolderMapNode(
                title = item.name,
                subtitle = sub,
                path = item.path,
                bytes = bytes,
                isDirectory = item.isDirectory,
                selectable = !item.isDirectory
            )
        }

        val result = rawNodes.sumOf { it.second } to nodes
        cachedFolderMaps["$dirPath|$showHidden"] = result
        return result
    }

    private fun mayContainUnindexedSubtrees(dirItem: FileItem): Boolean {
        val lower = dirItem.name.lowercase(Locale.ROOT)
        if (lower == "android" || lower == "media" || lower == "whatsapp" ||
            lower == "whatsapp business" || lower == "telegram" || lower == "signal"
        ) {
            return true
        }
        return runCatching { File(dirItem.path, ".nomedia").exists() }.getOrDefault(false)
    }

    private fun measureSubtreeCapped(root: File, showHidden: Boolean, maxFiles: Int): Pair<Int, Long> {
        if (Excluder.isAndroidPrivatePath(root.absolutePath)) return 0 to 0L
        var files = 0
        var bytes = 0L
        val stack = ArrayDeque<File>()
        stack.add(root)
        var dirsVisited = 0
        while (stack.isNotEmpty() && files < maxFiles && dirsVisited < 600) {
            val cur = stack.removeLast()
            dirsVisited++
            val kids = try {
                cur.listFiles() ?: continue
            } catch (_: Exception) {
                continue
            }
            for (k in kids) {
                if (!showHidden && k.name.startsWith(".") && k.name != ".Statuses") continue
                if (k.isDirectory) {
                    if (!Excluder.isAndroidPrivatePath(k.absolutePath)) stack.add(k)
                } else {
                    files++
                    bytes += k.length()
                }
            }
        }
        return files to bytes
    }

    // --------------------------------------------------------- 4. 3-Stage Fast Deduplicator

    fun scanDuplicates(
        context: Context,
        maxGroups: Int = 180,
        maxFiles: Int = 1200,
        cancelled: AtomicBoolean? = null
    ): List<DuplicateGroup> {
        val app = context.applicationContext
        val prefs = AppPrefs(app)
        val idx = Repo.index(app)

        // Stage 1: Exact file-size buckets >= 4 KB ranked by potential savings
        val candidateSizes = idx.duplicateSizeCandidatesAtLeast(minBytes = 4096L, limit = maxGroups)
        if (candidateSizes.isEmpty()) return emptyList()

        val stage2Matches = ArrayList<Pair<Long, List<FileItem>>>()
        var budget = maxFiles

        for (size in candidateSizes) {
            if (cancelled?.get() == true || budget <= 0) break
            val sameSize = idx.sameSizeAll(size, limit = 80)
                .filter { !prefs.isPathInsideLockedFolder(it.path) && File(it.path).isFile }
            if (sameSize.size < 2) continue
            budget -= sameSize.size

            // For tiny files <= 16 KB, edge fingerprint IS the whole file!
            val byEdge = HashMap<Long, MutableList<FileItem>>()
            for (item in sameSize) {
                if (cancelled?.get() == true) break
                val edge = edgeFingerprint12K(File(item.path), size) ?: continue
                byEdge.getOrPut(edge) { ArrayList() }.add(item)
            }
            for ((_, bucket) in byEdge) {
                if (bucket.size > 1) {
                    stage2Matches.add(size to bucket)
                }
            }
        }

        if (stage2Matches.isEmpty()) return emptyList()

        // Stage 3: Full SHA-256 only on Stage 2 survivors, using capped SQLite cache for >= 2 MB files
        val largePaths = stage2Matches
            .filter { it.first >= 2L * 1024 * 1024 }
            .flatMap { pair -> pair.second.map { it.path } }
        val cachedMap = idx.getCachedHashes(largePaths)
        val newlyHashedLarge = ArrayList<Triple<FileItem, Long, String>>()
        val groups = ArrayList<DuplicateGroup>()

        for ((size, bucket) in stage2Matches) {
            if (cancelled?.get() == true) break
            val byFullHash = HashMap<String, MutableList<FileItem>>()
            for (item in bucket) {
                if (cancelled?.get() == true) break
                val cached = cachedMap[item.path]
                val sha = if (cached != null && cached.first == size && cached.second == item.lastModified && cached.third.isNotEmpty()) {
                    cached.third
                } else {
                    val computed = sha256Cancellable(File(item.path), cancelled)
                    if (computed.isNotEmpty() && size >= 2L * 1024 * 1024) {
                        newlyHashedLarge.add(Triple(item, size, computed))
                    }
                    computed
                }
                if (sha.isNotEmpty()) {
                    byFullHash.getOrPut(sha) { ArrayList() }.add(item)
                }
            }
            for ((sha, exactClones) in byFullHash) {
                if (exactClones.size > 1) {
                    groups.add(
                        DuplicateGroup(
                            hash = sha,
                            files = exactClones,
                            fileSize = size
                        )
                    )
                }
            }
        }

        if (newlyHashedLarge.isNotEmpty()) {
            idx.putCachedHashes(newlyHashedLarge)
        }

        val sortedGroups = groups.sortedByDescending { it.reclaimableBytes() }
        if (cancelled?.get() != true) {
            cachedDuplicates = sortedGroups
        }
        return sortedGroups
    }

    /** Reads 4 KB at start, middle, and end (max 12 KB I/O regardless of file size). */
    private fun edgeFingerprint12K(file: File, size: Long): Long? {
        if (!file.isFile || size <= 0L) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val crc = CRC32()
                val buf = ByteArray(4096)
                if (size <= 12288L) {
                    var rem = size
                    while (rem > 0L) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        crc.update(buf, 0, n)
                        rem -= n
                    }
                } else {
                    val offsets = longArrayOf(0L, (size / 2L) - 2048L, size - 4096L)
                    for (off in offsets) {
                        raf.seek(off.coerceAtLeast(0L))
                        val n = raf.read(buf)
                        if (n > 0) crc.update(buf, 0, n)
                    }
                }
                (crc.value shl 24) xor size
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Cancellable(file: File, cancelled: AtomicBoolean?): String {
        if (!file.isFile) return ""
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    if (cancelled?.get() == true) return ""
                    val r = input.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                }
            }
            val digest = md.digest()
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format("%02x", b))
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }

    // --------------------------------------------------------- 6. Corpses & Messenger Bloat (Merged into Safe Clean)

    @Suppress("DEPRECATION")
    private fun scanLeftoversAndApks(
        context: Context,
        cancelled: AtomicBoolean?
    ): List<SafeCleanEntry> {
        val app = context.applicationContext
        val pm = app.packageManager
        val prefs = AppPrefs(app)
        val root = FileUtils.internalRoot()
        val out = ArrayList<SafeCleanEntry>()
        val seen = HashSet<String>()

        // A. CorpseFinder: orphaned Android/media/<pkg> folders from uninstalled apps
        val androidMedia = File(root, "Android/media")
        if (androidMedia.isDirectory) {
            val pkgDirs = runCatching { androidMedia.listFiles() }.getOrNull().orEmpty()
            for (pkgDir in pkgDirs) {
                if (cancelled?.get() == true) return out
                if (!pkgDir.isDirectory) continue
                if (prefs.isPathInsideLockedFolder(pkgDir.absolutePath)) continue
                val pkg = pkgDir.name
                if (!PACKAGE_NAME_REGEX.matches(pkg)) continue
                if (pkg.startsWith("com.android.") || pkg.startsWith("com.google.android.")) continue

                val isInstalled = runCatching { pm.getPackageInfo(pkg, 0) != null }.getOrDefault(false)
                if (!isInstalled) {
                    val (count, bytes) = measureSubtreeCapped(pkgDir, showHidden = true, maxFiles = 5000)
                    if (bytes > 0L || count > 0) {
                        seen.add(pkgDir.absolutePath)
                        out.add(
                            SafeCleanEntry(
                                title = pkg,
                                subtitle = "Uninstalled app leftover ($count files)",
                                path = pkgDir.absolutePath,
                                bytes = bytes,
                                isDirectory = true,
                                safeAutoSelect = true
                            )
                        )
                    }
                }
            }
        }

        // B. Ephemeral 24-hour Status caches (safe disposable cache)
        val statusCacheDirs = listOf(
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/.Statuses") to "WhatsApp Status cache",
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/.Statuses") to "WA Business Status cache",
            File(root, "WhatsApp/Media/.Statuses") to "WhatsApp Status cache"
        )

        for ((targetDir, label) in statusCacheDirs) {
            if (cancelled?.get() == true) return out
            if (!targetDir.isDirectory || !seen.add(targetDir.absolutePath)) continue
            if (prefs.isPathInsideLockedFolder(targetDir.absolutePath)) continue
            val (count, bytes) = measureSubtreeCapped(targetDir, showHidden = true, maxFiles = 5000)
            if (bytes > 64 * 1024L && count > 0) {
                out.add(
                    SafeCleanEntry(
                        title = targetDir.name,
                        subtitle = "$label · $count files",
                        path = targetDir.absolutePath,
                        bytes = bytes,
                        isDirectory = true,
                        safeAutoSelect = true
                    )
                )
            }
        }

        // C. Smart APK verdicts (single pass)
        for (apk in inspectApkFiles(app)) {
            if (cancelled?.get() == true) return out
            if (prefs.isPathInsideLockedFolder(apk.path)) continue
            if (!seen.add(apk.path)) continue
            out.add(
                SafeCleanEntry(
                    title = apk.title,
                    subtitle = apk.subtitle,
                    path = apk.path,
                    bytes = apk.bytes,
                    isDirectory = false,
                    safeAutoSelect = apk.safeAutoSelect
                )
            )
        }

        return out
    }

}

