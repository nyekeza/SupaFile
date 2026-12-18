package com.supafile.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.ActionMode
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.supafile.app.R
import com.supafile.app.engine.DocSearch
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.engine.ReadingHub
import com.supafile.app.ui.DocStylizer.UiDocBlock
import com.supafile.app.ui.OfficeTableRenderer.OfficeTableGridView
import com.supafile.app.ui.OfficeTableRenderer.PreparedTable
import com.supafile.app.ui.OfficeTableRenderer.SearchLeaf
import com.supafile.app.ui.OfficeTableRenderer.TableCellHighlight
import com.supafile.app.ui.OfficeTableRenderer.TableHorizontalScrollView
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Built-in reader and plain-text editor for Office documents, spreadsheets, slides, EPUB,
 * Markdown, CSV/TSV, code, and UTF-8 text. Streams the first viewport immediately while
 * preparing full prose and table layouts off the UI thread.
 */
class TextActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private lateinit var item: FileItem
    private var writeBackUri: android.net.Uri? = null

    private lateinit var cardReaderPage: FrameLayout
    private lateinit var blocksContainer: LinearLayout
    private lateinit var bodyWrapView: TextView
    private lateinit var editView: EditText
    private lateinit var zoomHost: FrameLayout
    private lateinit var scroller: ScrollView
    private lateinit var pagePill: TextView
    private var fastScroller: FastScroller? = null
    private var textFastScroller: FastScroller? = null

    private lateinit var chrome: ViewerChrome
    private lateinit var searchBar: ViewerChrome.SearchController
    private var btnSearch: MaterialButton? = null
    private var btnEditSave: MaterialButton? = null
    private var btnShare: MaterialButton? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var chromeTopClearancePx: Int = 0

    private var rawContent: String = ""
    private var textPageStarts = IntArray(0)
    private var textPage = 0
    private var restoreTextPage = 0
    private var textList: RecyclerView? = null
    private var textListAdapter: TextListAdapter? = null
    private var textStream = ""
    private var textSections: List<RenderedTextSection> = emptyList()
    private lateinit var zoomContent: FrameLayout
    private var textPageHits: List<Int> = emptyList()
    private var textPageHitIndex = -1
    private var textPageQuery = ""
    private val inTextPages: Boolean get() = textPageStarts.isNotEmpty() && !editing
    private var richStructuredBlocks: List<DocSearch.DocBlock>? = null
    private var isPreviewRender: Boolean = false
    private var usingTableBlocksMode: Boolean = false
    private var usingPaginatedOfficeMode: Boolean = false
    private var usingSpreadsheetMode: Boolean = false
    private var officePageViews: ArrayList<View> = ArrayList()
    private var totalOfficePageCount: Int = 0
    private var lastLaidOutHostWidth: Int = 0
    private var textSelectionModeActive: Boolean = false
    private var loaded: Boolean = false
    private var attachedPrewarm: PrewarmEntry? = null
    private var editing: Boolean = false
    private var canEditFile: Boolean = false
    private var isCodeOrConfig: Boolean = false
    private var isLogFile: Boolean = false
    private var vaultMode: Boolean = false
    private var vaultTempPath: String? = null

    private sealed class PreparedBlock {
        data class Prose(val styled: SpannableStringBuilder, val plain: String) : PreparedBlock()
        data class CodeBox(val rawText: String) : PreparedBlock()
        data class Table(val title: String?, val prepared: PreparedTable) : PreparedBlock()
    }

    private sealed class PreparedDocument {
        abstract val measuredHostWidth: Int

        data class Empty(override val measuredHostWidth: Int) : PreparedDocument()

        data class PlainText(
            override val measuredHostWidth: Int,
            val styled: SpannableStringBuilder,
            val plain: String
        ) : PreparedDocument()

        data class BlockPages(
            override val measuredHostWidth: Int,
            val pages: List<List<PreparedBlock>>,
            val paginatedCards: Boolean,
            val spreadsheetMode: Boolean,
            val extLower: String,
            val colorPrimary: Int
        ) : PreparedDocument()
    }

    private var activeBlockDoc: PreparedDocument.BlockPages? = null
    private var nextPageIndexToMount: Int = 0
    private var activeLeavesAccumulator: ArrayList<SearchLeaf> = ArrayList()
    private val incrementalMountRunnable = object : Runnable {
        override fun run() {
            val doc = activeBlockDoc ?: return
            if (isDestroyed || isFinishing || editing) return
            if (nextPageIndexToMount < doc.pages.size) {
                mountPageRange(doc, nextPageIndexToMount, min(nextPageIndexToMount + INCREMENTAL_BATCH_PAGES, doc.pages.size))
                if (nextPageIndexToMount < doc.pages.size) {
                    mainHandler.post(this)
                } else {
                    fastScroller?.notifyScrolled(active = false)
                }
            }
        }
    }

    private class MatchBgSpan(color: Int) : BackgroundColorSpan(color)

    private sealed class ResolvedHit {
        data class TextHit(
            val view: TextView,
            val start: Int,
            val end: Int,
            val parentHScroll: HorizontalScrollView?
        ) : ResolvedHit()

        data class GridHit(
            val view: OfficeTableGridView,
            val highlight: TableCellHighlight,
            val parentHScroll: HorizontalScrollView?
        ) : ResolvedHit()
    }

    private val searchGeneration = AtomicInteger(0)
    private var pendingSearchQuery: String = ""
    private val pendingSearchRunnable = Runnable { executeFindQueryNow(pendingSearchQuery, scrollToCurrent = true) }
    private var searchableLeaves: List<SearchLeaf> = emptyList()
    private var resolvedHits: List<ResolvedHit> = emptyList()
    private val highlightedTextViews = HashSet<TextView>()
    private val highlightedGridViews = HashSet<OfficeTableGridView>()
    private var activeMatchSpan: MatchBgSpan? = null
    private var activeMatchSpanView: TextView? = null
    private var activeMatchIndex: Int = -1
    private val renderGeneration = AtomicInteger(0)
    private val paintedGeneration = AtomicInteger(0)

    private var zoomFrame: ZoomableViewportFrame? = null
    private var resetZoomFn: (() -> Unit)? = null

    private fun hasUnsavedChanges(): Boolean =
        editing && editView.text?.toString().orEmpty() != rawContent

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        ThemeHelper.applyTheme(this, prefs)
        super.onCreate(savedInstanceState)
        vaultMode = intent.getBooleanExtra(EXTRA_VAULT_MODE, false)
        if (vaultMode) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContentView(R.layout.activity_text_viewer)
        ThemeHelper.applySystemBars(this, prefs)

        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val vaultDisplayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)
        writeBackUri = intent.getStringExtra(ExternalOpen.EXTRA_WRITEBACK_URI)
            ?.takeIf { it.isNotEmpty() }
            ?.let { android.net.Uri.parse(it) }
        if (vaultMode) vaultTempPath = path
        val diskFile = File(path)
        if (path.isEmpty() || !diskFile.exists()) {
            finish()
            return
        }
        val baseItem = FileItem.fromFile(diskFile)
        val cleanName = vaultDisplayName?.takeIf { it.isNotBlank() }
            ?: FileOps.parseNativeTrashName(diskFile.name)?.second
        item = if (cleanName != null) {
            baseItem.copy(name = cleanName, extension = FileItem.extensionOf(cleanName))
        } else {
            baseItem
        }

        val density = resources.displayMetrics.density
        chromeTopClearancePx = (78f * density).roundToInt()

        val root = findViewById<ViewGroup>(R.id.text_root)
        cardReaderPage = findViewById(R.id.card_reader_page)
        blocksContainer = findViewById(R.id.blocks_container)
        bodyWrapView = findViewById(R.id.text_body)
        SelectionActions.protectVault(bodyWrapView, vaultMode)
        editView = findViewById(R.id.edit_body)
        zoomHost = findViewById(R.id.zoom_viewport_host)
        scroller = findViewById(R.id.text_scroll)
        attachZoomViewport()
        pagePill = ViewerChrome.attachPagePill(zoomHost) {
            val totalPages = max(totalOfficePageCount, officePageViews.size)
            ViewerChrome.showJumpToPageDialog(this, totalPages) { pageIdx ->
                flushPendingPagesNow()
                val targetPage = officePageViews.getOrNull(pageIdx) ?: return@showJumpToPageDialog
                var y = 0
                var cur: View? = targetPage
                while (cur != null && cur !== scroller) {
                    y += cur.top
                    cur = cur.parent as? View
                }
                scroller.smoothScrollTo(0, (y - scroller.paddingTop).coerceAtLeast(0))
                scroller.postDelayed({ updateOfficePageIndicator() }, 180L)
            }
        }
        fastScroller = FastScroller.attachToScrollView(zoomHost, scroller) {
            loaded && !editing && !inTextPages
        }
        scroller.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            val dy = scrollY - oldScrollY
            fastScroller?.notifyScrolled(active = dy != 0)
            if (usingPaginatedOfficeMode) updateOfficePageIndicator()
            if (::chrome.isInitialized) {
                if (dy != 0 || scrollY <= (8f * density).toInt()) {
                    chrome.onContentScrolled(
                        deltaPx = dy,
                        atStart = scrollY <= (8f * density).toInt()
                    )
                }
            }
        }
        zoomHost.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val w = right - left
            if (w > 0 && abs(w - lastLaidOutHostWidth) > 6) {
                val hadPrev = lastLaidOutHostWidth > 0
                lastLaidOutHostWidth = w
                if (hadPrev && loaded && !editing && usingTableBlocksMode) {
                    renderReadBody()
                }
            }
        }

        val extLower = item.extension.lowercase(Locale.ROOT)
        val isRichDoc = extLower in RICH_DOC_EXTENSIONS
        isLogFile = extLower == "log"
        isCodeOrConfig = !isRichDoc && (extLower in CODE_EXTENSIONS ||
            (item.name.startsWith(".") && extLower != "txt" && extLower != "md"))

        val size = diskFile.length()
        val inTempCache = diskFile.absolutePath.startsWith(cacheDir.absolutePath)
        canEditFile = !vaultMode && !TrashViewerActions.contains(this, item) && !isRichDoc && size <= EDIT_MAX_BYTES &&
            (writeBackUri != null || (!inTempCache && (diskFile.canWrite() || diskFile.parentFile?.canWrite() == true)))

        chrome = ViewerChrome.attach(this, root, item.name)
        chrome.attachDocumentStatusScrim(root)
        chrome.pinVisibleWhen = { searchBar.isOpen || editing }
        searchBar = chrome.attachSearchBar(
            hint = getString(R.string.reader_find_hint),
            closeDesc = getString(R.string.action_close),
            prevDesc = getString(R.string.reader_prev_match),
            nextDesc = getString(R.string.reader_next_match),
            onQueryChanged = { scheduleFindQuery(it) },
            onSubmit = { q ->
                mainHandler.removeCallbacks(pendingSearchRunnable)
                executeFindQueryNow(q, scrollToCurrent = true)
            },
            onStep = { stepMatch(it) },
            onClosed = {
                mainHandler.removeCallbacks(pendingSearchRunnable)
                searchGeneration.incrementAndGet()
                clearAllMatchHighlights()
            },
            onOpenedWithExistingQuery = { executeFindQueryNow(it, scrollToCurrent = true) }
        )
        chrome.onBack { attemptBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = attemptBack()
        })

        btnSearch = chrome.action(R.drawable.ic_search, getString(R.string.reader_find_hint)) {
            if (!loaded || editing) return@action
            searchBar.setOpen(true)
        }
        if (canEditFile) {
            btnEditSave = chrome.action(R.drawable.ic_edit, getString(R.string.action_edit_text)) {
                if (!loaded) return@action
                if (!editing) enterEditMode(null) else saveEdits()
            }
        }
        if (!vaultMode && TrashViewerActions.contains(this, item)) {
            TrashViewerActions.attach(chrome, this, item)
        } else {
            btnShare = chrome.shareAction(vaultMode) { item }
            chrome.action(R.drawable.ic_more, getString(R.string.action_more)) {
                ViewerChrome.showDocumentMoreMenu(this, item, vaultMode)
            }
        }

        configureBaseTypography()
        applySurfaceBackdrop(paginatedOffice = extLower in PAGINATED_CARD_EXTENSIONS)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(0, 0, 0, bars.bottom)
            val wantedTopClearance = sysBars.top + (68f * density).roundToInt()
            if (chromeTopClearancePx != wantedTopClearance) {
                chromeTopClearancePx = wantedTopClearance
                fastScroller?.setTrackInsets(wantedTopClearance, (56f * density).toInt())
                textFastScroller?.setTrackInsets(wantedTopClearance, (56f * density).toInt())
                textList?.let { it.setPadding(it.paddingLeft, wantedTopClearance, it.paddingRight, it.paddingBottom) }
                applySurfaceBackdrop(paginatedOffice = usingPaginatedOfficeMode)
            }
            insets
        }

        restoreTextPage = savedInstanceState?.getInt(STATE_TEXT_PAGE, 0) ?: 0
        val pendingScroll = savedInstanceState?.getInt(STATE_SCROLL, 0)
            ?: if (!vaultMode) ReadingHub.getProgress(this, diskFile.absolutePath)?.position ?: 0 else 0
        val restoreEditing = savedInstanceState?.getBoolean(STATE_EDITING, false) == true
        val restoreDraft = savedInstanceState?.getString(STATE_DRAFT)
        var initialPositionApplied = false

        if (isRichDoc && size > RICH_DOC_MAX_BYTES) {
            bodyWrapView.text = getString(R.string.text_viewer_too_big, FileUtils.formatSize(size))
            applyWrapVisibility()
        } else {
            attachOrStartPrewarm(
                file = diskFile,
                extLower = extLower,
                onPreview = { previewBlocks ->
                    if (isDestroyed || isFinishing || loaded) return@attachOrStartPrewarm
                    richStructuredBlocks = previewBlocks
                    rawContent = ""
                    loaded = true
                    isPreviewRender = true
                    renderReadBody(preserveScrollOnUpgrade = false) {
                        if (!initialPositionApplied) {
                            initialPositionApplied = true
                            if (pendingScroll > 0) {
                                scroller.post { scroller.scrollTo(0, pendingScroll) }
                            }
                        }
                    }
                },
                onComplete = { fullBlocks, plainDecoded ->
                    if (isDestroyed || isFinishing) return@attachOrStartPrewarm
                    val upgradingFromPreview = isPreviewRender
                    if (isRichDoc && fullBlocks == null && plainDecoded.isEmpty()) {
                        if (upgradingFromPreview) {
                            // Do not replace a useful preview with an empty failed parse.
                            isPreviewRender = false
                            android.widget.Toast.makeText(this, R.string.text_viewer_unavailable, android.widget.Toast.LENGTH_LONG).show()
                        } else {
                            bodyWrapView.text = getString(R.string.text_viewer_unavailable)
                            applyWrapVisibility()
                        }
                        return@attachOrStartPrewarm
                    }
                    richStructuredBlocks = fullBlocks
                    rawContent = plainDecoded
                    loaded = true
                    isPreviewRender = false
                    renderReadBody(preserveScrollOnUpgrade = upgradingFromPreview) {
                        if (restoreEditing && canEditFile && !editing) {
                            enterEditMode(restoreDraft)
                        }
                        if (!initialPositionApplied) {
                            initialPositionApplied = true
                            scroller.post {
                                if (pendingScroll > 0 && !inTextPages) scroller.scrollTo(0, pendingScroll)
                                fastScroller?.showBriefly()
                            }
                        } else {
                            scroller.post { fastScroller?.notifyScrolled(active = false) }
                        }
                    }
                }
            )
        }
    }

    private fun resolvedTypeface(): Typeface =
        if (isCodeOrConfig || isLogFile) Typeface.MONOSPACE else Typeface.SANS_SERIF

    private fun readerFontSp(): Float = when (item.extension.lowercase(Locale.ROOT)) {
        "md", "markdown", "txt" -> 16f
        else -> 15f
    }

    private fun configureBaseTypography() {
        val sp = readerFontSp()
        val face = resolvedTypeface()
        bodyWrapView.typeface = face
        editView.typeface = face
        bodyWrapView.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        editView.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (sp > 15f) {
            val extra = 6f * resources.displayMetrics.density
            bodyWrapView.setLineSpacing(extra, 1f)
            editView.setLineSpacing(extra, 1f)
            bodyWrapView.setTextColor(0xFF1E293B.toInt())
            editView.setTextColor(0xFF1E293B.toInt())
        }
    }

    override fun onActionModeStarted(mode: ActionMode?) {
        super.onActionModeStarted(mode)
        textSelectionModeActive = true
    }

    override fun onActionModeFinished(mode: ActionMode?) {
        textSelectionModeActive = false
        super.onActionModeFinished(mode)
    }

    private fun isAnyTextSelected(): Boolean {
        if (textSelectionModeActive) return true
        return hasSelectionRecursive(zoomContent)
    }

    private fun hasSelectionRecursive(v: View): Boolean {
        if (v is TextView && v.hasSelection()) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                if (hasSelectionRecursive(v.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun updateOfficePageIndicator() {
        val pages = officePageViews
        val total = max(totalOfficePageCount, pages.size)
        if (!usingPaginatedOfficeMode || editing || pages.isEmpty() || total <= 0) {
            if (::pagePill.isInitialized && pagePill.visibility != View.GONE) {
                pagePill.visibility = View.GONE
            }
            return
        }
        val cur = if (pages.size >= total && !scroller.canScrollVertically(1) && scroller.scrollY > 0) {
            total - 1
        } else {
            val viewCenterY = scroller.scrollY + scroller.height / 2
            var bestIdx = 0
            var bestDist = Int.MAX_VALUE
            for (i in pages.indices) {
                val pView = pages[i]
                var topInScroller = 0
                var curV: View? = pView
                while (curV != null && curV !== scroller) {
                    topInScroller += curV.top
                    curV = curV.parent as? View
                }
                val mid = topInScroller + pView.height / 2
                val dist = abs(mid - viewCenterY)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
            bestIdx
        }
        pagePill.text = "${cur + 1} / $total"
        if (pagePill.visibility != View.VISIBLE) pagePill.visibility = View.VISIBLE
    }

    private fun applySurfaceBackdrop(paginatedOffice: Boolean) {
        val density = resources.displayMetrics.density
        val dp = { v: Float -> (v * density).roundToInt() }
        val topPad = chromeTopClearancePx.coerceAtLeast(dp(76f))
        zoomHost.setBackgroundColor(Color.WHITE)
        zoomFrame?.setBackgroundColor(Color.WHITE)
        scroller.setBackgroundColor(Color.WHITE)
        cardReaderPage.setBackgroundColor(Color.WHITE)
        if (paginatedOffice && !editing) {
            scroller.setPadding(0, topPad, 0, dp(76f))
            blocksContainer.setPadding(0, 0, 0, 0)
        } else if (usingSpreadsheetMode && !editing) {
            scroller.setPadding(0, topPad, 0, dp(56f))
            blocksContainer.setPadding(0, dp(4f), 0, dp(8f))
        } else {
            scroller.setPadding(dp(10f), topPad, dp(10f), dp(56f))
            blocksContainer.setPadding(dp(2f), dp(4f), dp(2f), dp(4f))
        }
    }

    private fun effectiveHostWidthPx(dm: DisplayMetrics): Int {
        val minValid = (180f * dm.density).roundToInt()
        return zoomHost.width.takeIf { it > minValid } ?: dm.widthPixels
    }

    private fun computeInnerBlockContentWidth(
        hostW: Int,
        density: Float,
        inPaginatedCard: Boolean,
        spreadsheetMode: Boolean
    ): Int {
        val dp = { v: Float -> (v * density).roundToInt() }
        val totalHorizPadding = when {
            inPaginatedCard -> dp(24f)
            spreadsheetMode -> dp(20f)
            else -> dp(24f)
        }
        return (hostW - totalHorizPadding).coerceAtLeast(dp(200f))
    }

    private fun applyWrapVisibility() {
        if (editing) {
            applySurfaceBackdrop(paginatedOffice = false)
            blocksContainer.visibility = View.GONE
            bodyWrapView.visibility = View.GONE
            editView.visibility = View.VISIBLE
            if (::pagePill.isInitialized) pagePill.visibility = View.GONE
            resetZoomFn?.invoke()
            return
        }
        editView.visibility = View.GONE
        if (usingTableBlocksMode) {
            applySurfaceBackdrop(paginatedOffice = usingPaginatedOfficeMode)
            blocksContainer.visibility = View.VISIBLE
            bodyWrapView.visibility = View.GONE
            updateOfficePageIndicator()
            return
        }
        applySurfaceBackdrop(paginatedOffice = false)
        if (::pagePill.isInitialized) pagePill.visibility = View.GONE
        blocksContainer.visibility = View.GONE
        bodyWrapView.visibility = View.VISIBLE
    }

    private fun resolvePaperHeadingColor(): Int {
        val raw = ThemeHelper.resolveColor(this, "colorPrimary")
        return if (ColorUtils.calculateLuminance(raw) > 0.36) {
            ColorUtils.blendARGB(raw, 0xFF0F172A.toInt(), 0.45f)
        } else {
            raw
        }
    }

    private fun cancelIncrementalMount() {
        mainHandler.removeCallbacks(incrementalMountRunnable)
        activeBlockDoc = null
        nextPageIndexToMount = 0
    }

    private fun flushPendingPagesNow() {
        val doc = activeBlockDoc ?: return
        mainHandler.removeCallbacks(incrementalMountRunnable)
        if (nextPageIndexToMount < doc.pages.size) {
            mountPageRange(doc, nextPageIndexToMount, doc.pages.size)
        }
    }

    private fun renderReadBody(
        preserveScrollOnUpgrade: Boolean = false,
        onPainted: (() -> Unit)? = null
    ) {
        if (!loaded) return
        val gen = renderGeneration.incrementAndGet()
        val isStage1Preview = isPreviewRender
        val contentSnapshot = rawContent
        val richBlocksSnap = richStructuredBlocks

        if (contentSnapshot.isEmpty() && richBlocksSnap.isNullOrEmpty()) {
            textPageStarts = IntArray(0)
            textList?.visibility = View.GONE
            textFastScroller?.hideImmediate()
            scroller.visibility = View.VISIBLE
            paintedGeneration.set(gen)
            cancelIncrementalMount()
            usingTableBlocksMode = false
            usingPaginatedOfficeMode = false
            usingSpreadsheetMode = false
            officePageViews.clear()
            totalOfficePageCount = 0
            searchableLeaves = emptyList()
            clearAllMatchHighlights()
            bodyWrapView.text = getString(R.string.text_viewer_empty)
            applyWrapVisibility()
            onPainted?.invoke()
            return
        }

        val extForPages = item.extension.lowercase(Locale.ROOT)
        if (extForPages !in RICH_DOC_EXTENSIONS && TextPageRanges.needsPaging(contentSnapshot)) {
            showContinuousText(contentSnapshot, extForPages, gen, onPainted)
            return
        }
        textPageStarts = IntArray(0)
        textList?.visibility = View.GONE
        textFastScroller?.hideImmediate()
        scroller.visibility = View.VISIBLE

        val dm = resources.displayMetrics
        val hostW = effectiveHostWidthPx(dm)
        lastLaidOutHostWidth = hostW

        val extLower = item.extension.lowercase(Locale.ROOT)
        val isOfficeDocNow = extLower in RICH_DOC_EXTENSIONS
        val isSpreadsheetExt = extLower in SPREADSHEET_EXTENSIONS
        val isCsvOrTsv = (extLower == "csv" || extLower == "tsv") && contentSnapshot.length <= 320_000
        val isMarkdownFile = extLower == "md" || extLower == "markdown"
        val styleMarkdownish = !isCodeOrConfig && !isLogFile &&
            (isMarkdownFile || extLower in RICH_DOC_EXTENSIONS || (extLower == "txt" && contentSnapshot.contains("```")))
        val styleLogs = isLogFile
        val face = resolvedTypeface()
        val fontSp = readerFontSp()

        val colorPrimary = resolvePaperHeadingColor()
        val colorMuted = 0xFF64748B.toInt()
        val colorError = 0xFFDC2626.toInt()
        val colorWarn = 0xFFB45309.toInt()
        val colorCodeBg = 0xFFF1F5F9.toInt()
        val queryNow = if (searchBar.isOpen) searchBar.query else ""

        fun isStale(): Boolean = if (isStage1Preview) {
            paintedGeneration.get() >= gen
        } else {
            gen != renderGeneration.get()
        }

        AppExecutors.viewer {
            if (isStale()) return@viewer

            val prepared: PreparedDocument = if (isOfficeDocNow) {
                val baseOfficeBlocks = richBlocksSnap?.takeIf { it.isNotEmpty() }
                    ?: listOf(DocSearch.DocBlock.Prose(contentSnapshot))

                val pagesUi: List<List<UiDocBlock>>
                val paginatedCards: Boolean
                val spreadsheetMode: Boolean
                if (isSpreadsheetExt) {
                    val continuous = ArrayList<UiDocBlock>()
                    for (b in baseOfficeBlocks) {
                        when (b) {
                            is DocSearch.DocBlock.Table -> if (b.rows.isNotEmpty()) {
                                continuous.add(UiDocBlock.Table(b))
                            }
                            is DocSearch.DocBlock.Prose -> if (b.text.isNotBlank()) {
                                continuous.add(UiDocBlock.Prose(b.text))
                            }
                            DocSearch.DocBlock.PageBreak -> Unit
                        }
                    }
                    if (continuous.isEmpty()) continuous.add(UiDocBlock.Prose(contentSnapshot))
                    pagesUi = continuous.map { listOf(it) }
                    paginatedCards = false
                    spreadsheetMode = true
                } else {
                    val useCards = extLower in PAGINATED_CARD_EXTENSIONS
                    val sections = DocStylizer.splitOfficeSections(
                        blocks = baseOfficeBlocks,
                        splitCardsOnPageBreak = useCards
                    )
                    pagesUi = sections
                    paginatedCards = useCards && sections.size > 1
                    spreadsheetMode = false
                }

                val innerW = computeInnerBlockContentWidth(
                    hostW = hostW,
                    density = dm.density,
                    inPaginatedCard = paginatedCards,
                    spreadsheetMode = spreadsheetMode
                )

                // If nothing has painted yet and the document has many pages/sheets, emit the first
                // 2 pages immediately (< 2 ms) before styling pages 3..N!
                if (!isStage1Preview && paintedGeneration.get() == 0 && pagesUi.size > 3) {
                    val quickSlice = prepareUiPagesOffThread(
                        pages = pagesUi.subList(0, INITIAL_MOUNT_PAGES),
                        dm = dm,
                        innerWidthPx = innerW,
                        fontSp = fontSp,
                        face = face,
                        colorPrimary = colorPrimary,
                        colorMuted = colorMuted,
                        colorError = colorError,
                        colorWarn = colorWarn,
                        colorCodeBg = colorCodeBg,
                        isStale = ::isStale
                    )
                    if (quickSlice != null) {
                        val quickDoc = PreparedDocument.BlockPages(
                            measuredHostWidth = hostW,
                            pages = quickSlice,
                            paginatedCards = paginatedCards,
                            spreadsheetMode = spreadsheetMode,
                            extLower = extLower,
                            colorPrimary = colorPrimary
                        )
                        val expectedTotal = if (paginatedCards) pagesUi.size else 0
                        runOnUiThread {
                            if (!isDestroyed && !isFinishing && paintedGeneration.get() == 0) {
                                applyPreparedDocumentOnUi(quickDoc, INITIAL_MOUNT_PAGES)
                                if (expectedTotal > 0) {
                                    totalOfficePageCount = expectedTotal
                                    updateOfficePageIndicator()
                                }
                            }
                        }
                    }
                }

                val preparedPages = prepareUiPagesOffThread(
                    pages = pagesUi,
                    dm = dm,
                    innerWidthPx = innerW,
                    fontSp = fontSp,
                    face = face,
                    colorPrimary = colorPrimary,
                    colorMuted = colorMuted,
                    colorError = colorError,
                    colorWarn = colorWarn,
                    colorCodeBg = colorCodeBg,
                    isStale = ::isStale
                ) ?: return@viewer

                PreparedDocument.BlockPages(
                    measuredHostWidth = hostW,
                    pages = preparedPages,
                    paginatedCards = paginatedCards,
                    spreadsheetMode = spreadsheetMode,
                    extLower = extLower,
                    colorPrimary = colorPrimary
                )
            } else {
                val nonOfficeBlocks: List<UiDocBlock>? = when {
                    isCsvOrTsv -> DocStylizer.parseCsvBlocks(contentSnapshot, if (extLower == "tsv") '\t' else ',')
                        ?.mapNotNull { b -> if (b is DocSearch.DocBlock.Table) UiDocBlock.Table(b) else null }
                    styleMarkdownish && contentSnapshot.length <= 260_000 &&
                        !DocStylizer.isStyleTooDense(contentSnapshot) &&
                        (contentSnapshot.contains('|') || contentSnapshot.contains("```")) ->
                        DocStylizer.parseMarkdownUiBlocks(contentSnapshot)
                    else -> null
                }

                if (!nonOfficeBlocks.isNullOrEmpty() &&
                    nonOfficeBlocks.any { it is UiDocBlock.Table || it is UiDocBlock.CodeBox }
                ) {
                    val innerW = computeInnerBlockContentWidth(
                        hostW = hostW,
                        density = dm.density,
                        inPaginatedCard = false,
                        spreadsheetMode = isCsvOrTsv
                    )
                    val preparedPages = prepareUiPagesOffThread(
                        pages = nonOfficeBlocks.map { listOf(it) },
                        dm = dm,
                        innerWidthPx = innerW,
                        fontSp = fontSp,
                        face = face,
                        colorPrimary = colorPrimary,
                        colorMuted = colorMuted,
                        colorError = colorError,
                        colorWarn = colorWarn,
                        colorCodeBg = colorCodeBg,
                        isStale = ::isStale
                    ) ?: return@viewer

                    PreparedDocument.BlockPages(
                        measuredHostWidth = hostW,
                        pages = preparedPages,
                        paginatedCards = false,
                        spreadsheetMode = isCsvOrTsv,
                        extLower = extLower,
                        colorPrimary = colorPrimary
                    )
                } else {
                    val built = DocStylizer.buildStyledDocument(
                        raw = contentSnapshot,
                        styleProse = styleMarkdownish,
                        styleLogs = styleLogs,
                        colorPrimary = colorPrimary,
                        colorMuted = colorMuted,
                        colorError = colorError,
                        colorWarn = colorWarn,
                        colorCodeBg = colorCodeBg
                    )
                    PreparedDocument.PlainText(
                        measuredHostWidth = hostW,
                        styled = built,
                        plain = built.toString()
                    )
                }
            }

            if (isStale()) return@viewer

            runOnUiThread {
                if (isDestroyed || isFinishing || gen < paintedGeneration.get()) return@runOnUiThread
                if (!isStage1Preview && gen != renderGeneration.get()) return@runOnUiThread
                val alreadyPaintedEarlier = paintedGeneration.get() > 0 || officePageViews.isNotEmpty() || blocksContainer.childCount > 0
                paintedGeneration.set(gen)
                val keepScroll = preserveScrollOnUpgrade || alreadyPaintedEarlier
                val savedScrollY = if (keepScroll) scroller.scrollY else 0
                val prevMountedCount = officePageViews.size
                applyPreparedDocumentOnUi(
                    prepared = prepared,
                    minInitialPages = if (keepScroll) prevMountedCount.coerceIn(2, 6) else INITIAL_MOUNT_PAGES
                )
                if (keepScroll && savedScrollY > 0) {
                    scroller.scrollTo(0, savedScrollY)
                }
                if (queryNow.isNotEmpty()) {
                    executeFindQueryNow(queryNow, scrollToCurrent = false)
                }
                onPainted?.invoke()
            }
        }
    }

    private data class RenderedTextSection(val styled: SpannableStringBuilder, val code: Boolean)

    /** Render on the viewer worker, and recycle views instead of laying out the entire file. */
    private fun showContinuousText(text: String, extension: String, generation: Int, onPainted: (() -> Unit)?) {
        cancelIncrementalMount()
        clearAllMatchHighlights()
        usingTableBlocksMode = false
        usingPaginatedOfficeMode = false
        usingSpreadsheetMode = false
        val markdown = extension == "md" || extension == "markdown" ||
            (extension == "txt" && (text.contains("```") || text.contains("~~~")))
        val primary = resolvePaperHeadingColor()
        AppExecutors.viewer {
            val sections = ArrayList<RenderedTextSection>()
            val starts = ArrayList<Int>()
            val joined = StringBuilder()
            for (part in MarkdownSections.split(text, markdown)) {
                if (generation != renderGeneration.get()) return@viewer
                val styled = DocStylizer.buildStyledDocument(
                    raw = part.text, styleProse = markdown && !part.code,
                    styleLogs = isLogFile && !part.code, colorPrimary = primary,
                    colorMuted = 0xFF64748B.toInt(), colorError = 0xFFDC2626.toInt(),
                    colorWarn = 0xFFB45309.toInt(), colorCodeBg = 0xFFF1F5F9.toInt()
                )
                starts.add(joined.length)
                joined.append(styled)
                sections.add(RenderedTextSection(styled, part.code))
            }
            runOnUiThread {
                if (isDestroyed || isFinishing || editing || generation != renderGeneration.get()) return@runOnUiThread
                if (sections.isEmpty()) {
                    textPageStarts = IntArray(0)
                    textList?.visibility = View.GONE
                    textFastScroller?.hideImmediate()
                    scroller.visibility = View.VISIBLE
                    bodyWrapView.text = text
                    applyWrapVisibility()
                    onPainted?.invoke()
                    return@runOnUiThread
                }
                textSections = sections
                textPageStarts = starts.toIntArray()
                textStream = joined.toString()
                textPageHits = emptyList()
                textPageHitIndex = -1
                textPageQuery = ""
                blocksContainer.removeAllViews()
                bodyWrapView.text = ""
                scroller.visibility = View.GONE
                fastScroller?.hideImmediate()
                if (textList == null) {
                    val density = resources.displayMetrics.density
                    textList = RecyclerView(this).apply {
                        layoutManager = LinearLayoutManager(this@TextActivity)
                        setBackgroundColor(Color.WHITE)
                        clipToPadding = false
                        setPadding((18 * density).toInt(), chromeTopClearancePx, (18 * density).toInt(), (56 * density).toInt())
                        overScrollMode = View.OVER_SCROLL_NEVER
                        isVerticalScrollBarEnabled = false
                        addOnScrollListener(object : RecyclerView.OnScrollListener() {
                            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                                textFastScroller?.notifyScrolled(active = dy != 0)
                                if (dy != 0 && ::chrome.isInitialized) {
                                    chrome.onContentScrolled(dy, !recyclerView.canScrollVertically(-1))
                                }
                            }
                        })
                    }
                    zoomContent.addView(textList, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    textFastScroller = FastScroller.attachDocument(zoomHost, stateProvider = {
                        val rv = textList
                        if (rv == null || rv.visibility != View.VISIBLE || editing) null else {
                            val range = rv.computeVerticalScrollRange() - rv.computeVerticalScrollExtent()
                            FastScroller.ScrollState(range > 0, if (range > 0) (rv.computeVerticalScrollOffset().toFloat() / range).coerceIn(0f, 1f) else 0f)
                        }
                    }, onScrubFraction = { fraction ->
                        val rv = textList
                        val count = textSections.size
                        if (rv != null && count > 0) {
                            if (count == 1) {
                                val range = (rv.computeVerticalScrollRange() - rv.computeVerticalScrollExtent()).coerceAtLeast(0)
                                rv.scrollBy(0, (fraction * range).roundToInt() - rv.computeVerticalScrollOffset())
                            } else {
                                val target = (fraction * (count - 1)).roundToInt().coerceIn(0, count - 1)
                                (rv.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(target, 0)
                                if (fraction >= 0.999f) rv.post { rv.scrollBy(0, rv.computeVerticalScrollRange()) }
                            }
                        }
                        "${(fraction * 100f).roundToInt()}%"
                    }).also { it.setTrackInsets(chromeTopClearancePx, (56f * density).toInt()) }
                }
                textListAdapter = TextListAdapter()
                textList?.adapter = textListAdapter
                textList?.visibility = View.VISIBLE
                textFastScroller?.showBriefly()
                (textList?.layoutManager as? LinearLayoutManager)?.scrollToPosition(restoreTextPage.coerceIn(0, sections.lastIndex))
                if (searchBar.isOpen && searchBar.query.isNotEmpty()) executeFindQueryNow(searchBar.query, false)
                paintedGeneration.set(generation)
                onPainted?.invoke()
            }
        }
    }

    private inner class TextListAdapter : RecyclerView.Adapter<TextListAdapter.Holder>() {
        inner class Holder(val tv: TextView, val codeScroll: TableHorizontalScrollView?) :
            RecyclerView.ViewHolder(codeScroll ?: tv)

        override fun getItemCount(): Int = textSections.size
        override fun getItemViewType(position: Int): Int = if (textSections[position].code) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val density = resources.displayMetrics.density
            val tv = TextView(this@TextActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, readerFontSp())
                setTextColor(0xFF1E293B.toInt())
                setLineSpacing((if (readerFontSp() > 15f) 6f else 5f) * density, 1f)
                setTextIsSelectable(true)
            }
            SelectionActions.protectVault(tv, vaultMode)
            if (viewType == 0) {
                tv.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                return Holder(tv, null)
            }
            tv.setHorizontallyScrolling(true)
            val hs = TableHorizontalScrollView(this@TextActivity, ::isAnyTextSelected) { zoomFrame?.currentScale ?: 1f }.apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                isFillViewport = true
                isHorizontalScrollBarEnabled = true
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            return Holder(tv, hs)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val part = textSections[position]
            val tv = holder.tv
            tv.typeface = if (part.code || isCodeOrConfig || isLogFile) Typeface.MONOSPACE else Typeface.SANS_SERIF
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (part.code) (readerFontSp() - 1.2f).coerceIn(11f, 20f) else readerFontSp())
            val density = resources.displayMetrics.density
            tv.setLineSpacing((if (part.code) 3f else if (readerFontSp() > 15f) 6f else 5f) * density, 1f)
            holder.codeScroll?.let { hs ->
                val first = position == 0 || !textSections[position - 1].code
                val last = position == textSections.lastIndex || !textSections[position + 1].code
                val top = if (first) 6f * density else 0f
                val bottom = if (last) 6f * density else 0f
                hs.background = GradientDrawable().apply {
                    setColor(0xFFF8FAFC.toInt())
                    cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
                }
                tv.setPadding((12f * density).toInt(), if (first) (10f * density).toInt() else 0,
                    (12f * density).toInt(), if (last) (10f * density).toInt() else 0)
                hs.scrollTo(0, 0)
            }
            tv.setText(part.styled, TextView.BufferType.SPANNABLE)
            val start = textPageStarts[position]
            val end = start + part.styled.length
            val span = tv.text as? Spannable
            if (span != null && textPageQuery.isNotEmpty()) {
                var i = TextPageRanges.firstOverlappingHit(textPageHits, textPageQuery.length, start)
                while (i < textPageHits.size && textPageHits[i] < end) {
                    val hit = textPageHits[i]
                    val from = (hit - start).coerceAtLeast(0)
                    val to = (hit + textPageQuery.length - start).coerceAtMost(end - start)
                    if (to > from) span.setSpan(MatchBgSpan(if (i == textPageHitIndex) MATCH_ACTIVE_BG else MATCH_PASSIVE_BG),
                        from, to, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i++
                }
            }
        }
    }

    private fun showTextPage(requested: Int, matchOffset: Int? = null) {
        if (!inTextPages) return
        textPage = requested.coerceIn(0, textPageStarts.lastIndex)
        restoreTextPage = textPage
        textListAdapter?.notifyDataSetChanged()
        (textList?.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(textPage, 0)
        if (matchOffset != null) textList?.post {
            val holder = textList?.findViewHolderForAdapterPosition(textPage) as? TextListAdapter.Holder ?: return@post
            val tv = holder.tv
            val local = (matchOffset - textPageStarts[textPage]).coerceIn(0, tv.length())
            val y = tv.layout?.let { it.getLineTop(it.getLineForOffset(local)) } ?: 0
            textList?.scrollBy(0, (y - (textList?.height ?: 0) / 3).coerceAtLeast(0))
            holder.codeScroll?.let { hs ->
                val x = tv.layout?.getPrimaryHorizontal(local)?.toInt() ?: 0
                hs.scrollTo((x - hs.width / 4).coerceAtLeast(0), 0)
            }
        }
    }

    private fun findInPagedText(query: String, scrollToCurrent: Boolean) {
        val generation = searchGeneration.incrementAndGet()
        val text = textStream
        AppExecutors.viewer {
            val hits = ArrayList<Int>()
            var from = 0
            while (from <= text.length - query.length && hits.size < 2000) {
                if (generation != searchGeneration.get()) return@viewer
                val found = text.indexOf(query, from, ignoreCase = true)
                if (found < 0) break
                hits.add(found)
                from = found + query.length.coerceAtLeast(1)
            }
            runOnUiThread {
                if (isDestroyed || isFinishing || !inTextPages || generation != searchGeneration.get()) return@runOnUiThread
                textPageHits = hits
                textPageQuery = query
                textPageHitIndex = if (hits.isEmpty()) -1 else 0
                updateMatchCounterLabel()
                if (scrollToCurrent && hits.isNotEmpty()) showTextPage(TextPageRanges.pageFor(textPageStarts, hits[0]), hits[0])
                else textListAdapter?.notifyDataSetChanged()
            }
        }
    }

    private fun prepareUiPagesOffThread(
        pages: List<List<UiDocBlock>>,
        dm: DisplayMetrics,
        innerWidthPx: Int,
        fontSp: Float,
        face: Typeface,
        colorPrimary: Int,
        colorMuted: Int,
        colorError: Int,
        colorWarn: Int,
        colorCodeBg: Int,
        isStale: () -> Boolean
    ): List<List<PreparedBlock>>? {
        val outPages = ArrayList<List<PreparedBlock>>(pages.size)
        val tableFontSp = (fontSp - 1f).coerceIn(11.5f, 22f)
        for (page in pages) {
            if (isStale()) return null
            val outBlocks = ArrayList<PreparedBlock>(page.size)
            for (b in page) {
                when (b) {
                    is UiDocBlock.Prose -> {
                        val styled = DocStylizer.buildStyledDocument(
                            raw = b.text,
                            styleProse = true,
                            styleLogs = false,
                            colorPrimary = colorPrimary,
                            colorMuted = colorMuted,
                            colorError = colorError,
                            colorWarn = colorWarn,
                            colorCodeBg = colorCodeBg
                        )
                        outBlocks.add(PreparedBlock.Prose(styled, styled.toString()))
                    }
                    is UiDocBlock.CodeBox -> {
                        outBlocks.add(PreparedBlock.CodeBox(b.text))
                    }
                    is UiDocBlock.Table -> {
                        val prepTbl = OfficeTableRenderer.prepareTable(
                            dm = dm,
                            table = b.table,
                            fontSp = tableFontSp,
                            face = face,
                            availOuterWidthPx = innerWidthPx
                        )
                        outBlocks.add(PreparedBlock.Table(b.table.title, prepTbl))
                    }
                }
            }
            outPages.add(outBlocks)
        }
        return outPages
    }

    private fun applyPreparedDocumentOnUi(
        prepared: PreparedDocument,
        minInitialPages: Int
    ) {
        cancelIncrementalMount()
        clearAllMatchHighlights()
        lastLaidOutHostWidth = prepared.measuredHostWidth

        when (prepared) {
            is PreparedDocument.Empty -> {
                usingTableBlocksMode = false
                usingPaginatedOfficeMode = false
                usingSpreadsheetMode = false
                officePageViews.clear()
                totalOfficePageCount = 0
                blocksContainer.removeAllViews()
                searchableLeaves = emptyList()
                bodyWrapView.text = getString(R.string.text_viewer_empty)
                applyWrapVisibility()
            }

            is PreparedDocument.PlainText -> {
                usingTableBlocksMode = false
                usingPaginatedOfficeMode = false
                usingSpreadsheetMode = false
                officePageViews.clear()
                totalOfficePageCount = 0
                blocksContainer.removeAllViews()
                bodyWrapView.setText(prepared.styled, TextView.BufferType.SPANNABLE)
                searchableLeaves = listOf(SearchLeaf.Text(bodyWrapView, prepared.plain, null))
                applyWrapVisibility()
                scroller.post { fastScroller?.notifyScrolled(active = false) }
            }

            is PreparedDocument.BlockPages -> {
                usingTableBlocksMode = true
                usingPaginatedOfficeMode = prepared.paginatedCards
                usingSpreadsheetMode = prepared.spreadsheetMode
                blocksContainer.removeAllViews()
                officePageViews = ArrayList(prepared.pages.size)
                totalOfficePageCount = if (prepared.paginatedCards) prepared.pages.size else 0
                activeLeavesAccumulator = ArrayList()
                activeBlockDoc = prepared
                nextPageIndexToMount = 0

                val initialEnd = min(max(INITIAL_MOUNT_PAGES, minInitialPages), prepared.pages.size)
                mountPageRange(prepared, 0, initialEnd)
                applyWrapVisibility()

                if (nextPageIndexToMount < prepared.pages.size) {
                    mainHandler.post(incrementalMountRunnable)
                } else {
                    scroller.post {
                        if (usingPaginatedOfficeMode) updateOfficePageIndicator()
                        fastScroller?.notifyScrolled(active = false)
                    }
                }
            }
        }
    }

    private fun mountPageRange(
        doc: PreparedDocument.BlockPages,
        startIdx: Int,
        endIdxExclusive: Int
    ) {
        if (startIdx >= endIdxExclusive) return
        val dm = resources.displayMetrics
        val density = dm.density
        val dp = { v: Float -> (v * density).roundToInt() }
        val fontSp = readerFontSp()
        val face = resolvedTypeface()
        val innerContentWidth = computeInnerBlockContentWidth(
            hostW = doc.measuredHostWidth,
            density = density,
            inPaginatedCard = doc.paginatedCards,
            spreadsheetMode = doc.spreadsheetMode
        )
        val totalPages = doc.pages.size
        val isSlideDeck = doc.extLower in setOf("pptx", "pptm", "ppt", "odp")
        val paperMinHeightPx = when {
            isSlideDeck -> dp(260f)
            totalPages > 1 -> (innerContentWidth * 1.28f).roundToInt().coerceAtLeast(dp(440f))
            else -> dp(440f)
        }
        val separatorPx = (1.15f * density).roundToInt().coerceAtLeast(1)
        val titleBoldFace = Typeface.create("sans-serif-medium", Typeface.BOLD)

        for (pageIdx in startIdx until endIdxExclusive) {
            val pageBlocks = doc.pages[pageIdx]
            var contentContainer: LinearLayout = blocksContainer
            if (doc.paginatedCards) {
                val sheetCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    clipChildren = false
                    clipToPadding = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(dp(12f), dp(18f), dp(12f), dp(14f))
                    minimumHeight = paperMinHeightPx
                    setBackgroundColor(Color.WHITE)
                }
                val bodyHolder = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    clipChildren = false
                    clipToPadding = false
                    minimumHeight = (paperMinHeightPx - dp(32f)).coerceAtLeast(dp(180f))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                sheetCard.addView(bodyHolder)
                blocksContainer.addView(sheetCard)
                if (pageIdx < totalPages - 1) {
                    blocksContainer.addView(View(this).apply {
                        setBackgroundColor(PdfActivity.PAGE_SEPARATOR_COLOR)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            separatorPx
                        )
                    })
                }
                officePageViews.add(sheetCard)
                contentContainer = bodyHolder
            }

            for ((blockIdx, block) in pageBlocks.withIndex()) {
                when (block) {
                    is PreparedBlock.Prose -> {
                        val tv = TextView(this).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply {
                                if (blockIdx > 0) topMargin = dp(12f)
                            }
                            val hPad = if (doc.spreadsheetMode) dp(16f) else dp(2f)
                            setPadding(hPad, dp(2f), hPad, dp(2f))
                            typeface = face
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp)
                            setTextColor(0xFF111827.toInt())
                            setLineSpacing(dp(if (fontSp > 15f) 6f else 5f).toFloat(), 1f)
                            setTextIsSelectable(true)
                        }
                        SelectionActions.protectVault(tv, vaultMode)
                        tv.setText(block.styled, TextView.BufferType.SPANNABLE)
                        if (block.plain.isNotEmpty()) {
                            activeLeavesAccumulator.add(SearchLeaf.Text(tv, block.plain, null))
                        }
                        contentContainer.addView(tv)
                    }

                    is PreparedBlock.CodeBox -> {
                        val boxView = OfficeTableRenderer.buildCodeOrAsciiBoxView(
                            context = this,
                            rawBoxText = block.rawText,
                            fontSp = (fontSp - 1.2f).coerceIn(11f, 20f),
                            outLeaves = activeLeavesAccumulator,
                            topMarginPx = dp(if (blockIdx > 0) 12f else 4f),
                            minBoxWidthPx = innerContentWidth,
                            isAnyTextSelected = ::isAnyTextSelected,
                            currentZoomScale = { zoomFrame?.currentScale ?: 1f },
                            vaultMode = vaultMode
                        )
                        contentContainer.addView(boxView)
                    }

                    is PreparedBlock.Table -> {
                        val titleStr = block.title
                        if (!titleStr.isNullOrBlank()) {
                            val titleTv = TextView(this).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply {
                                    topMargin = dp(if (blockIdx > 0 || pageIdx > 0) 18f else 4f)
                                    bottomMargin = dp(4f)
                                }
                                if (doc.spreadsheetMode) {
                                    setPadding(dp(16f), 0, dp(16f), 0)
                                }
                                typeface = titleBoldFace
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (doc.spreadsheetMode) 15f else 14f)
                                setTextColor(doc.colorPrimary)
                                setTextIsSelectable(true)
                                text = titleStr
                            }
                            SelectionActions.protectVault(titleTv, vaultMode)
                            activeLeavesAccumulator.add(SearchLeaf.Text(titleTv, titleStr, null))
                            contentContainer.addView(titleTv)
                        }
                        val tableView = OfficeTableRenderer.mountPreparedTableView(
                            context = this,
                            prepared = block.prepared,
                            spreadsheetMode = doc.spreadsheetMode,
                            outLeaves = activeLeavesAccumulator,
                            topMarginPx = dp(if (blockIdx > 0 && titleStr.isNullOrBlank()) 14f else 4f),
                            isAnyTextSelected = ::isAnyTextSelected,
                            currentZoomScale = { zoomFrame?.currentScale ?: 1f },
                            onSelectCell = ::showSelectableTableCell
                        )
                        contentContainer.addView(tableView)
                    }
                }
            }
        }

        nextPageIndexToMount = endIdxExclusive
        searchableLeaves = ArrayList(activeLeavesAccumulator)
        if (nextPageIndexToMount >= totalPages) {
            activeBlockDoc = null
        }
        if (usingPaginatedOfficeMode) {
            updateOfficePageIndicator()
        }
    }

    private fun showSelectableTableCell(value: String) {
        val density = resources.displayMetrics.density
        val content = TextView(this).apply {
            text = value
            setTextColor(0xFF1E293B.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding((20 * density).toInt(), (16 * density).toInt(),
                (20 * density).toInt(), (16 * density).toInt())
            setTextIsSelectable(true)
        }
        SelectionActions.protectVault(content, vaultMode)
        val scroll = ScrollView(this).apply { addView(content) }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(R.string.text_select_cell)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        if (vaultMode) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        content.post {
            if (dialog.isShowing) {
                content.requestFocus()
                content.performLongClick()
            }
        }
    }

    private fun clearAllMatchHighlights() {
        for (tv in highlightedTextViews) {
            val sp = tv.text as? Spannable ?: continue
            val existing = sp.getSpans(0, sp.length, MatchBgSpan::class.java)
            for (s in existing) sp.removeSpan(s)
        }
        highlightedTextViews.clear()
        for (gv in highlightedGridViews) {
            gv.clearSearchHighlights()
        }
        highlightedGridViews.clear()
        activeMatchSpan = null
        activeMatchSpanView = null
        textPageHits = emptyList()
        textPageHitIndex = -1
        textPageQuery = ""
        textListAdapter?.notifyDataSetChanged()
        resolvedHits = emptyList()
        activeMatchIndex = -1
        updateMatchCounterLabel()
    }

    private fun scheduleFindQuery(query: String) {
        mainHandler.removeCallbacks(pendingSearchRunnable)
        pendingSearchQuery = query
        if (query.isEmpty()) {
            searchGeneration.incrementAndGet()
            clearAllMatchHighlights()
            return
        }
        mainHandler.postDelayed(pendingSearchRunnable, 110L)
    }

    private fun executeFindQueryNow(query: String, scrollToCurrent: Boolean) {
        if (!loaded) return
        if (query.isEmpty()) {
            searchGeneration.incrementAndGet()
            clearAllMatchHighlights()
            return
        }
        if (inTextPages) {
            findInPagedText(query, scrollToCurrent)
            return
        }
        flushPendingPagesNow()
        val gen = searchGeneration.incrementAndGet()
        val leavesSnap = searchableLeaves
        AppExecutors.viewer {
            val hits = ArrayList<ResolvedHit>()
            val qLen = query.length
            outer@ for (leaf in leavesSnap) {
                if (gen != searchGeneration.get()) return@viewer
                when (leaf) {
                    is SearchLeaf.Text -> {
                        val hay = leaf.plainText
                        if (hay.length < qLen) continue
                        var start = 0
                        while (start <= hay.length - qLen) {
                            val idx = hay.indexOf(query, startIndex = start, ignoreCase = true)
                            if (idx < 0) break
                            hits.add(ResolvedHit.TextHit(leaf.view, idx, idx + qLen, leaf.parentHScroll))
                            start = idx + qLen.coerceAtLeast(1)
                            if (hits.size >= 2000) break@outer
                        }
                    }

                    is SearchLeaf.TableGrid -> {
                        val rows = leaf.prepared.rows
                        for (r in rows.indices) {
                            val row = rows[r]
                            for (c in row.indices) {
                                val cell = row[c]
                                if (cell.length < qLen) continue
                                var start = 0
                                while (start <= cell.length - qLen) {
                                    val idx = cell.indexOf(query, startIndex = start, ignoreCase = true)
                                    if (idx < 0) break
                                    hits.add(
                                        ResolvedHit.GridHit(
                                            view = leaf.view,
                                            highlight = TableCellHighlight(r, c, idx, idx + qLen, active = false),
                                            parentHScroll = leaf.parentHScroll
                                        )
                                    )
                                    start = idx + qLen.coerceAtLeast(1)
                                    if (hits.size >= 2000) break@outer
                                }
                            }
                        }
                    }
                }
            }

            runOnUiThread {
                if (isDestroyed || isFinishing || gen != searchGeneration.get()) return@runOnUiThread
                for (tv in highlightedTextViews) {
                    val sp = tv.text as? Spannable ?: continue
                    val existing = sp.getSpans(0, sp.length, MatchBgSpan::class.java)
                    for (s in existing) sp.removeSpan(s)
                }
                highlightedTextViews.clear()
                for (gv in highlightedGridViews) {
                    gv.clearSearchHighlights()
                }
                highlightedGridViews.clear()
                activeMatchSpan = null
                activeMatchSpanView = null

                resolvedHits = hits
                activeMatchIndex = if (hits.isEmpty()) -1 else 0

                val gridBuckets = HashMap<OfficeTableGridView, MutableList<TableCellHighlight>>()
                for ((hIdx, hit) in hits.withIndex()) {
                    val isAct = hIdx == activeMatchIndex
                    when (hit) {
                        is ResolvedHit.TextHit -> {
                            val tv = hit.view
                            if (tv.text !is Spannable) {
                                tv.setText(tv.text, TextView.BufferType.SPANNABLE)
                            }
                            val sp = tv.text as? Spannable ?: continue
                            val s = hit.start.coerceIn(0, sp.length)
                            val e = hit.end.coerceIn(s, sp.length)
                            if (e <= s) continue
                            val span = MatchBgSpan(if (isAct) MATCH_ACTIVE_BG else MATCH_PASSIVE_BG)
                            sp.setSpan(span, s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            highlightedTextViews.add(tv)
                            if (isAct) {
                                activeMatchSpan = span
                                activeMatchSpanView = tv
                            }
                        }

                        is ResolvedHit.GridHit -> {
                            hit.highlight.active = isAct
                            gridBuckets.getOrPut(hit.view) { ArrayList() }.add(hit.highlight)
                        }
                    }
                }
                for ((gv, list) in gridBuckets) {
                    gv.setSearchHighlights(list, MATCH_PASSIVE_BG, MATCH_ACTIVE_BG)
                    highlightedGridViews.add(gv)
                }

                updateMatchCounterLabel()
                if (scrollToCurrent && activeMatchIndex >= 0) {
                    scrollToMatch(activeMatchIndex)
                }
            }
        }
    }

    private fun stepMatch(delta: Int) {
        if (inTextPages) {
            if (textPageHits.isEmpty()) return
            textPageHitIndex = (textPageHitIndex + delta + textPageHits.size) % textPageHits.size
            val hit = textPageHits[textPageHitIndex]
            updateMatchCounterLabel()
            showTextPage(TextPageRanges.pageFor(textPageStarts, hit), hit)
            return
        }
        val hits = resolvedHits
        if (hits.isEmpty()) return
        val count = hits.size
        val prevIdx = activeMatchIndex
        val nextIdx = ((prevIdx + delta) % count + count) % count
        if (nextIdx == prevIdx && count == 1) {
            scrollToMatch(nextIdx)
            return
        }

        // Demote previous active hit in O(1)
        when (val prevHit = hits.getOrNull(prevIdx)) {
            is ResolvedHit.TextHit -> {
                val oldSpan = activeMatchSpan
                val oldView = activeMatchSpanView
                if (oldSpan != null && oldView != null) {
                    val sp = oldView.text as? Spannable
                    if (sp != null) {
                        val s = sp.getSpanStart(oldSpan)
                        val e = sp.getSpanEnd(oldSpan)
                        sp.removeSpan(oldSpan)
                        if (s >= 0 && e > s) {
                            sp.setSpan(MatchBgSpan(MATCH_PASSIVE_BG), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                }
                activeMatchSpan = null
                activeMatchSpanView = null
            }
            is ResolvedHit.GridHit -> {
                prevHit.highlight.active = false
                prevHit.view.refreshHighlights()
            }
            null -> Unit
        }

        // Promote new active hit in O(1)
        when (val nextHit = hits[nextIdx]) {
            is ResolvedHit.TextHit -> {
                val nextTv = nextHit.view
                if (nextTv.text !is Spannable) {
                    nextTv.setText(nextTv.text, TextView.BufferType.SPANNABLE)
                }
                val nextSp = nextTv.text as? Spannable
                if (nextSp != null) {
                    val s = nextHit.start.coerceIn(0, nextSp.length)
                    val e = nextHit.end.coerceIn(s, nextSp.length)
                    if (e > s) {
                        val overlapping = nextSp.getSpans(s, e, MatchBgSpan::class.java)
                        for (ov in overlapping) {
                            if (nextSp.getSpanStart(ov) == s && nextSp.getSpanEnd(ov) == e) {
                                nextSp.removeSpan(ov)
                            }
                        }
                        val newAct = MatchBgSpan(MATCH_ACTIVE_BG)
                        nextSp.setSpan(newAct, s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        highlightedTextViews.add(nextTv)
                        activeMatchSpan = newAct
                        activeMatchSpanView = nextTv
                    }
                }
            }
            is ResolvedHit.GridHit -> {
                nextHit.highlight.active = true
                nextHit.view.refreshHighlights()
            }
        }

        activeMatchIndex = nextIdx
        updateMatchCounterLabel()
        scrollToMatch(nextIdx)
    }

    private fun updateMatchCounterLabel() {
        if (!searchBar.isOpen || searchBar.query.isEmpty()) {
            searchBar.setCounter(visible = false, label = "", navEnabled = false)
        } else if (inTextPages) {
            searchBar.setCounter(visible = true,
                label = if (textPageHits.isEmpty()) "0" else "${textPageHitIndex + 1}/${textPageHits.size}",
                navEnabled = textPageHits.isNotEmpty())
        } else if (resolvedHits.isEmpty()) {
            searchBar.setCounter(visible = true, label = "0", navEnabled = false)
        } else {
            searchBar.setCounter(
                visible = true,
                label = "${activeMatchIndex + 1}/${resolvedHits.size}",
                navEnabled = true
            )
        }
    }

    private fun scrollToMatch(idx: Int) {
        when (val hit = resolvedHits.getOrNull(idx) ?: return) {
            is ResolvedHit.TextHit -> {
                val tv = hit.view
                tv.post {
                    var yInScroller = 0
                    var cur: View? = tv
                    while (cur != null && cur !== scroller) {
                        yInScroller += cur.top
                        cur = cur.parent as? View
                    }
                    val layout = tv.layout
                    val extraLineY = if (layout != null && tv.text.isNotEmpty()) {
                        val line = layout.getLineForOffset(hit.start.coerceIn(0, tv.text.length))
                        layout.getLineTop(line)
                    } else 0
                    val targetY = (yInScroller + extraLineY - (scroller.height / 3)).coerceAtLeast(0)
                    scroller.smoothScrollTo(0, targetY)

                    hit.parentHScroll?.let { hs ->
                        var xInHs = 0
                        var c: View? = tv
                        while (c != null && c !== hs) {
                            xInHs += c.left
                            c = c.parent as? View
                        }
                        val targetX = (xInHs - (hs.width / 4)).coerceAtLeast(0)
                        hs.smoothScrollTo(targetX, 0)
                    }
                }
            }

            is ResolvedHit.GridHit -> {
                val gv = hit.view
                gv.post {
                    var yInScroller = 0
                    var cur: View? = gv
                    while (cur != null && cur !== scroller) {
                        yInScroller += cur.top
                        cur = cur.parent as? View
                    }
                    val cellY = gv.cellTopPx(hit.highlight.row)
                    val targetY = (yInScroller + cellY - (scroller.height / 3)).coerceAtLeast(0)
                    scroller.smoothScrollTo(0, targetY)

                    hit.parentHScroll?.let { hs ->
                        val cellX = gv.cellLeftPx(hit.highlight.col)
                        val targetX = (cellX - (hs.width / 4)).coerceAtLeast(0)
                        hs.smoothScrollTo(targetX, 0)
                    }
                }
            }
        }
    }

    private fun enterEditMode(draftOverride: String?) {
        cancelIncrementalMount()
        val scrollY = scroller.scrollY
        if (inTextPages) {
            val pos = (textList?.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: -1
            if (pos >= 0) restoreTextPage = pos
        }
        editing = true
        textList?.visibility = View.GONE
        textFastScroller?.hideImmediate()
        scroller.visibility = View.VISIBLE
        if (::chrome.isInitialized) chrome.setScrollHidden(hidden = false, animate = true)
        if (searchBar.isOpen) searchBar.setOpen(false)
        fastScroller?.hideImmediate()
        btnSearch?.visibility = View.GONE
        // Share only the saved version, never an unsaved editor draft.
        btnShare?.visibility = View.GONE

        val textToEdit = draftOverride ?: rawContent
        editView.setText(textToEdit)
        applyWrapVisibility()
        btnEditSave?.setIconResource(R.drawable.ic_check)
        btnEditSave?.contentDescription = getString(R.string.action_save_text)
        scroller.post {
            scroller.scrollTo(0, scrollY)
            editView.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(editView, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun exitEditMode() {
        val scrollY = scroller.scrollY
        editing = false
        hideKeyboardFrom(editView)
        editView.clearFocus()
        btnSearch?.visibility = View.VISIBLE
        btnShare?.visibility = View.VISIBLE
        btnEditSave?.setIconResource(R.drawable.ic_edit)
        btnEditSave?.contentDescription = getString(R.string.action_edit_text)
        renderReadBody {
            scroller.post {
                scroller.scrollTo(0, scrollY)
                fastScroller?.notifyScrolled(active = false)
            }
        }
    }

    private fun saveEdits() {
        val newContent = editView.text?.toString().orEmpty()
        val target = File(item.path)
        val remoteUri = writeBackUri
        AppExecutors.io {
            val ok = runCatching {
                if (remoteUri != null) {
                    if (!ExternalOpen.writeTextToUri(applicationContext, remoteUri, newContent)) {
                        return@runCatching false
                    }
                    if (target.absolutePath.startsWith(cacheDir.absolutePath)) {
                        runCatching { target.writeText(newContent, Charsets.UTF_8) }
                    } else {
                        target.parentFile?.let { Repo.indexDirectory(applicationContext, it) }
                    }
                    return@runCatching true
                }
                val parent = target.parentFile
                if (parent != null && parent.canWrite()) {
                    val tmp = File(parent, ".supaedit-${System.nanoTime()}-${target.name}")
                    try {
                        tmp.writeText(newContent, Charsets.UTF_8)
                        if (!tmp.renameTo(target)) {
                            target.writeText(newContent, Charsets.UTF_8)
                            tmp.delete()
                        }
                    } catch (e: Exception) {
                        runCatching { tmp.delete() }
                        target.writeText(newContent, Charsets.UTF_8)
                    }
                } else {
                    target.writeText(newContent, Charsets.UTF_8)
                }
                target.parentFile?.let { Repo.indexDirectory(applicationContext, it) }
                true
            }.getOrDefault(false)

            runOnUiThread {
                if (ok) {
                    rawContent = newContent
                    val dispName = item.name
                    item = FileItem.fromFile(target).copy(
                        name = dispName,
                        extension = FileItem.extensionOf(dispName)
                    )
                    exitEditMode()
                    Notify.show(
                        context = this,
                        message = getString(R.string.msg_text_saved, item.name)
                    )
                } else {
                    Notify.show(
                        context = this,
                        message = getString(R.string.msg_text_save_failed),
                        error = true
                    )
                }
            }
        }
    }

    private fun attemptBack() {
        if (searchBar.isOpen) {
            searchBar.setOpen(false)
            return
        }
        val zf = zoomFrame
        if (!editing && zf != null && zf.currentScale > 1.02f) {
            zf.animateResetZoom()
            return
        }
        if (!editing) {
            ExternalOpen.closeViewer(this)
            return
        }
        if (!hasUnsavedChanges()) {
            exitEditMode()
            return
        }
        DialogCard.confirm(
            context = this,
            title = getString(R.string.discard_changes_title),
            body = getString(R.string.discard_changes_body, item.name),
            action = getString(R.string.action_discard),
            danger = true
        ) {
            exitEditMode()
        }
    }

    private fun findHorizontalScrollAt(parent: ViewGroup, xInParent: Float, yInParent: Float): HorizontalScrollView? {
        for (i in parent.childCount - 1 downTo 0) {
            val child = parent.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            val cx = xInParent - child.left
            val cy = yInParent - child.top
            if (cx >= 0f && cx <= child.width && cy >= 0f && cy <= child.height) {
                if (child is TableHorizontalScrollView && child.hasHorizontalOverflow()) {
                    return child
                }
                if (child is ViewGroup) {
                    val sub = findHorizontalScrollAt(child, cx + child.scrollX, cy + child.scrollY)
                    if (sub != null) return sub
                }
            }
        }
        return null
    }

    private fun attachZoomViewport() {
        zoomHost.removeView(scroller)
        zoomContent = object : FrameLayout(this) {
            private fun scrollingChild(): View = if (textList?.visibility == View.VISIBLE) textList!! else scroller
            override fun canScrollVertically(direction: Int): Boolean = scrollingChild().canScrollVertically(direction)
            override fun scrollBy(x: Int, y: Int) { scrollingChild().scrollBy(x, y) }
        }
        zoomContent.addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val frame = ZoomableViewportFrame(
            context = this,
            target = zoomContent,
            doubleTapScale = 2.2f,
            isBypassed = { editing },
            isSelectionBlockingPan = { isAnyTextSelected() },
            onSingleTapScreen = { _, _ ->
                if (!editing && ::chrome.isInitialized && !searchBar.isOpen && !isAnyTextSelected()) {
                    chrome.setScrollHidden(!chrome.isScrollHidden, animate = true)
                }
            },
            findHorizontalScrollerAtPoint = { screenX, screenY, scale, panX, panY ->
                val f = zoomFrame
                if (f == null || f.width <= 0 || f.height <= 0) {
                    null
                } else {
                    val s = scale.coerceAtLeast(1f)
                    val px = f.width / 2f
                    val py = f.height / 2f
                    val x = px + (screenX - px - panX) / s
                    val y = py + (screenY - py - panY) / s
                    val list = textList
                    if (list != null && list.visibility == View.VISIBLE) {
                        findHorizontalScrollAt(list, x - list.left, y - list.top)
                    } else if (blocksContainer.visibility == View.VISIBLE) {
                        findHorizontalScrollAt(scroller, x, y + scroller.scrollY)
                    } else null
                }
            }
        ).apply {
            setBackgroundColor(Color.WHITE)
        }
        zoomFrame = frame
        resetZoomFn = { frame.resetZoomImmediate() }
        zoomHost.addView(
            frame,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    private fun hideKeyboardFrom(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::scroller.isInitialized) {
            outState.putInt(STATE_SCROLL, scroller.scrollY)
        }
        if (inTextPages) {
            val pos = (textList?.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: -1
            if (pos >= 0) restoreTextPage = pos
        }
        outState.putInt(STATE_TEXT_PAGE, restoreTextPage)
        outState.putBoolean(STATE_EDITING, editing)
        if (editing && ::editView.isInitialized) {
            outState.putString(STATE_DRAFT, editView.text?.toString())
        }
    }

    override fun onStop() {
        super.onStop()
        if (!vaultMode && !inTextPages && ::scroller.isInitialized && ::item.isInitialized && File(item.path).isFile) {
            val contentHeight = scroller.getChildAt(0)?.height ?: 0
            val maxScroll = (contentHeight - scroller.height).coerceAtLeast(0)
            if (maxScroll > 200) {
                ReadingHub.saveProgress(
                    applicationContext,
                    item.path,
                    scroller.scrollY.coerceIn(0, maxScroll),
                    maxScroll,
                    ReadingHub.Kind.DOC
                )
            }
        }
        if (vaultMode && !isChangingConfigurations && !isFinishing) {
            VaultManager.launchingInternalVaultViewer = false
            com.supafile.app.util.BiometricAuth.invalidateSession()
            finish()
        }
    }

    override fun onDestroy() {
        cancelIncrementalMount()
        mainHandler.removeCallbacksAndMessages(null)
        renderGeneration.incrementAndGet()
        searchGeneration.incrementAndGet()
        val entry = attachedPrewarm
        entry?.detach(this)
        attachedPrewarm = null
        if (isFinishing && activePrewarm === entry) clearPrewarm()
        if (isFinishing && vaultMode) {
            VaultManager.wipeSingleTempFile(vaultTempPath)
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_VAULT_MODE = "vault_mode"
        private const val EXTRA_DISPLAY_NAME = "vault_display_name"
        private const val STATE_SCROLL = "scroll"
        private const val STATE_TEXT_PAGE = "text_page"
        private const val STATE_EDITING = "editing"
        private const val STATE_DRAFT = "draft"
        private const val READ_WINDOW_BYTES = 2 * 1024 * 1024
        private const val RICH_DOC_MAX_BYTES = 64L * 1024 * 1024
        private const val EDIT_MAX_BYTES = 512L * 1024

        private const val INITIAL_MOUNT_PAGES = 2
        private const val INCREMENTAL_BATCH_PAGES = 3

        private const val MATCH_PASSIVE_BG = 0x99FDE047.toInt()
        private const val MATCH_ACTIVE_BG = 0xCCF59E0B.toInt()

        private val SPREADSHEET_EXTENSIONS = setOf("xlsx", "xlsm", "xls", "ods")
        private val PAGINATED_CARD_EXTENSIONS = setOf("pptx", "pptm", "ppt", "odp", "epub")

        val RICH_DOC_EXTENSIONS = setOf(
            "docx", "docm", "doc", "odt", "rtf",
            "xlsx", "xlsm", "xls", "ods",
            "pptx", "pptm", "ppt", "odp",
            "epub"
        )

        private val CODE_EXTENSIONS = setOf(
            "json", "jsonl", "xml", "yaml", "yml", "toml", "ini", "cfg", "conf", "env",
            "properties", "kt", "kts", "java", "js", "mjs", "ts", "tsx", "jsx", "css",
            "scss", "py", "sh", "bash", "zsh", "gradle", "csv", "tsv", "sql",
            "c", "cpp", "h", "hpp", "rs", "go", "rb", "php", "swift", "dart", "bat", "ps1",
            "html", "htm"
        )

        /**
         * Single-slot pre-launch head-start cache so tapping a document starts parsing on
         * [AppExecutors.viewer] (`THREAD_PRIORITY_DISPLAY`) ~120–160 ms BEFORE [onCreate] runs.
         */
        private class PrewarmEntry(val key: String) {
            private val lock = Any()
            private var previewBlocks: List<DocSearch.DocBlock>? = null
            private var fullBlocks: List<DocSearch.DocBlock>? = null
            private var plainDecoded: String = ""
            private var done: Boolean = false
            private var previewListener: ((List<DocSearch.DocBlock>) -> Unit)? = null
            private var completeListener: ((List<DocSearch.DocBlock>?, String) -> Unit)? = null
            private var listenerOwner: Any? = null

            fun detach(owner: Any) {
                synchronized(lock) {
                    if (listenerOwner === owner) {
                        previewListener = null
                        completeListener = null
                        listenerOwner = null
                    }
                }
            }

            fun deliverPreview(blocks: List<DocSearch.DocBlock>) {
                val cb: ((List<DocSearch.DocBlock>) -> Unit)?
                synchronized(lock) {
                    if (done || previewBlocks != null) return
                    previewBlocks = blocks
                    cb = previewListener
                }
                cb?.invoke(blocks)
            }

            fun deliverComplete(blocks: List<DocSearch.DocBlock>?, plain: String) {
                val cb: ((List<DocSearch.DocBlock>?, String) -> Unit)?
                synchronized(lock) {
                    done = true
                    fullBlocks = blocks
                    plainDecoded = plain
                    previewListener = null
                    cb = completeListener
                    completeListener = null
                    listenerOwner = null
                }
                cb?.invoke(blocks, plain)
            }

            fun attach(
                owner: Any,
                uiHandler: Handler,
                onPreview: (List<DocSearch.DocBlock>) -> Unit,
                onComplete: (List<DocSearch.DocBlock>?, String) -> Unit
            ) {
                var immediateComplete = false
                var snapFull: List<DocSearch.DocBlock>? = null
                var snapPlain = ""
                var snapPreview: List<DocSearch.DocBlock>? = null

                synchronized(lock) {
                    if (done) {
                        immediateComplete = true
                        snapFull = fullBlocks
                        snapPlain = plainDecoded
                    } else {
                        snapPreview = previewBlocks
                        listenerOwner = owner
                        previewListener = { p -> uiHandler.post { onPreview(p) } }
                        completeListener = { f, pl -> uiHandler.post { onComplete(f, pl) } }
                    }
                }

                if (immediateComplete) {
                    onComplete(snapFull, snapPlain)
                } else if (snapPreview != null) {
                    onPreview(snapPreview!!)
                }
            }
        }

        @Volatile
        private var activePrewarm: PrewarmEntry? = null

        private fun clearPrewarm() {
            activePrewarm = null
        }

        private fun prewarmKey(file: File, extLower: String): String =
            "${file.absolutePath}|$extLower|${file.lastModified()}|${file.length()}"

        private fun startOrGetPrewarm(file: File, extLower: String): PrewarmEntry {
            val key = prewarmKey(file, extLower)
            activePrewarm?.let { existing ->
                if (existing.key == key) return existing
            }
            val entry = PrewarmEntry(key)
            activePrewarm = entry
            val isRich = extLower in RICH_DOC_EXTENSIONS
            AppExecutors.viewer {
                if (isRich) {
                    if (file.length() > RICH_DOC_MAX_BYTES) {
                        entry.deliverComplete(null, "")
                        return@viewer
                    }
                    val blocks = DocSearch.extractStructuredDocument(
                        file = file,
                        extRaw = extLower,
                        onPreviewReady = { preview -> entry.deliverPreview(preview) }
                    )
                    entry.deliverComplete(blocks, "")
                } else {
                    val decoded = DocStylizer.readSmartTextWindowed(file, READ_WINDOW_BYTES)
                    entry.deliverComplete(null, decoded)
                }
            }
            return entry
        }

        private fun TextActivity.attachOrStartPrewarm(
            file: File,
            extLower: String,
            onPreview: (List<DocSearch.DocBlock>) -> Unit,
            onComplete: (List<DocSearch.DocBlock>?, String) -> Unit
        ) {
            val entry = startOrGetPrewarm(file, extLower)
            attachedPrewarm = entry
            entry.attach(this, mainHandler, onPreview, onComplete)
        }

        fun open(
            context: Context,
            item: FileItem,
            externalSession: Boolean = false,
            writeBackUri: android.net.Uri? = null
        ) {
            val f = File(item.path)
            val ext = item.extension.ifEmpty { FileItem.extensionOf(item.name) }.lowercase(Locale.ROOT)
            if (f.isFile) {
                startOrGetPrewarm(f, ext)
            }
            val intent = Intent(context, TextActivity::class.java)
                .putExtra(EXTRA_PATH, item.path)
                .putExtra(ExternalOpen.EXTRA_EXTERNAL_SESSION, externalSession)
            if (writeBackUri != null) {
                intent.putExtra(ExternalOpen.EXTRA_WRITEBACK_URI, writeBackUri.toString())
                intent.clipData = android.content.ClipData.newRawUri("", writeBackUri)
                intent.addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun openFromVault(
            context: Context,
            tempFile: File,
            displayName: String
        ) {
            val ext = FileItem.extensionOf(displayName).lowercase(Locale.ROOT)
            if (tempFile.isFile) {
                startOrGetPrewarm(tempFile, ext)
            }
            VaultManager.launchingInternalVaultViewer = true
            val intent = Intent(context, TextActivity::class.java)
                .putExtra(EXTRA_PATH, tempFile.absolutePath)
                .putExtra(EXTRA_VAULT_MODE, true)
                .putExtra(EXTRA_DISPLAY_NAME, displayName)
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}

