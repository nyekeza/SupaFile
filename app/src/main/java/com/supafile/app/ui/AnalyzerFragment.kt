package com.supafile.app.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.engine.StorageAnalyzerEngine
import com.supafile.app.model.Category
import com.supafile.app.model.DuplicateGroup
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Blazing-fast, clutter-free Storage Analyzer:
 *  - Zero percentage clutter anywhere in Overview or detail views.
 *  - Pre-warmed in-memory caches so tapping any Category or Bento tool renders in 0 ms.
 *  - Duplicate & Similar sets expand by default with individual per-file selection and
 *    distinct folder paths — zero Keep/Duplicate assumptions or whole-card highlighting.
 */
class AnalyzerFragment : Fragment() {

    private enum class QuickFilter(val label: String) {
        ALL("All"),
        VIDEOS("Videos"),
        IMAGES("Photos"),
        AUDIO("Audio"),
        DOCS("Docs & ZIP"),
        APKS("APKs"),
        OTHER("Other")
    }

    private data class PreparedDetail(
        val rows: List<DuplicateAdapter.Row>,
        val groups: List<DuplicateGroup>,
        val subtitle: String
    )

    // Overview views
    private lateinit var scrollOverview: NestedScrollView
    private lateinit var textStorageUsed: TextView
    private lateinit var textOverviewSub: TextView
    private lateinit var segVideos: View
    private lateinit var segImages: View
    private lateinit var segAudio: View
    private lateinit var segDocs: View
    private lateinit var segApks: View
    private lateinit var segOther: View
    private lateinit var segFree: View
    private lateinit var layoutLegend: LinearLayout

    private lateinit var cardSafeClean: View
    private lateinit var iconSafeClean: ImageView
    private lateinit var textSafeCleanHeadline: TextView
    private lateinit var textSafeCleanSub: TextView

    private lateinit var bentoFolders: View
    private lateinit var bentoDuplicates: View
    private lateinit var bentoLarge: View
    private lateinit var bentoOld: View

    private lateinit var textBentoFoldersSub: TextView
    private lateinit var textBentoDuplicatesSub: TextView
    private lateinit var textBentoLargeSub: TextView
    private lateinit var textBentoOldSub: TextView

    // Detail views
    private lateinit var layoutDetail: View
    private lateinit var scrollDetailFilters: HorizontalScrollView
    private lateinit var layoutDetailFilters: LinearLayout
    private lateinit var recycler: RecyclerView
    private lateinit var layoutEmpty: View
    private lateinit var textEmptyTitle: TextView
    private lateinit var textEmpty: TextView
    private lateinit var progress: CircularProgressIndicator
    private lateinit var rowActions: View
    private lateinit var cardSelHelpers: View
    private lateinit var btnSelAll: MaterialButton
    private lateinit var btnSelSimilar: MaterialButton
    private lateinit var btnClean: MaterialButton

    private val viewReady: Boolean
        get() = isAdded && view != null && ::scrollOverview.isInitialized

    private val adapter = DuplicateAdapter(
        onRowClick = { row -> onRowClick(row) },
        onCopyClick = { item ->
            val act = activity as? MainActivity
            if (act != null && File(item.path).exists()) {
                act.onFileClicked(item)
            }
        },
        onLocateFolder = { path ->
            val act = activity as? MainActivity
            if (act != null && File(path).exists()) {
                act.openPathInBrowser(path)
            }
        },
        onSelectionChanged = { syncSelectionControls() }
    )

    private var mode: String = MODE_OVERVIEW
    private var currentTitle: String = ""
    private var currentSubtitle: String = ""
    private var folderMapDir: File = FileUtils.internalRoot()
    private var folderDrillEntryRoot: File = FileUtils.internalRoot()
    private var returnModeBeforeFolderDrill: String? = null

    private var allDetailRows: MutableList<DuplicateAdapter.Row> = mutableListOf()
    private var activeFilter: QuickFilter = QuickFilter.ALL

    private var generation: Int = 0
    private var activeScanCancel: AtomicBoolean? = null
    private var skipNextResumeScan: Boolean = false
    private var cleanVisible: Boolean = false

    private var currentGroups: List<DuplicateGroup> = emptyList()
    private var cachedSafeCleanItems: List<StorageAnalyzerEngine.SafeCleanEntry> = emptyList()

    private val delayedSpinnerRunnable = Runnable {
        if (viewReady && mode != MODE_OVERVIEW && adapter.itemCount == 0) {
            progress.visibility = View.VISIBLE
        }
    }

    private val indexBuildListener: (Int) -> Unit = { count ->
        val act = activity as? MainActivity
        if (act != null && count > 0) {
            StorageAnalyzerEngine.invalidateCache()
            act.runOnUiThread {
                if (!isAdded || !viewReady) return@runOnUiThread
                if (mode == MODE_OVERVIEW) {
                    loadOverview()
                } else if (adapter.itemCount == 0 && progress.visibility != View.VISIBLE) {
                    scanDetail()
                }
            }
        }
    }

    fun cancelPendingWork() {
        generation++
        activeScanCancel?.set(true)
        activeScanCancel = null
        view?.removeCallbacks(delayedSpinnerRunnable)
    }

    fun scrollToTop() {
        if (!viewReady) return
        if (mode == MODE_OVERVIEW) {
            scrollOverview.smoothScrollTo(0, 0)
        } else {
            recycler.smoothScrollToPosition(0)
        }
    }

    fun onTopSelectClicked() {
        if (!viewReady || mode == MODE_OVERVIEW) return
        if (adapter.selectedPaths.isNotEmpty()) {
            adapter.clearSelection()
        } else if (mode != MODE_DUPLICATES) {
            adapter.selectAll()
        }
    }

    fun onTopRefreshClicked() {
        if (!viewReady) return
        val ctx = requireContext().applicationContext
        StorageAnalyzerEngine.invalidateCache()
        Repo.ensureIndexed(ctx, force = true)
        (activity as? MainActivity)?.showSnackbar("Refreshing storage index…")
        if (mode == MODE_OVERVIEW) {
            loadOverview(forceFresh = true)
        } else {
            scanDetail(forceFresh = true)
        }
    }

    fun stepBack(): Boolean {
        if (!viewReady) return false

        if (adapter.selectionMode) {
            adapter.clearSelection()
            return true
        }

        if (mode == MODE_FOLDERS) {
            val stopAt = folderDrillEntryRoot.absolutePath
            val parent = folderMapDir.parentFile
            if (folderMapDir.absolutePath != stopAt &&
                parent != null &&
                parent.absolutePath.startsWith(FileUtils.internalRoot().absolutePath)
            ) {
                folderMapDir = parent
                scanDetail()
                return true
            }
            val prevMode = returnModeBeforeFolderDrill
            if (prevMode != null && prevMode != MODE_OVERVIEW && prevMode != MODE_FOLDERS) {
                returnModeBeforeFolderDrill = null
                folderDrillEntryRoot = FileUtils.internalRoot()
                mode = prevMode
                scanDetail()
                return true
            }
        }

        if (mode != MODE_OVERVIEW) {
            switchToOverview()
            return true
        }
        return false
    }

    fun onPathsRenamed(renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        StorageAnalyzerEngine.invalidateCache()
        if (!viewReady) return
        if (allDetailRows.isNotEmpty()) {
            allDetailRows = allDetailRows.mapTo(ArrayList(allDetailRows.size)) { r ->
                when (r) {
                    is DuplicateAdapter.Row.Dup -> {
                        val mf = r.group.files.map { FileUtils.relocateItem(it, renames) }
                        if (mf != r.group.files) DuplicateAdapter.Row.Dup(r.group.copy(files = mf)) else r
                    }
                    is DuplicateAdapter.Row.Single -> {
                        val np = FileUtils.relocatePath(r.path, renames)
                        if (np != r.path) {
                            val oldName = r.path.trimEnd('/').substringAfterLast('/')
                            val newName = np.trimEnd('/').substringAfterLast('/')
                            r.copy(title = if (r.title == oldName) newName else r.title, path = np)
                        } else r
                    }
                }
            }
            currentGroups = currentGroups.map { g ->
                val mf = g.files.map { FileUtils.relocateItem(it, renames) }
                if (mf != g.files) g.copy(files = mf) else g
            }
            adapter.relocatePaths(renames)
        }
    }

    fun onExternalFilesChanged() {
        StorageAnalyzerEngine.invalidateCache()
        if (!viewReady) return
        if (mode == MODE_OVERVIEW) {
            loadOverview(forceFresh = true)
        } else {
            val missing = adapter.findMissingDiskPaths()
            if (missing.isNotEmpty()) {
                pruneDeletedPathsInPlace(missing)
            } else {
                scanDetail(forceFresh = true)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_analyzer, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        scrollOverview = view.findViewById(R.id.scroll_analyzer_overview)
        textStorageUsed = view.findViewById(R.id.text_storage_used)
        textOverviewSub = view.findViewById(R.id.text_overview_sub)
        segVideos = view.findViewById(R.id.seg_videos)
        segImages = view.findViewById(R.id.seg_images)
        segAudio = view.findViewById(R.id.seg_audio)
        segDocs = view.findViewById(R.id.seg_docs)
        segApks = view.findViewById(R.id.seg_apks)
        segOther = view.findViewById(R.id.seg_other)
        segFree = view.findViewById(R.id.seg_free)
        layoutLegend = view.findViewById(R.id.layout_storage_legend)

        cardSafeClean = view.findViewById(R.id.card_safe_clean)
        iconSafeClean = view.findViewById(R.id.icon_safe_clean)
        textSafeCleanHeadline = view.findViewById(R.id.text_safe_clean_headline)
        textSafeCleanSub = view.findViewById(R.id.text_safe_clean_sub)

        bentoFolders = view.findViewById(R.id.bento_folders)
        bentoDuplicates = view.findViewById(R.id.bento_duplicates)
        bentoLarge = view.findViewById(R.id.bento_large)
        bentoOld = view.findViewById(R.id.bento_old)

        textBentoFoldersSub = view.findViewById(R.id.text_bento_folders_sub)
        textBentoDuplicatesSub = view.findViewById(R.id.text_bento_duplicates_sub)
        textBentoLargeSub = view.findViewById(R.id.text_bento_large_sub)
        textBentoOldSub = view.findViewById(R.id.text_bento_old_sub)

        layoutDetail = view.findViewById(R.id.layout_analyzer_detail)
        scrollDetailFilters = view.findViewById(R.id.scroll_detail_filters)
        layoutDetailFilters = view.findViewById(R.id.layout_detail_filters)
        recycler = view.findViewById(R.id.recycler_analyzer)
        layoutEmpty = view.findViewById(R.id.layout_analyzer_empty)
        textEmptyTitle = view.findViewById(R.id.text_analyzer_empty_title)
        textEmpty = view.findViewById(R.id.text_analyzer_empty)
        progress = view.findViewById(R.id.progress_analyzer)
        rowActions = view.findViewById(R.id.row_analyzer_actions)
        cardSelHelpers = view.findViewById(R.id.card_analyzer_sel_helpers)
        btnSelAll = view.findViewById(R.id.btn_analyzer_sel_all)
        btnSelSimilar = view.findViewById(R.id.btn_analyzer_sel_similar)
        btnClean = view.findViewById(R.id.btn_clean)

        recycler.layoutManager = LinearLayoutManager(requireContext())
        recycler.setHasFixedSize(false)
        (recycler.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        recycler.adapter = adapter

        Repo.addBuildListener(indexBuildListener)

        // Hero bar segments open their categories on tap too!
        segVideos.setOnClickListener { openCategoryInstant(Category.VIDEOS) }
        segImages.setOnClickListener { openCategoryInstant(Category.IMAGES) }
        segAudio.setOnClickListener { openCategoryInstant(Category.AUDIO) }
        segDocs.setOnClickListener { openCategoryInstant(Category.DOCUMENTS) }
        segApks.setOnClickListener { openCategoryInstant(Category.APKS) }
        segOther.setOnClickListener { openCategoryInstant(Category.OTHERS) }

        // Overview actions
        cardSafeClean.setOnClickListener { openSubTool(MODE_JUNK) }
        bentoFolders.setOnClickListener {
            returnModeBeforeFolderDrill = null
            folderDrillEntryRoot = FileUtils.internalRoot()
            folderMapDir = FileUtils.internalRoot()
            openSubTool(MODE_FOLDERS)
        }
        bentoDuplicates.setOnClickListener { openSubTool(MODE_DUPLICATES) }
        bentoLarge.setOnClickListener { openSubTool(MODE_LARGE) }
        bentoOld.setOnClickListener { openSubTool(MODE_OLD) }

        btnSelAll.setOnClickListener { adapter.selectAllAllRows() }
        btnSelSimilar.setOnClickListener { adapter.selectSimilar() }
        btnClean.setOnClickListener { cleanSelected() }

        val warmOverview = StorageAnalyzerEngine.cachedOverview
        if (warmOverview != null) {
            paintOverviewSummary(warmOverview)
        } else {
            paintBreakdownHero(StorageAnalyzerEngine.computeBreakdown(requireContext()), 0L)
        }

        skipNextResumeScan = true
        applyModeUi()
    }

    private fun openCategoryInstant(cat: Category) {
        (activity as? MainActivity)?.openCategory(cat)
    }

    override fun onDestroyView() {
        Repo.removeBuildListener(indexBuildListener)
        cancelPendingWork()
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        if (skipNextResumeScan) {
            skipNextResumeScan = false
            syncAnalyzerTopBar()
            return
        }
        if (mode == MODE_OVERVIEW) {
            syncAnalyzerTopBar()
            loadOverview()
        } else {
            val missing = adapter.findMissingDiskPaths()
            if (missing.isNotEmpty()) {
                pruneDeletedPathsInPlace(missing)
            } else if (adapter.itemCount == 0 && progress.visibility != View.VISIBLE && allDetailRows.isEmpty()) {
                scanDetail()
            } else {
                syncAnalyzerTopBar()
            }
        }
    }

    fun setMode(newMode: String) {
        val normalized = normalizeMode(newMode)
        returnModeBeforeFolderDrill = null
        activeFilter = QuickFilter.ALL
        mode = normalized
        if (normalized == MODE_FOLDERS) {
            folderDrillEntryRoot = FileUtils.internalRoot()
            folderMapDir = FileUtils.internalRoot()
        }
        if (viewReady) applyModeUi()
    }

    private fun normalizeMode(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
        MODE_JUNK -> MODE_JUNK
        MODE_FOLDERS -> MODE_FOLDERS
        MODE_DUPLICATES -> MODE_DUPLICATES
        MODE_LARGE -> MODE_LARGE
        MODE_OLD -> MODE_OLD
        else -> MODE_OVERVIEW
    }

    private fun openSubTool(targetMode: String) {
        activeFilter = QuickFilter.ALL
        mode = targetMode
        applyModeUi()
    }

    private fun switchToOverview() {
        cancelPendingWork()
        returnModeBeforeFolderDrill = null
        activeFilter = QuickFilter.ALL
        adapter.clearSelection()
        mode = MODE_OVERVIEW
        applyModeUi()
    }

    private fun applyModeUi() {
        if (!viewReady) return
        if (mode == MODE_OVERVIEW) {
            currentTitle = getString(R.string.analyzer_title)
            currentSubtitle = ""
            layoutDetail.visibility = View.GONE
            scrollOverview.visibility = View.VISIBLE
            syncAnalyzerTopBar()
            loadOverview()
        } else {
            scrollOverview.visibility = View.GONE
            layoutDetail.visibility = View.VISIBLE
            scanDetail()
        }
    }

    // --------------------------------------------------------- Single Unified Top Bar

    private fun syncAnalyzerTopBar() {
        if (!viewReady) return
        val act = activity as? MainActivity ?: return
        if (mode == MODE_OVERVIEW) {
            act.setAnalyzerHeader(
                title = getString(R.string.analyzer_title),
                subtitle = null,
                truncateStart = false,
                showSelectButton = false,
                hasSelection = false
            )
            return
        }

        val selectableTotal = adapter.selectableCount()
        val (cleanCount, cleanBytes) = adapter.selectionStats()
        val hasSel = cleanCount > 0
        // In Duplicates & Similar, copies live in different paths so we never show bulk Select All;
        // once 1+ copies are manually selected, show the Clear Selection button.
        val canSelect = when (mode) {
            MODE_DUPLICATES -> hasSel
            else -> selectableTotal > 0
        }

        val liveSubtitle = when {
            hasSel -> {
                if (cleanBytes > 0L) {
                    "$cleanCount selected · ${FileUtils.formatSize(cleanBytes)}"
                } else {
                    "$cleanCount selected"
                }
            }
            layoutEmpty.visibility == View.VISIBLE -> null
            else -> currentSubtitle.ifBlank { null }
        }

        val truncStart = mode == MODE_FOLDERS && currentTitle.contains(" › ")
        act.setAnalyzerHeader(
            title = currentTitle.ifEmpty { getString(R.string.analyzer_title) },
            subtitle = liveSubtitle,
            truncateStart = truncStart,
            showSelectButton = canSelect,
            hasSelection = hasSel
        )
    }

    // --------------------------------------------------------- Overview Rendering

    private fun paintOverviewSummary(summary: StorageAnalyzerEngine.OverviewSummary) {
        if (!viewReady) return
        cachedSafeCleanItems = summary.safeCleanItems
        paintBreakdownHero(summary.breakdown, summary.safeCleanBytes)

        val autoItems = summary.safeCleanItems.filter { it.safeAutoSelect }
        val reviewOnlyItems = summary.safeCleanItems.filter { !it.safeAutoSelect }

        if (summary.safeCleanItems.isEmpty()) {
            cardSafeClean.visibility = View.GONE
        } else if (autoItems.isNotEmpty()) {
            cardSafeClean.visibility = View.VISIBLE
            iconSafeClean.setImageResource(R.drawable.ic_erase)
            val readyLabel = if (summary.safeCleanBytes > 0L) {
                getString(
                    R.string.analyzer_safe_clean_ready,
                    FileUtils.formatSize(summary.safeCleanBytes)
                )
            } else {
                "${autoItems.size} empty folder trees"
            }
            textSafeCleanHeadline.text =
                "${getString(R.string.analyzer_safe_clean_title)} · $readyLabel"
            textSafeCleanSub.text = if (reviewOnlyItems.isNotEmpty()) {
                "${autoItems.size} safe + ${reviewOnlyItems.size} optional · Tap to review"
            } else {
                "${autoItems.size} items · ${getString(R.string.analyzer_safe_clean_sub)}"
            }
        } else {
            val reviewBytes = reviewOnlyItems.sumOf { it.bytes }
            cardSafeClean.visibility = View.VISIBLE
            iconSafeClean.setImageResource(R.drawable.ic_erase)
            textSafeCleanHeadline.text =
                "${getString(R.string.analyzer_safe_clean_title)} · ${FileUtils.formatSize(reviewBytes)}"
            textSafeCleanSub.text =
                "${reviewOnlyItems.size} optional items · Tap to review"
        }

        textBentoFoldersSub.text = summary.topFolderSummary
        textBentoDuplicatesSub.text = summary.duplicateHint
        textBentoLargeSub.text = summary.largeAndOldHint

        val oldFiles = StorageAnalyzerEngine.cachedOldFiles
        if (oldFiles != null && oldFiles.isNotEmpty()) {
            textBentoOldSub.text = "${oldFiles.size} files · ${FileUtils.formatSize(oldFiles.sumOf { it.size })}"
        } else {
            textBentoOldSub.text = getString(R.string.analyzer_card_old_sub)
        }
    }

    private fun loadOverview(forceFresh: Boolean = false) {
        if (!viewReady) return
        val act = activity as? MainActivity ?: return
        val ctx = requireContext().applicationContext

        if (!forceFresh) {
            val cached = StorageAnalyzerEngine.cachedOverview
            if (cached != null) {
                paintOverviewSummary(cached)
                return
            }
        }

        cancelPendingWork()
        val myGen = ++generation
        val cancel = AtomicBoolean(false)
        activeScanCancel = cancel

        AppExecutors.io {
            val summary = StorageAnalyzerEngine.loadOverviewSummary(ctx, cancel)
            act.runOnUiThread {
                if (!isAdded || !viewReady || myGen != generation || mode != MODE_OVERVIEW) return@runOnUiThread
                paintOverviewSummary(summary)
            }
        }
    }

    private fun paintBreakdownHero(
        b: StorageAnalyzerEngine.StorageBreakdown,
        reclaimableHintBytes: Long
    ) {
        if (!isAdded || !viewReady) return
        val total = b.totalBytes.coerceAtLeast(1L)

        textStorageUsed.text = "${FileUtils.formatSize(b.usedBytes)} / ${FileUtils.formatSize(total)}"
        textOverviewSub.text = if (reclaimableHintBytes > 0L) {
            getString(
                R.string.analyzer_overview_reclaim_sub,
                FileUtils.formatSize(b.freeBytes),
                FileUtils.formatSize(reclaimableHintBytes)
            )
        } else {
            "${FileUtils.formatSize(b.freeBytes)} available on device"
        }

        fun segWeight(bytes: Long): Int =
            if (bytes <= 0L) 0 else ((bytes * 1000L) / total).toInt().coerceAtLeast(14)

        val rawWeights = intArrayOf(
            segWeight(b.videoBytes),
            segWeight(b.imageBytes),
            segWeight(b.audioBytes),
            segWeight(b.docAndArchiveBytes),
            segWeight(b.apkBytes),
            segWeight(b.otherBytes)
        )
        val usedWeightCap = ((b.usedBytes * 1000L) / total).toInt().coerceIn(0, 1000)
        val rawSum = rawWeights.sum().coerceAtLeast(1)
        val scale = if (rawSum > usedWeightCap && usedWeightCap > 0) {
            usedWeightCap.toDouble() / rawSum.toDouble()
        } else {
            1.0
        }

        val density = resources.displayMetrics.density
        val primary = ThemeHelper.resolveColor(layoutLegend, "colorPrimary", 0xFF4F34C6.toInt())
        val tertiary = ThemeHelper.resolveColor(layoutLegend, "colorTertiary", 0xFF136C55.toInt())
        val outline = ThemeHelper.resolveColor(layoutLegend, "colorOutline", 0xFF787586.toInt())
        val baseHsv = FloatArray(3)
        Color.colorToHSV(primary, baseHsv)
        fun shiftHue(deg: Float): Int = Color.HSVToColor(
            floatArrayOf((baseHsv[0] + deg + 360f) % 360f, baseHsv[1].coerceAtLeast(0.28f), baseHsv[2])
        )

        val segColors = intArrayOf(
            primary,
            tertiary,
            shiftHue(110f),
            shiftHue(200f),
            shiftHue(155f),
            outline
        )
        val segViews = arrayOf(segVideos, segImages, segAudio, segDocs, segApks, segOther)
        var assigned = 0
        for (i in segViews.indices) {
            val w = (rawWeights[i] * scale).toInt()
            segViews[i].background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 100f * density
                setColor(segColors[i])
            }
            segViews[i].visibility = if (w > 0) View.VISIBLE else View.GONE
            setWeight(segViews[i], w)
            assigned += w
        }
        setWeight(segFree, (1000 - assigned).coerceAtLeast(0))

        layoutLegend.removeAllViews()
        val legendDefs = listOf(
            Triple(segColors[0], "Videos ${FileUtils.formatSize(b.videoBytes)}", Category.VIDEOS),
            Triple(segColors[1], "Images ${FileUtils.formatSize(b.imageBytes)}", Category.IMAGES),
            Triple(segColors[2], "Audio ${FileUtils.formatSize(b.audioBytes)}", Category.AUDIO),
            Triple(segColors[3], "Docs & ZIP ${FileUtils.formatSize(b.docAndArchiveBytes)}", Category.DOCUMENTS),
            Triple(segColors[4], "APKs ${FileUtils.formatSize(b.apkBytes)}", Category.APKS),
            Triple(segColors[5], "Other ${FileUtils.formatSize(b.otherBytes)}", Category.OTHERS)
        )
        val textCol = ThemeHelper.resolveColor(layoutLegend, "colorOnSurfaceVariant", 0xFFB3AEB6.toInt())

        for ((dotColor, label, cat) in legendDefs) {
            val chip = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (10 * density).toInt(),
                    (5 * density).toInt(),
                    (12 * density).toInt(),
                    (5 * density).toInt()
                )
                background = requireContext().getDrawable(R.drawable.bg_analyzer_pill)
                isClickable = true
                isFocusable = true
                setOnClickListener { openCategoryInstant(cat) }
            }
            val dot = View(requireContext()).apply {
                val sz = (8 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    marginEnd = (6 * density).toInt()
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                }
            }
            val tv = TextView(requireContext()).apply {
                text = label
                textSize = 11.5f
                setTextColor(textCol)
            }
            chip.addView(dot)
            chip.addView(tv)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * density).toInt() }
            layoutLegend.addView(chip, lp)
        }
    }

    private fun setWeight(view: View, weight: Int) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.weight != weight.toFloat()) {
            lp.weight = weight.toFloat()
            view.layoutParams = lp
        }
    }

    private data class CleanTarget(
        val path: String,
        val title: String,
        val isDirectory: Boolean,
        val bytes: Long
    )

    private fun trashCleanTargets(
        targets: List<CleanTarget>,
        showTaskCard: Boolean,
        zeroBytesMessage: (Int) -> String,
        onFinishedUi: (Set<String>) -> Unit
    ) {
        val act = activity as? MainActivity ?: return
        if (targets.isEmpty()) return
        val ctx = act.applicationContext
        val task = if (showTaskCard) {
            act.startTask(
                title = getString(R.string.analyzer_safe_clean_title),
                iconRes = R.drawable.ic_erase,
                initialDetail = "${targets.size} items",
                cancellable = true,
                indeterminate = false
            )
        } else null

        AppExecutors.io {
            var cleaned = 0
            var freed = 0L
            val trashedFiles = ArrayList<FileItem>(targets.size)
            val cleanedOriginals = HashSet<String>(targets.size)
            val total = targets.size.coerceAtLeast(1)

            for ((idx, t) in targets.withIndex()) {
                if (task?.cancelled?.get() == true) break
                task?.update(
                    percent = ((idx * 100) / total).coerceIn(0, 100),
                    detail = "${idx + 1} / $total · ${t.title}"
                )
                if (!cleanedOriginals.add(t.path)) continue
                val f = File(t.path)
                if (!f.exists()) continue
                val fi = FileItem.fromFile(f).let {
                    if (t.isDirectory) it.copy(isDirectory = true, size = t.bytes) else it
                }
                val dest = FileOps.moveToTrash(ctx, fi)
                if (dest != null) {
                    cleaned++
                    freed += t.bytes
                    trashedFiles.add(FileItem.fromFile(dest))
                    Repo.forget(ctx, t.path)
                } else {
                    cleanedOriginals.remove(t.path)
                }
            }
            StorageAnalyzerEngine.invalidateCache()
            task?.finish()
            val finalCleaned = cleaned
            val finalFreed = freed
            act.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                onFinishedUi(cleanedOriginals)
                if (finalCleaned > 0) {
                    val msg = if (finalFreed > 0L) {
                        act.getString(R.string.msg_moved_items_to_trash, finalCleaned, FileUtils.formatSize(finalFreed))
                    } else {
                        zeroBytesMessage(finalCleaned)
                    }
                    act.showSnackbar(msg, act.getString(R.string.action_undo)) {
                        act.restoreItemsFromTrash(trashedFiles)
                    }
                }
                act.updateDrawerStorage()
            }
        }
    }

    // --------------------------------------------------------- Detail Scanning & 0ms Instant Cache

    private fun emptyDetailMessage(activeMode: String): String = when (activeMode) {
        MODE_FOLDERS -> getString(R.string.msg_empty_folder)
        MODE_JUNK -> getString(R.string.analyzer_safe_clean_clear)
        MODE_DUPLICATES -> getString(R.string.analyzer_empty_duplicates)
        MODE_LARGE -> "No files over 50 MB"
        MODE_OLD -> "No files older than 1 year"
        else -> ""
    }

    private fun titleForMode(activeMode: String): String = when (activeMode) {
        MODE_FOLDERS -> {
            val rootPath = FileUtils.internalRoot().absolutePath
            val rel = folderMapDir.absolutePath.removePrefix(rootPath).trimStart('/')
            if (rel.isEmpty()) getString(R.string.analyzer_card_folders) else rel.replace("/", " › ")
        }
        MODE_DUPLICATES -> getString(R.string.analyzer_card_duplicates)
        MODE_JUNK -> getString(R.string.analyzer_safe_clean_title)
        MODE_LARGE -> getString(R.string.analyzer_card_large)
        MODE_OLD -> getString(R.string.analyzer_card_old)
        else -> getString(R.string.analyzer_title)
    }

    /**
     * Returns a ready-to-render [PreparedDetail] in 0 ms on the UI thread whenever
     * the pre-warmed memory cache (or fast SQLite index) already holds the data!
     */
    private fun tryBuildCachedDetail(
        act: MainActivity,
        activeMode: String
    ): PreparedDetail? {
        val showHidden = act.prefs.showHidden
        return when (activeMode) {
            MODE_FOLDERS -> {
                val cached = StorageAnalyzerEngine.getCachedFolderMap(folderMapDir.absolutePath, showHidden)
                    ?: return null
                val (totalBytes, nodes) = cached
                val filteredNodes = nodes.filter { !act.blocksBrowserPath(it.path) }
                val rows = filteredNodes.map { n ->
                    DuplicateAdapter.Row.Single(
                        title = n.title,
                        subtitle = n.subtitle,
                        path = n.path,
                        size = n.bytes,
                        badge = if (n.isDirectory) "DIR" else "FILE",
                        selectable = n.selectable,
                        autoSelectSafe = false
                    )
                }
                val sub = if (rows.isEmpty()) {
                    emptyDetailMessage(MODE_FOLDERS)
                } else {
                    "${FileUtils.formatSize(totalBytes)} total · ${rows.size} items"
                }
                PreparedDetail(rows, emptyList(), sub)
            }
            MODE_JUNK -> {
                val safeList = cachedSafeCleanItems.ifEmpty {
                    StorageAnalyzerEngine.cachedOverview?.safeCleanItems ?: return null
                }
                var safeReclaim = 0L
                val rows = safeList.map { s ->
                    if (s.safeAutoSelect) safeReclaim += s.bytes
                    DuplicateAdapter.Row.Single(
                        title = s.title,
                        subtitle = s.subtitle,
                        path = s.path,
                        size = s.bytes,
                        badge = if (s.isDirectory) "DIR" else "FILE",
                        selectable = true,
                        autoSelectSafe = s.safeAutoSelect
                    )
                }
                val sub = when {
                    rows.isEmpty() -> emptyDetailMessage(MODE_JUNK)
                    safeReclaim > 0L -> "${FileUtils.formatSize(safeReclaim)} auto-selected · ${rows.size} items"
                    else -> "${rows.size} items · Review before cleaning"
                }
                PreparedDetail(rows, emptyList(), sub)
            }
            MODE_LARGE -> {
                val big = StorageAnalyzerEngine.cachedLargeFiles ?: return null
                var reclaim = 0L
                val rows = big.map { f ->
                    reclaim += f.size
                    val where = FileUtils.folderLabel(f.path)?.takeIf { it.isNotBlank() }
                    val sub = listOfNotNull(where, f.formattedDate().takeIf { it.isNotBlank() }).joinToString(" · ")
                    DuplicateAdapter.Row.Single(
                        title = f.name,
                        subtitle = sub,
                        path = f.path,
                        size = f.size,
                        selectable = true,
                        autoSelectSafe = false
                    )
                }
                val sub = if (rows.isEmpty()) {
                    emptyDetailMessage(MODE_LARGE)
                } else {
                    "${rows.size} files over 50 MB · ${FileUtils.formatSize(reclaim)}"
                }
                PreparedDetail(rows, emptyList(), sub)
            }
            MODE_OLD -> {
                val old = StorageAnalyzerEngine.cachedOldFiles ?: return null
                var reclaim = 0L
                val rows = old.map { f ->
                    reclaim += f.size
                    val where = FileUtils.folderLabel(f.path)?.takeIf { it.isNotBlank() }
                    val sub = listOfNotNull(where, f.formattedDate().takeIf { it.isNotBlank() }).joinToString(" · ")
                    DuplicateAdapter.Row.Single(
                        title = f.name,
                        subtitle = sub,
                        path = f.path,
                        size = f.size,
                        selectable = true,
                        autoSelectSafe = false
                    )
                }
                val sub = if (rows.isEmpty()) {
                    emptyDetailMessage(MODE_OLD)
                } else {
                    "${rows.size} files older than 1 year · ${FileUtils.formatSize(reclaim)}"
                }
                PreparedDetail(rows, emptyList(), sub)
            }
            MODE_DUPLICATES -> {
                val groups = StorageAnalyzerEngine.cachedDuplicates ?: return null
                var reclaim = 0L
                val rows = groups.map { g ->
                    reclaim += g.reclaimableBytes()
                    DuplicateAdapter.Row.Dup(g)
                }
                val sub = if (groups.isEmpty()) {
                    emptyDetailMessage(MODE_DUPLICATES)
                } else {
                    "${groups.size} duplicate sets · Select files one by one"
                }
                PreparedDetail(rows, groups, sub)
            }
            else -> null
        }
    }

    private fun renderPreparedDetail(prepared: PreparedDetail) {
        progress.visibility = View.GONE
        view?.removeCallbacks(delayedSpinnerRunnable)
        currentGroups = prepared.groups
        currentSubtitle = prepared.subtitle
        allDetailRows = prepared.rows.toMutableList()
        val visibleRows = if (activeFilter == QuickFilter.ALL) {
            prepared.rows
        } else {
            prepared.rows.filter { matchesQuickFilter(it, activeFilter) }
        }
        adapter.submit(visibleRows)
        recycler.scrollToPosition(0)
        rebuildQuickFilterBar()
        syncEmptyState(prepared.subtitle)
        syncSelectionControls()
    }

    private fun scanDetail(forceFresh: Boolean = false) {
        if (!viewReady) return
        val act = activity as? MainActivity ?: return
        val ctx = requireContext().applicationContext

        cancelPendingWork()
        val myGen = ++generation
        val cancel = AtomicBoolean(false)
        activeScanCancel = cancel
        val activeMode = mode

        if (Repo.index(ctx).indexedCount() == 0) {
            Repo.ensureIndexed(ctx, force = false)
        }

        currentTitle = titleForMode(activeMode)

        if (!forceFresh) {
            val instant = tryBuildCachedDetail(act, activeMode)
            if (instant != null) {
                renderPreparedDetail(instant)
                return
            }
        }

        currentSubtitle = getString(R.string.tools_searching)
        scrollDetailFilters.visibility = View.GONE
        adapter.clearSelection()
        adapter.submit(emptyList())
        syncAnalyzerTopBar()
        progress.visibility = View.GONE
        layoutEmpty.visibility = View.GONE
        view?.postDelayed(delayedSpinnerRunnable, 120L)

        AppExecutors.io {
            val rows = mutableListOf<DuplicateAdapter.Row>()
            var groups: List<DuplicateGroup> = emptyList()
            var subtitleSummary = ""

            when (activeMode) {
                MODE_FOLDERS -> {
                    val dirSnap = folderMapDir
                    val (totalBytes, nodes) = StorageAnalyzerEngine.scanFolderMap(
                        context = ctx,
                        dir = dirSnap,
                        blocksPath = { act.blocksBrowserPath(it) }
                    )
                    for (n in nodes) {
                        rows.add(
                            DuplicateAdapter.Row.Single(
                                title = n.title,
                                subtitle = n.subtitle,
                                path = n.path,
                                size = n.bytes,
                                badge = if (n.isDirectory) "DIR" else "FILE",
                                selectable = n.selectable,
                                autoSelectSafe = false
                            )
                        )
                    }
                    subtitleSummary = if (nodes.isEmpty()) {
                        emptyDetailMessage(MODE_FOLDERS)
                    } else {
                        "${FileUtils.formatSize(totalBytes)} total · ${nodes.size} items"
                    }
                }
                MODE_DUPLICATES -> {
                    groups = StorageAnalyzerEngine.scanDuplicates(
                        context = ctx,
                        cancelled = cancel
                    )
                    for (g in groups) {
                        rows.add(DuplicateAdapter.Row.Dup(g))
                    }
                    subtitleSummary = if (groups.isEmpty()) {
                        getString(R.string.analyzer_all_clear_title)
                    } else {
                        "${groups.size} duplicate sets · Select files one by one"
                    }
                }
                MODE_JUNK -> {
                    val safeList = StorageAnalyzerEngine.scanSafeClean(ctx, cancel)
                    cachedSafeCleanItems = safeList
                    var safeReclaim = 0L
                    for (s in safeList) {
                        rows.add(
                            DuplicateAdapter.Row.Single(
                                title = s.title,
                                subtitle = s.subtitle,
                                path = s.path,
                                size = s.bytes,
                                badge = if (s.isDirectory) "DIR" else "FILE",
                                selectable = true,
                                autoSelectSafe = s.safeAutoSelect
                            )
                        )
                        if (s.safeAutoSelect) safeReclaim += s.bytes
                    }
                    subtitleSummary = when {
                        rows.isEmpty() -> getString(R.string.analyzer_safe_clean_clear)
                        safeReclaim > 0L -> "${FileUtils.formatSize(safeReclaim)} auto-selected · ${rows.size} items"
                        else -> "${rows.size} items · Review before cleaning"
                    }
                }
                MODE_LARGE -> {
                    val big = Repo.large(ctx, 50L * 1024 * 1024, 300)
                    var reclaim = 0L
                    for (f in big) {
                        val where = FileUtils.folderLabel(f.path)?.takeIf { it.isNotBlank() }
                        val sub = listOfNotNull(where, f.formattedDate().takeIf { it.isNotBlank() })
                            .joinToString(" · ")
                        rows.add(
                            DuplicateAdapter.Row.Single(
                                title = f.name,
                                subtitle = sub,
                                path = f.path,
                                size = f.size,
                                selectable = true,
                                autoSelectSafe = false
                            )
                        )
                        reclaim += f.size
                    }
                    subtitleSummary = if (rows.isEmpty()) {
                        emptyDetailMessage(MODE_LARGE)
                    } else {
                        "${rows.size} files over 50 MB · ${FileUtils.formatSize(reclaim)}"
                    }
                }
                MODE_OLD -> {
                    val old = Repo.oldest(ctx, 365, 300)
                    var reclaim = 0L
                    for (f in old) {
                        val where = FileUtils.folderLabel(f.path)?.takeIf { it.isNotBlank() }
                        val sub = listOfNotNull(where, f.formattedDate().takeIf { it.isNotBlank() })
                            .joinToString(" · ")
                        rows.add(
                            DuplicateAdapter.Row.Single(
                                title = f.name,
                                subtitle = sub,
                                path = f.path,
                                size = f.size,
                                selectable = true,
                                autoSelectSafe = false
                            )
                        )
                        reclaim += f.size
                    }
                    subtitleSummary = if (rows.isEmpty()) {
                        emptyDetailMessage(MODE_OLD)
                    } else {
                        "${rows.size} files older than 1 year · ${FileUtils.formatSize(reclaim)}"
                    }
                }
            }

            if (cancel.get()) return@io

            act.runOnUiThread {
                if (!isAdded || !viewReady || myGen != generation || mode != activeMode) return@runOnUiThread
                view?.removeCallbacks(delayedSpinnerRunnable)
                progress.visibility = View.GONE
                renderPreparedDetail(PreparedDetail(rows, groups, subtitleSummary))
            }
        }
    }

    private fun categoryOfFilterTarget(row: DuplicateAdapter.Row): QuickFilter {
        val sampleName = when (row) {
            is DuplicateAdapter.Row.Dup -> row.group.files.firstOrNull()?.name.orEmpty()
            is DuplicateAdapter.Row.Single -> row.title
        }
        val ext = FileItem.extensionOf(sampleName)
        return when (FileUtils.categoryOfExtension(ext)) {
            Category.VIDEOS -> QuickFilter.VIDEOS
            Category.IMAGES -> QuickFilter.IMAGES
            Category.AUDIO -> QuickFilter.AUDIO
            Category.DOCUMENTS, Category.ARCHIVES -> QuickFilter.DOCS
            Category.APKS -> QuickFilter.APKS
            else -> QuickFilter.OTHER
        }
    }

    private fun matchesQuickFilter(row: DuplicateAdapter.Row, filter: QuickFilter): Boolean {
        if (filter == QuickFilter.ALL) return true
        return categoryOfFilterTarget(row) == filter
    }

    private fun rebuildQuickFilterBar() {
        if (!viewReady) return
        val supportsCategoryFilters = mode == MODE_DUPLICATES
        val supportsExpandAll = mode == MODE_DUPLICATES && adapter.hasDuplicateRows()

        if ((!supportsCategoryFilters && !supportsExpandAll) || allDetailRows.isEmpty()) {
            scrollDetailFilters.visibility = View.GONE
            layoutDetailFilters.removeAllViews()
            return
        }

        val counts = HashMap<QuickFilter, Int>()
        if (supportsCategoryFilters) {
            for (r in allDetailRows) {
                val qf = categoryOfFilterTarget(r)
                counts[qf] = (counts[qf] ?: 0) + 1
            }
        }
        val activeCategories = QuickFilter.entries.filter { it != QuickFilter.ALL && (counts[it] ?: 0) > 0 }
        val showCatPills = supportsCategoryFilters && activeCategories.size >= 2

        if (!showCatPills && !supportsExpandAll) {
            scrollDetailFilters.visibility = View.GONE
            layoutDetailFilters.removeAllViews()
            return
        }

        layoutDetailFilters.removeAllViews()
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val primaryBg = ThemeHelper.resolveColor(layoutDetailFilters, "colorSecondaryContainer", 0xFF4A4458.toInt())
        val primaryFg = ThemeHelper.resolveColor(layoutDetailFilters, "colorOnSecondaryContainer", 0xFFE8DEF8.toInt())
        val idleBg = ThemeHelper.resolveColor(layoutDetailFilters, "colorSurfaceContainerHighest", 0xFF36343B.toInt())
        val idleFg = ThemeHelper.resolveColor(layoutDetailFilters, "colorOnSurfaceVariant", 0xFFCAC4D0.toInt())

        fun makePill(label: String, selected: Boolean, onClick: () -> Unit): TextView {
            return TextView(ctx).apply {
                text = label
                textSize = 11.5f
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) primaryFg else idleFg)
                setPadding(
                    (11 * density).toInt(),
                    (5 * density).toInt(),
                    (11 * density).toInt(),
                    (5 * density).toInt()
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 100f * density
                    setColor(if (selected) primaryBg else idleBg)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }

        if (supportsExpandAll) {
            val allExpanded = adapter.areAllDuplicatesExpanded()
            val expLabel = if (allExpanded) "Collapse all" else "Expand all"
            val expPill = makePill(expLabel, !allExpanded) {
                adapter.setAllDuplicatesExpanded(!adapter.areAllDuplicatesExpanded())
                rebuildQuickFilterBar()
            }
            layoutDetailFilters.addView(
                expPill,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * density).toInt() }
            )
        }

        if (showCatPills) {
            val orderedFilters = listOf(QuickFilter.ALL) + activeCategories
            for (qf in orderedFilters) {
                val n = if (qf == QuickFilter.ALL) allDetailRows.size else (counts[qf] ?: 0)
                val pillText = "${qf.label} ($n)"
                val pill = makePill(pillText, activeFilter == qf) {
                    if (activeFilter != qf) {
                        activeFilter = qf
                        val filtered = if (qf == QuickFilter.ALL) {
                            allDetailRows.toList()
                        } else {
                            allDetailRows.filter { matchesQuickFilter(it, qf) }
                        }
                        adapter.submitFiltered(filtered)
                        rebuildQuickFilterBar()
                        refreshDetailSubtitleInPlace()
                    }
                }
                layoutDetailFilters.addView(
                    pill,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (6 * density).toInt() }
                )
            }
        }

        scrollDetailFilters.visibility = View.VISIBLE
    }

    private fun syncEmptyState(subtitle: String) {
        if (adapter.itemCount == 0) {
            if (mode == MODE_FOLDERS) {
                textEmptyTitle.text = getString(R.string.meta_folder_empty)
                textEmpty.visibility = View.GONE
            } else {
                val allClear = getString(R.string.analyzer_all_clear_title)
                textEmptyTitle.text = allClear
                val cleanSub = subtitle
                    .removePrefix("$allClear · ")
                    .removePrefix("$allClear - ")
                    .trim()
                if (cleanSub.isEmpty() || cleanSub.equals(allClear, ignoreCase = true)) {
                    val fallback = emptyDetailMessage(mode)
                    if (fallback.isEmpty() || fallback.equals(allClear, ignoreCase = true)) {
                        textEmpty.visibility = View.GONE
                    } else {
                        textEmpty.text = fallback
                        textEmpty.visibility = View.VISIBLE
                    }
                } else {
                    textEmpty.text = cleanSub
                    textEmpty.visibility = View.VISIBLE
                }
            }
            layoutEmpty.visibility = View.VISIBLE
        } else {
            layoutEmpty.visibility = View.GONE
        }
    }

    private fun pruneDeletedPathsInPlace(removed: Set<String>) {
        if (removed.isEmpty() || !viewReady) return
        StorageAnalyzerEngine.invalidateCache()

        val nextAll = ArrayList<DuplicateAdapter.Row>(allDetailRows.size)
        val nextGroups = ArrayList<DuplicateGroup>(currentGroups.size)

        for (row in allDetailRows) {
            when (row) {
                is DuplicateAdapter.Row.Dup -> {
                    val rem = row.group.files.filterNot { it.path in removed }
                    if (rem.size >= 2) {
                        val updatedGroup = row.group.copy(files = rem)
                        nextGroups.add(updatedGroup)
                        nextAll.add(DuplicateAdapter.Row.Dup(updatedGroup))
                    }
                }
                is DuplicateAdapter.Row.Single -> {
                    if (row.path !in removed) {
                        nextAll.add(row)
                    }
                }
            }
        }
        allDetailRows = nextAll
        currentGroups = nextGroups
        if (activeFilter != QuickFilter.ALL && allDetailRows.none { matchesQuickFilter(it, activeFilter) }) {
            activeFilter = QuickFilter.ALL
            adapter.submitFiltered(allDetailRows.toList())
        } else {
            adapter.prunePaths(removed)
        }
        rebuildQuickFilterBar()
        refreshDetailSubtitleInPlace()
    }

    private fun refreshDetailSubtitleInPlace() {
        val visible = adapter.currentRows()
        val summary = when (mode) {
            MODE_DUPLICATES -> {
                val dups = visible.filterIsInstance<DuplicateAdapter.Row.Dup>()
                if (dups.isEmpty()) {
                    emptyDetailMessage(MODE_DUPLICATES)
                } else {
                    "${dups.size} duplicate sets · Select files one by one"
                }
            }
            MODE_JUNK -> {
                val singles = visible.filterIsInstance<DuplicateAdapter.Row.Single>()
                if (singles.isEmpty()) {
                    emptyDetailMessage(MODE_JUNK)
                } else {
                    "${singles.size} safe items · ${FileUtils.formatSize(singles.sumOf { it.size })} reclaimable"
                }
            }
            else -> {
                val singles = visible.filterIsInstance<DuplicateAdapter.Row.Single>()
                if (singles.isEmpty()) {
                    emptyDetailMessage(mode)
                } else {
                    "${singles.size} items · ${FileUtils.formatSize(singles.sumOf { it.size })}"
                }
            }
        }
        currentSubtitle = summary
        syncEmptyState(summary)
        syncAnalyzerTopBar()
    }

    private fun onRowClick(row: DuplicateAdapter.Row) {
        val act = activity as? MainActivity ?: return
        when (row) {
            is DuplicateAdapter.Row.Dup -> {
                val chosen = row.group.files.firstOrNull() ?: return
                val f = File(chosen.path)
                if (f.exists()) act.onFileClicked(chosen)
            }
            is DuplicateAdapter.Row.Single -> {
                val f = File(row.path)
                if (f.isDirectory) {
                    if (mode != MODE_FOLDERS) {
                        returnModeBeforeFolderDrill = mode
                        folderDrillEntryRoot = f
                    }
                    folderMapDir = f
                    mode = MODE_FOLDERS
                    scanDetail()
                } else if (f.exists()) {
                    act.onFileClicked(FileItem.fromFile(f))
                }
            }
        }
    }

    private fun syncSelectionControls() {
        if (!viewReady || mode == MODE_OVERVIEW) return
        val (cleanCount, cleanBytes) = adapter.selectionStats()
        syncAnalyzerTopBar()

        val shouldShowActions = cleanCount > 0
        if (shouldShowActions) {
            cardSelHelpers.visibility = if (mode != MODE_DUPLICATES) View.VISIBLE else View.GONE
            btnClean.text = if (cleanBytes > 0L) {
                getString(R.string.analyzer_clean_contextual, cleanCount, FileUtils.formatSize(cleanBytes))
            } else {
                getString(R.string.analyzer_clean_count, cleanCount)
            }
            cleanVisible = true
            rowActions.visibility = View.VISIBLE
        } else {
            cleanVisible = false
            rowActions.visibility = View.GONE
        }
    }

    // --------------------------------------------------------- Clean & Shrink Actions

    private fun cleanSelected() {
        val act = activity as? MainActivity ?: return
        val selected = adapter.selectedPaths.toSet()
        if (selected.isEmpty()) return
        val (cleanCount, cleanBytes) = adapter.selectionStats()

        val zeroKeptSets = adapter.groupsWithZeroKeptCount()
        if (zeroKeptSets > 0) {
            val setWord = if (zeroKeptSets == 1) "1 set" else "$zeroKeptSets sets"
            DialogCard.confirm(
                context = act,
                title = "Delete all copies in $setWord?",
                body = "Every copy in $setWord is selected (${FileUtils.formatSize(cleanBytes)}). All selected copies will be deleted.",
                action = act.getString(R.string.action_delete),
                danger = true
            ) {
                executeCleanSelected(selected)
            }
            return
        }

        val hasManualRiskyRow = when (mode) {
            MODE_FOLDERS, MODE_LARGE -> true
            MODE_JUNK -> adapter.currentRows().any {
                it is DuplicateAdapter.Row.Single && selected.contains(it.path) && !it.autoSelectSafe
            }
            else -> false
        }
        if (hasManualRiskyRow) {
            val itemWord = if (cleanCount == 1) "1 item" else "$cleanCount items"
            val sizeNote = if (cleanBytes > 0L) " (${FileUtils.formatSize(cleanBytes)})" else ""
            DialogCard.confirm(
                context = act,
                title = "Delete $itemWord?",
                body = "$itemWord$sizeNote will be deleted.",
                action = act.getString(R.string.action_delete),
                danger = true
            ) {
                executeCleanSelected(selected)
            }
            return
        }

        executeCleanSelected(selected)
    }

    private fun executeCleanSelected(selected: Set<String>) {
        if (activity !is MainActivity) return
        val targets = ArrayList<CleanTarget>()
        for (row in adapter.currentRows()) {
            when (row) {
                is DuplicateAdapter.Row.Dup -> {
                    for (file in row.group.files) {
                        if (selected.contains(file.path)) {
                            targets.add(
                                CleanTarget(
                                    path = file.path,
                                    title = file.name,
                                    isDirectory = false,
                                    bytes = file.size.takeIf { it > 0L } ?: row.group.fileSize
                                )
                            )
                        }
                    }
                }
                is DuplicateAdapter.Row.Single -> {
                    if (selected.contains(row.path)) {
                        targets.add(
                            CleanTarget(
                                path = row.path,
                                title = row.title,
                                isDirectory = row.badge == "DIR",
                                bytes = row.size
                            )
                        )
                    }
                }
            }
        }
        if (targets.isEmpty()) return
        progress.visibility = View.VISIBLE
        btnClean.isEnabled = false
        trashCleanTargets(
            targets = targets,
            showTaskCard = false,
            zeroBytesMessage = { n -> "Deleted $n items" }
        ) { cleanedOriginals ->
            if (!isAdded || !viewReady) return@trashCleanTargets
            btnClean.isEnabled = true
            progress.visibility = View.GONE
            pruneDeletedPathsInPlace(cleanedOriginals)
            if (mode == MODE_JUNK && allDetailRows.isEmpty()) {
                switchToOverview()
            }
        }
    }

    companion object {
        const val MODE_OVERVIEW = "overview"
        const val MODE_FOLDERS = "folders"
        const val MODE_DUPLICATES = "duplicates"
        const val MODE_JUNK = "junk"
        const val MODE_LARGE = "large"
        const val MODE_OLD = "old"
    }
}

