package com.supafile.app.engine

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Looper
import com.supafile.app.model.Category
import com.supafile.app.model.CategorySummary
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single lightweight entry point for all file metadata in the app.
 *
 * Backed by one compact SQLite filename/metadata index (`supafile_index.db`).
 * Directory listings read the filesystem once and mirror into the index.
 */
object Repo {

    const val STALE_MS = 24 * 60 * 60 * 1000L
    private const val MAX_FILES = 60000
    private const val MAX_DEPTH = 14

    @Volatile private var db: FileIndex? = null
    @Volatile var indexing: Boolean = false
        private set
    @Volatile var indexedCount: Int = 0
        private set
    @Volatile var progress: Int = 0
        private set
    @Volatile var skippedFolders: Int = 0
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val buildListeners = CopyOnWriteArrayList<(Int) -> Unit>()
    private val cachedSummaries = java.util.concurrent.ConcurrentHashMap<Boolean, List<CategorySummary>>(4)
    private val cachedCategoryLists = java.util.concurrent.ConcurrentHashMap<String, List<FileItem>>(16)
    private val ensureCheckInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    fun invalidateMemoryCaches() {
        cachedSummaries.clear()
        cachedCategoryLists.clear()
    }

    fun peekCategoryFiles(category: Category, showHidden: Boolean): List<FileItem>? =
        cachedCategoryLists["${category.name}|$showHidden"]

    fun addIndexListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeIndexListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun addBuildListener(l: (Int) -> Unit) {
        if (!buildListeners.contains(l)) buildListeners.add(l)
    }

    fun removeBuildListener(l: (Int) -> Unit) {
        buildListeners.remove(l)
    }

    private fun notifyDone(finishedBuild: Boolean = false) {
        for (l in listeners) {
            try {
                l()
            } catch (_: Exception) {
            }
        }
        if (finishedBuild) {
            for (l in buildListeners) {
                try {
                    l(indexedCount)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun index(context: Context): FileIndex {
        var local = db
        if (local == null) {
            synchronized(this) {
                local = db
                if (local == null) {
                    local = FileIndex(context.applicationContext).also { idx ->
                        idx.onInvalidate = { invalidateMemoryCaches() }
                    }
                    db = local
                }
            }
        }
        return local!!
    }

    /** Deletes legacy databases from removed features so existing installs reclaim disk space. */
    fun purgeLegacyDatabases(context: Context) {
        val app = context.applicationContext
        for (legacy in listOf("supafile_content.db", "supafile_tags.db", "supafile_history.db")) {
            runCatching {
                if (app.getDatabasePath(legacy).exists()) {
                    app.deleteDatabase(legacy)
                }
            }
        }
    }

    // ------------------------------------------------------------------ indexing

    fun ensureIndexed(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        if (!force && (indexing || !ensureCheckInFlight.compareAndSet(false, true))) return
        AppExecutors.io {
            try {
                val prefs = AppPrefs(app)
                val idx = index(app)
                val dbCount = idx.indexedCount()
                if (indexedCount == 0 && dbCount > 0) indexedCount = dbCount
                if (indexing) return@io

                if (!prefs.lightweightIndexV2 && dbCount > 0) {
                    prefs.lightweightIndexV2 = true
                    reconcile(app, idx, compactAfter = true)
                    return@io
                }

                if (!force && dbCount > 0) {
                    val age = System.currentTimeMillis() - idx.indexedAt()
                    if (age < STALE_MS) {
                        AppExecutors.index { purgeLegacyDatabases(app) }
                        DocSearch.ensureIndexedAsync(app)
                        return@io
                    }
                    reconcile(app, idx)
                    return@io
                }
                prefs.lightweightIndexV2 = true
                rebuild(app, idx)
            } finally {
                ensureCheckInFlight.set(false)
            }
        }
    }

    private fun reconcile(context: Context, idx: FileIndex, compactAfter: Boolean = false) {
        indexing = true
        progress = 0
        AppExecutors.index {
            try {
                val rows = ArrayList<FileIndex.Row>(8192)
                val ex = Excluder.snapshot(context)
                var skipped = 0
                for (root in roots()) skipped += collect(root, rows, ex)
                idx.syncAll(rows)
                if (compactAfter) {
                    idx.compact()
                }
                indexedCount = rows.size
                skippedFolders = skipped
            } catch (_: Exception) {
            } finally {
                indexing = false
                progress = 100
                notifyDone(finishedBuild = true)
                DocSearch.ensureIndexedAsync(context)
            }
        }
    }

    private fun roots(): List<File> {
        val list = FileUtils.storageRoots()
            .map { File(it.path) }
            .filter { it.exists() && it.canRead() }
            .toMutableList()
        if (list.isEmpty()) list.add(FileUtils.internalRoot())
        return list
    }

    private fun rebuild(context: Context, idx: FileIndex) {
        indexing = true
        progress = 0
        AppExecutors.index {
            try {
                val rows = ArrayList<FileIndex.Row>(8192)
                val ex = Excluder.snapshot(context)
                var skipped = 0
                for (root in roots()) skipped += collect(root, rows, ex)
                idx.replaceAll(rows)
                idx.compact()
                indexedCount = rows.size
                skippedFolders = skipped
            } catch (_: Exception) {
            } finally {
                indexing = false
                progress = 100
                notifyDone(finishedBuild = true)
                DocSearch.ensureIndexedAsync(context)
            }
        }
    }

    private fun collect(root: File, out: MutableList<FileIndex.Row>, ex: Excluder.Snapshot): Int {
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.add(Pair(root, 0))
        var skipped = 0
        val pendingAndroidMediaDirs = ArrayList<FileIndex.Row>(32)
        val mediaFilePaths = ArrayList<String>(256)

        while (queue.isNotEmpty() && out.size < MAX_FILES) {
            val (dir, depth) = queue.removeFirst()
            if (depth > MAX_DEPTH) continue
            val items = FileUtils.listChildren(dir, showHidden = true)
            for (item in items) {
                if (FileOps.isPendingOrTrashedName(item.name) || FileOps.isTrashDirName(item.name)) continue
                if (item.isDirectory) {
                    val dirFile = File(item.path)
                    if (ex.isExcluded(dirFile)) {
                        skipped++
                        continue
                    }
                    if (Excluder.isAndroidMediaPath(item.path)) {
                        // Defer Android/media directory rows until we know they hold real indexed files
                        if (!Excluder.isAndroidMediaRoot(item.path)) {
                            pendingAndroidMediaDirs.add(FileIndex.rowOf(item))
                        }
                    } else {
                        out.add(FileIndex.rowOf(item))
                    }
                    if (out.size >= MAX_FILES) break
                    queue.add(Pair(dirFile, depth + 1))
                } else {
                    if (Excluder.isExcludedFile(item.name, item.path)) continue
                    out.add(FileIndex.rowOf(item))
                    if (Excluder.isAndroidMediaPath(item.path)) {
                        mediaFilePaths.add(item.path)
                    }
                    if (out.size >= MAX_FILES) break
                }
            }
            progress = out.size
        }

        // Only index non-empty Android/media folders that actually hold indexed media/documents
        if (pendingAndroidMediaDirs.isNotEmpty() && mediaFilePaths.isNotEmpty()) {
            val nonEmptyAncestors = HashSet<String>(mediaFilePaths.size * 2)
            for (fp in mediaFilePaths) {
                var slash = fp.lastIndexOf('/')
                while (slash > 0) {
                    val anc = fp.substring(0, slash)
                    if (!Excluder.isAndroidMediaPath(anc) || Excluder.isAndroidMediaRoot(anc)) break
                    if (!nonEmptyAncestors.add(anc)) break
                    slash = anc.lastIndexOf('/')
                }
            }
            for (dirRow in pendingAndroidMediaDirs) {
                if (out.size >= MAX_FILES) break
                if (dirRow.path in nonEmptyAncestors) {
                    out.add(dirRow)
                }
            }
        }
        return skipped
    }

    fun indexDirectory(context: Context, dir: File) {
        try {
            val ex = Excluder.snapshot(context)
            if (ex.isExcluded(dir)) {
                runCatching { index(context).remove(dir.absolutePath) }
                notifyDone()
                return
            }
            val idx = index(context)
            if (!dir.isDirectory) return
            val children = FileUtils.listChildren(dir, showHidden = true)
            val rows = ArrayList<FileIndex.Row>(children.size)
            val inAndroidMedia = Excluder.isAndroidMediaPath(dir.absolutePath)
            for (item in children) {
                if (FileOps.isPendingOrTrashedName(item.name) || FileOps.isTrashDirName(item.name)) continue
                if (item.isDirectory) {
                    val sub = File(item.path)
                    if (ex.isExcluded(sub)) continue
                    if (inAndroidMedia && sub.list()?.isEmpty() != false) continue
                    rows.add(FileIndex.rowOf(item))
                } else {
                    if (Excluder.isExcludedFile(item.name, item.path)) continue
                    rows.add(FileIndex.rowOf(item))
                }
            }
            if (idx.replaceDirectory(dir.absolutePath, rows)) {
                notifyDone()
            }
        } catch (_: Exception) {
        }
    }

    /** Propagates file/folder renames across caches, clipboard, reading progress, basket, and SQLite. */
    fun applyRenames(context: Context, renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        val app = context.applicationContext
        invalidateMemoryCaches()
        StorageAnalyzerEngine.invalidateCache()
        com.supafile.app.ui.BrowseFragment.invalidateDirSnapshots()
        FileOps.relocateClipboardPaths(renames)
        ReadingHub.relocatePaths(app, renames)
        DropBasket.relocatePaths(app, renames)
        com.supafile.app.ui.ThumbLoader.relocatePaths(renames)
        for ((oldPath, newPath) in renames) {
            File(oldPath).parentFile?.absolutePath?.let { recentDirMirrorAt.remove(it) }
            File(newPath).parentFile?.absolutePath?.let { recentDirMirrorAt.remove(it) }
        }

        val persistWork = {
            try {
                index(app).relocatePaths(renames)
            } catch (_: Exception) {
            }
            notifyDone()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            AppExecutors.nav(persistWork)
        } else {
            persistWork()
        }

        AppExecutors.io {
            val scanPaths = ArrayList<String>(renames.size * 2)
            for ((o, n) in renames) {
                scanPaths.add(o)
                scanPaths.add(n)
            }
            runCatching { MediaScannerConnection.scanFile(app, scanPaths.toTypedArray(), null, null) }
        }
    }

    fun forget(context: Context, path: String) {
        ReadingHub.forgetPaths(context, listOf(path))
        DropBasket.forgetPaths(context, listOf(path))
        try {
            index(context).remove(path)
        } catch (_: Exception) {
        }
    }

    fun forgetPaths(context: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        ReadingHub.forgetPaths(context, paths)
        DropBasket.forgetPaths(context, paths)
        try {
            index(context).removeAll(paths)
        } catch (_: Exception) {
        }
    }

    /**
     * Immediately updates the SQLite index and Analyzer/Search caches when
     * folder index-locks are toggled on or off.
     */
    fun applyFolderLockChange(context: Context, paths: Collection<String>, nowLocked: Boolean) {
        if (paths.isEmpty()) return
        val app = context.applicationContext
        invalidateMemoryCaches()
        StorageAnalyzerEngine.invalidateCache()
        DocSearch.clearSessionCache()
        if (nowLocked) {
            AppExecutors.io {
                runCatching { index(app).removeAll(paths) }
                invalidateMemoryCaches()
                indexedCount = index(app).indexedCount()
                notifyDone(finishedBuild = true)
            }
        } else {
            AppExecutors.io {
                val idx = index(app)
                val ex = Excluder.snapshot(app)
                val rows = ArrayList<FileIndex.Row>(512)
                for (raw in paths) {
                    val dir = File(raw)
                    if (!dir.isDirectory || ex.isExcluded(dir)) continue
                    rows.add(FileIndex.rowOf(FileItem.fromFile(dir)))
                    collect(dir, rows, ex)
                    dir.parentFile?.let { indexDirectory(app, it) }
                }
                if (rows.isNotEmpty()) {
                    idx.upsertRows(rows)
                }
                invalidateMemoryCaches()
                indexedCount = idx.indexedCount()
                StorageAnalyzerEngine.invalidateCache()
                notifyDone(finishedBuild = true)
                DocSearch.ensureIndexedAsync(app)
            }
        }
    }

    // -------------------------------------------------------------------- reads

    private val recentDirMirrorAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun children(context: Context, dir: File, showHidden: Boolean): List<FileItem> {
        val live = FileUtils.listChildren(dir, showHidden)
            .filter { !FileOps.isTrashDirName(it.name) && !it.name.startsWith(".pending-", ignoreCase = true) }
        val now = android.os.SystemClock.uptimeMillis()
        val key = dir.absolutePath
        val prev = recentDirMirrorAt[key] ?: 0L
        // While a full background rebuild is running, skip the per-directory mirror:
        // it would only queue behind the build on the single index worker and stall
        // the UI's scan state. The in-flight rebuild replaces this directory anyway.
        if (!indexing && now - prev > 15_000L) {
            recentDirMirrorAt[key] = now
            val appCtx = context.applicationContext
            AppExecutors.index {
                indexDirectory(appCtx, dir)
            }
        }
        return live
    }

    fun search(context: Context, query: String, showHidden: Boolean, limit: Int = 300): List<FileItem> =
        index(context).search(query, limit, showHidden)

    fun recent(context: Context, limit: Int, showHidden: Boolean = false): List<FileItem> =
        index(context).recent(limit, showHidden)

    fun large(context: Context, threshold: Long = 50L * 1024 * 1024, limit: Int = 300): List<FileItem> =
        index(context).largest(threshold, limit)

    fun oldest(context: Context, thresholdDays: Int = 365, limit: Int = 300): List<FileItem> =
        index(context).oldest(thresholdDays, limit)

    fun ofCategory(
        context: Context,
        category: Category,
        limit: Int = 300,
        showHidden: Boolean = AppPrefs(context.applicationContext).showHidden
    ): List<FileItem> = categoryFiles(context, category, limit, showHidden)

    fun downloads(
        context: Context,
        limit: Int = 300,
        showHidden: Boolean = AppPrefs(context.applicationContext).showHidden
    ): List<FileItem> = index(context).inDownloads(limit, showHidden)

    fun emptyFolders(context: Context, limit: Int = 200): List<FileItem> =
        index(context).emptyFolders(limit)

    fun peekFolderStats(
        dir: File,
        showHidden: Boolean
    ): Map<String, Pair<Int, Long>>? =
        db?.peekChildFolderStats(dir.absolutePath, showHidden)

    fun folderStats(
        context: Context,
        dir: File,
        showHidden: Boolean = AppPrefs(context.applicationContext).showHidden
    ): Map<String, Pair<Int, Long>> =
        index(context).childFolderStats(dir.absolutePath, showHidden)

    fun folderSize(context: Context, dir: File): Long {
        val sizes = index(context).childFolderSizes(FileIndex.parentOf(dir.absolutePath))
        return sizes[dir.name] ?: 0L
    }

    // ------------------------------------------------------------- aggregates

    /**
     * Zero-I/O Frame-0 category summaries: returns warm RAM cache, or last saved
     * SharedPreferences snapshot, or an instant 8-card skeleton on first install.
     */
    fun instantCategorySummaries(prefs: AppPrefs): List<CategorySummary> {
        val showHidden = prefs.showHidden
        cachedSummaries[showHidden]?.let { return it }
        val snap = prefs.loadCategorySnapshot(showHidden)
        return CATEGORY_ROWS.map { (cat, title) ->
            val pair = snap?.get(cat.name)
            CategorySummary(cat, title, pair?.first ?: 0, pair?.second ?: 0L)
        }
    }

    private const val DEFAULT_CATEGORY_LIMIT = 50_000

    fun categorySummaries(context: Context): List<CategorySummary> {
        val prefs = AppPrefs(context.applicationContext)
        val showHidden = prefs.showHidden
        val arrived = ReadingHub.recentIncoming(context, prefs, DEFAULT_CATEGORY_LIMIT, showHidden)
        cachedCategoryLists["${Category.JUST_ARRIVED.name}|$showHidden"] = arrived
        val arrivedCount = arrived.size
        val arrivedBytes = arrived.sumOf { it.size }

        cachedSummaries[showHidden]?.let { existing ->
            val prevArrived = existing.firstOrNull { it.category == Category.JUST_ARRIVED }
            if (existing.size == CATEGORY_ROWS.size &&
                prevArrived != null &&
                prevArrived.fileCount == arrivedCount &&
                prevArrived.totalSize == arrivedBytes
            ) {
                return existing
            }
        }

        val totals = index(context).categoryTotals(showHidden, prefs.lockedFoldersSet())
        val snapMap = HashMap<String, Pair<Int, Long>>(CATEGORY_ROWS.size * 2)
        val built = CATEGORY_ROWS.map { (cat, title) ->
            val (c, sz) = if (cat == Category.JUST_ARRIVED) {
                arrivedCount to arrivedBytes
            } else {
                val entry = totals[cat.ordinal]
                (entry?.first ?: 0) to (entry?.second ?: 0L)
            }
            snapMap[cat.name] = c to sz
            CategorySummary(cat, title, c, sz)
        }
        cachedSummaries[showHidden] = built
        prefs.saveCategorySnapshot(showHidden, snapMap)
        return built
    }

    fun categoryTitle(category: Category): String =
        if (category == Category.OTHERS) "Others"
        else CATEGORY_ROWS.firstOrNull { it.first == category }?.second ?: category.name

    fun categoryFiles(
        context: Context,
        category: Category,
        limit: Int = DEFAULT_CATEGORY_LIMIT,
        showHidden: Boolean = AppPrefs(context.applicationContext).showHidden
    ): List<FileItem> {
        val cacheKey = "${category.name}|$showHidden"
        if (category == Category.JUST_ARRIVED) {
            val prefs = AppPrefs(context.applicationContext)
            val fresh = ReadingHub.recentIncoming(context, prefs, limit, showHidden)
            if (limit == DEFAULT_CATEGORY_LIMIT) cachedCategoryLists[cacheKey] = fresh
            return fresh
        }
        if (limit == DEFAULT_CATEGORY_LIMIT) {
            cachedCategoryLists[cacheKey]?.let { return it }
        }
        val prefs = AppPrefs(context.applicationContext)
        val idx = index(context)
        val raw = when (category) {
            Category.FOLDERS -> idx.folders(limit, showHidden)
            Category.DOWNLOADS -> idx.inDownloads(limit, showHidden)
            else -> idx.ofCategory(category.ordinal, limit, showHidden)
        }
        val filtered = raw.filter { item ->
            FileUtils.matchesCategory(item, category) &&
                !prefs.isPathInsideLockedFolder(item.path) &&
                !(item.isDirectory && prefs.isFolderLocked(item.path)) &&
                (showHidden || !FileUtils.isHiddenPath(item.path)) &&
                (if (item.isDirectory) !Excluder.shouldPurgeIndexedDir(item.name, item.path)
                 else !Excluder.isExcludedFile(item.name, item.path))
        }
        if (limit == DEFAULT_CATEGORY_LIMIT) {
            cachedCategoryLists[cacheKey] = filtered
        }
        return filtered
    }

    /** Gently pre-warms category lists at MIN_PRIORITY so tapping any Home category card opens in 0 ms. */
    fun warmCategoriesAsync(context: Context) {
        val app = context.applicationContext
        val showHidden = AppPrefs(app).showHidden
        AppExecutors.index {
            for ((cat, _) in CATEGORY_ROWS) {
                val key = "${cat.name}|$showHidden"
                if (!cachedCategoryLists.containsKey(key)) {
                    categoryFiles(app, cat, DEFAULT_CATEGORY_LIMIT, showHidden)
                }
            }
        }
    }

    private val CATEGORY_ROWS = listOf(
        Category.JUST_ARRIVED to "Just Arrived",
        Category.DOWNLOADS to "Downloads",
        Category.DOCUMENTS to "Documents",
        Category.IMAGES to "Images",
        Category.VIDEOS to "Videos",
        Category.AUDIO to "Audio",
        Category.ARCHIVES to "Archives",
        Category.APKS to "APKs"
    )
}

