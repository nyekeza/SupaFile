package com.supafile.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.Archives
import com.supafile.app.engine.Repo
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.SortMode
import com.supafile.app.model.ViewMode
import java.io.File

/**
 * File browser. Listings come from the filesystem once and are mirrored into the
 * SQLite index; folder sizes and global ("everywhere") search come straight from
 * the index, so both are instant.
 */
class BrowseFragment : Fragment(), ListHost {

    private lateinit var recyclerFiles: RecyclerView
    private lateinit var layoutEmpty: LinearLayout
    private lateinit var iconEmpty: android.widget.ImageView
    private lateinit var textEmpty: TextView
    private lateinit var textEmptySub: TextView
    private lateinit var progressLoading: CircularProgressIndicator
    private lateinit var btnGrantEmpty: com.google.android.material.button.MaterialButton

    /** True only while this fragment is attached *and* its view hierarchy exists. */
    private val viewReady: Boolean
        get() = isAdded && view != null && ::recyclerFiles.isInitialized

    private val adapter = FileAdapter(
        onClick = { item -> onItemClicked(item) },
        onLongClick = { item -> onItemLongClicked(item) },
        onShare = { item -> (activity as? MainActivity)?.shareSelection(listOf(item)) }
    )

    /** Albums: the Images category grouped by folder (see AlbumAdapter). */
    private val albumAdapter = AlbumAdapter { album -> openAlbum(album) }

    private var currentDir: File = FileUtils.internalRoot()

    /** When set, the list shows that category from the index instead of a folder. */
    private var categoryFilter: Category? = null
    private var allItems: List<FileItem> = emptyList()
    private var selectedPaths: MutableSet<String> = mutableSetOf()
    /** The item whose long-press started the selection — the "similar" reference. */
    private var selectionAnchor: FileItem? = null
    private var lastRangeAnchorPath: String? = null
    private var albumOrigin: Category? = null

    /** The folder an album page opened at; subfolders are still inside it. */
    private var albumRoot: File? = null
    private var isCategoryInstance: Boolean = false

    /** In-place archive navigation state when the user presses "View" on a .zip / archive. */
    private data class ArchiveFrame(
        val file: File,
        val prefix: String,
        val summary: Archives.Summary?
    )
    private val archiveStack = ArrayDeque<ArchiveFrame>()
    private var archiveFile: File? = null
    private var archivePrefix: String = ""
    private var archiveSummary: Archives.Summary? = null
    private var preArchiveCategory: Category? = null
    private var preArchiveAlbumOrigin: Category? = null
    private var preArchiveAlbumRoot: File? = null
    private var preArchiveDir: File? = null

    companion object {
        private const val KEY_SCROLL = "browse_scroll"
        private const val ARG_CATEGORY = "arg_category"
        private const val KEY_ALBUM_ORIGIN = "browse_album_origin"
        private const val KEY_ALBUM_ROOT = "browse_album_root"
        private const val KEY_CAT_DIR = "browse_cat_dir"
        private const val ARCHIVE_URI_PREFIX = "archive://"

        fun invalidateDirSnapshots() = DirSnapshotCache.invalidate()

        fun prewarmStorageRoot(context: android.content.Context) =
            DirSnapshotCache.prewarmStorageRoot(context)

        fun prewarmPinnedFolders(context: android.content.Context) =
            DirSnapshotCache.prewarmPinnedFolders(context)

        fun forCategory(category: Category): BrowseFragment = BrowseFragment().apply {
            arguments = Bundle().apply { putString(ARG_CATEGORY, category.name) }
        }
    }
    private var viewMode: ViewMode = ViewMode.LIST
    private var hiddenInCurrentDir: Int = 0
    private var generation: Int = 0
    private var lastRefreshUptime: Long = 0L
    private var watcher: com.supafile.app.engine.DirWatcher? = null
    private var lastRenderedPathKey: String = ""
    private var pendingFastSwapReset: Boolean = false

    /** First visible row, carried across a rotation so the list doesn't jump. */
    private var pendingScroll: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingScroll = savedInstanceState?.getInt(KEY_SCROLL, -1) ?: -1
        val catArg = arguments?.getString(ARG_CATEGORY)
        if (!catArg.isNullOrEmpty()) {
            isCategoryInstance = true
            val restoredOrigin = savedInstanceState?.getString(KEY_ALBUM_ORIGIN)
                ?.let { runCatching { Category.valueOf(it) }.getOrNull() }
            if (restoredOrigin != null) {
                albumOrigin = restoredOrigin
                savedInstanceState.getString(KEY_ALBUM_ROOT)?.let { p -> albumRoot = File(p) }
                savedInstanceState.getString(KEY_CAT_DIR)?.let { p -> currentDir = File(p) }
                categoryFilter = null
            } else if (categoryFilter == null && albumOrigin == null) {
                categoryFilter = runCatching { Category.valueOf(catArg) }.getOrNull()
            }
        } else if (savedInstanceState != null) {
            savedInstanceState.getString(KEY_CAT_DIR)?.let { p ->
                val f = File(p)
                if (f.isDirectory) currentDir = f
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val lm = if (::recyclerFiles.isInitialized) recyclerFiles.layoutManager else null
        val first = (lm as? androidx.recyclerview.widget.LinearLayoutManager)
            ?.findFirstVisibleItemPosition() ?: -1
        outState.putInt(KEY_SCROLL, first)
        if (isCategoryInstance) {
            albumOrigin?.let { outState.putString(KEY_ALBUM_ORIGIN, it.name) }
            albumRoot?.let { outState.putString(KEY_ALBUM_ROOT, it.absolutePath) }
            outState.putString(KEY_CAT_DIR, currentDir.absolutePath)
        } else {
            outState.putString(KEY_CAT_DIR, currentDir.absolutePath)
        }
    }

    private fun restoreScrollIfPending() {
        if (pendingScroll <= 0) return
        val target = pendingScroll
        pendingScroll = -1
        recyclerFiles.post { runCatching { recyclerFiles.scrollToPosition(target) } }
    }

    /**
     * Loads from the index usually finish in a few ms; showing the ring at once
     * made it flash on every entry into Browse. show() honours app:showDelay,
     * so the ring only appears when a load is genuinely slow.
     */
    private fun showSpinnerDelayed() {
        if (viewReady) progressLoading.show()
    }

    private fun hideSpinner() {
        if (viewReady) progressLoading.hide()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_browse, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        recyclerFiles = view.findViewById(R.id.recycler_files)
        layoutEmpty = view.findViewById(R.id.layout_empty)
        iconEmpty = view.findViewById(R.id.icon_empty)
        textEmpty = view.findViewById(R.id.text_empty)
        textEmptySub = view.findViewById(R.id.text_empty_sub)
        progressLoading = view.findViewById(R.id.progress_loading)
        btnGrantEmpty = view.findViewById(R.id.btn_grant_empty)

        btnGrantEmpty.setOnClickListener {
            // Prefer the welcome page — it explains the permission instead of
            // dropping the user straight into a system settings list.
            (activity as? MainActivity)?.showWelcome()
                ?: com.supafile.app.util.PermissionHelper.requestStorageAccess(requireActivity())
        }

        val act = activity as? MainActivity
        if (act != null) {
            viewMode = runCatching { ViewMode.valueOf(act.prefs.viewMode) }
                .getOrDefault(ViewMode.LIST)
            adapter.gridColumns = act.prefs.gridColumns
            adapter.itemScalePercent = act.prefs.itemScalePercent
            albumAdapter.viewMode = viewMode
            albumAdapter.gridColumns = act.prefs.gridColumns
            albumAdapter.itemScalePercent = act.prefs.itemScalePercent
            albumAdapter.textScale = act.prefs.textScale
            albumAdapter.showSizes = act.prefs.showSizes
            if (!isCategoryInstance) {
                currentDir = act.browseDir
            }
        }
        recyclerFiles.setHasFixedSize(true)
        recyclerFiles.setItemViewCacheSize(24)
        recyclerFiles.recycledViewPool.setMaxRecycledViews(0, 18)
        recyclerFiles.recycledViewPool.setMaxRecycledViews(1, 18)
        recyclerFiles.recycledViewPool.setMaxRecycledViews(2, 8)
        (recyclerFiles.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        applyLayoutManager()
        recyclerFiles.adapter = adapter
        BottomChromeAutoHide.attach(this, recyclerFiles)
        FastScroller.attach(recyclerFiles) { pos ->
            if (recyclerFiles.adapter !== adapter) null
            else {
                val item = adapter.itemAtAdapterPosition(pos)
                if (item == null) null
                else when (sortMode()) {
                    SortMode.SIZE -> {
                        val sz = if (item.isDirectory) adapter.folderSizes[item.path] ?: 0L else item.size
                        FileUtils.formatSize(sz)
                    }
                    SortMode.DATE -> adapter.sectionLabelAtAdapterPosition(pos) ?: item.formattedDate()
                    SortMode.NAME -> {
                        val ch = item.name.trimStart('.').firstOrNull()?.uppercaseChar()
                        when {
                            ch == null -> "#"
                            ch in 'A'..'Z' -> ch.toString()
                            ch.isDigit() -> "#"
                            else -> ch.toString()
                        }
                    }
                }
            }
        }

        // Defer initial load to onResume() so pre-attached state only loads once.
    }

    override fun onPause() {
        watcher?.stop()
        watcher = null
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        val act = activity as? MainActivity
        if (act != null && !isCategoryInstance && categoryFilter == null && albumOrigin == null && archiveFile == null) {
            currentDir = act.browseDir
        }
        if (isHidden) {
            preloadIfNeeded()
            return
        }
        act?.syncBrowseChrome()
        startWatching()
        // Instant 0 ms paint when opening a pre-warmed Category or revisited folder!
        val cat = categoryFilter
        if (allItems.isEmpty() && archiveFile == null && act != null) {
            val showHiddenNow = act.prefs.showHidden
            if (cat != null) {
                Repo.peekCategoryFiles(cat, showHiddenNow)?.let { warmCat ->
                    allItems = sortItems(warmCat, emptyMap(), sortMode(), sortAscending())
                    hiddenInCurrentDir = 0
                    adapter.folderSizes = emptyMap()
                    adapter.folderCounts = emptyMap()
                    updateScreenTitle()
                    applyFilter()
                }
            } else if (albumOrigin == null) {
                DirSnapshotCache.get(currentDir.absolutePath, showHiddenNow, sortMode(), sortAscending())?.let { snap ->
                    allItems = snap.items
                    hiddenInCurrentDir = snap.hiddenCount
                    adapter.folderSizes = snap.sizes
                    adapter.folderCounts = snap.counts
                    updateScreenTitle()
                    applyFilter()
                }
            }
        }
        refresh(silent = allItems.isNotEmpty())
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!viewReady) return
        if (hidden) {
            watcher?.stop()
            watcher = null
            hideSpinner()
        } else {
            val act = activity as? MainActivity
            if (act != null && !isCategoryInstance && categoryFilter == null && albumOrigin == null && archiveFile == null) {
                currentDir = act.browseDir
            }
            renderPath()
            startWatching()
            val now = android.os.SystemClock.uptimeMillis()
            if (allItems.isEmpty()) {
                refresh(silent = false)
            } else if (now - lastRefreshUptime > 4_000L) {
                lastRefreshUptime = now
                view?.postDelayed({
                    if (viewReady && !isHidden) {
                        refresh(silent = true)
                    }
                }, 220L)
            }
        }
    }

    private var poolPrewarmed: Boolean = false

    /** Pre-warms the root folder list, breadcrumb bar, and ViewHolder pool while hidden on Home. */
    fun preloadIfNeeded() {
        if (!viewReady) return
        renderPath()
        prewarmViewPool()
        if (allItems.isEmpty()) {
            refresh(silent = true)
        }
    }

    private fun prewarmViewPool() {
        if (poolPrewarmed || !viewReady) return
        poolPrewarmed = true
        val targetViewType = if (viewMode == ViewMode.GRID) 1 else 0
        var created = 0
        val totalTarget = if (targetViewType == 1) 12 else 11
        android.os.Looper.myQueue().addIdleHandler {
            if (!viewReady || activity?.isFinishing == true || activity?.isDestroyed == true) {
                return@addIdleHandler false
            }
            // Only pre-inflate while Browse is hidden so we never steal a frame from active scrolling
            if (!isHidden) return@addIdleHandler false
            val batch = minOf(3, totalTarget - created)
            repeat(batch) {
                val vh = adapter.createViewHolder(recyclerFiles, targetViewType)
                recyclerFiles.recycledViewPool.putRecycledView(vh)
                created++
            }
            created < totalTarget
        }
    }

    /**
     * Clears any previous category/folder ViewHolders immediately without running
     * DiffUtil fade-out animations, so switching categories or folders never
     * flashes stale rows from the previous screen.
     */
    private fun clearDisplayedRowsImmediate() {
        allItems = emptyList()
        adapter.clearImmediate()
        albumAdapter.clearImmediate()
        if (viewReady) {
            recyclerFiles.itemAnimator?.endAnimations()
            applyLayoutManager()
            val targetAdapter: RecyclerView.Adapter<*> = if (albumsOn()) albumAdapter else adapter
            if (recyclerFiles.adapter !== targetAdapter) {
                recyclerFiles.adapter = targetAdapter
            }
            recyclerFiles.scrollToPosition(0)
            layoutEmpty.visibility = View.GONE
        }
    }

    // -------------------------------------------------------------- data loading

    fun setDirectory(dir: File) {
        val act = activity as? MainActivity
        if (act != null && act.blocksBrowserPath(dir.absolutePath)) {
            act.openPathInBrowser(dir.absolutePath)
            return
        }
        val wasInArchive = archiveFile != null
        val wasVirtual = wasInArchive || categoryFilter != null || albumOrigin != null
        archiveStack.clear()
        archiveFile = null
        archivePrefix = ""
        archiveSummary = null
        val changed = wasVirtual || currentDir.absolutePath != dir.absolutePath
        categoryFilter = null
        currentDir = dir
        if (!isCategoryInstance && albumOrigin == null) {
            act?.browseDir = dir
        }
        if (changed) {
            val showHiddenNow = act?.prefs?.showHidden ?: false
            val snap = if (albumOrigin == null) {
                DirSnapshotCache.get(dir.absolutePath, showHiddenNow, sortMode(), sortAscending())
            } else null
            if (snap != null && viewReady) {
                // Paint warm folder snapshot in 0 ms on the UI thread without any thread hop!
                pendingFastSwapReset = false
                recyclerFiles.itemAnimator?.endAnimations()
                adapter.clearImmediate()
                allItems = snap.items
                hiddenInCurrentDir = snap.hiddenCount
                adapter.folderSizes = snap.sizes
                adapter.folderCounts = snap.counts
                renderPath()
                updateScreenTitle()
                applyFilter()
                recyclerFiles.scrollToPosition(0)
                if (isResumed && !isHidden) startWatching()
                refresh(silent = true)
                return
            }
            if (wasVirtual || isHidden) {
                // When Browse was hidden (e.g., pre-warmed at root behind Home and now
                // opening a pinned folder), clear stale root rows & crumbs immediately
                // BEFORE unhiding so Browse root never flashes for even a single frame!
                clearDisplayedRowsImmediate()
                renderPath()
            } else {
                // Keep current frame steady for ~2 ms while Stage 1 lists immediate children,
                // then swap atomically on the UI thread (zero blank flash, zero O(N*M) DiffUtil)!
                pendingFastSwapReset = true
            }
        }
        // The watcher follows the folder on screen, not the one Browse resumed in.
        if (isResumed && !isHidden) startWatching()
        refresh(silent = true)
    }

    override fun refresh() = refresh(silent = false)

    fun refresh(silent: Boolean) {
        // Ignore early calls before onViewCreated(); onResume() will run the initial load.
        if (!viewReady) return
        val act = activity as? MainActivity ?: return
        val ctx = requireContext().applicationContext
        val dir = currentDir
        val showHidden = act.prefs.showHidden
        val generationSnapshot = ++generation
        val swapReset = pendingFastSwapReset
        pendingFastSwapReset = false
        lastRefreshUptime = android.os.SystemClock.uptimeMillis()

        val category = categoryFilter
        val origin = albumOrigin
        val activeZip = archiveFile
        val activeZipPrefix = archivePrefix
        val cachedZipSummary = archiveSummary
        val mode = sortMode()
        val asc = sortAscending()

        // Only arm the delayed spinner when inspecting a cold archive from disk;
        // normal folders & categories paint in < 5 ms via Stage 1 on AppExecutors.nav!
        if (activeZip != null && cachedZipSummary == null && allItems.isEmpty() && !silent) {
            showSpinnerDelayed()
        } else {
            hideSpinner()
        }
        updateScreenTitle()

        // 1. Archive branch
        if (activeZip != null) {
            val runArchive: () -> Unit = {
                val loadRes = if (cachedZipSummary != null) {
                    Archives.LoadResult.Ok(cachedZipSummary)
                } else {
                    Archives.inspect(activeZip)
                }
                when (loadRes) {
                    is Archives.LoadResult.Encrypted -> {
                        act.runOnUiThread {
                            if (!viewReady || generationSnapshot != generation) return@runOnUiThread
                            hideSpinner()
                            ArchiveBrowserSheet.promptPassword(
                                activity = act,
                                archiveFile = activeZip,
                                wrongAttempt = loadRes.wrongPassword,
                                onCancelled = {
                                    if (isAdded && archiveFile == activeZip) {
                                        backOutOfArchive()
                                    }
                                }
                            ) {}
                        }
                    }
                    is Archives.LoadResult.Error -> {
                        act.runOnUiThread {
                            if (!viewReady || generationSnapshot != generation) return@runOnUiThread
                            hideSpinner()
                            DialogCard.notice(
                                act,
                                act.getString(R.string.viewer_extract_failed_title),
                                loadRes.message
                            )
                            backOutOfArchive()
                        }
                    }
                    is Archives.LoadResult.Ok -> {
                        val sum = loadRes.summary
                        val rawNodes = Archives.listLevel(sum, activeZipPrefix)
                        val visibleNodes = if (showHidden) {
                            rawNodes
                        } else {
                            rawNodes.filter { !it.name.startsWith(".") }
                        }
                        val zipSizes = HashMap<String, Long>()
                        val zipCounts = HashMap<String, Int>()
                        val built = ArrayList<FileItem>(visibleNodes.size)
                        for (node in visibleNodes) {
                            val vpath = "$ARCHIVE_URI_PREFIX${activeZip.absolutePath}!/${node.fullPath}"
                            val ext = if (node.isDirectory) "" else FileItem.extensionOf(node.name)
                            built.add(
                                FileItem(
                                    name = node.name,
                                    path = vpath,
                                    isDirectory = node.isDirectory,
                                    size = node.size,
                                    lastModified = node.lastModified,
                                    extension = ext
                                )
                            )
                            if (node.isDirectory) {
                                zipSizes[vpath] = node.size
                                zipCounts[vpath] = node.childCount
                            }
                        }
                        val sortedZip = sortItems(built, zipSizes, mode, asc)
                        act.runOnUiThread {
                            if (!viewReady || generationSnapshot != generation) return@runOnUiThread
                            hideSpinner()
                            if (swapReset) adapter.clearImmediate()
                            archiveSummary = sum
                            allItems = sortedZip
                            hiddenInCurrentDir = if (sortedZip.isEmpty() && !showHidden) {
                                rawNodes.count { it.name.startsWith(".") }
                            } else 0
                            adapter.folderSizes = zipSizes
                            adapter.folderCounts = zipCounts
                            applyFilter()
                            if (swapReset) recyclerFiles.scrollToPosition(0)
                        }
                    }
                }
            }
            if (cachedZipSummary != null) {
                com.supafile.app.util.AppExecutors.nav(runArchive)
            } else {
                com.supafile.app.util.AppExecutors.io(runArchive)
            }
            return
        }

        // 2. Category or Album branch (fast indexed read on interactive nav worker)
        if (category != null || origin != null) {
            com.supafile.app.util.AppExecutors.nav {
                if (generationSnapshot != generation) return@nav
                var catSizes: Map<String, Long> = emptyMap()
                var catCounts: Map<String, Int> = emptyMap()
                val items = if (category != null) {
                    val rawCat = Repo.categoryFiles(ctx, category, showHidden = showHidden)
                    if (category == Category.FOLDERS && rawCat.isNotEmpty()) {
                        val sizeMap = HashMap<String, Long>(rawCat.size * 2)
                        val countMap = HashMap<String, Int>(rawCat.size * 2)
                        for ((parentPath, group) in rawCat.groupBy { File(it.path).parent ?: "" }) {
                            if (parentPath.isEmpty()) continue
                            val stats = Repo.folderStats(ctx, File(parentPath), showHidden)
                            for (dirItem in group) {
                                val st = stats[dirItem.name] ?: continue
                                countMap[dirItem.path] = st.first
                                sizeMap[dirItem.path] = st.second
                            }
                        }
                        catSizes = sizeMap
                        catCounts = countMap
                    }
                    sortItems(rawCat, catSizes, mode, asc)
                } else {
                    val albumItems = Repo.children(ctx, dir, showHidden)
                        .filter {
                            FileUtils.matchesCategory(it, origin!!) &&
                                !act.prefs.isPathInsideLockedFolder(it.path)
                        }
                    sortItems(albumItems, emptyMap(), mode, asc)
                }
                act.runOnUiThread {
                    if (!viewReady || generationSnapshot != generation) return@runOnUiThread
                    hideSpinner()
                    // If the last photo in an opened album was deleted/trashed/vaulted,
                    // step cleanly back to the Albums grid instead of showing an empty folder.
                    if (origin != null && items.isEmpty()) {
                        backOutOfAlbum()
                        act.syncBrowseChrome()
                        return@runOnUiThread
                    }
                    if (swapReset) adapter.clearImmediate()
                    allItems = items
                    hiddenInCurrentDir = 0
                    adapter.folderSizes = catSizes
                    adapter.folderCounts = catCounts
                    applyFilter()
                    if (swapReset) recyclerFiles.scrollToPosition(0)
                }
            }
            return
        }

        // 3. Folder branch — 2-Stage Instant Paint:
        //    Stage 1 (< 2–5 ms on AppExecutors.nav): immediate children + warm RAM stats -> paint now!
        //    Stage 2 (silent on AppExecutors.io, only if needed): SQLite stats + capped counts -> payload update!
        val lockedRootsSnap = act.prefs.lockedFoldersSet()
        com.supafile.app.util.AppExecutors.nav {
            if (generationSnapshot != generation) return@nav
            val prefix = if (dir.absolutePath.endsWith("/")) dir.absolutePath else dir.absolutePath + "/"
            val rawChildren = Repo.children(ctx, dir, showHidden)
            val hasChildDirs = rawChildren.any { it.isDirectory }
            val nameStats = if (hasChildDirs) Repo.peekFolderStats(dir, showHidden) else null

            var stage1Sizes: Map<String, Long> = emptyMap()
            var stage1Counts: Map<String, Int> = emptyMap()
            var needsStage2 = hasChildDirs

            if (nameStats != null) {
                stage1Sizes = nameStats.entries.associate { (name, st) -> prefix + name to st.second }
                val cm = HashMap<String, Int>(nameStats.size)
                for ((name, st) in nameStats) {
                    cm[prefix + name] = st.first
                }
                stage1Counts = cm
                // Only run Stage 2 if at least one unlocked non-Android child dir lacked an indexed count
                needsStage2 = rawChildren.any { child ->
                    child.isDirectory &&
                        !cm.containsKey(child.path) &&
                        !lockedRootsSnap.contains(child.path.trimEnd('/')) &&
                        !child.name.equals("Android", ignoreCase = true) &&
                        !com.supafile.app.engine.Excluder.isAndroidPrivatePath(child.path)
                }
            }

            if (needsStage2) {
                // Preserve a warm subtitle while fresh stats load; on a cold load reserve
                // its line instead of flashing "Folder" before the count is ready.
                val cached = DirSnapshotCache.get(dir.absolutePath, showHidden, mode, asc)
                val counts = stage1Counts.toMutableMap()
                val sizes = stage1Sizes.toMutableMap()
                for (child in rawChildren) {
                    if (!child.isDirectory || counts.containsKey(child.path) ||
                        lockedRootsSnap.contains(child.path.trimEnd('/')) ||
                        child.name.equals("Android", ignoreCase = true) ||
                        com.supafile.app.engine.Excluder.isAndroidPrivatePath(child.path)) continue
                    val oldCount = cached?.counts?.get(child.path)?.takeIf { it >= 0 }
                    counts[child.path] = oldCount ?: FileAdapter.FOLDER_COUNT_PENDING
                    if (oldCount != null && !sizes.containsKey(child.path)) {
                        cached?.sizes?.get(child.path)?.let { sizes[child.path] = it }
                    }
                }
                stage1Counts = counts
                stage1Sizes = sizes
            }

            val stage1Items = sortItems(rawChildren, stage1Sizes, mode, asc)
            val hiddenCount = if (stage1Items.isEmpty() && !showHidden) {
                DirSnapshotCache.countImmediateEntriesFast(dir.absolutePath, showHidden = true) ?: 0
            } else 0

            if (!needsStage2) {
                DirSnapshotCache.put(
                    dir.absolutePath,
                    showHidden,
                    mode,
                    asc,
                    DirSnapshotCache.Snapshot(stage1Items, stage1Sizes, stage1Counts, hiddenCount)
                )
            }

            act.runOnUiThread {
                if (!viewReady || generationSnapshot != generation) return@runOnUiThread
                hideSpinner()
                if (swapReset) {
                    recyclerFiles.itemAnimator?.endAnimations()
                    adapter.clearImmediate()
                }
                allItems = stage1Items
                hiddenInCurrentDir = hiddenCount
                adapter.folderSizes = stage1Sizes
                adapter.folderCounts = stage1Counts
                applyFilter()
                if (swapReset) {
                    recyclerFiles.scrollToPosition(0)
                }
            }

            if (!needsStage2) return@nav

            // Stage 2: silent background subfolder stats (zero spinner, zero layout jump)
            com.supafile.app.util.AppExecutors.io {
                if (generationSnapshot != generation) return@io
                val snap = runCatching { DirSnapshotCache.buildAndCacheSnapshot(
                    context = ctx,
                    dir = dir,
                    rawChildren = rawChildren,
                    showHidden = showHidden,
                    mode = mode,
                    asc = asc,
                    lockedRoots = lockedRootsSnap,
                    preSortedNonSize = stage1Items,
                    precomputedHiddenCount = hiddenCount,
                    isCancelled = { generationSnapshot != generation }
                ) }.getOrNull()
                act.runOnUiThread {
                    if (!viewReady || generationSnapshot != generation) return@runOnUiThread
                    if (snap != null) {
                        allItems = snap.items
                        adapter.folderSizes = snap.sizes
                        adapter.folderCounts = snap.counts
                    } else {
                        // A failed scan must not leave loading placeholders invisible forever.
                        adapter.folderCounts = stage1Counts.filterValues { it != FileAdapter.FOLDER_COUNT_PENDING }
                    }
                    applyFilter()
                }
            }
        }
    }

    private fun sortItems(
        items: List<FileItem>,
        sizes: Map<String, Long>,
        mode: SortMode,
        ascending: Boolean
    ): List<FileItem> = DirSnapshotCache.sortItems(items, sizes, mode, ascending)

    private fun currentSortPair(): Pair<String, Boolean> {
        val cat = categoryFilter ?: albumOrigin
        val prefs = (activity as? MainActivity)?.prefs
            ?: return if (cat != null) ("DATE" to false) else ("NAME" to true)
        return if (cat != null) {
            prefs.sortForCategory(cat.name)
        } else {
            prefs.sortFor(currentDir)
        }
    }

    private fun saveCurrentSort(mode: SortMode, ascending: Boolean) {
        val prefs = (activity as? MainActivity)?.prefs ?: return
        val cat = categoryFilter ?: albumOrigin
        if (cat != null) {
            prefs.setSortForCategory(cat.name, mode.name, ascending)
        } else {
            prefs.setSortFor(currentDir, mode.name, ascending)
        }
    }

    private fun sortMode(): SortMode = try {
        SortMode.valueOf(currentSortPair().first)
    } catch (e: Exception) {
        SortMode.NAME
    }

    private fun sortAscending(): Boolean = currentSortPair().second

    /**
     * Synchronously updates folder tabs, current/split/album paths, folder stats/covers,
     * and displayed items in 0 ms on Frame 0 when files or folders are renamed anywhere.
     */
    fun onPathsRenamed(renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        invalidateDirSnapshots()
        val act = activity as? MainActivity

        // 1. Relocate currentDir & albumRoot if renamed
        var pathStructureChanged = false
        val mappedCur = FileUtils.relocatePath(currentDir.absolutePath, renames)
        if (mappedCur != currentDir.absolutePath) {
            currentDir = File(mappedCur)
            if (!isCategoryInstance) act?.browseDir = currentDir
            pathStructureChanged = true
        }
        albumRoot?.let { ar ->
            val mappedAr = FileUtils.relocatePath(ar.absolutePath, renames)
            if (mappedAr != ar.absolutePath) {
                albumRoot = File(mappedAr)
                pathStructureChanged = true
            }
        }

        if (!viewReady) return
        clearSelection()

        if (pathStructureChanged) {
            lastRenderedPathKey = ""
            updateScreenTitle()
            if (isResumed && !isHidden) startWatching()
        }

        // 2. Patch displayed items & folder stat/cover maps in-place in 0 ms
        if (allItems.isNotEmpty() && archiveFile == null) {
            var itemChanged = false
            val remapped = ArrayList<FileItem>(allItems.size)
            val cat = categoryFilter ?: albumOrigin
            val inAlbumDir = if (albumOrigin != null) currentDir.absolutePath.trimEnd('/') else null
            val showHiddenNow = act?.prefs?.showHidden ?: false
            for (it in allItems) {
                val next = FileUtils.relocateItem(it, renames)
                if (next != it) itemChanged = true
                if (!showHiddenNow && (next.name.startsWith(".") || FileUtils.isHiddenPath(next.path))) continue
                if (act != null && (act.prefs.isPathInsideLockedFolder(next.path) ||
                        (next.isDirectory && act.prefs.isFolderLocked(next.path)))
                ) continue
                if (inAlbumDir != null && File(next.path).parent?.trimEnd('/') != inAlbumDir) continue
                if (cat != null && !FileUtils.matchesCategory(next, cat)) continue
                remapped.add(next)
            }
            if (itemChanged || remapped.size != allItems.size) {
                val nextSizes = adapter.folderSizes.entries.associate { (k, v) ->
                    FileUtils.relocatePath(k, renames) to v
                }
                val nextCounts = adapter.folderCounts.entries.associate { (k, v) ->
                    FileUtils.relocatePath(k, renames) to v
                }
                adapter.folderSizes = nextSizes
                adapter.folderCounts = nextCounts
                allItems = sortItems(remapped, nextSizes, sortMode(), sortAscending())

                val savedAnim = recyclerFiles.itemAnimator
                recyclerFiles.itemAnimator = null
                applyFilter()
                recyclerFiles.post {
                    if (viewReady && recyclerFiles.itemAnimator == null) {
                        recyclerFiles.itemAnimator = savedAnim
                    }
                }
            }
        }
    }

    fun onClipboardChanged() {
        if (!viewReady) return
        val removedSel = selectedPaths.removeAll { com.supafile.app.engine.FileOps.isCutPending(it) }
        if (removedSel) {
            (activity as? MainActivity)?.updateSelection(selectedItems())
        }
        applyFilter()
    }

    private fun applyFilter() {
        if (!viewReady) return
        val act = activity as? MainActivity
        val cutFiltered = if (com.supafile.app.engine.FileOps.clipboardIsCut) {
            allItems.filter { !com.supafile.app.engine.FileOps.isCutPending(it.path) }
        } else {
            allItems
        }
        val filtered = if (act != null && act.isPickerMode && act.hasStrictPickerMimeFilter()) {
            cutFiltered.filter { it.isDirectory || act.pickerMatchesMime(it) }
        } else {
            cutFiltered
        }
        val hasAccess0 = com.supafile.app.util.PermissionHelper.hasStorageAccess(requireActivity())
        if (albumsOn()) {
            // Photos as albums: adapts to View Mode, grid columns, item scale, text scale & sort.
            albumAdapter.viewMode = viewMode
            albumAdapter.gridColumns = act?.prefs?.gridColumns ?: 3
            albumAdapter.itemScalePercent = act?.prefs?.itemScalePercent ?: 100
            albumAdapter.textScale = act?.prefs?.textScale ?: 1
            albumAdapter.showSizes = act?.prefs?.showSizes ?: true
            applyLayoutManager()
            val albums = buildAlbums(filtered)
            if (recyclerFiles.adapter !== albumAdapter) recyclerFiles.adapter = albumAdapter
            albumAdapter.submit(albums)
            btnGrantEmpty.visibility = if (hasAccess0) View.GONE else View.VISIBLE
            layoutEmpty.visibility = if (albums.isEmpty() || !hasAccess0) View.VISIBLE else View.GONE
            iconEmpty.setImageResource(R.drawable.ic_folder)
            textEmpty.text = if (!hasAccess0) getString(R.string.msg_no_permission)
            else "No photos yet"
            textEmptySub.visibility = View.GONE
            updateScreenTitle()
            return
        }

        applyLayoutManager()
        if (recyclerFiles.adapter !== adapter) recyclerFiles.adapter = adapter
        adapter.showExtensions = act?.prefs?.showExtensions ?: true
        adapter.textScale = act?.prefs?.textScale ?: 1
        adapter.itemScalePercent = act?.prefs?.itemScalePercent ?: 100
        adapter.showSizes = act?.prefs?.showSizes ?: true
        adapter.viewMode = viewMode
        val lockedSet = act?.prefs?.lockedFolders()?.toSet().orEmpty()
        adapter.lockedPaths = lockedSet
        val showDateHeaders = (categoryFilter != null || albumOrigin != null) && sortMode() == SortMode.DATE
        adapter.groupByDateSections = showDateHeaders
        if (showDateHeaders) {
            adapter.dateLabels = FileUtils.DateLabels(
                today = getString(R.string.date_section_today),
                yesterday = getString(R.string.date_section_yesterday),
                thisWeek = getString(R.string.date_section_this_week),
                thisMonth = getString(R.string.date_section_this_month),
                older = getString(R.string.date_section_older)
            )
        }
        restoreScrollIfPending()
        val selSnapshot = selectedPaths.toSet()
        adapter.selectionMode = selSnapshot.isNotEmpty()
        adapter.selectedPaths = selSnapshot
        if (categoryFilter == Category.JUST_ARRIVED && filtered.isNotEmpty()) {
            val nowMs = System.currentTimeMillis()
            val trails = HashMap<String, String>(filtered.size * 2)
            for (f in filtered) {
                trails[f.path] = com.supafile.app.engine.ReadingHub.relativeTime(f.lastModified, nowMs)
            }
            adapter.trailHints = trails
        } else if (adapter.trailHints.isNotEmpty()) {
            adapter.trailHints = emptyMap()
        }
        adapter.submit(filtered)

        val hasAccess = com.supafile.app.util.PermissionHelper.hasStorageAccess(requireActivity())
        val pickerFilteredOutAll = act != null && act.isPickerMode &&
            act.hasStrictPickerMimeFilter() && filtered.isEmpty() && cutFiltered.isNotEmpty()
        btnGrantEmpty.visibility = if (hasAccess) View.GONE else View.VISIBLE
        layoutEmpty.visibility = if (filtered.isEmpty() || !hasAccess) View.VISIBLE else View.GONE
        val category = categoryFilter
        iconEmpty.setImageResource(R.drawable.ic_folder)
        textEmpty.text = when {
            !hasAccess -> getString(R.string.msg_no_permission)
            pickerFilteredOutAll -> getString(R.string.picker_empty_filtered, act!!.pickerMimeSummaryLabel())
            category != null && filtered.isEmpty() ->
                getString(R.string.browse_empty_category, Repo.categoryTitle(category))
            else -> getString(R.string.msg_empty_folder)
        }
        val subText = when {
            !hasAccess || filtered.isNotEmpty() || pickerFilteredOutAll -> null
            category != null || albumOrigin != null -> null
            hiddenInCurrentDir > 0 -> getString(R.string.browse_empty_hidden_hint, hiddenInCurrentDir)
            else -> getString(R.string.browse_empty_folder_hint)
        }
        if (!subText.isNullOrBlank()) {
            textEmptySub.text = subText
            textEmptySub.visibility = View.VISIBLE
        } else {
            textEmptySub.visibility = View.GONE
        }
        // Repaint the title from the state that produced this list, so clearing a
        // search can never leave "query" · Folder behind.
        updateScreenTitle()
    }

    /**
     * Dot-entries sitting in the folder on screen, so an empty-looking folder can
     * say why it looks empty. The trash lives in app-private storage, never here,
     * so every dot-file counted is genuinely a hidden file of the user's.
     */

    fun currentViewMode(): ViewMode = viewMode

    fun currentSortState(): Pair<SortMode, Boolean> = sortMode() to sortAscending()

    fun applySortFromSheet(mode: SortMode, ascending: Boolean) {
        saveCurrentSort(mode, ascending)
        refresh()
    }

    /** True when browsing the Images category or an album opened from Images. */
    fun isImagesView(): Boolean =
        categoryFilter == Category.IMAGES || albumOrigin == Category.IMAGES

    /** Re-reads the view prefs and repaints the list in place. */
    fun applyViewSettings() {
        val act = activity as? MainActivity ?: return
        val prefs = act.prefs
        viewMode = runCatching { ViewMode.valueOf(prefs.viewMode) }.getOrDefault(ViewMode.LIST)
        adapter.gridColumns = prefs.gridColumns
        adapter.textScale = prefs.textScale
        adapter.itemScalePercent = prefs.itemScalePercent
        adapter.showSizes = prefs.showSizes
        albumAdapter.viewMode = viewMode
        albumAdapter.gridColumns = prefs.gridColumns
        albumAdapter.textScale = prefs.textScale
        albumAdapter.itemScalePercent = prefs.itemScalePercent
        albumAdapter.showSizes = prefs.showSizes
        if (!prefs.albumGrouping && albumOrigin != null) {
            leaveAlbum()
            act.syncBrowseChrome()
            return
        }
        if (prefs.albumGrouping && categoryFilter == Category.IMAGES && selectedPaths.isNotEmpty()) {
            clearSelection()
        }
        applyLayoutManager()
        applyFilter()
        act.syncBrowseChrome()
    }

    /**
     * Back inside an album is a folder walk, not a jump: one level up each time,
     * and only when the album's own folder is on screen does Back return to the
     * collections grid. Returns false when this isn't an album at all.
     */
    fun backOutOfAlbum(): Boolean {
        if (albumOrigin == null) return false
        val root = albumRoot
        val rootPath = root?.absolutePath?.trimEnd('/')
        if (root != null && rootPath != null && currentDir.absolutePath.trimEnd('/') != rootPath) {
            val parent = currentDir.parentFile
            val parentPath = parent?.absolutePath?.trimEnd('/')
            // Never climb above the album's folder: that's the grid's job.
            val target = if (parent != null &&
                (parentPath == rootPath || parentPath?.startsWith("$rootPath/") == true)
            ) parent else root
            setDirectory(target)
            return true
        }
        leaveAlbum()
        return true
    }

    /** Abandon anything in flight: a load that lands late must paint nothing. */
    fun cancelPendingWork() {
        generation++
        // Always call hide() rather than visibility = GONE so CircularProgressIndicator cancels its showDelay runnable.
        hideSpinner()
    }

    /** Back out of an album: the grid it came from, exactly as it was. */
    fun leaveAlbum() {
        val back = albumOrigin ?: return
        albumOrigin = null
        albumRoot = null
        categoryFilter = back
        clearDisplayedRowsImmediate()
        refresh(silent = false)
    }

    /** True when the list should be drawn as photo albums instead of files. */
    private fun albumsOn(): Boolean {
        if (categoryFilter != Category.IMAGES) return false
        return (activity as? MainActivity)?.prefs?.albumGrouping ?: false
    }

    private fun buildAlbums(items: List<FileItem>): List<AlbumAdapter.Album> {
        val act = activity as? MainActivity
        val rawAlbums = items.filter {
            FileUtils.matchesCategory(it, Category.IMAGES) &&
                (act == null || !act.prefs.isPathInsideLockedFolder(it.path))
        }
            .groupBy { File(it.path).parent ?: "" }
            .map { (parent, files) ->
                val folder = File(parent)
                val newestFile = files.maxByOrNull { it.lastModified }
                AlbumAdapter.Album(
                    folderPath = parent,
                    name = FileUtils.displayName(folder),
                    count = files.size,
                    bytes = files.sumOf { it.size },
                    lastModified = newestFile?.lastModified ?: 0L,
                    coverPath = newestFile?.path.orEmpty()
                )
            }
        val mode = sortMode()
        val asc = sortAscending()
        val ordered: Comparator<AlbumAdapter.Album> = when (mode) {
            SortMode.NAME -> {
                val base = compareBy<AlbumAdapter.Album, String>(FileUtils.NATURAL_NAME_ORDER) { it.name }
                if (asc) base else base.reversed()
            }
            SortMode.DATE -> {
                val base = compareBy<AlbumAdapter.Album> { it.lastModified }
                (if (asc) base else base.reversed()).thenBy(FileUtils.NATURAL_NAME_ORDER) { it.name }
            }
            SortMode.SIZE -> {
                val base = compareBy<AlbumAdapter.Album> { it.bytes }
                (if (asc) base else base.reversed()).thenBy(FileUtils.NATURAL_NAME_ORDER) { it.name }
            }
        }
        return rawAlbums.sortedWith(ordered)
    }

    /** Opening an album is just browsing its folder. */
    private fun openAlbum(album: AlbumAdapter.Album) {
        val act = activity as? MainActivity ?: return
        val dir = File(album.folderPath)
        // Refuse before touching any state: clearing the category first left the
        // page half-switched (no category, an album origin set) on a refusal.
        if (act.blocksBrowserPath(dir.absolutePath)) {
            act.showSnackbar(getString(R.string.msg_not_a_folder_you_can_browse))
            return
        }
        // Back from an album belongs to the album grid, not to DCIM's parent.
        albumOrigin = categoryFilter ?: Category.IMAGES
        categoryFilter = null
        albumRoot = dir
        currentDir = dir
        if (!isCategoryInstance) {
            act.browseDir = dir
        }
        clearDisplayedRowsImmediate()
        // The watcher follows the folder on screen.
        if (isResumed && !isHidden) startWatching()
        refresh(silent = false)
    }

    private fun applyLayoutManager() {
        if (!::recyclerFiles.isInitialized) return
        val existing = recyclerFiles.layoutManager
        if (viewMode == ViewMode.GRID) {
            val columns = (activity as? MainActivity)?.prefs?.gridColumns ?: 3
            val glm = if (existing is GridLayoutManager) {
                if (existing.spanCount != columns) existing.spanCount = columns
                existing
            } else {
                GridLayoutManager(requireContext(), columns).also { recyclerFiles.layoutManager = it }
            }
            glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return if (recyclerFiles.adapter === adapter && adapter.isSectionHeader(position)) {
                        glm.spanCount
                    } else {
                        1
                    }
                }
            }
        } else {
            if (existing !is LinearLayoutManager || existing is GridLayoutManager) {
                recyclerFiles.layoutManager = LinearLayoutManager(requireContext())
            }
        }
    }

    /** The toolbar carries the folder name; the breadcrumb strip below it carries the full path. */
    private fun updateScreenTitle() {
        renderPath()
        if (isHidden) return
        val act = activity as? MainActivity ?: return
        if (!act.isActiveBrowser(this)) return
        val activeZip = archiveFile
        val place = when {
            activeZip != null -> {
                if (archivePrefix.isNotEmpty()) {
                    archivePrefix.trimEnd('/').substringAfterLast('/').ifEmpty { activeZip.name }
                } else {
                    activeZip.name
                }
            }
            categoryFilter != null -> Repo.categoryTitle(categoryFilter!!)
            albumOrigin != null && FileUtils.isInternalRoot(currentDir.absolutePath) ->
                getString(R.string.storage_internal)
            FileUtils.isInternalRoot(currentDir.absolutePath) -> getString(R.string.nav_browse)
            else -> FileUtils.displayName(currentDir)
        }
        act.setScreenTitle(place)
        act.syncBrowseChrome()
    }

    /**
     * Breadcrumb: Internal storage › A › B (and inside an archive: › Archive.zip › sub).
     * Every crumb is a tappable pill; the active place is filled with the primary
     * container, the rest are tonal text pills.
     */
    private fun renderPath() {
        val act = activity as? MainActivity
        val lockedSet = act?.prefs?.lockedFolders()?.toSet().orEmpty()
        lastRenderedPathKey = BrowseBreadcrumbs.render(
            rootView = view,
            lastRenderedPathKey = lastRenderedPathKey,
            hideBar = categoryFilter != null || albumOrigin != null,
            currentDir = currentDir,
            archiveFile = archiveFile,
            archivePrefix = archivePrefix,
            lockedSet = lockedSet,
            onDirectoryTap = ::setDirectory,
            onArchivePrefixTap = { targetPrefix ->
                archivePrefix = targetPrefix
                clearDisplayedRowsImmediate()
                updateScreenTitle()
                refresh(silent = false)
            },
            onVolumeSwitchTap = if (act != null) {
                { MainDialogs.showStoragePickerOrInfo(act) }
            } else {
                null
            }
        )
    }

    // -------------------------------------------------------------- interaction

    private fun onItemClicked(item: FileItem) {
        val act = activity as? MainActivity
        if (selectedPaths.isNotEmpty()) {
            if (act?.isPickerMode == true && item.isDirectory) {
                clearSelection()
                setDirectory(File(item.path))
                return
            }
            toggleSelect(item)
            return
        }
        val activeZip = archiveFile
        if (activeZip != null && item.path.startsWith(ARCHIVE_URI_PREFIX)) {
            val relPath = item.path.substringAfter("!/")
            if (item.isDirectory) {
                archivePrefix = if (relPath.endsWith("/")) relPath else "$relPath/"
                clearDisplayedRowsImmediate()
                updateScreenTitle()
                refresh(silent = false)
            } else {
                val hostAct = act ?: return
                ArchiveBrowserSheet.previewArchiveEntry(hostAct, activeZip, relPath, item.name)
            }
            return
        }
        if (item.isDirectory) {
            setDirectory(File(item.path))
        } else {
            val siblings = if (FileUtils.categoryOf(item) == Category.IMAGES) {
                adapter.items.filter { !it.isDirectory && FileUtils.categoryOf(it) == Category.IMAGES }
            } else null
            act?.onFileClicked(item, siblings)
        }
    }

    private fun syncAdapterSelection() {
        adapter.setSelected(selectedPaths.toSet())
    }

    private fun isLockedFolderItem(act: MainActivity?, item: FileItem): Boolean {
        if (act == null || !item.isDirectory || item.path.startsWith(ARCHIVE_URI_PREFIX)) return false
        return act.prefs.isFolderLocked(item.path)
    }

    private fun selectionHasLockedFolder(act: MainActivity?): Boolean {
        if (act == null || selectedPaths.isEmpty()) return false
        val lockedSet = act.prefs.lockedFoldersSet()
        if (lockedSet.isEmpty()) return false
        return selectedPaths.any { lockedSet.contains(it.trimEnd('/')) }
    }

    fun onItemLongClicked(item: FileItem) {
        val act = activity as? MainActivity
        if (act?.isPickerMode == true) {
            if (item.isDirectory) {
                onItemClicked(item)
                return
            }
            if (!act.pickerMatchesMime(item)) {
                act.notifyPickerMimeMismatch()
                return
            }
            if (!act.pickerAllowMultiple) {
                selectedPaths.clear()
                selectedPaths.add(item.path)
                selectionAnchor = item
                lastRangeAnchorPath = item.path
                syncAdapterSelection()
                act.updateSelection(selectedItems())
                return
            }
        }
        val visible = adapter.items
        val anchorPath = lastRangeAnchorPath ?: selectionAnchor?.path
        if (selectedPaths.isNotEmpty() && anchorPath != null && anchorPath != item.path) {
            val selLocked = selectionHasLockedFolder(act)
            val fromIdx = visible.indexOfFirst { it.path == anchorPath }
            val toIdx = visible.indexOfFirst { it.path == item.path }
            if (fromIdx >= 0 && toIdx >= 0) {
                val lo = minOf(fromIdx, toIdx)
                val hi = maxOf(fromIdx, toIdx)
                for (i in lo..hi) {
                    val candidate = visible[i]
                    val candLocked = isLockedFolderItem(act, candidate)
                    if (selLocked != candLocked) continue
                    if (act?.isPickerMode == true && (candidate.isDirectory || !act.pickerMatchesMime(candidate))) {
                        continue
                    }
                    selectedPaths.add(candidate.path)
                }
                lastRangeAnchorPath = item.path
                syncAdapterSelection()
                act?.updateSelection(selectedItems())
                return
            }
        }
        if (selectedPaths.isEmpty()) selectionAnchor = item
        toggleSelect(item)
    }

    private fun toggleSelect(item: FileItem) {
        val act = activity as? MainActivity
        if (act?.isPickerMode == true) {
            if (item.isDirectory) return
            if (!act.pickerMatchesMime(item)) {
                act.notifyPickerMimeMismatch()
                return
            }
            if (!act.pickerAllowMultiple && !selectedPaths.contains(item.path)) {
                selectedPaths.clear()
            }
        }
        if (selectedPaths.isNotEmpty() && !selectedPaths.contains(item.path)) {
            val selLocked = selectionHasLockedFolder(act)
            val itemLocked = isLockedFolderItem(act, item)
            if (selLocked && !itemLocked) {
                return
            }
            if (!selLocked && itemLocked) {
                act?.notifyLockedFolderRestricted(FileUtils.displayName(item.path, item.name))
                return
            }
        }
        if (selectedPaths.isEmpty()) selectionAnchor = item
        if (selectedPaths.contains(item.path)) {
            selectedPaths.remove(item.path)
        } else {
            selectedPaths.add(item.path)
            lastRangeAnchorPath = item.path
        }
        syncAdapterSelection()
        act?.updateSelection(selectedItems())
    }

    override fun clearSelection() {
        if (selectedPaths.isEmpty() && selectionAnchor == null) return
        selectedPaths.clear()
        selectionAnchor = null
        lastRangeAnchorPath = null
        syncAdapterSelection()
        // Whoever cleared the selection (back, an action, another screen) does not
        // have to remember to put the nav bar back.
        (activity as? MainActivity)?.updateSelection(emptyList())
    }

    override fun selectedItems(): List<FileItem> =
        if (selectedPaths.isEmpty()) emptyList()
        else allItems.filter { selectedPaths.contains(it.path) }

    override fun selectSimilar(): Int {
        if (albumsOn()) return 0
        val act = activity as? MainActivity
        if (act?.isPickerMode == true && !act.pickerAllowMultiple) {
            act.showSnackbar(getString(R.string.picker_single_only))
            return selectedPaths.size
        }
        val anchor = selectionAnchor ?: selectedItems().firstOrNull() ?: return 0
        val source = adapter.items.ifEmpty { allItems }
        val lockedSet = act?.prefs?.lockedFoldersSet().orEmpty()
        val anchorIsLocked = anchor.isDirectory &&
            !anchor.path.startsWith(ARCHIVE_URI_PREFIX) &&
            lockedSet.contains(anchor.path.trimEnd('/'))
        val siblings = if (anchorIsLocked || selectionHasLockedFolder(act)) {
            source.filter {
                it.isDirectory &&
                    !it.path.startsWith(ARCHIVE_URI_PREFIX) &&
                    lockedSet.contains(it.path.trimEnd('/'))
            }
        } else {
            source.filter {
                ListHost.isExactSimilar(it, anchor) &&
                    !(it.isDirectory && lockedSet.contains(it.path.trimEnd('/'))) &&
                    (act?.isPickerMode != true || (!it.isDirectory && act.pickerMatchesMime(it)))
            }
        }
        if (siblings.isEmpty()) return 0
        selectedPaths = siblings.map { it.path }.toMutableSet()
        lastRangeAnchorPath = siblings.last().path
        syncAdapterSelection()
        val items = selectedItems()
        // The top chip is the feedback; no snackbar at the bottom any more.
        act?.updateSelection(items, MainActivity.SelectionOrigin.SIMILAR)
        return items.size
    }

    override fun scrollToTop() {
        if (viewReady) recyclerFiles.scrollToPosition(0)
    }

    override fun selectAll() {
        if (albumsOn()) return
        val act = activity as? MainActivity
        if (act?.isPickerMode == true && !act.pickerAllowMultiple) {
            act.showSnackbar(getString(R.string.picker_single_only))
            return
        }
        val visible = adapter.items.ifEmpty { allItems }
        if (visible.isEmpty()) return
        val lockedSet = act?.prefs?.lockedFolders()?.toSet().orEmpty()
        val baseSelectable = if (lockedSet.isEmpty()) {
            visible
        } else {
            visible.filterNot { it.isDirectory && lockedSet.contains(it.path.trimEnd('/')) }
        }
        val selectable = if (act?.isPickerMode == true) {
            baseSelectable.filter { !it.isDirectory && act.pickerMatchesMime(it) }
        } else {
            baseSelectable
        }
        if (selectable.isEmpty()) {
            clearSelection()
            act?.showSnackbar(getString(R.string.msg_select_all_skipped_locked))
            return
        }
        selectedPaths = selectable.map { it.path }.toMutableSet()
        selectionAnchor = selectable.firstOrNull()
        lastRangeAnchorPath = selectable.lastOrNull()?.path
        syncAdapterSelection()
        act?.updateSelection(
            selectedItems(),
            MainActivity.SelectionOrigin.ALL
        )
    }

    /** Compact Sort sheet (with `View options` button) — driven from the single top-bar button. */
    fun openSortMenu(@Suppress("UNUSED_PARAMETER") anchor: View) {
        val act = activity as? MainActivity ?: return
        ViewOptionsSheet.showSortMenu(act, this)
    }

    fun currentDirectory(): File = currentDir

    fun isShowingArchive(): Boolean = archiveFile != null

    fun currentArchiveFile(): File? = archiveFile

    private fun restorePreArchiveOriginIfAny() {
        val savedCat = preArchiveCategory
        val savedOrigin = preArchiveAlbumOrigin
        val savedRoot = preArchiveAlbumRoot
        val savedDir = preArchiveDir
        preArchiveCategory = null
        preArchiveAlbumOrigin = null
        preArchiveAlbumRoot = null
        preArchiveDir = null
        if (savedCat != null || savedOrigin != null) {
            categoryFilter = savedCat
            albumOrigin = savedOrigin
            albumRoot = savedRoot
            if (savedDir != null) currentDir = savedDir
        }
    }

    fun closeArchiveView() {
        if (archiveFile == null) return
        archiveStack.clear()
        archiveFile = null
        archivePrefix = ""
        archiveSummary = null
        restorePreArchiveOriginIfAny()
        clearDisplayedRowsImmediate()
        if (isResumed && !isHidden) startWatching()
        if (viewReady) {
            updateScreenTitle()
            refresh(silent = false)
        }
    }

    /** Navigates Browse directly inside [file] (called when "View" is pressed on an archive). */
    fun openArchive(file: File, preloadedSummary: Archives.Summary? = null) {
        cancelPendingWork()
        clearSelection()
        val act = activity as? MainActivity
        val prevZip = archiveFile
        if (prevZip != null && prevZip.absolutePath != file.absolutePath) {
            archiveStack.addLast(ArchiveFrame(prevZip, archivePrefix, archiveSummary))
        } else {
            archiveStack.clear()
            if (prevZip == null && (categoryFilter != null || albumOrigin != null)) {
                preArchiveCategory = categoryFilter
                preArchiveAlbumOrigin = albumOrigin
                preArchiveAlbumRoot = albumRoot
                preArchiveDir = currentDir
            }
            val parent = file.parentFile
            if (parent != null && (act == null || !act.blocksBrowserPath(parent.absolutePath))) {
                currentDir = parent
                if (!isCategoryInstance) {
                    act?.browseDir = parent
                }
            }
        }
        categoryFilter = null
        albumOrigin = null
        albumRoot = null
        selectionAnchor = null
        watcher?.stop()
        watcher = null
        archiveFile = file
        archivePrefix = ""
        archiveSummary = preloadedSummary
        clearDisplayedRowsImmediate()
        if (!viewReady) return
        applyLayoutManager()
        updateScreenTitle()
        refresh(silent = false)
    }

    /**
     * Steps up one folder inside an open archive, or exits back to [currentDir]
     * (or the originating Category/Album) when already at the archive's root.
     */
    fun backOutOfArchive(): Boolean {
        if (archiveFile == null) return false
        clearSelection()
        if (archivePrefix.isNotEmpty()) {
            val trimmed = archivePrefix.trimEnd('/')
            val slash = trimmed.lastIndexOf('/')
            archivePrefix = if (slash >= 0) trimmed.substring(0, slash + 1) else ""
            clearDisplayedRowsImmediate()
            updateScreenTitle()
            refresh(silent = false)
            return true
        }
        if (archiveStack.isNotEmpty()) {
            val outer = archiveStack.removeLast()
            archiveFile = outer.file
            archivePrefix = outer.prefix
            archiveSummary = outer.summary
            clearDisplayedRowsImmediate()
            updateScreenTitle()
            refresh(silent = false)
            return true
        }
        archiveFile = null
        archivePrefix = ""
        archiveSummary = null
        restorePreArchiveOriginIfAny()
        clearDisplayedRowsImmediate()
        if (isResumed && !isHidden) startWatching()
        updateScreenTitle()
        refresh(silent = false)
        return true
    }

    /** Stages the currently viewed archive (or current archive subfolder) for extraction. */
    fun promptExtractCurrentArchive() {
        val act = activity as? MainActivity ?: return
        val zip = archiveFile ?: return
        if (archivePrefix.isNotEmpty()) {
            val parentStrip = archivePrefix.trimEnd('/').substringBeforeLast('/', "")
                .let { if (it.isEmpty()) "" else "$it/" }
            ArchiveBrowserSheet.stageForExtraction(
                activity = act,
                archiveFile = zip,
                preloadedSummary = archiveSummary,
                selectedPrefixes = setOf(archivePrefix),
                stripPrefix = parentStrip
            )
        } else {
            ArchiveBrowserSheet.stageForExtraction(
                activity = act,
                archiveFile = zip,
                preloadedSummary = archiveSummary
            )
        }
    }

    /** Extracts only the selected entries inside the currently viewed archive. */
    fun extractSelectedArchiveItems() {
        val act = activity as? MainActivity ?: return
        val zip = archiveFile ?: return
        val sel = selectedItems()
            .filter { it.path.startsWith(ARCHIVE_URI_PREFIX) }
            .map { it.path.substringAfter("!/") }
            .filter { it.isNotEmpty() }
            .toSet()
        if (sel.isEmpty()) return
        ArchiveBrowserSheet.stageForExtraction(
            activity = act,
            archiveFile = zip,
            preloadedSummary = archiveSummary,
            selectedPrefixes = sel,
            stripPrefix = archivePrefix
        )
    }

    /**
     * Hard-resets folder Browse to the internal storage root, cancelling any
     * in-flight work, active selection, archive view, or subfolder depth.
     */
    fun resetToStorageRoot() {
        cancelPendingWork()
        clearSelection()
        showFolder(resetToRoot = true)
    }

    fun showFolder(resetToRoot: Boolean = false) {
        val act = activity as? MainActivity
        val wasVirtual = archiveFile != null || categoryFilter != null || albumOrigin != null
        archiveStack.clear()
        archiveFile = null
        archivePrefix = ""
        archiveSummary = null
        preArchiveCategory = null
        preArchiveAlbumOrigin = null
        preArchiveAlbumRoot = null
        preArchiveDir = null
        categoryFilter = null
        selectionAnchor = null
        albumOrigin = null
        albumRoot = null
        val prevPath = currentDir.absolutePath
        if (resetToRoot) {
            currentDir = FileUtils.internalRoot()
            if (!isCategoryInstance) act?.browseDir = currentDir
        } else {
            act?.browseDir?.let { currentDir = it }
        }
        val dirChanged = currentDir.absolutePath != prevPath
        if (isResumed && !isHidden) startWatching()
        if (!viewReady) {
            if (wasVirtual || dirChanged) {
                allItems = emptyList()
                adapter.clearImmediate()
                albumAdapter.clearImmediate()
            }
            return
        }

        // Fast path 1: already holding the exact folder rows -> 0ms switch, zero main-thread churn!
        if (!wasVirtual && !dirChanged && allItems.isNotEmpty()) {
            applyLayoutManager()
            renderPath()
            if (resetToRoot) {
                recyclerFiles.itemAnimator?.endAnimations()
                recyclerFiles.scrollToPosition(0)
                updateScreenTitle()
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (resetToRoot || now - lastRefreshUptime > 4_000L) {
                lastRefreshUptime = now
                val targetPath = currentDir.absolutePath
                view?.postDelayed({
                    if (viewReady && !isHidden && currentDir.absolutePath == targetPath &&
                        archiveFile == null && categoryFilter == null
                    ) {
                        refresh(silent = true)
                    }
                }, 240L)
            }
            return
        }

        // Fast path 2: warm snapshot in DirSnapshotCache or Storage Root -> paint in 0ms without blank flash!
        val showHiddenNow = act?.prefs?.showHidden ?: false
        val rootPath = FileUtils.internalRoot().absolutePath
        val curMode = sortMode()
        val curAsc = sortAscending()
        val snap = DirSnapshotCache.get(currentDir.absolutePath, showHiddenNow, curMode, curAsc)
            ?: if (currentDir.absolutePath == rootPath) DirSnapshotCache.getWarmRoot(showHiddenNow, curMode, curAsc) else null
        if (snap != null) {
            recyclerFiles.itemAnimator?.endAnimations()
            applyLayoutManager()
            if (recyclerFiles.adapter !== adapter) {
                recyclerFiles.adapter = adapter
            }
            allItems = snap.items
            hiddenInCurrentDir = snap.hiddenCount
            adapter.folderSizes = snap.sizes
            adapter.folderCounts = snap.counts
            updateScreenTitle()
            applyFilter()
            recyclerFiles.scrollToPosition(0)
            lastRefreshUptime = android.os.SystemClock.uptimeMillis()
            val targetPath = currentDir.absolutePath
            view?.postDelayed({
                if (viewReady && !isHidden && currentDir.absolutePath == targetPath && archiveFile == null) {
                    refresh(silent = true)
                }
            }, 240L)
            return
        }

        if (wasVirtual || dirChanged) {
            clearDisplayedRowsImmediate()
        } else {
            applyLayoutManager()
        }
        updateScreenTitle()
        refresh(silent = !resetToRoot)
    }

    fun activeCategoryOrAlbumOrigin(): Category? = categoryFilter ?: albumOrigin

    fun isShowingCategory(): Boolean = categoryFilter != null

    fun isShowingCategoryOrAlbum(): Boolean = categoryFilter != null || albumOrigin != null

    /** Folders update themselves as files land — no pull-to-refresh needed. */
    private fun startWatching() {
        // Always drop the old watcher first. Returning early at the storage root
        // used to leave the previous folder's watcher running.
        watcher?.stop()
        watcher = null
        if (categoryFilter != null || archiveFile != null) return
        val dir = currentDir
        if (dir.absolutePath == FileUtils.internalRoot().absolutePath) return
        val ctx = requireContext().applicationContext
        watcher = com.supafile.app.engine.DirWatcher(dir) {
            if (!viewReady || categoryFilter != null || currentDir.absolutePath != dir.absolutePath) return@DirWatcher
            // Indexing reads the disk; DirWatcher calls back on the main thread.
            com.supafile.app.util.AppExecutors.index {
                Repo.indexDirectory(ctx, dir)
                activity?.runOnUiThread {
                    if (viewReady && currentDir.absolutePath == dir.absolutePath) refresh()
                }
            }
        }.also { it.start() }
    }
}

