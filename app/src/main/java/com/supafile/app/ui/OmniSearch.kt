package com.supafile.app.ui

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DocSearch
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.RecentSearches
import com.supafile.app.engine.Repo
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.Notify
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Global search bottom sheet combining filename matches and SQLite FTS4 inside-document
 * text snippets, with multi-selection and quick folder jump.
 */
object OmniSearch {

    private const val DEBOUNCE_MS = 35L
    private const val MAX_RESULTS = 200
    private const val HISTORY_LIMIT = 5

    private var current: BottomSheetDialog? = null
    private var activeClearSelection: (() -> Unit)? = null
    private var activeRenameDispatcher: ((List<Pair<String, String>>) -> Unit)? = null
    private var activeNoticeDispatcher: ((String, String?, Boolean, Int, (() -> Unit)?) -> Boolean)? = null

    fun dismiss() {
        val sheet = current ?: return
        current = null
        activeClearSelection = null
        activeRenameDispatcher = null
        activeNoticeDispatcher = null
        runCatching { sheet.dismiss() }
    }

    /** True while the OmniSearch sheet is visible (BottomSheetDialog). */
    fun isShowing(): Boolean = current?.isShowing == true

    fun clearSelectionIfOpen() {
        activeClearSelection?.invoke()
    }

    fun onPathsRenamed(renames: List<Pair<String, String>>) {
        activeRenameDispatcher?.invoke(renames)
    }

    fun showNoticeIfOpen(
        message: String,
        actionLabel: String?,
        error: Boolean,
        iconRes: Int,
        action: (() -> Unit)?
    ): Boolean {
        val sheet = current ?: return false
        if (!sheet.isShowing) return false
        return activeNoticeDispatcher?.invoke(message, actionLabel, error, iconRes, action) ?: false
    }

    private fun queryWords(query: String): List<String> =
        query.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 || (it.length == 1 && it[0].isDigit()) }
            .take(8)

    fun show(activity: MainActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        dismiss()
        DocSearch.ensureIndexedAsync(activity.applicationContext)

        val sheet = BottomSheetDialog(activity)
        current = sheet
        val view = LayoutInflater.from(activity).inflate(R.layout.sheet_omni, null)
        sheet.setContentView(view)
        SheetChrome.clearNavigationBar(view)

        val edit = view.findViewById<EditText>(R.id.edit_omni)
        val recycler = view.findViewById<RecyclerView>(R.id.recycler_omni)
        val btnClear = view.findViewById<View>(R.id.btn_omni_clear)
        val chipsTypes = view.findViewById<ChipGroup>(R.id.chips_types)
        val headerResults = view.findViewById<View>(R.id.header_omni_results)
        val textTitle = view.findViewById<TextView>(R.id.text_results_title)
        val textSubtitle = view.findViewById<TextView>(R.id.text_results_subtitle)
        val layoutEmpty = view.findViewById<View>(R.id.layout_omni_empty)
        val textEmptyTitle = view.findViewById<TextView>(R.id.text_empty_title)
        val textEmptyBody = view.findViewById<TextView>(R.id.text_empty_body)

        val sectionRecentSearches = view.findViewById<View>(R.id.section_recent_searches)
        val chipsRecentSearches = view.findViewById<ChipGroup>(R.id.chips_recent_searches)
        val btnClearRecentSearches = view.findViewById<View>(R.id.btn_clear_recent_searches)

        // Selection UI views inside sheet_omni.xml
        val headerSelection = view.findViewById<View>(R.id.header_omni_selection)
        val selectionChip = view.findViewById<MaterialCardView>(R.id.omni_selection_chip)
        val textSelectionCount = view.findViewById<TextView>(R.id.omni_text_selection_count)
        val selectionActionsCard = view.findViewById<MaterialCardView>(R.id.selection_actions_card)
        val searchFooter = view.findViewById<View>(R.id.omni_search_footer)
        val selectionFooter = view.findViewById<View>(R.id.omni_selection_footer)
        val selectionBar = view.findViewById<MaterialCardView>(R.id.selection_bar)
        val noticeSlot = view.findViewById<FrameLayout>(R.id.omni_notice_slot)

        val handler = Handler(Looper.getMainLooper())
        var pending: Runnable? = null
        var hideNoticeRunnable: Runnable? = null
        var noticeCard: MaterialCardView? = null
        val generation = AtomicInteger(0)
        val fastWorker = Executors.newSingleThreadExecutor()
        val catchUpWorker = Executors.newSingleThreadExecutor()
        var typeFilter: Category? = null
        var lastLaunchedKey: String? = null

        var selectedPaths = LinkedHashSet<String>()
        var selectionAnchor: FileItem? = null
        var lastRangeAnchorPath: String? = null
        var selectionOrigin = MainActivity.SelectionOrigin.TAP
        var hadSelectionBefore = false

        lateinit var adapter: SearchAdapter

        val dpDensity = activity.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * dpDensity).toInt()

        /**
         * Records a search term only at a deliberate commit point. Typing never reaches
         * this, so prefixes of the same query cannot pile up in the history.
         */
        fun commitQuery(query: String) {
            val q = query.trim()
            if (q.length < 2 || !activity.prefs.saveSearchHistory) return
            RecentSearches.record(activity, q)
        }

        /** Paints the committed search terms above the type chips. */
        fun renderIdle() {

            // Recent searches — capped to the last few so the row never dominates
            val queries = if (activity.prefs.saveSearchHistory) {
                RecentSearches.queries(activity).take(HISTORY_LIMIT)
            } else {
                emptyList()
            }
            chipsRecentSearches.removeAllViews()
            if (queries.isEmpty()) {
                sectionRecentSearches.visibility = View.GONE
            } else {
                sectionRecentSearches.visibility = View.VISIBLE
                for (q in queries) {
                    val chip = Chip(activity).apply {
                        text = q
                        isCheckable = false
                        isClickable = true
                        setChipIconResource(R.drawable.ic_history)
                        chipIconSize = dp(16f).toFloat()
                        iconStartPadding = dp(4f).toFloat()
                        setOnClickListener {
                            edit.setText(q)
                            edit.setSelection(q.length)
                            edit.requestFocus()
                        }
                        setOnLongClickListener {
                            RecentSearches.remove(activity, q)
                            renderIdle()
                            Notify.show(
                                activity,
                                activity.getString(R.string.search_recent_query_removed, q),
                                iconRes = R.drawable.ic_history
                            )
                            true
                        }
                    }
                    chipsRecentSearches.addView(chip)
                }
            }
        }

        fun hideKeyboard() {
            val imm = activity.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(edit.windowToken, 0)
            edit.clearFocus()
        }

        fun dismissSheetNotice() {
            hideNoticeRunnable?.let { handler.removeCallbacks(it) }
            hideNoticeRunnable = null
            noticeCard?.visibility = View.GONE
        }

        activeNoticeDispatcher = { message, actionLabel, error, iconRes, action ->
            if (activity.isFinishing || activity.isDestroyed || !sheet.isShowing) {
                false
            } else {
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || !sheet.isShowing) return@runOnUiThread
                    hideNoticeRunnable?.let { handler.removeCallbacks(it) }
                    var card = noticeCard
                    if (card == null || card.parent !== noticeSlot) {
                        noticeSlot.removeAllViews()
                        card = LayoutInflater.from(activity)
                            .inflate(R.layout.chip_notice, noticeSlot, false) as MaterialCardView
                        val lp = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER_HORIZONTAL
                        )
                        noticeSlot.addView(card, lp)
                        noticeCard = card
                    }
                    Notify.bindCard(
                        card = card,
                        themeRef = noticeSlot,
                        message = message,
                        actionLabel = actionLabel,
                        error = error,
                        iconRes = iconRes,
                        action = action,
                        onDismiss = ::dismissSheetNotice
                    )
                    card.visibility = View.VISIBLE
                    val duration = if (!actionLabel.isNullOrBlank() && action != null) 4500L else 2800L
                    val task = Runnable { dismissSheetNotice() }
                    hideNoticeRunnable = task
                    handler.postDelayed(task, duration)
                }
                true
            }
        }

        fun selectedItems(): List<FileItem> {
            if (selectedPaths.isEmpty()) return emptyList()
            val byPath = adapter.currentSelectableItems().associateBy { it.path }
            return selectedPaths.mapNotNull { byPath[it] }
        }

        val selectionBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                activeClearSelection?.invoke()
            }
        }
        sheet.onBackPressedDispatcher.addCallback(selectionBackCallback)

        lateinit var selectionChrome: SelectionChrome

        fun syncSelectionUi() {
            val items = selectedItems()
            if (items.size != selectedPaths.size) {
                val valid = items.mapTo(LinkedHashSet(items.size)) { it.path }
                selectedPaths = valid
            }
            adapter.updateSelection(selectedPaths)

            val hasSelection = items.isNotEmpty()
            selectionBackCallback.isEnabled = hasSelection
            val currentQuery = edit.text?.toString().orEmpty().trim()

            if (!hasSelection) {
                headerSelection.visibility = View.GONE
                selectionFooter.visibility = View.GONE
                selectionBar.visibility = View.GONE
                selectionActionsCard.visibility = View.GONE
                searchFooter.visibility = View.VISIBLE
                headerResults?.visibility = if (currentQuery.isBlank()) View.GONE else View.VISIBLE
                hadSelectionBefore = false
                return
            }

            hideKeyboard()
            headerResults?.visibility = View.GONE
            headerSelection.visibility = View.VISIBLE
            searchFooter.visibility = View.GONE
            selectionFooter.visibility = View.VISIBLE
            selectionBar.visibility = View.VISIBLE

            if (!hadSelectionBefore) {
                hadSelectionBefore = true
                runCatching { sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED }
            }

            selectionChrome.applyState(items, selectionOrigin)
        }

        fun clearSelection() {
            if (selectedPaths.isEmpty() && selectionAnchor == null && !adapter.selectionMode) return
            selectedPaths.clear()
            selectionAnchor = null
            lastRangeAnchorPath = null
            selectionOrigin = MainActivity.SelectionOrigin.TAP
            syncSelectionUi()
        }
        activeClearSelection = ::clearSelection
        activeRenameDispatcher = { renames ->
            clearSelection()
            adapter.relocatePathsImmediate(renames) { updatedItem -> metaFor(activity, updatedItem) }
        }

        fun toggleSelect(item: FileItem) {
            if (activity.isPickerMode) {
                if (item.isDirectory) return
                if (!activity.pickerMatchesMime(item)) {
                    activity.notifyPickerMimeMismatch()
                    return
                }
                if (!activity.pickerAllowMultiple && !selectedPaths.contains(item.path)) {
                    selectedPaths.clear()
                }
            }
            selectionOrigin = MainActivity.SelectionOrigin.TAP
            if (selectedPaths.isEmpty()) selectionAnchor = item
            if (selectedPaths.contains(item.path)) {
                selectedPaths.remove(item.path)
                if (selectionAnchor?.path == item.path) {
                    selectionAnchor = selectedItems().firstOrNull()
                }
            } else {
                selectedPaths.add(item.path)
                lastRangeAnchorPath = item.path
            }
            if (selectedPaths.isEmpty()) {
                selectionAnchor = null
                lastRangeAnchorPath = null
            }
            syncSelectionUi()
        }

        fun onRowLongClicked(item: FileItem) {
            if (activity.isPickerMode) {
                if (item.isDirectory) {
                    sheet.dismiss()
                    open(activity, item)
                    return
                }
                if (!activity.pickerMatchesMime(item)) {
                    activity.notifyPickerMimeMismatch()
                    return
                }
                if (!activity.pickerAllowMultiple) {
                    selectedPaths.clear()
                    selectedPaths.add(item.path)
                    selectionAnchor = item
                    lastRangeAnchorPath = item.path
                    selectionOrigin = MainActivity.SelectionOrigin.TAP
                    syncSelectionUi()
                    return
                }
            }

            val visible = adapter.currentSelectableItems()
            val anchorPath = lastRangeAnchorPath ?: selectionAnchor?.path
            if (selectedPaths.isNotEmpty() && anchorPath != null && anchorPath != item.path) {
                val fromIdx = visible.indexOfFirst { it.path == anchorPath }
                val toIdx = visible.indexOfFirst { it.path == item.path }
                if (fromIdx >= 0 && toIdx >= 0) {
                    val lo = minOf(fromIdx, toIdx)
                    val hi = maxOf(fromIdx, toIdx)
                    for (i in lo..hi) {
                        val candidate = visible[i]
                        if (activity.isPickerMode && (candidate.isDirectory || !activity.pickerMatchesMime(candidate))) {
                            continue
                        }
                        selectedPaths.add(candidate.path)
                    }
                    lastRangeAnchorPath = item.path
                    selectionOrigin = MainActivity.SelectionOrigin.TAP
                    syncSelectionUi()
                    return
                }
            }

            if (selectedPaths.isEmpty()) selectionAnchor = item
            toggleSelect(item)
        }

        adapter = SearchAdapter(
            onClick = { item ->
                if (adapter.selectionMode) {
                    toggleSelect(item)
                } else if (activity.isPickerMode && !item.isDirectory && !activity.pickerMatchesMime(item)) {
                    activity.notifyPickerMimeMismatch()
                } else {
                    // Opening a result proves the query worked — the best commit signal.
                    commitQuery(edit.text?.toString().orEmpty())
                    sheet.dismiss()
                    open(activity, item)
                }
            },
            onLongClick = { item ->
                onRowLongClicked(item)
            }
        )
        recycler.setItemViewCacheSize(24)
        (recycler.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        recycler.layoutManager = LinearLayoutManager(activity)
        recycler.adapter = adapter

        // Wire shared top & bottom selection action chrome (Select Similar kept intact)
        selectionChip.setOnClickListener { clearSelection() }
        selectionChrome = SelectionChrome(
            activity = activity,
            topCard = selectionActionsCard,
            bottomCard = selectionBar,
            countText = textSelectionCount,
            currentSelection = ::selectedItems,
            clearSelection = ::clearSelection,
            onSelectAll = {
                if (activity.isPickerMode && !activity.pickerAllowMultiple) {
                    activity.showSnackbar(activity.getString(R.string.picker_single_only))
                } else {
                    val selectable = adapter.currentSelectableItems().let { all ->
                        if (activity.isPickerMode) all.filter { !it.isDirectory && activity.pickerMatchesMime(it) }
                        else all
                    }
                    if (selectable.isNotEmpty()) {
                        if (selectedPaths.size == selectable.size && selectable.all { selectedPaths.contains(it.path) }) {
                            clearSelection()
                        } else {
                            selectedPaths = selectable.mapTo(LinkedHashSet(selectable.size)) { it.path }
                            selectionAnchor = selectable.firstOrNull()
                            lastRangeAnchorPath = selectable.lastOrNull()?.path
                            selectionOrigin = MainActivity.SelectionOrigin.ALL
                            syncSelectionUi()
                        }
                    }
                }
            },
            onSelectSimilar = {
                if (activity.isPickerMode && !activity.pickerAllowMultiple) {
                    activity.showSnackbar(activity.getString(R.string.picker_single_only))
                } else {
                    val anchor = selectionAnchor ?: selectedItems().firstOrNull()
                    if (anchor != null) {
                        val siblings = adapter.currentSelectableItems().filter {
                            ListHost.isExactSimilar(it, anchor) &&
                                (!activity.isPickerMode || (!it.isDirectory && activity.pickerMatchesMime(it)))
                        }
                        if (siblings.isEmpty()) {
                            activity.showSnackbar(activity.getString(R.string.msg_nothing_similar_here))
                        } else {
                            selectedPaths = siblings.mapTo(LinkedHashSet(siblings.size)) { it.path }
                            lastRangeAnchorPath = siblings.last().path
                            selectionOrigin = MainActivity.SelectionOrigin.SIMILAR
                            syncSelectionUi()
                        }
                    }
                }
            },
            onBeforeExtractFiles = ::clearSelection,
            onLocateSingle = { single ->
                val parent = File(single.path).parentFile
                if (parent != null) {
                    sheet.dismiss()
                    activity.openPathInBrowser(parent.absolutePath)
                }
            },
            dismissHostBeforeLeave = { sheet.dismiss() }
        )

        val chipLabels = linkedMapOf(
            R.id.chip_type_all to R.string.search_all_types,
            R.id.chip_type_folders to R.string.cat_folders,
            R.id.chip_type_images to R.string.cat_images,
            R.id.chip_type_videos to R.string.cat_videos,
            R.id.chip_type_audio to R.string.cat_audio,
            R.id.chip_type_docs to R.string.cat_documents,
            R.id.chip_type_apks to R.string.cat_apks,
            R.id.chip_type_archives to R.string.cat_archives
        )

        fun typeOf(id: Int): Category? = when (id) {
            R.id.chip_type_folders -> Category.FOLDERS
            R.id.chip_type_images -> Category.IMAGES
            R.id.chip_type_videos -> Category.VIDEOS
            R.id.chip_type_audio -> Category.AUDIO
            R.id.chip_type_docs -> Category.DOCUMENTS
            R.id.chip_type_apks -> Category.APKS
            R.id.chip_type_archives -> Category.ARCHIVES
            else -> null
        }

        fun paintChips(allMatches: List<FileItem>, showCounts: Boolean) {
            val total = allMatches.size
            for ((id, labelRes) in chipLabels) {
                val chip = view.findViewById<Chip>(id) ?: continue
                if (!showCounts) {
                    chip.text = activity.getString(labelRes)
                    continue
                }
                val type = typeOf(id)
                val count = if (type == null) total
                else allMatches.count { FileUtils.matchesCategory(it, type) }
                chip.text = if (count > 0) getStringCount(activity, labelRes, count)
                else activity.getString(labelRes)
            }
        }

        fun buildCombinedRows(
            nameItems: List<FileItem>,
            contentHits: List<DocSearch.ContentHit>
        ): List<SearchAdapter.Row> {
            val orderedContent = contentHits.sortedByDescending { it.item.lastModified }

            if (orderedContent.isEmpty()) {
                return nameItems.map { item ->
                    SearchAdapter.Row(
                        item = item,
                        meta = metaFor(activity, item)
                    )
                }
            }

            val out = ArrayList<SearchAdapter.Row>(nameItems.size + orderedContent.size + 2)
            if (nameItems.isNotEmpty()) {
                out.add(
                    SearchAdapter.Row(
                        header = true,
                        title = activity.getString(R.string.search_group_names),
                        count = nameItems.size
                    )
                )
                for (item in nameItems) {
                    out.add(
                        SearchAdapter.Row(
                            item = item,
                            meta = metaFor(activity, item)
                        )
                    )
                }
            }
            out.add(
                SearchAdapter.Row(
                    header = true,
                    title = activity.getString(R.string.search_group_inside),
                    count = orderedContent.size
                )
            )
            for (hit in orderedContent) {
                out.add(
                    SearchAdapter.Row(
                        item = hit.item,
                        meta = metaFor(activity, hit.item),
                        snippet = hit.snippet,
                        snippetMarks = hit.marks
                    )
                )
            }
            return out
        }

        fun paintResultsOnUi(
            gen: Int,
            query: String,
            wordsNow: List<String>,
            filterNow: Category?,
            nameHitsAll: List<FileItem>,
            narrowedNames: List<FileItem>,
            contentHitsAll: List<DocSearch.ContentHit>,
            backgroundIndexing: Boolean,
            scrollTop: Boolean
        ) {
            if (gen != generation.get()) return
            val narrowedContent = if (filterNow == null) contentHitsAll
            else contentHitsAll.filter { FileUtils.matchesCategory(it.item, filterNow) }

            val allItemsForChips = ArrayList<FileItem>(nameHitsAll.size + contentHitsAll.size).apply {
                addAll(nameHitsAll)
                for (ch in contentHitsAll) add(ch.item)
            }

            val wasEmpty = adapter.itemCount == 0
            adapter.queryWords = wordsNow
            val rows = buildCombinedRows(narrowedNames, narrowedContent)
            adapter.submit(rows)

            val total = narrowedNames.size + narrowedContent.size
            textTitle.text = activity.resources.getQuantityString(
                R.plurals.search_results, total, total
            )
            if (backgroundIndexing && total == 0) {
                textSubtitle.text = activity.getString(R.string.search_content_scanning)
                textSubtitle.visibility = View.VISIBLE
            } else {
                textSubtitle.text = ""
                textSubtitle.visibility = View.GONE
            }
            paintChips(allItemsForChips, showCounts = true)

            if (selectedPaths.isNotEmpty()) {
                syncSelectionUi()
            } else {
                headerResults?.visibility = View.VISIBLE
            }

            val showEmpty = total == 0 && !backgroundIndexing
            layoutEmpty.visibility = if (showEmpty) View.VISIBLE else View.GONE
            if (showEmpty) {
                textEmptyTitle.text = activity.getString(R.string.search_no_results_title)
                textEmptyBody.text = if (filterNow != null) {
                    activity.getString(
                        R.string.search_no_filter_results,
                        activity.getString(
                            chipLabels.entries
                                .firstOrNull { typeOf(it.key) == filterNow }?.value
                                ?: R.string.search_all_types
                        )
                    )
                } else {
                    activity.getString(R.string.search_no_results_body, query)
                }
            }

            if (wasEmpty && rows.isNotEmpty()) {
                recycler.requestLayout()
                view.requestLayout()
                runCatching { sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED }
            }
            if (scrollTop && rows.isNotEmpty()) {
                runCatching { recycler.scrollToPosition(0) }
            }
        }

        fun run(query: String, scrollTopOnPaint: Boolean = true) {
            lastLaunchedKey = "$query|${typeFilter?.name.orEmpty()}"
            val gen = generation.incrementAndGet()

            // When nothing is typed, NEVER dump files even if a filter chip is selected!
            if (query.isBlank()) {
                adapter.queryWords = emptyList()
                adapter.submit(emptyList())
                clearSelection()
                headerResults?.visibility = View.GONE
                textTitle.text = ""
                textSubtitle.text = ""
                textSubtitle.visibility = View.GONE
                layoutEmpty.visibility = View.GONE
                paintChips(emptyList(), showCounts = false)
                renderIdle()
                return
            }

            val ctx: Context = activity.applicationContext
            val showHidden = activity.prefs.showHidden
            sectionRecentSearches.visibility = View.GONE
            val wordsNow = queryWords(query).ifEmpty { listOf(query) }
            val filterNow = typeFilter
            val canSearchDocs = query.length >= 2 &&
                (filterNow == null || filterNow == Category.DOCUMENTS || filterNow == Category.OTHERS)

            // Instant `< 4 ms` combined SQLite filename + FTS4 document content query!
            if (fastWorker.isShutdown) return
            runCatching {
                fastWorker.execute {
                    if (gen != generation.get()) return@execute

                    val nameHitsAll: List<FileItem> = try {
                        Repo.search(ctx, query, showHidden, MAX_RESULTS)
                            .filter {
                                !activity.prefs.isFolderLocked(it.path) &&
                                    !activity.prefs.isPathInsideLockedFolder(it.path)
                            }
                            .let { hits ->
                                if (FileOps.clipboardIsCut) hits.filter { !FileOps.isCutPending(it.path) }
                                else hits
                            }
                            .let { hits ->
                                if (activity.isPickerMode && activity.hasStrictPickerMimeFilter()) {
                                    hits.filter { it.isDirectory || activity.pickerMatchesMime(it) }
                                } else {
                                    hits
                                }
                            }
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    if (gen != generation.get()) return@execute

                    val narrowedNames = if (filterNow == null) nameHitsAll
                    else nameHitsAll.filter { FileUtils.matchesCategory(it, filterNow) }

                    val namePathSet = nameHitsAll.mapTo(HashSet(nameHitsAll.size)) { it.path }
                    val instantContentHits: List<DocSearch.ContentHit> = if (canSearchDocs) {
                        try {
                            DocSearch.searchFast(
                                context = ctx,
                                rawQuery = query,
                                showHidden = showHidden,
                                typeFilter = null,
                                excludePaths = namePathSet
                            ).filter {
                                !activity.prefs.isFolderLocked(it.item.path) &&
                                    !activity.prefs.isPathInsideLockedFolder(it.item.path)
                            }.let { hits ->
                                if (FileOps.clipboardIsCut) hits.filter { !FileOps.isCutPending(it.item.path) }
                                else hits
                            }.let { hits ->
                                if (activity.isPickerMode && activity.hasStrictPickerMimeFilter()) {
                                    hits.filter { activity.pickerMatchesMime(it.item) }
                                } else {
                                    hits
                                }
                            }
                        } catch (_: Throwable) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    if (gen != generation.get()) return@execute

                    val ftsStillWarming = canSearchDocs && DocSearch.isIndexing
                    activity.runOnUiThread {
                        paintResultsOnUi(
                            gen = gen,
                            query = query,
                            wordsNow = wordsNow,
                            filterNow = filterNow,
                            nameHitsAll = nameHitsAll,
                            narrowedNames = narrowedNames,
                            contentHitsAll = instantContentHits,
                            backgroundIndexing = ftsStillWarming,
                            scrollTop = scrollTopOnPaint
                        )
                    }

                    if (!canSearchDocs || catchUpWorker.isShutdown) return@execute

                    // Lightweight micro catch-up (< 85ms max) ONLY if brand-new files were dropped in Documents/Download
                    // or if initial first-run background FTS build is currently committing batches.
                    runCatching {
                        catchUpWorker.execute {
                            if (gen != generation.get()) return@execute
                            val addedNew = try {
                                DocSearch.catchUpQuick(ctx, showHidden) { gen != generation.get() }
                            } catch (_: Throwable) {
                                false
                            }
                            if (gen != generation.get()) return@execute

                            if (addedNew || ftsStillWarming) {
                                if (ftsStillWarming && !addedNew) {
                                    try { Thread.sleep(380L) } catch (_: InterruptedException) { return@execute }
                                }
                                if (gen != generation.get()) return@execute
                                val refreshedHits = try {
                                    DocSearch.searchFast(
                                        context = ctx,
                                        rawQuery = query,
                                        showHidden = showHidden,
                                        typeFilter = null,
                                        excludePaths = namePathSet
                                    ).filter {
                                        !activity.prefs.isFolderLocked(it.item.path) &&
                                            !activity.prefs.isPathInsideLockedFolder(it.item.path)
                                    }.let { hits ->
                                        if (FileOps.clipboardIsCut) hits.filter { !FileOps.isCutPending(it.item.path) }
                                        else hits
                                    }.let { hits ->
                                        if (activity.isPickerMode && activity.hasStrictPickerMimeFilter()) {
                                            hits.filter { activity.pickerMatchesMime(it.item) }
                                        } else {
                                            hits
                                        }
                                    }
                                } catch (_: Throwable) {
                                    instantContentHits
                                }
                                if (gen != generation.get()) return@execute
                                activity.runOnUiThread {
                                    paintResultsOnUi(
                                        gen = gen,
                                        query = query,
                                        wordsNow = wordsNow,
                                        filterNow = filterNow,
                                        nameHitsAll = nameHitsAll,
                                        narrowedNames = narrowedNames,
                                        contentHitsAll = refreshedHits,
                                        backgroundIndexing = false,
                                        scrollTop = false
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val repoListener: () -> Unit = {
            activity.runOnUiThread {
                if (sheet.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                    val q = edit.text?.toString().orEmpty().trim()
                    if (q.isNotEmpty()) {
                        run(q, scrollTopOnPaint = false)
                    }
                }
            }
        }
        Repo.addIndexListener(repoListener)

        chipsTypes.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: R.id.chip_type_all
            typeFilter = typeOf(id)
            handler.removeCallbacksAndMessages(null)
            val q = edit.text?.toString().orEmpty().trim()
            if (q.isNotEmpty()) commitQuery(q)
            run(q)
        }

        btnClearRecentSearches.setOnClickListener {
            RecentSearches.clear(activity)
            renderIdle()
            Notify.show(
                activity,
                activity.getString(R.string.search_recent_queries_cleared),
                iconRes = R.drawable.ic_history
            )
        }

        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                val q = s?.toString().orEmpty().trim()
                btnClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                pending?.let { handler.removeCallbacks(it) }
                if (q.isEmpty()) {
                    run("")
                } else {
                    val task = Runnable { run(q) }
                    pending = task
                    handler.postDelayed(task, DEBOUNCE_MS)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        edit.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null && event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                isEnter
            ) {
                val q = edit.text?.toString().orEmpty().trim()
                if (q.isNotEmpty()) {
                    commitQuery(q)
                    val desiredKey = "$q|${typeFilter?.name.orEmpty()}"
                    if (lastLaunchedKey != desiredKey) {
                        handler.removeCallbacksAndMessages(null)
                        run(q)
                    }
                }
                hideKeyboard()
                true
            } else {
                false
            }
        }

        btnClear.setOnClickListener {
            edit.setText("")
            edit.requestFocus()
        }

        sheet.setOnDismissListener {
            activity.syncBrowseChrome()
            Repo.removeIndexListener(repoListener)
            handler.removeCallbacksAndMessages(null)
            generation.incrementAndGet()
            fastWorker.shutdownNow()
            catchUpWorker.shutdownNow()
            if (current === sheet) {
                current = null
                activeClearSelection = null
                activeRenameDispatcher = null
                activeNoticeDispatcher = null
            }
        }

        val breathing = (8 * activity.resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val pad = maxOf(ime, sys) + breathing
            if (v.paddingBottom != pad) {
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, pad)
            }
            insets
        }

        sheet.setOnShowListener {
            activity.syncBrowseChrome()
            edit.requestFocus()
            sheet.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            )
            sheet.behavior.skipCollapsed = true
            sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            view.requestApplyInsets()
        }

        run("")
        sheet.show()
    }

    private fun metaFor(activity: Activity, item: FileItem): String {
        val bits = mutableListOf<String>()
        bits.add(if (item.isDirectory) activity.getString(R.string.meta_folder) else item.formattedSize())
        FileUtils.folderLabel(item.path)?.takeIf { it.isNotBlank() }?.let { bits.add(it) }
        item.formattedDate().takeIf { it.isNotBlank() }?.let { bits.add(it) }
        return bits.joinToString(" · ")
    }

    private fun getStringCount(activity: Activity, labelRes: Int, count: Int): String =
        activity.getString(R.string.search_chip_count, activity.getString(labelRes), count)

    private fun open(activity: MainActivity, item: FileItem) {
        if (item.isDirectory) {
            activity.openPathInBrowser(item.path)
        } else {
            activity.onFileClicked(item)
        }
    }
}

