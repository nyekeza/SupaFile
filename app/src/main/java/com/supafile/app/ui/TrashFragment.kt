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
import com.supafile.app.model.SortMode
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

        FileOps.peekCachedTrash()?.let { bindLoadedEntries(it) }
        refresh()
    }

    fun hasEntries(): Boolean = entries.isNotEmpty()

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

    fun bytesOf(path: String): Long = byPath[path]?.bytes ?: 0L

    private fun bindLoadedEntries(loaded: List<FileOps.Trashed>) {
        entries = loaded
        allItems = loaded.map { it.item }
        byPath = loaded.associateBy { it.item.path }
        selectedPaths.retainAll(byPath.keys)
        if (selectedPaths.isEmpty()) lastRangeAnchorPath = null
        applyFilter()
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

    private fun applyFilter() {
        if (!viewReady) return
        val prefs = (activity as? MainActivity)?.prefs
        val days = AppPrefs.TRASH_RETENTION_DAYS
        val keepLabel = getString(R.string.trash_keep_30d)

        val viewMode = runCatching { ViewMode.valueOf(prefs?.viewMode ?: "LIST") }.getOrDefault(ViewMode.LIST)
        val columns = prefs?.gridColumns ?: 3
        adapter.viewMode = viewMode
        adapter.gridColumns = columns
        applyLayoutManager(viewMode, columns)
        adapter.showExtensions = prefs?.showExtensions ?: true
        adapter.textScale = prefs?.textScale ?: 1
        adapter.itemScalePercent = prefs?.itemScalePercent ?: 100
        adapter.showSizes = prefs?.showSizes ?: true
        adapter.folderSizes = entries
            .filter { it.item.isDirectory }
            .associate { it.item.path to it.bytes }
        adapter.originHints = entries.mapNotNull { entry ->
            entry.originLabel().takeIf { it.isNotEmpty() }?.let { entry.item.path to it }
        }.toMap()
        adapter.trailHints = entries.mapNotNull { entry ->
            ageLabel(entry.deletedAt, days)?.let { entry.item.path to it }
        }.toMap()
        val sortMode = runCatching { SortMode.valueOf(prefs?.sortMode ?: "NAME") }.getOrDefault(SortMode.NAME)
        adapter.groupByDateSections = sortMode == SortMode.DATE
        if (adapter.groupByDateSections) {
            adapter.dateLabels = FileUtils.DateLabels(
                today = getString(R.string.date_section_today),
                yesterday = getString(R.string.date_section_yesterday),
                thisWeek = getString(R.string.date_section_this_week),
                thisMonth = getString(R.string.date_section_this_month),
                older = getString(R.string.date_section_older)
            )
        }
        adapter.selectionMode = selectedPaths.isNotEmpty()
        adapter.selectedPaths = selectedPaths.toSet()
        adapter.submit(DirSnapshotCache.sortItems(allItems, adapter.folderSizes, sortMode, prefs?.sortAsc ?: true))

        val empty = entries.isEmpty()
        val selecting = selectedPaths.isNotEmpty()
        layoutEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        header.visibility = if (empty || selecting) View.GONE else View.VISIBLE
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
        val entry = byPath[item.path]
        val menu = buildList {
            if (canSafePreviewInTrash(item)) {
                add(SheetMenu.Entry(getString(R.string.action_open), R.drawable.ic_open) {
                    QuickView.openBuiltIn(act, item)
                })
            }
            add(SheetMenu.Entry(getString(R.string.action_restore), R.drawable.ic_replay) {
                act.restoreItemsFromTrash(listOf(item))
            })
            add(SheetMenu.Entry(getString(R.string.action_delete_forever), R.drawable.ic_trash) {
                act.deleteItems(listOf(item), permanent = true)
            })
            add(SheetMenu.Entry(getString(R.string.action_properties), R.drawable.ic_info) {
                val dateFmt = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
                val bytes = entry?.bytes ?: item.size
                val orig = entry?.originalPath?.ifEmpty { item.path } ?: item.path
                val body = buildString {
                    appendLine("Name:          ${item.name}")
                    appendLine("Original path: $orig")
                    appendLine("Size:          ${FileUtils.formatSize(bytes)}")
                    if ((entry?.deletedAt ?: 0L) > 0L) {
                        appendLine("Deleted:       ${dateFmt.format(Date(entry!!.deletedAt))}")
                        ageLabel(entry.deletedAt, AppPrefs.TRASH_RETENTION_DAYS)?.let {
                            append("Retention:     $it")
                        }
                    }
                }.trimEnd()
                DialogCard.panel(act, item.name, body)
            })
        }
        SheetMenu.show(act, item.name, menu)
    }

    fun toggleSelect(item: FileItem) {
        if (!selectedPaths.remove(item.path)) {
            selectedPaths.add(item.path)
            lastRangeAnchorPath = item.path
        }
        header.visibility = if (entries.isEmpty() || selectedPaths.isNotEmpty()) View.GONE else View.VISIBLE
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
                header.visibility = if (entries.isEmpty() || selectedPaths.isNotEmpty()) View.GONE else View.VISIBLE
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
        header.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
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

