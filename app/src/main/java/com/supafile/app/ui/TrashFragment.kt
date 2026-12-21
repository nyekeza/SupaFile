package com.supafile.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.SortState
import com.supafile.app.model.ViewMode
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Trash drawer page backed by Android-native in-place `.trashed-<expirySec>-<name>` entries
 * (`30`-day automatic retention, shared with MediaStore & system gallery apps).
 */
class TrashFragment : Fragment(), ListHost {

    private lateinit var recyclerTrash: RecyclerView
    private lateinit var layoutEmpty: View
    private lateinit var textSummary: TextView
    private lateinit var textRetention: TextView
    private lateinit var header: View

    private val adapter = FileAdapter(
        onClick = { item -> onTrashItemClicked(item) },
        onLongClick = { item -> onLongPress(item) },
        showShare = false
    )

    private var entries: List<FileOps.Trashed> = emptyList()
    private var currentRoot: FileOps.Trashed? = null
    private var currentDirectory: File? = null
    private var folderGeneration = 0
    private var nestedFolderSizes: Map<String, Long> = emptyMap()
    private var allItems: List<FileItem> = emptyList()
    private var byPath: Map<String, FileOps.Trashed> = emptyMap()
    private var selectedPaths: MutableSet<String> = mutableSetOf()
    private var lastRangeAnchorPath: String? = null
    private var generation: Int = 0
    private var firstResume: Boolean = true
    private var loading: Boolean = false

    fun cancelPendingWork() {
        generation++
    }

    private val viewReady: Boolean
        get() = isAdded && view != null && ::recyclerTrash.isInitialized

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_trash, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        recyclerTrash = view.findViewById(R.id.recycler_trash)
        layoutEmpty = view.findViewById(R.id.layout_empty)
        textSummary = view.findViewById(R.id.text_trash_summary)
        textRetention = view.findViewById(R.id.text_trash_retention)
        header = view.findViewById(R.id.trash_header)

        recyclerTrash.setHasFixedSize(true)
        recyclerTrash.setItemViewCacheSize(24)
        (recyclerTrash.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        recyclerTrash.layoutManager = LinearLayoutManager(requireContext())
        recyclerTrash.adapter = adapter

        val baseClearance = (80 * resources.displayMetrics.density).toInt()
        val baseTop = recyclerTrash.paddingTop
        val baseSide = recyclerTrash.paddingStart
        ViewCompat.setOnApplyWindowInsetsListener(recyclerTrash) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val bottom = baseClearance + sys
            if (v.paddingBottom != bottom) {
                v.setPadding(baseSide, baseTop, baseSide, bottom)
            }
            insets
        }
        recyclerTrash.requestApplyInsets()
        BottomChromeAutoHide.attach(this, recyclerTrash)

        FileOps.peekCachedTrash()?.let { bindLoadedEntries(it) }
        refresh()
    }

    fun hasEntries(): Boolean = entries.isNotEmpty()
    fun isInsideFolder(): Boolean = currentDirectory != null

    /** View Options entry point; Trash has no sort control, so this sheet holds no sort rows. */
    fun openSortMenu(@Suppress("UNUSED_PARAMETER") anchor: View) {
        val act = activity as? MainActivity ?: return
        ViewOptionsSheet.showSortMenuForTrash(act, this)
    }

    /** Re-reads the shared view settings and repaints. */
    fun applySortFromSheet() = applyFilter()

    fun currentViewMode(): ViewMode =
        runCatching { ViewMode.valueOf((activity as? MainActivity)?.prefs?.viewMode ?: "LIST") }
            .getOrDefault(ViewMode.LIST)

    fun stepBack(): Boolean {
        val dir = currentDirectory ?: return false
        val root = currentRoot ?: return false
        currentDirectory = if (dir.absolutePath == root.item.path) null else dir.parentFile
        if (currentDirectory == null) currentRoot = null
        loadCurrentItems()
        return true
    }

    private fun loadCurrentItems() {
        val token = ++folderGeneration
        val dir = currentDirectory
        val root = currentRoot
        if (dir == null || root == null) {
            allItems = entries.map { it.item }
            nestedFolderSizes = emptyMap()
            byPath = entries.associateBy { it.item.path }
            selectedPaths.retainAll(byPath.keys)
            (activity as? MainActivity)?.setScreenTitle(getString(R.string.nav_trash))
            applyFilter()
            return
        }
        allItems = emptyList()
        nestedFolderSizes = emptyMap()
        byPath = emptyMap()
        selectedPaths.clear()
        adapter.submit(emptyList())
        (activity as? MainActivity)?.setScreenTitle(if (dir.absolutePath == root.item.path) root.item.name else dir.name)
        (activity as? MainActivity)?.chrome?.syncChrome()
        val host = activity ?: return
        AppExecutors.nav {
            val rootPath = runCatching { File(root.item.path).canonicalPath.trimEnd('/') + "/" }.getOrNull()
            val children = dir.listFiles().orEmpty().filter {
                val path = runCatching { it.canonicalPath }.getOrNull()
                rootPath != null && path != null && path.startsWith(rootPath)
            }.map { FileItem.fromFile(it) }
            host.runOnUiThread {
                if (!viewReady || token != folderGeneration || currentDirectory != dir) return@runOnUiThread
                allItems = children
                byPath = children.associate { item -> item.path to FileOps.Trashed(item, "", root.deletedAt, item.size) }
                selectedPaths.retainAll(byPath.keys)
                applyFilter()
            }
            AppExecutors.io {
            // Folder byte totals do not follow symlinks.
            val sizes = children.filter { it.isDirectory }.associate { item ->
                item.path to runCatching {
                    var total = 0L
                    java.nio.file.Files.walkFileTree(File(item.path).toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                        override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                            if (attrs.isRegularFile) total += attrs.size()
                            return java.nio.file.FileVisitResult.CONTINUE
                        }
                        override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException): java.nio.file.FileVisitResult =
                            java.nio.file.FileVisitResult.CONTINUE
                    })
                    total
                }.getOrDefault(0L)
            }
            host.runOnUiThread {
                if (!viewReady || token != folderGeneration || currentDirectory != dir) return@runOnUiThread
                nestedFolderSizes = sizes
                applyFilter()
            }
            }
        }
    }

    fun onTopRestoreAllClicked() {
        if (entries.isEmpty()) return
        (activity as? MainActivity)?.restoreAllFromTrash(entries)
    }

    fun onTopEmptyClicked() {
        if (entries.isEmpty()) return
        (activity as? MainActivity)?.confirmEmptyTrash(entries.size, entries.sumOf { it.bytes })
    }

    override fun onResume() {
        super.onResume()
        if (firstResume) {
            firstResume = false
            return
        }
        applyFilter()
        refresh()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // The tabs use hide()/show(), so this is where a view change made elsewhere arrives.
        if (!hidden && viewReady) syncViewPrefs()
    }

    fun bytesOf(path: String): Long = byPath[path]?.bytes ?: 0L

    private fun bindLoadedEntries(loaded: List<FileOps.Trashed>) {
        entries = loaded
        currentRoot?.let { old ->
            currentRoot = loaded.firstOrNull { it.item.path == old.item.path }
            if (currentRoot == null || currentDirectory?.isDirectory != true) {
                currentRoot = null
                currentDirectory = null
            }
        }
        loadCurrentItems()
        if (selectedPaths.isEmpty()) lastRangeAnchorPath = null
    }

    override fun refresh() {
        if (!viewReady || loading) return
        val act = activity as? MainActivity ?: return
        val ctx = requireContext().applicationContext
        val snapshot = ++generation
        loading = true
        AppExecutors.nav {
            val fastLoaded = FileOps.trashEntriesFast(ctx)
            act.runOnUiThread {
                loading = false
                if (!isAdded || snapshot != generation) return@runOnUiThread
                bindLoadedEntries(fastLoaded)
            }
            AppExecutors.io {
                val reconciled = FileOps.reconcileFilesystemTrashIfNeeded(ctx)
                if (reconciled != null) {
                    act.runOnUiThread {
                        if (!isAdded || snapshot != generation) return@runOnUiThread
                        bindLoadedEntries(reconciled)
                    }
                }
            }
        }
    }

    /** Applies the shared view settings to the list without rebuilding it. */
    private fun syncViewPrefs() {
        val prefs = (activity as? MainActivity)?.prefs ?: return
        val mode = runCatching { ViewMode.valueOf(prefs.viewMode) }.getOrDefault(ViewMode.LIST)
        val columns = prefs.gridColumns
        val layoutChanged = adapter.viewMode != mode ||
            (mode == ViewMode.GRID && adapter.gridColumns != columns)
        adapter.viewMode = mode
        adapter.gridColumns = columns
        if (layoutChanged || recyclerTrash.layoutManager == null) applyLayoutManager(mode, columns)
        adapter.showExtensions = prefs.showExtensions
        adapter.textScale = prefs.textScale
        adapter.itemScalePercent = prefs.itemScalePercent
        adapter.showSizes = prefs.showSizes
    }

    private fun applyFilter() {
        if (!viewReady) return
        val prefs = (activity as? MainActivity)?.prefs
        val days = AppPrefs.TRASH_RETENTION_DAYS
        val keepLabel = getString(R.string.trash_keep_30d)

        syncViewPrefs()
        adapter.folderSizes = if (currentDirectory != null) nestedFolderSizes else entries
            .filter { it.item.isDirectory }
            .associate { it.item.path to it.bytes }
        adapter.originHints = entries.mapNotNull { entry ->
            entry.originLabel().takeIf { it.isNotEmpty() }?.let { entry.item.path to it }
        }.toMap()
        adapter.trailHints = entries.mapNotNull { entry ->
            ageLabel(entry.deletedAt, days)?.let { entry.item.path to it }
        }.toMap()
        // Trash has no sort control: deleted things are always shown newest first.
        val sortState = SortState.NEWEST_FIRST
        // Date bands belong to the Categories view, where unrelated files share one flat list.
        // Trash is a flat list of deleted entries and its rows already say "deleted N ago".
        adapter.groupByDateSections = false
        adapter.selectionMode = selectedPaths.isNotEmpty()
        adapter.selectedPaths = selectedPaths.toSet()
        adapter.submit(DirSnapshotCache.sortItems(allItems, adapter.folderSizes, sortState))

        val empty = if (currentDirectory == null) entries.isEmpty() else allItems.isEmpty()
        val selecting = selectedPaths.isNotEmpty()
        layoutEmpty.visibility = if (empty && currentDirectory == null) View.VISIBLE else View.GONE
        header.visibility = if (empty || selecting || currentDirectory != null) View.GONE else View.VISIBLE
        textRetention.text = getString(R.string.trash_empty_retention, keepLabel)
        if (!empty) {
            val count = entries.size
            val items = resources.getQuantityString(R.plurals.trash_items_count, count, count)
            val size = FileUtils.formatSize(entries.sumOf { it.bytes })
            textSummary.text = getString(R.string.trash_summary_retention, items, size, keepLabel)
        }
        (activity as? MainActivity)?.chrome?.syncChrome()
    }

    private fun applyLayoutManager(viewMode: ViewMode, columns: Int) {
        val existing = recyclerTrash.layoutManager
        if (viewMode == ViewMode.GRID) {
            val grid = if (existing is GridLayoutManager) {
                if (existing.spanCount != columns) existing.spanCount = columns
                existing
            } else {
                GridLayoutManager(requireContext(), columns).also { recyclerTrash.layoutManager = it }
            }
            grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.isSectionHeader(position)) grid.spanCount else 1
            }
        } else if (existing !is LinearLayoutManager || existing is GridLayoutManager) {
            recyclerTrash.layoutManager = LinearLayoutManager(requireContext())
        }
    }

    private fun ageLabel(deletedAt: Long, retentionDays: Int): String? {
        if (deletedAt <= 0L) return null
        val elapsedDays = ((System.currentTimeMillis() - deletedAt) / DAY_MS).toInt().coerceAtLeast(0)
        val left = retentionDays - elapsedDays
        return if (left <= 0) getString(R.string.trash_expiring_now)
        else resources.getQuantityString(R.plurals.trash_days_left, left, left)
    }

    private fun canSafePreviewInTrash(item: FileItem): Boolean =
        !item.isDirectory && File(item.path).isFile && QuickView.opensStandaloneActivity(item)

    private fun onTrashItemClicked(item: FileItem) {
        if (selectedPaths.isNotEmpty()) {
            toggleSelect(item)
            return
        }
        val act = activity as? MainActivity ?: return
        if (item.isDirectory) {
            if (currentDirectory == null) currentRoot = entries.firstOrNull { it.item.path == item.path }
            if (currentRoot == null) return
            currentDirectory = File(item.path)
            loadCurrentItems()
        } else if (!canSafePreviewInTrash(item) || !QuickView.openBuiltIn(act, item, siblings = listOf(item))) {
            TrashDetailsActivity.open(act, item)
        }
    }

    fun restoreCurrentFolder() {
        currentDirectory?.let { (activity as? MainActivity)?.restoreItemsFromTrash(listOf(FileItem.fromFile(it))) }
    }

    fun deleteCurrentFolder() {
        currentDirectory?.let { (activity as? MainActivity)?.deleteItems(listOf(FileItem.fromFile(it)), permanent = true) }
    }

    fun showCurrentFolderProperties() {
        val dir = currentDirectory ?: return
        val host = activity ?: return
        MainDialogs.showPropertiesDialog(host, listOf(FileItem.fromFile(dir)))
    }

    fun toggleSelect(item: FileItem) {
        if (!selectedPaths.remove(item.path)) {
            selectedPaths.add(item.path)
            lastRangeAnchorPath = item.path
        }
        header.visibility = if (currentDirectory != null || entries.isEmpty() || selectedPaths.isNotEmpty()) View.GONE else View.VISIBLE
        adapter.setSelected(selectedPaths.toSet())
        (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
    }

    private fun onLongPress(item: FileItem) {
        val visible = adapter.items
        val anchorPath = lastRangeAnchorPath
        if (selectedPaths.isNotEmpty() && anchorPath != null && anchorPath != item.path) {
            val fromIdx = visible.indexOfFirst { it.path == anchorPath }
            val toIdx = visible.indexOfFirst { it.path == item.path }
            if (fromIdx >= 0 && toIdx >= 0) {
                for (i in minOf(fromIdx, toIdx)..maxOf(fromIdx, toIdx)) {
                    selectedPaths.add(visible[i].path)
                }
                lastRangeAnchorPath = item.path
                header.visibility = if (currentDirectory != null || entries.isEmpty() || selectedPaths.isNotEmpty()) View.GONE else View.VISIBLE
                adapter.setSelected(selectedPaths.toSet())
                (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
                return
            }
        }
        toggleSelect(item)
    }

    override fun clearSelection() {
        if (selectedPaths.isEmpty()) return
        selectedPaths.clear()
        lastRangeAnchorPath = null
        header.visibility = if (currentDirectory != null || entries.isEmpty()) View.GONE else View.VISIBLE
        adapter.setSelected(emptySet())
        (activity as? MainActivity)?.updateSelection(emptyList())
    }

    override fun selectedItems(): List<FileItem> =
        selectedPaths.mapNotNull { path -> byPath[path]?.item }

    override fun selectSimilar(): Int = 0

    override fun scrollToTop() {
        if (viewReady) recyclerTrash.scrollToPosition(0)
    }

    override fun selectAll() {
        selectedPaths = allItems.map { it.path }.toMutableSet()
        adapter.setSelected(selectedPaths.toSet())
        (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.ALL)
    }

    private companion object {
        const val DAY_MS = 24L * 60L * 60L * 1000L
    }
}

