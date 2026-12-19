package com.supafile.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.LruCache
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.supafile.app.R
import com.supafile.app.engine.DocSearch
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.PdfOcrEngine
import com.supafile.app.engine.ReadingHub
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.FileItem
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * In-process PDF viewer powered by Android's [PdfRenderer] with pinch-to-zoom, high-DPI
 * zoom re-rendering, find-in-document search, text selection, and automatic page resume.
 */
class PdfActivity : AppCompatActivity() {

    private data class NormMatch(
        val pageIndex: Int,
        val rects: List<RectF> // normalized [0..1] page coordinates; empty when page-level hit
    )

    private data class PdfTextSelection(
        val pageIndex: Int,
        val rects: List<RectF>,
        val startHandle: PointF,
        val stopHandle: PointF,
        val text: String
    )

    private lateinit var file: File
    private lateinit var item: FileItem
    private lateinit var recycler: RecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var zoomContainer: ZoomableViewportFrame
    private lateinit var pagePill: TextView
    private lateinit var loadingRing: CircularProgressIndicator
    private lateinit var adapter: PdfPageAdapter
    private var fastScroller: FastScroller? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val rendererLock = Any()
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    @Volatile private var pageCount: Int = 0
    @Volatile private var pageRatios: FloatArray = FloatArray(0) // height / width
    private var currentPageIndex: Int = 0
    private var restoredInitialPage: Boolean = false

    private val renderDeque = LinkedBlockingDeque<Runnable>()
    private var renderWorker: Thread? = null

    private val bitmapCache: LruCache<String, Bitmap> = run {
        val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val maxKb = (heapKb / 8).coerceIn(8 * 1024, 56 * 1024)
        object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    // Search state
    private val searchGeneration = AtomicInteger(0)
    private var searchMatches: List<NormMatch> = emptyList()
    private var currentMatchIdx: Int = 0
    private var matchesByPage: Map<Int, List<Pair<RectF, Boolean>>> = emptyMap()
    private var cachedFallbackPageTexts: List<String>? = null
    private val cachedOcrPageRuns = ConcurrentHashMap<Int, List<PdfOcrEngine.PdfTextRun>>()

    // Long-press PDF text selection state
    private var activeSelection: PdfTextSelection? = null
    private var selectionActionMode: ActionMode? = null
    private val selectionGeneration = AtomicInteger(0)
    private var signController: PdfSignController? = null
    private lateinit var viewerRoot: FrameLayout

    private lateinit var searchBar: ViewerChrome.SearchController
    private var vaultMode: Boolean = false
    private var vaultTempPath: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = AppPrefs(this)
        ThemeHelper.applyTheme(this, prefs)
        super.onCreate(savedInstanceState)
        vaultMode = intent.getBooleanExtra(EXTRA_VAULT_MODE, false)
        if (vaultMode) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContentView(R.layout.activity_image_viewer)
        ThemeHelper.applySystemBars(this, prefs)

        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val vaultDisplayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)
        if (vaultMode) vaultTempPath = path
        file = File(path)
        if (path.isEmpty() || !file.isFile || file.length() <= 0L) {
            fail("Couldn't open this PDF")
            return
        }
        val baseItem = FileItem.fromFile(file)
        val cleanName = vaultDisplayName?.takeIf { it.isNotBlank() }
            ?: FileOps.parseNativeTrashName(file.name)?.second
        item = if (cleanName != null) baseItem.copy(name = cleanName) else baseItem

        startRenderWorker()

        val root = findViewById<FrameLayout>(R.id.viewer_root)
        viewerRoot = root
        val body = findViewById<FrameLayout>(R.id.viewer_body)
        body.setBackgroundColor(Color.WHITE)

        val chrome = ViewerChrome.attach(this, root, item.name)
        chrome.attachDocumentStatusScrim(root)
        chrome.pinVisibleWhen = { searchBar.isOpen || activeSelection != null }
        searchBar = chrome.attachSearchBar(
            hint = getString(R.string.reader_find_hint),
            closeDesc = getString(R.string.action_close),
            prevDesc = getString(R.string.reader_prev_match),
            nextDesc = getString(R.string.reader_next_match),
            onQueryChanged = { scheduleSearch(it) },
            onSubmit = { q ->
                mainHandler.removeCallbacks(pendingSearchRunnable)
                executeSearchNow(q)
            },
            onStep = { stepMatch(it) },
            onClosed = {
                mainHandler.removeCallbacks(pendingSearchRunnable)
                searchGeneration.incrementAndGet()
                clearSearchHighlights()
            },
            onOpenedWithExistingQuery = { executeSearchNow(it) }
        )

        chrome.action(R.drawable.ic_search, getString(R.string.reader_find_hint)) {
            searchBar.setOpen(true)
        }
        if (!vaultMode && TrashViewerActions.contains(this, item)) {
            TrashViewerActions.attach(chrome, this, item)
        } else {
            chrome.shareAction(vaultMode) { item }
            chrome.action(R.drawable.ic_more, getString(R.string.action_more)) { showMoreMenu() }
        }

        fun handleBackAction() {
            if (signController?.isActive == true) {
                signController?.dismiss()
            } else if (activeSelection != null) {
                clearPdfTextSelection()
            } else if (searchBar.isOpen) {
                searchBar.setOpen(false)
            } else if (zoomContainer.currentScale > 1.02f) {
                zoomContainer.animateResetZoom()
            } else {
                ExternalOpen.closeViewer(this)
            }
        }
        chrome.onBack { handleBackAction() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBackAction()
        })

        val density = resources.displayMetrics.density
        adapter = PdfPageAdapter()
        layoutManager = LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        recycler = RecyclerView(this).apply {
            layoutManager = this@PdfActivity.layoutManager
            adapter = this@PdfActivity.adapter
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            setItemViewCacheSize(4)
            val topPad = (76 * density).roundToInt()
            val bottomPad = (72 * density).roundToInt()
            setPadding(0, topPad, 0, bottomPad)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    updatePageIndicator()
                    fastScroller?.notifyScrolled(active = dy != 0)
                    if (dy != 0 || !recyclerView.canScrollVertically(-1)) {
                        chrome.onContentScrolled(
                            deltaPx = dy,
                            atStart = !recyclerView.canScrollVertically(-1)
                        )
                    }
                    if (dy != 0 && activeSelection != null) {
                        selectionActionMode?.invalidateContentRect()
                    }
                }

                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE && zoomContainer.currentScale > 1.35f) {
                        requestHiResVisiblePages(zoomContainer.currentScale)
                    }
                }
            })
        }

        zoomContainer = ZoomableViewportFrame(
            context = this,
            target = recycler,
            doubleTapScale = 2.4f,
            onStopTargetScroll = { recycler.stopScroll() },
            onZoomSettled = { settledScale ->
                refreshVisibleSelections()
                selectionActionMode?.invalidateContentRect()
                if (settledScale > 1.35f) {
                    requestHiResVisiblePages(settledScale)
                }
            },
            onLongPressScreen = { sx, sy -> handlePdfLongPress(sx, sy) },
            onSingleTapScreen = { sx, sy ->
                if (activeSelection != null && hitTestSelectionHandle(sx, sy) == HANDLE_NONE) {
                    clearPdfTextSelection()
                } else if (activeSelection == null && !searchBar.isOpen) {
                    chrome.setScrollHidden(!chrome.isScrollHidden, animate = true)
                }
            },
            hitTestHandle = { sx, sy -> hitTestSelectionHandle(sx, sy) },
            onDragHandleScreen = { handleId, sx, sy -> handleSelectionHandleDrag(handleId, sx, sy) },
            onTransformChanged = {
                refreshVisibleSelections()
                selectionActionMode?.invalidateContentRect()
            }
        )
        body.addView(
            zoomContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        loadingRing = CircularProgressIndicator(this).apply {
            isIndeterminate = true
            trackCornerRadius = (4 * density).roundToInt()
        }
        body.addView(
            loadingRing,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        pagePill = ViewerChrome.attachPagePill(body) {
            ViewerChrome.showJumpToPageDialog(this, pageCount) { pageIdx ->
                layoutManager.scrollToPositionWithOffset(pageIdx, recycler.paddingTop)
                recycler.post { updatePageIndicator() }
            }
        }

        fastScroller = FastScroller.attachDocument(
            container = body,
            stateProvider = {
                val total = pageCount
                if (total <= 0) {
                    FastScroller.ScrollState(canScroll = false, fraction = 0f)
                } else if (total <= 12) {
                    val scrollable = recycler.computeVerticalScrollRange() - recycler.computeVerticalScrollExtent()
                    if (scrollable <= (100 * density).roundToInt()) {
                        FastScroller.ScrollState(canScroll = false, fraction = 0f)
                    } else {
                        val frac = (recycler.computeVerticalScrollOffset().toFloat() / scrollable.toFloat()).coerceIn(0f, 1f)
                        FastScroller.ScrollState(canScroll = true, fraction = frac)
                    }
                } else {
                    val frac = when {
                        !recycler.canScrollVertically(-1) -> 0f
                        !recycler.canScrollVertically(1) -> 1f
                        else -> {
                            val first = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
                            val v = layoutManager.findViewByPosition(first)
                            val sub = if (v != null && v.height > 0) {
                                ((recycler.paddingTop - v.top).toFloat() / v.height.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            ((first + sub) / (total - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                        }
                    }
                    FastScroller.ScrollState(canScroll = true, fraction = frac)
                }
            },
            onScrubFraction = { fraction ->
                val total = pageCount
                if (total <= 0) {
                    null
                } else if (total == 1) {
                    val scrollable = (recycler.computeVerticalScrollRange() - recycler.computeVerticalScrollExtent()).coerceAtLeast(0)
                    val delta = (fraction * scrollable).roundToInt() - recycler.computeVerticalScrollOffset()
                    if (delta != 0) recycler.scrollBy(0, delta)
                    updatePageIndicator()
                    "1 / 1"
                } else {
                    val posFloat = fraction * (total - 1)
                    val targetPage = posFloat.toInt().coerceIn(0, total - 1)
                    val rem = (posFloat - targetPage).coerceIn(0f, 1f)
                    val availW = (recycler.width - recycler.paddingLeft - recycler.paddingRight).coerceAtLeast(1)
                    val estH = availW * pageRatios.getOrElse(targetPage) { 1.4142f }
                    if (fraction >= 0.998f) {
                        layoutManager.scrollToPosition(total - 1)
                    } else {
                        layoutManager.scrollToPositionWithOffset(targetPage, -(rem * estH).roundToInt())
                    }
                    updatePageIndicator()
                    val shownPage = posFloat.roundToInt().coerceIn(0, total - 1) + 1
                    "$shownPage / $total"
                }
            }
        ).apply {
            setTrackInsets(
                (76 * density).roundToInt(),
                (62 * density).roundToInt()
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(body) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            recycler.setPadding(
                0,
                sys.top + (72 * density).roundToInt(),
                0,
                sys.bottom + (64 * density).roundToInt()
            )
            (pagePill.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = sys.bottom + (16 * density).roundToInt()
                pagePill.layoutParams = lp
            }
            fastScroller?.setTrackInsets(
                sys.top + (74 * density).roundToInt(),
                sys.bottom + (60 * density).roundToInt()
            )
            insets
        }

        openDocument(password = null)
    }

    private fun startRenderWorker() {
        renderWorker = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
            while (!closed.get()) {
                try {
                    renderDeque.takeFirst().run()
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }, "SupaPdfRender").apply {
            isDaemon = true
            start()
        }
    }

    private fun enqueueLifo(task: Runnable) {
        if (closed.get()) return
        while (renderDeque.size > 48) {
            renderDeque.pollLast()
        }
        renderDeque.offerFirst(task)
    }

    private fun enqueueFifo(task: Runnable) {
        if (closed.get()) return
        renderDeque.offerLast(task)
    }

    // -------------------------------------------------------------- Document open & rendering

    private fun supportsPasswordLoadParams(): Boolean = try {
        Class.forName("android.graphics.pdf.LoadParams\$Builder")
        true
    } catch (_: Throwable) {
        false
    }

    private fun createRendererWithOptionalPassword(
        fd: ParcelFileDescriptor,
        password: String?
    ): PdfRenderer {
        if (password != null) {
            val builderCls = Class.forName("android.graphics.pdf.LoadParams\$Builder")
            val loadParamsCls = Class.forName("android.graphics.pdf.LoadParams")
            val builder = builderCls.getDeclaredConstructor().newInstance()
            builderCls.getMethod("setPassword", String::class.java).invoke(builder, password)
            val params = builderCls.getMethod("build").invoke(builder)
            val ctor = PdfRenderer::class.java.getConstructor(ParcelFileDescriptor::class.java, loadParamsCls)
            return ctor.newInstance(fd, params)
        }
        return PdfRenderer(fd)
    }

    private fun openDocument(password: String?) {
        loadingRing.visibility = View.VISIBLE
        enqueueLifo(Runnable {
            if (closed.get()) return@Runnable
            var openedFd: ParcelFileDescriptor? = null
            try {
                openedFd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val pdf = createRendererWithOptionalPassword(openedFd, password)
                val count = pdf.pageCount
                if (count <= 0) {
                    runCatching { pdf.close() }
                    runCatching { openedFd.close() }
                    mainHandler.post { fail("This PDF has no pages") }
                    return@Runnable
                }
                var defaultRatio = 1.4142f
                val ratios = FloatArray(count)
                val inspectCount = min(count, 16)
                for (i in 0 until inspectCount) {
                    pdf.openPage(i).use { p ->
                        val r = if (p.width > 0 && p.height > 0) {
                            (p.height.toFloat() / p.width.toFloat()).coerceIn(0.2f, 6f)
                        } else {
                            defaultRatio
                        }
                        if (i == 0) defaultRatio = r
                        ratios[i] = r
                    }
                }
                for (i in inspectCount until count) {
                    ratios[i] = defaultRatio
                }

                synchronized(rendererLock) {
                    if (closed.get()) {
                        runCatching { pdf.close() }
                        runCatching { openedFd.close() }
                        return@Runnable
                    }
                    runCatching { renderer?.close() }
                    runCatching { pfd?.close() }
                    pfd = openedFd
                    renderer = pdf
                    pageCount = count
                    pageRatios = ratios
                }

                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    loadingRing.visibility = View.GONE
                    adapter.notifyDataSetChanged()
                    pagePill.visibility = View.VISIBLE
                    if (!vaultMode && !restoredInitialPage && count > 1) {
                        restoredInitialPage = true
                        val savedPage = ReadingHub.getProgress(applicationContext, file.absolutePath)?.position ?: 0
                        if (savedPage in 1 until count) {
                            currentPageIndex = savedPage
                            layoutManager.scrollToPositionWithOffset(savedPage, 0)
                            Notify.show(
                                this,
                                getString(R.string.msg_resumed_page, savedPage + 1),
                                iconRes = R.drawable.ic_doc
                            )
                        }
                    }
                    recycler.post { updatePageIndicator() }
                    fastScroller?.showBriefly()
                }
            } catch (sec: SecurityException) {
                runCatching { openedFd?.close() }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    loadingRing.visibility = View.GONE
                    if (supportsPasswordLoadParams()) {
                        promptPassword(wrong = password != null)
                    } else {
                        promptExternalPasswordFallback()
                    }
                }
            } catch (t: Throwable) {
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                runCatching { openedFd?.close() }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    loadingRing.visibility = View.GONE
                    if (cause is SecurityException ||
                        cause.javaClass.simpleName.contains("Password", ignoreCase = true)
                    ) {
                        if (supportsPasswordLoadParams()) {
                            promptPassword(wrong = password != null)
                        } else {
                            promptExternalPasswordFallback()
                        }
                    } else {
                        fail("Couldn't open this PDF")
                    }
                }
            }
        })
    }

    private fun promptPassword(wrong: Boolean) {
        if (isFinishing || isDestroyed) return
        val panel = LayoutInflater.from(this).inflate(R.layout.dialog_archive_password, null)
        val dialog = DialogCard.custom(this, panel, keyboardCard = true) ?: run {
            finish()
            return
        }
        val subView = panel.findViewById<TextView>(R.id.text_archive_pw_sub)
        val inputLayout = panel.findViewById<TextInputLayout>(R.id.input_layout_archive_pw)
        val editPw = panel.findViewById<TextInputEditText>(R.id.edit_archive_pw)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_archive_pw_cancel)
        val btnOk = panel.findViewById<MaterialButton>(R.id.btn_archive_pw_ok)

        subView.text = item.name
        if (wrong) inputLayout.error = getString(R.string.archive_password_wrong)

        var submitted = false
        fun submit() {
            val pw = editPw.text?.toString().orEmpty()
            if (pw.isEmpty()) {
                inputLayout.error = getString(R.string.archive_password_hint)
                return
            }
            submitted = true
            dialog.dismiss()
            openDocument(pw)
        }

        btnCancel.setOnClickListener {
            dialog.dismiss()
            finish()
        }
        btnOk.setOnClickListener { submit() }
        editPw.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        dialog.setOnCancelListener {
            if (!submitted) finish()
        }
        DialogCard.focusAndShowKeyboard(dialog, editPw)
    }

    private fun promptExternalPasswordFallback() {
        DialogCard.confirm(
            context = this,
            title = getString(R.string.archive_password_title),
            body = "This PDF is password-protected. Open it with another PDF app?",
            action = getString(R.string.action_open_with),
            onCancel = { finish() }
        ) {
            if (!FileOps.open(this, item)) {
                Notify.show(this, getString(R.string.msg_no_app_can_open_this_file), error = true, topCentered = true)
            }
            finish()
        }
    }

    private fun fail(message: String) {
        if (isFinishing) return
        Notify.show(this, message, error = true, topCentered = true)
        finish()
    }

    private fun showMoreMenu() {
        val topPdfTools = if (!vaultMode && pageCount > 0) {
            buildList {
                add(
                    SheetMenu.Entry(
                        getString(R.string.action_pdf_sign_fill),
                        R.drawable.ic_edit
                    ) {
                        openSignStudio()
                    }
                )
                if (pageCount >= 2) {
                    add(
                        SheetMenu.Entry(
                            getString(R.string.action_pdf_extract_pages),
                            R.drawable.ic_file_pdf
                        ) {
                            updatePageIndicator()
                            DocumentToolsUi.showExtractPdfPagesDialog(
                                activity = this@PdfActivity,
                                pdfFile = file,
                                pageCount = pageCount,
                                currentPageIndex = currentPageIndex
                            )
                        }
                    )
                }
            }
        } else emptyList()

        ViewerChrome.showDocumentMoreMenu(
            activity = this,
            item = item,
            vaultMode = vaultMode,
            extraTopEntries = topPdfTools,
            onBeforeTrash = {
                signController?.dismiss()
                clearPdfTextSelection()
                renderDeque.clear()
                synchronized(rendererLock) {
                    runCatching { renderer?.close() }
                    renderer = null
                    runCatching { pfd?.close() }
                    pfd = null
                }
            },
            onTrashFailed = {
                openDocument(null)
            }
        )
    }

    private fun openSignStudio() {
        if (vaultMode || pageCount <= 0) return
        clearPdfTextSelection()
        if (searchBar.isOpen) searchBar.setOpen(false)
        updatePageIndicator()
        signController?.dismiss()
        signController = PdfSignController(
            activity = this,
            hostContainer = viewerRoot,
            pdfFile = file,
            pageCount = pageCount,
            initialPageIndex = currentPageIndex
        ) {
            signController = null
        }
    }

    private fun updatePageIndicator() {
        val total = pageCount
        if (total <= 0) {
            pagePill.visibility = View.GONE
            return
        }
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        val cur = when {
            first == RecyclerView.NO_POSITION -> 0
            last == total - 1 && !recycler.canScrollVertically(1) -> total - 1
            else -> {
                val centerY = recycler.height / 2
                var bestPos = first
                var bestDist = Int.MAX_VALUE
                for (pos in first..max(first, last)) {
                    val v = layoutManager.findViewByPosition(pos) ?: continue
                    val mid = (v.top + v.bottom) / 2
                    val dist = abs(mid - centerY)
                    if (dist < bestDist) {
                        bestDist = dist
                        bestPos = pos
                    }
                }
                bestPos
            }
        }
        currentPageIndex = cur
        pagePill.text = "${cur + 1} / $total"
        if (pagePill.visibility != View.VISIBLE) pagePill.visibility = View.VISIBLE
    }

    private fun baseTargetWidthPx(): Int {
        val avail = (recycler.width - recycler.paddingLeft - recycler.paddingRight)
            .takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels - (20 * resources.displayMetrics.density).roundToInt())
        return (avail * 1.25f).roundToInt().coerceIn(640, 1920)
    }

    private fun requestHiResVisiblePages(scale: Float) {
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last < first) return
        val baseW = baseTargetWidthPx()
        val hiW = (baseW * scale.coerceIn(1.4f, 2.35f)).roundToInt().coerceIn(baseW, 2688)
        if (hiW <= baseW + 96) return
        for (pos in first..last) {
            val vh = recycler.findViewHolderForAdapterPosition(pos) as? PdfPageVH ?: continue
            renderPageInto(vh, pos, hiW)
        }
    }

    private fun renderPageInto(holder: PdfPageVH, pageIndex: Int, targetWidthPx: Int) {
        val key = "$pageIndex@$targetWidthPx"
        bitmapCache.get(key)?.let { cached ->
            holder.pageView.setPageBitmap(cached)
            return
        }
        // Paint lower-res base bitmap immediately if available while hi-res renders
        val baseKey = "$pageIndex@${baseTargetWidthPx()}"
        if (baseKey != key) {
            bitmapCache.get(baseKey)?.let { holder.pageView.setPageBitmap(it) }
        }

        enqueueLifo(Runnable {
            if (closed.get() || holder.boundPage != pageIndex) return@Runnable
            bitmapCache.get(key)?.let { already ->
                mainHandler.post {
                    if (!closed.get() && holder.boundPage == pageIndex) {
                        holder.pageView.setPageBitmap(already)
                    }
                }
                return@Runnable
            }
            var rendered: Bitmap? = null
            var updatedRatio = 0f
            synchronized(rendererLock) {
                val pdf = renderer ?: return@Runnable
                if (closed.get() || pageIndex !in 0 until pdf.pageCount) return@Runnable
                try {
                    pdf.openPage(pageIndex).use { page ->
                        val pw = page.width
                        val ph = page.height
                        if (pw <= 0 || ph <= 0) return@Runnable
                        val ratio = (ph.toFloat() / pw.toFloat()).coerceIn(0.2f, 6f)
                        updatedRatio = ratio
                        var dstW = targetWidthPx
                        var dstH = (dstW * ratio).roundToInt().coerceAtLeast(1)
                        val maxSide = 3200
                        if (dstH > maxSide) {
                            val s = maxSide.toFloat() / dstH.toFloat()
                            dstH = maxSide
                            dstW = (dstW * s).roundToInt().coerceAtLeast(1)
                        }
                        val bmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        rendered = bmp
                    }
                } catch (_: OutOfMemoryError) {
                    bitmapCache.trimToSize(bitmapCache.maxSize() / 2)
                } catch (_: Throwable) {
                }
            }
            val finalBmp = rendered ?: return@Runnable
            bitmapCache.put(key, finalBmp)
            mainHandler.post {
                if (closed.get()) return@post
                val ratios = pageRatios
                if (pageIndex in ratios.indices && updatedRatio > 0f && abs(ratios[pageIndex] - updatedRatio) > 0.015f) {
                    ratios[pageIndex] = updatedRatio
                    if (holder.boundPage == pageIndex) {
                        holder.updateAspectHeight(updatedRatio)
                    }
                }
                if (holder.boundPage == pageIndex) {
                    holder.pageView.setPageBitmap(finalBmp)
                }
            }
        })
    }

    // -------------------------------------------------------------- Long-press PDF text selection

    private fun screenToRecyclerPoint(screenX: Float, screenY: Float): PointF {
        val s = zoomContainer.currentScale.coerceAtLeast(1f)
        val px = zoomContainer.width / 2f
        val py = zoomContainer.height / 2f
        val rx = px + (screenX - px - zoomContainer.currentPanX) / s
        val ry = py + (screenY - py - zoomContainer.currentPanY) / s
        return PointF(rx, ry)
    }

    private fun pageNormToScreenPoint(pageIndex: Int, normX: Float, normY: Float): PointF? {
        val vh = recycler.findViewHolderForAdapterPosition(pageIndex) as? PdfPageVH ?: return null
        val pv = vh.pageView
        if (pv.width <= 0 || pv.height <= 0) return null
        val rx = pv.left + normX * pv.width
        val ry = pv.top + normY * pv.height
        val s = zoomContainer.currentScale.coerceAtLeast(1f)
        val px = zoomContainer.width / 2f
        val py = zoomContainer.height / 2f
        val sx = px + (rx - px) * s + zoomContainer.currentPanX
        val sy = py + (ry - py) * s + zoomContainer.currentPanY
        return PointF(sx, sy)
    }

    private fun hitTestSelectionHandle(screenX: Float, screenY: Float): Int {
        val sel = activeSelection ?: return HANDLE_NONE
        val touchRadius = 28f * resources.displayMetrics.density
        val r2 = touchRadius * touchRadius
        val startScreen = pageNormToScreenPoint(sel.pageIndex, sel.startHandle.x, sel.startHandle.y)
        val stopScreen = pageNormToScreenPoint(sel.pageIndex, sel.stopHandle.x, sel.stopHandle.y)
        val dStart = startScreen?.let {
            val dx = screenX - it.x
            val dy = screenY - (it.y + 8f * resources.displayMetrics.density)
            dx * dx + dy * dy
        } ?: Float.MAX_VALUE
        val dStop = stopScreen?.let {
            val dx = screenX - it.x
            val dy = screenY - (it.y + 8f * resources.displayMetrics.density)
            dx * dx + dy * dy
        } ?: Float.MAX_VALUE
        val best = min(dStart, dStop)
        if (best > r2) return HANDLE_NONE
        return if (dStart <= dStop) HANDLE_START else HANDLE_STOP
    }

    private fun handlePdfLongPress(screenX: Float, screenY: Float) {
        if (pageCount <= 0 || closed.get()) return
        val rPt = screenToRecyclerPoint(screenX, screenY)
        val child = recycler.findChildViewUnder(rPt.x, rPt.y) ?: return
        val vh = recycler.getChildViewHolder(child) as? PdfPageVH ?: return
        val pageIdx = vh.boundPage
        if (pageIdx !in 0 until pageCount) return
        val pv = vh.pageView
        if (pv.width <= 0 || pv.height <= 0) return
        val normX = ((rPt.x - pv.left) / pv.width.toFloat()).coerceIn(0f, 1f)
        val normY = ((rPt.y - pv.top) / pv.height.toFloat()).coerceIn(0f, 1f)

        zoomContainer.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val gen = selectionGeneration.incrementAndGet()

        enqueueLifo(Runnable {
            if (closed.get() || gen != selectionGeneration.get()) return@Runnable
            var nativeSel: PdfTextSelection? = null
            var fallbackPageText: String? = null

            if (PdfSelectionReflect.isSupported) {
                synchronized(rendererLock) {
                    val pdf = renderer
                    if (pdf != null && !closed.get() && pageIdx in 0 until pdf.pageCount) {
                        runCatching {
                            pdf.openPage(pageIdx).use { page ->
                                nativeSel = PdfSelectionReflect.selectWordNear(page, pageIdx, normX, normY)
                                if (nativeSel == null) {
                                    fallbackPageText = PdfSelectionReflect.extractPageText(page)
                                }
                            }
                        }
                    }
                }
            }

            if (nativeSel == null && fallbackPageText.isNullOrBlank()) {
                val pages = cachedFallbackPageTexts ?: DocSearch.extractPdfPagesForViewer(file, pageCount)
                    .also { cachedFallbackPageTexts = it }
                fallbackPageText = pages.getOrNull(pageIdx)?.trim()
                if (fallbackPageText.isNullOrBlank()) {
                    val ocrRuns = getOrRecognizePageOcrRuns(pageIdx)
                    if (ocrRuns.isNotEmpty()) {
                        fallbackPageText = ocrRuns.joinToString("\n") { it.text }.trim()
                    }
                }
            }

            mainHandler.post {
                if (closed.get() || isFinishing || isDestroyed || gen != selectionGeneration.get()) return@post
                val chosen = nativeSel
                if (chosen != null && chosen.text.isNotBlank()) {
                    applyPdfSelection(chosen, showToolbar = true)
                } else if (!fallbackPageText.isNullOrBlank()) {
                    showSelectablePageTextSheet(pageIdx, fallbackPageText.orEmpty())
                } else {
                    Notify.show(this, "No selectable text on this page")
                }
            }
        })
    }

    private var lastHandleQueryUptime: Long = 0L

    private fun handleSelectionHandleDrag(handleId: Int, screenX: Float, screenY: Float) {
        val current = activeSelection ?: return
        if (!PdfSelectionReflect.isSupported) return
        val now = SystemClock.uptimeMillis()
        if (now - lastHandleQueryUptime < 24L) return
        lastHandleQueryUptime = now

        val vh = recycler.findViewHolderForAdapterPosition(current.pageIndex) as? PdfPageVH ?: return
        val pv = vh.pageView
        if (pv.width <= 0 || pv.height <= 0) return
        val rPt = screenToRecyclerPoint(screenX, screenY)
        val fingerNormX = ((rPt.x - pv.left) / pv.width.toFloat()).coerceIn(0.005f, 0.995f)
        val fingerNormY = ((rPt.y - pv.top) / pv.height.toFloat()).coerceIn(0.005f, 0.995f)

        val anchorNorm = if (handleId == HANDLE_START) current.stopHandle else current.startHandle
        val startNorm = if (handleId == HANDLE_START) PointF(fingerNormX, fingerNormY) else anchorNorm
        val stopNorm = if (handleId == HANDLE_START) anchorNorm else PointF(fingerNormX, fingerNormY)
        val pageIdx = current.pageIndex
        val gen = selectionGeneration.incrementAndGet()

        enqueueLifo(Runnable {
            if (closed.get() || gen != selectionGeneration.get()) return@Runnable
            var updated: PdfTextSelection? = null
            synchronized(rendererLock) {
                val pdf = renderer ?: return@Runnable
                if (closed.get() || pageIdx !in 0 until pdf.pageCount) return@Runnable
                runCatching {
                    pdf.openPage(pageIdx).use { page ->
                        updated = PdfSelectionReflect.selectBetweenNorm(
                            page = page,
                            pageIndex = pageIdx,
                            startNormX = startNorm.x,
                            startNormY = startNorm.y,
                            stopNormX = stopNorm.x,
                            stopNormY = stopNorm.y
                        )
                    }
                }
            }
            val nextSel = updated ?: return@Runnable
            mainHandler.post {
                if (!closed.get() && gen == selectionGeneration.get() && nextSel.text.isNotBlank()) {
                    applyPdfSelection(nextSel, showToolbar = true)
                }
            }
        })
    }

    private fun selectAllOnCurrentSelectionPage() {
        val pageIdx = activeSelection?.pageIndex ?: return
        if (!PdfSelectionReflect.isSupported) return
        val gen = selectionGeneration.incrementAndGet()
        enqueueLifo(Runnable {
            if (closed.get() || gen != selectionGeneration.get()) return@Runnable
            var allSel: PdfTextSelection? = null
            synchronized(rendererLock) {
                val pdf = renderer ?: return@Runnable
                if (closed.get() || pageIdx !in 0 until pdf.pageCount) return@Runnable
                runCatching {
                    pdf.openPage(pageIdx).use { page ->
                        allSel = PdfSelectionReflect.selectAllOnPage(page, pageIdx)
                    }
                }
            }
            val res = allSel ?: return@Runnable
            mainHandler.post {
                if (!closed.get() && gen == selectionGeneration.get() && res.text.isNotBlank()) {
                    applyPdfSelection(res, showToolbar = true)
                }
            }
        })
    }

    private fun applyPdfSelection(sel: PdfTextSelection, showToolbar: Boolean) {
        activeSelection = sel
        refreshVisibleSelections()
        if (showToolbar) {
            ensureSelectionActionMode()
            selectionActionMode?.invalidateContentRect()
        }
    }

    private fun clearPdfTextSelection() {
        selectionGeneration.incrementAndGet()
        if (activeSelection != null) {
            activeSelection = null
            refreshVisibleSelections()
        }
        val mode = selectionActionMode
        selectionActionMode = null
        mode?.finish()
    }

    private fun refreshVisibleSelections() {
        val scale = if (::zoomContainer.isInitialized) zoomContainer.currentScale else 1f
        val sel = activeSelection
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i) ?: continue
            val vh = recycler.getChildViewHolder(child) as? PdfPageVH ?: continue
            val pageSel = if (sel != null && sel.pageIndex == vh.boundPage) sel else null
            vh.pageView.setSelection(pageSel, scale)
        }
    }

    private fun ensureSelectionActionMode() {
        if (selectionActionMode != null) return
        val callback = object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, MENU_COPY, 0, android.R.string.copy)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, MENU_SELECT_ALL, 1, android.R.string.selectAll)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                if (!vaultMode) {
                    menu.add(0, MENU_SHARE, 2, getString(R.string.action_share))
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    // Match Android's selectable TextView: offer installed read-only
                    // PROCESS_TEXT actions without exporting vault content.
                    val request = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
                    @Suppress("DEPRECATION")
                    val handlers = runCatching { packageManager.queryIntentActivities(request, 0) }.getOrDefault(emptyList())
                    for (handler in handlers) {
                        val info = handler.activityInfo ?: continue
                        if (!info.exported && info.packageName != packageName) continue
                        val permission = info.permission
                        if (permission != null && checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) continue
                        val label = runCatching { handler.loadLabel(packageManager) }.getOrNull() ?: continue
                        val action = Intent(request).setClassName(info.packageName, info.name)
                            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                        menu.add(label).apply {
                            intent = action
                            setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                        }
                    }
                }
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val txt = activeSelection?.text.orEmpty()
                return when (item.itemId) {
                    MENU_COPY -> {
                        if (txt.isNotEmpty()) {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("PDF text", txt))
                            Notify.show(this@PdfActivity, "Copied to clipboard")
                        }
                        clearPdfTextSelection()
                        true
                    }
                    MENU_SELECT_ALL -> {
                        selectAllOnCurrentSelectionPage()
                        true
                    }
                    MENU_SHARE -> {
                        if (txt.isNotEmpty() && !vaultMode) {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, txt)
                            }
                            startActivity(Intent.createChooser(send, getString(R.string.action_share)))
                        }
                        clearPdfTextSelection()
                        true
                    }
                    else -> {
                        val action = item.intent
                        if (!vaultMode && txt.isNotEmpty() && action?.action == Intent.ACTION_PROCESS_TEXT) {
                            val request = Intent(action).putExtra(Intent.EXTRA_PROCESS_TEXT, txt)
                            val opened = runCatching { startActivity(request) }.isSuccess
                            if (!opened) Notify.show(this@PdfActivity, getString(R.string.text_process_unavailable))
                            clearPdfTextSelection()
                            true
                        } else false
                    }
                }
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (selectionActionMode === mode) {
                    selectionActionMode = null
                    if (activeSelection != null) {
                        activeSelection = null
                        refreshVisibleSelections()
                    }
                }
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val sel = activeSelection
                if (sel == null || sel.rects.isEmpty()) {
                    outRect.set(view.width / 4, view.height / 4, view.width * 3 / 4, view.height / 2)
                    return
                }
                var minX = Float.MAX_VALUE
                var minY = Float.MAX_VALUE
                var maxX = -Float.MAX_VALUE
                var maxY = -Float.MAX_VALUE
                for (r in sel.rects) {
                    val tl = pageNormToScreenPoint(sel.pageIndex, r.left, r.top) ?: continue
                    val br = pageNormToScreenPoint(sel.pageIndex, r.right, r.bottom) ?: continue
                    minX = min(minX, tl.x)
                    minY = min(minY, tl.y)
                    maxX = max(maxX, br.x)
                    maxY = max(maxY, br.y)
                }
                if (minX <= maxX && minY <= maxY) {
                    val pad = (10 * resources.displayMetrics.density).roundToInt()
                    outRect.set(
                        minX.roundToInt().coerceIn(0, view.width),
                        (minY.roundToInt() - pad).coerceIn(0, view.height),
                        maxX.roundToInt().coerceIn(0, view.width),
                        (maxY.roundToInt() + pad * 2).coerceIn(0, view.height)
                    )
                } else {
                    outRect.set(view.width / 4, view.height / 4, view.width * 3 / 4, view.height / 2)
                }
            }
        }
        selectionActionMode = zoomContainer.startActionMode(callback, ActionMode.TYPE_FLOATING)
    }

    /**
     * Fallback selectable sheet for Android 10–11 devices without S Extensions 13
     * `PdfRenderer.Page.selectContent`, providing full native long-press text selection.
     */
    private fun showSelectablePageTextSheet(pageIndex: Int, pageText: String) {
        val density = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).roundToInt()

        val dialog = BottomSheetDialog(this)
        val rootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(20f))
            setBackgroundColor(Color.WHITE)
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = getString(R.string.pdf_select_text_title, pageIndex + 1)
            setTextColor(0xFF0F172A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val copyAllBtn = TextView(this).apply {
            text = getString(android.R.string.copy)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = 99f * density
                setColor(0xFF1E293B.toInt())
            }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("PDF page text", pageText))
                Notify.show(this@PdfActivity, "Copied to clipboard")
                dialog.dismiss()
            }
        }
        headerRow.addView(titleTv)
        headerRow.addView(copyAllBtn)
        rootCol.addView(headerRow)

        val scrollBox = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.52f).roundToInt()
            ).apply {
                topMargin = dp(12f)
            }
            background = GradientDrawable().apply {
                cornerRadius = 8f * density
                setColor(0xFFF8FAFC.toInt())
                setStroke(dp(1f).coerceAtLeast(1), 0xFFCBD5E1.toInt())
            }
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            clipToPadding = false
        }
        val selectableTv = TextView(this).apply {
            text = pageText
            setTextColor(0xFF0F172A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setLineSpacing(dp(4f).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        SelectionActions.protectVault(selectableTv, vaultMode)
        scrollBox.addView(
            selectableTv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        rootCol.addView(scrollBox)
        dialog.setContentView(rootCol)
        if (vaultMode) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    // -------------------------------------------------------------- Search in document

    private val pendingSearchRunnable = Runnable {
        executeSearchNow(searchBar.query)
    }

    private fun scheduleSearch(rawQuery: String) {
        mainHandler.removeCallbacks(pendingSearchRunnable)
        if (rawQuery.isBlank()) {
            searchGeneration.incrementAndGet()
            clearSearchHighlights()
            return
        }
        mainHandler.postDelayed(pendingSearchRunnable, 220L)
    }

    private fun clearSearchHighlights() {
        searchMatches = emptyList()
        currentMatchIdx = 0
        matchesByPage = emptyMap()
        searchBar.setCounter(visible = false, label = "", navEnabled = false)
        refreshVisibleHighlights()
    }

    private fun executeSearchNow(rawQuery: String) {
        val needle = rawQuery.trim()
        if (needle.isEmpty() || pageCount <= 0) {
            clearSearchHighlights()
            return
        }
        val myGen = searchGeneration.incrementAndGet()
        enqueueFifo(Runnable {
            if (closed.get() || myGen != searchGeneration.get()) return@Runnable
            val found = searchPdfPages(needle, myGen) ?: return@Runnable
            mainHandler.post {
                if (closed.get() || myGen != searchGeneration.get()) return@post
                searchMatches = found
                currentMatchIdx = 0
                if (found.isEmpty()) {
                    searchBar.setCounter(visible = true, label = "0", navEnabled = false)
                    matchesByPage = emptyMap()
                    refreshVisibleHighlights()
                } else {
                    applyActiveMatch(scrollToIt = true)
                }
            }
        })
    }

    private fun stepMatch(delta: Int) {
        val total = searchMatches.size
        if (total <= 0) return
        currentMatchIdx = (currentMatchIdx + delta + total) % total
        applyActiveMatch(scrollToIt = true)
    }

    private fun applyActiveMatch(scrollToIt: Boolean) {
        val total = searchMatches.size
        if (total <= 0) return
        val idx = currentMatchIdx.coerceIn(0, total - 1)
        searchBar.setCounter(visible = true, label = "${idx + 1}/$total", navEnabled = true)
        val map = HashMap<Int, MutableList<Pair<RectF, Boolean>>>()
        searchMatches.forEachIndexed { i, m ->
            if (m.rects.isNotEmpty()) {
                val list = map.getOrPut(m.pageIndex) { ArrayList() }
                val active = (i == idx)
                for (r in m.rects) {
                    list.add(r to active)
                }
            }
        }
        matchesByPage = map
        refreshVisibleHighlights()

        if (scrollToIt) {
            val hit = searchMatches[idx]
            val pageRatio = pageRatios.getOrElse(hit.pageIndex) { 1.4142f }
            val availW = (recycler.width - recycler.paddingLeft - recycler.paddingRight).coerceAtLeast(1)
            val estPageH = availW * pageRatio
            val relY = hit.rects.firstOrNull()?.centerY() ?: 0.1f
            val targetOffset = (recycler.paddingTop + (recycler.height - recycler.paddingTop) * 0.25f - estPageH * relY).roundToInt()
            layoutManager.scrollToPositionWithOffset(hit.pageIndex, targetOffset)
            recycler.post {
                refreshVisibleHighlights()
                updatePageIndicator()
            }
        }
    }

    private fun refreshVisibleHighlights() {
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i) ?: continue
            val vh = recycler.getChildViewHolder(child) as? PdfPageVH ?: continue
            val p = vh.boundPage
            vh.pageView.setHighlights(matchesByPage[p].orEmpty())
        }
    }

    private fun searchPdfPages(needle: String, gen: Int): List<NormMatch>? {
        val searchMethod = try {
            PdfRenderer.Page::class.java.getMethod("searchText", String::class.java)
        } catch (_: Throwable) {
            null
        }

        if (searchMethod != null) {
            val out = ArrayList<NormMatch>()
            val total = pageCount
            for (pIdx in 0 until total) {
                if (closed.get() || gen != searchGeneration.get()) return null
                synchronized(rendererLock) {
                    val pdf = renderer ?: return null
                    if (pIdx >= pdf.pageCount) return@synchronized
                    try {
                        pdf.openPage(pIdx).use { page ->
                            val pw = page.width.toFloat().coerceAtLeast(1f)
                            val ph = page.height.toFloat().coerceAtLeast(1f)
                            val rawList = searchMethod.invoke(page, needle) as? List<*> ?: emptyList<Any>()
                            for (matchObj in rawList) {
                                if (matchObj == null) continue
                                val boundsMethod = matchObj.javaClass.getMethod("getBounds")
                                val rectList = boundsMethod.invoke(matchObj) as? List<*> ?: continue
                                val normRects = ArrayList<RectF>(rectList.size)
                                for (rObj in rectList) {
                                    when (rObj) {
                                        is RectF -> normRects.add(
                                            RectF(rObj.left / pw, rObj.top / ph, rObj.right / pw, rObj.bottom / ph)
                                        )
                                        is Rect -> normRects.add(
                                            RectF(rObj.left / pw, rObj.top / ph, rObj.right / pw, rObj.bottom / ph)
                                        )
                                    }
                                }
                                if (normRects.isNotEmpty()) {
                                    out.add(NormMatch(pIdx, normRects))
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            if (out.isNotEmpty()) return out
        }

        // Fallback for Android 10–14 or PDFs with non-standard encodings:
        // delegate per-page PDF text extraction to DocSearch (ToUnicode CMap + XRef aware).
        val pages = cachedFallbackPageTexts ?: DocSearch.extractPdfPagesForViewer(file, pageCount).also {
            cachedFallbackPageTexts = it
        }
        if (closed.get() || gen != searchGeneration.get()) return null
        if (pages.any { it.isNotBlank() }) {
            val out = ArrayList<NormMatch>()
            pages.forEachIndexed { pIdx, text ->
                var from = 0
                while (true) {
                    val hit = text.indexOf(needle, from, ignoreCase = true)
                    if (hit < 0) break
                    out.add(NormMatch(pIdx, emptyList()))
                    from = hit + needle.length
                    if (out.size >= 500) return out
                }
            }
            return out
        }

        // Legacy scanned / image-only PDFs with no embedded text stream:
        // run cached on-device OCR per page and highlight exact matched bounding boxes.
        val ocrOut = ArrayList<NormMatch>()
        val scanLimit = min(pageCount, 24)
        for (pIdx in 0 until scanLimit) {
            if (closed.get() || gen != searchGeneration.get()) return null
            val runs = getOrRecognizePageOcrRuns(pIdx)
            if (runs.isEmpty()) continue
            val rects = PdfOcrEngine.findRunMatches(runs, needle)
            for (r in rects) {
                ocrOut.add(NormMatch(pIdx, listOf(r)))
                if (ocrOut.size >= 500) return ocrOut
            }
        }
        return ocrOut
    }

    private fun getOrRecognizePageOcrRuns(pageIdx: Int): List<PdfOcrEngine.PdfTextRun> {
        cachedOcrPageRuns[pageIdx]?.let { return it }
        if (closed.get()) return emptyList()
        val bmp: Bitmap = synchronized(rendererLock) {
            val pdf = renderer ?: return emptyList()
            if (pageIdx !in 0 until pdf.pageCount) return emptyList()
            try {
                pdf.openPage(pageIdx).use { page ->
                    val pw = page.width.coerceAtLeast(1)
                    val ph = page.height.coerceAtLeast(1)
                    val scale = 1760f / max(pw, ph).toFloat()
                    val bw = (pw * scale).roundToInt().coerceAtLeast(1)
                    val bh = (ph * scale).roundToInt().coerceAtLeast(1)
                    Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(Color.WHITE)
                        page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            } catch (_: Throwable) {
                null
            }
        } ?: return emptyList()

        return try {
            val runs = PdfOcrEngine.recognizeTextRuns(applicationContext, bmp, closed)
            cachedOcrPageRuns[pageIdx] = runs
            runs
        } finally {
            bmp.recycle()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!vaultMode && ::file.isInitialized && file.isFile && pageCount > 1) {
            ReadingHub.saveProgress(
                applicationContext,
                file.absolutePath,
                currentPageIndex,
                pageCount,
                ReadingHub.Kind.PDF
            )
        }
        if (vaultMode && !isChangingConfigurations && !isFinishing) {
            VaultManager.launchingInternalVaultViewer = false
            com.supafile.app.util.BiometricAuth.invalidateSession()
            finish()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            bitmapCache.evictAll()
        }
    }

    override fun onDestroy() {
        clearPdfTextSelection()
        closed.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        renderDeque.clear()
        renderWorker?.interrupt()
        synchronized(rendererLock) {
            runCatching { renderer?.close() }
            renderer = null
            runCatching { pfd?.close() }
            pfd = null
        }
        bitmapCache.evictAll()
        if (isFinishing && vaultMode) {
            VaultManager.wipeSingleTempFile(vaultTempPath)
        }
        super.onDestroy()
    }

    // -------------------------------------------------------------- Adapter & Views

    private inner class PdfPageAdapter : RecyclerView.Adapter<PdfPageVH>() {
        override fun getItemCount(): Int = pageCount

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PdfPageVH {
            val pageView = PdfPageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            return PdfPageVH(pageView)
        }

        override fun onBindViewHolder(holder: PdfPageVH, position: Int) {
            holder.boundPage = position
            val ratio = pageRatios.getOrElse(position) { 1.4142f }
            holder.pageView.showBottomSeparator = position < pageCount - 1
            holder.updateAspectHeight(ratio)
            holder.pageView.clearPageBitmap()
            holder.pageView.setHighlights(matchesByPage[position].orEmpty())
            val scale = zoomContainer.currentScale
            val sel = activeSelection?.takeIf { it.pageIndex == position }
            holder.pageView.setSelection(sel, scale)
            val baseW = baseTargetWidthPx()
            val targetW = if (scale > 1.35f) {
                (baseW * scale.coerceIn(1.4f, 2.35f)).roundToInt().coerceIn(baseW, 2688)
            } else {
                baseW
            }
            renderPageInto(holder, position, targetW)
        }

        override fun onViewRecycled(holder: PdfPageVH) {
            holder.boundPage = RecyclerView.NO_POSITION
            holder.pageView.showBottomSeparator = false
            holder.pageView.clearPageBitmap()
            holder.pageView.setHighlights(emptyList())
            holder.pageView.setSelection(null, 1f)
        }
    }

    private inner class PdfPageVH(val pageView: PdfPageView) : RecyclerView.ViewHolder(pageView) {
        @Volatile var boundPage: Int = RecyclerView.NO_POSITION

        fun updateAspectHeight(ratio: Float) {
            pageView.aspectRatio = ratio
            pageView.requestLayout()
        }
    }

    /**
     * Full-bleed white paper sheet view that sizes itself proportionally from [aspectRatio],
     * draws the rendered [Bitmap], search match highlights, native long-press text selection
     * overlays + teardrop handles, and a thin black horizontal page separator line.
     */
    private class PdfPageView(context: Context) : View(context) {
        var aspectRatio: Float = 1.4142f
        var showBottomSeparator: Boolean = false
        private var bitmap: Bitmap? = null
        private var highlights: List<Pair<RectF, Boolean>> = emptyList()
        private var selection: PdfTextSelection? = null
        private var hostScale: Float = 1f
        private val density = resources.displayMetrics.density
        private val dstRect = RectF()
        private val hiRect = RectF()
        private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private val highlightCurrentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = HIGHLIGHT_CURRENT
            style = Paint.Style.FILL
        }
        private val highlightOtherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = HIGHLIGHT_OTHER
            style = Paint.Style.FILL
        }
        private val selectionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x4D2563EB
            style = Paint.Style.FILL
        }
        private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF2563EB.toInt()
            style = Paint.Style.FILL
        }
        private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
        }
        private val separatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = PAGE_SEPARATOR_COLOR
            style = Paint.Style.STROKE
            strokeWidth = (1.15f * density).coerceAtLeast(1f)
        }
        private val cornerRadiusPx = 3f * density

        init {
            setBackgroundColor(Color.WHITE)
        }

        fun setPageBitmap(bmp: Bitmap) {
            bitmap = bmp
            invalidate()
        }

        fun clearPageBitmap() {
            bitmap = null
            invalidate()
        }

        fun setHighlights(items: List<Pair<RectF, Boolean>>) {
            if (highlights == items) return
            highlights = items
            invalidate()
        }

        fun setSelection(sel: PdfTextSelection?, currentScale: Float) {
            if (selection == sel && abs(hostScale - currentScale) < 0.02f) return
            selection = sel
            hostScale = currentScale.coerceAtLeast(1f)
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
            val h = (w * aspectRatio).roundToInt().coerceAtLeast(1)
            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val bmp = bitmap
            if (bmp != null && !bmp.isRecycled) {
                dstRect.set(0f, 0f, w, h)
                canvas.drawBitmap(bmp, null, dstRect, bmpPaint)
            }
            if (highlights.isNotEmpty()) {
                for ((norm, isCurrent) in highlights) {
                    hiRect.set(
                        norm.left * w,
                        norm.top * h,
                        norm.right * w,
                        norm.bottom * h
                    )
                    hiRect.inset(-2f, -2f)
                    canvas.drawRoundRect(
                        hiRect,
                        cornerRadiusPx,
                        cornerRadiusPx,
                        if (isCurrent) highlightCurrentPaint else highlightOtherPaint
                    )
                }
            }
            val sel = selection
            if (sel != null && sel.rects.isNotEmpty()) {
                val invScale = 1f / hostScale.coerceAtLeast(1f)
                val selCorner = 2.5f * density * invScale
                for (norm in sel.rects) {
                    hiRect.set(
                        norm.left * w,
                        norm.top * h,
                        norm.right * w,
                        norm.bottom * h
                    )
                    canvas.drawRoundRect(hiRect, selCorner, selCorner, selectionFillPaint)
                }
                val r = (7.5f * density * invScale).coerceAtLeast(3f)
                handleRingPaint.strokeWidth = (1.6f * density * invScale).coerceAtLeast(1f)
                val sx = (sel.startHandle.x * w).coerceIn(r + 2f, (w - r - 2f).coerceAtLeast(r + 2f))
                val sy = (sel.startHandle.y * h + r).coerceIn(r + 2f, (h - r - 2f).coerceAtLeast(r + 2f))
                val ex = (sel.stopHandle.x * w).coerceIn(r + 2f, (w - r - 2f).coerceAtLeast(r + 2f))
                val ey = (sel.stopHandle.y * h + r).coerceIn(r + 2f, (h - r - 2f).coerceAtLeast(r + 2f))
                canvas.drawCircle(sx, sy, r, handleFillPaint)
                canvas.drawCircle(sx, sy, r, handleRingPaint)
                canvas.drawCircle(ex, ey, r, handleFillPaint)
                canvas.drawCircle(ex, ey, r, handleRingPaint)
            }
            if (showBottomSeparator) {
                val y = h - separatorPaint.strokeWidth * 0.5f
                canvas.drawLine(0f, y, w, y, separatorPaint)
            }
        }
    }

    /**
     * Reflection bridge to Android S Extensions 13+ / API 35+ `PdfRenderer.Page.selectContent`
     * and `getTextContents()`, degrading gracefully on older Android versions.
     */
    private object PdfSelectionReflect {
        private val boundaryClass: Class<*>? = runCatching {
            Class.forName("android.graphics.pdf.models.selection.SelectionBoundary")
        }.getOrNull()

        private val boundaryPointCtor = runCatching {
            boundaryClass?.getConstructor(Point::class.java)
        }.getOrNull()

        private val boundaryIndexCtor = runCatching {
            boundaryClass?.getConstructor(Int::class.javaPrimitiveType)
        }.getOrNull()

        private val selectContentMethod = runCatching {
            val bCls = boundaryClass ?: return@runCatching null
            PdfRenderer.Page::class.java.getMethod("selectContent", bCls, bCls)
        }.getOrNull()

        private val getTextContentsMethod = runCatching {
            PdfRenderer.Page::class.java.getMethod("getTextContents")
        }.getOrNull()

        val isSupported: Boolean
            get() = selectContentMethod != null && boundaryPointCtor != null

        fun selectWordNear(
            page: PdfRenderer.Page,
            pageIndex: Int,
            normX: Float,
            normY: Float
        ): PdfTextSelection? {
            val pw = page.width.coerceAtLeast(1)
            val ph = page.height.coerceAtLeast(1)
            val cx = (normX * pw).roundToInt().coerceIn(0, pw - 1)
            val cy = (normY * ph).roundToInt().coerceIn(0, ph - 1)
            val offsets = arrayOf(
                0 to 0, -6 to 0, 6 to 0, 0 to -6, 0 to 6, -12 to 0, 12 to 0
            )
            for ((ox, oy) in offsets) {
                val px = (cx + ox).coerceIn(0, pw - 1)
                val py = (cy + oy).coerceIn(0, ph - 1)
                val hit = invokeSelectPoints(page, pageIndex, Point(px, py), Point(px, py))
                if (hit != null && hit.text.isNotBlank()) return hit
            }
            return null
        }

        fun selectBetweenNorm(
            page: PdfRenderer.Page,
            pageIndex: Int,
            startNormX: Float,
            startNormY: Float,
            stopNormX: Float,
            stopNormY: Float
        ): PdfTextSelection? {
            val pw = page.width.coerceAtLeast(1)
            val ph = page.height.coerceAtLeast(1)
            val sPt = Point(
                (startNormX * pw).roundToInt().coerceIn(0, pw - 1),
                (startNormY * ph).roundToInt().coerceIn(0, ph - 1)
            )
            val ePt = Point(
                (stopNormX * pw).roundToInt().coerceIn(0, pw - 1),
                (stopNormY * ph).roundToInt().coerceIn(0, ph - 1)
            )
            return invokeSelectPoints(page, pageIndex, sPt, ePt)
        }

        fun selectAllOnPage(page: PdfRenderer.Page, pageIndex: Int): PdfTextSelection? {
            val idxCtor = boundaryIndexCtor ?: return null
            val selMethod = selectContentMethod ?: return null
            return try {
                val bStart = idxCtor.newInstance(0) ?: return null
                val bStop = idxCtor.newInstance(Int.MAX_VALUE) ?: return null
                val selObj = selMethod.invoke(page, bStart, bStop) ?: return null
                parsePageSelection(selObj, pageIndex, page.width.toFloat(), page.height.toFloat())
            } catch (_: Throwable) {
                null
            }
        }

        fun extractPageText(page: PdfRenderer.Page): String? {
            val m = getTextContentsMethod ?: return null
            return try {
                val list = m.invoke(page) as? List<*> ?: return null
                val sb = StringBuilder()
                for (item in list) {
                    if (item == null) continue
                    val txt = item.javaClass.getMethod("getText").invoke(item) as? String ?: continue
                    if (txt.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append("\n\n")
                        sb.append(txt.trim())
                    }
                }
                sb.toString().takeIf { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
        }

        private fun invokeSelectPoints(
            page: PdfRenderer.Page,
            pageIndex: Int,
            pStart: Point,
            pStop: Point
        ): PdfTextSelection? {
            val ptCtor = boundaryPointCtor ?: return null
            val selMethod = selectContentMethod ?: return null
            return try {
                val bStart = ptCtor.newInstance(pStart) ?: return null
                val bStop = ptCtor.newInstance(pStop) ?: return null
                val selObj = selMethod.invoke(page, bStart, bStop) ?: return null
                parsePageSelection(selObj, pageIndex, page.width.toFloat(), page.height.toFloat())
            } catch (_: Throwable) {
                null
            }
        }

        private fun parsePageSelection(
            selObj: Any,
            pageIndex: Int,
            pwRaw: Float,
            phRaw: Float
        ): PdfTextSelection? {
            val pw = pwRaw.coerceAtLeast(1f)
            val ph = phRaw.coerceAtLeast(1f)
            val selCls = selObj.javaClass
            val contents = selCls.getMethod("getSelectedTextContents").invoke(selObj) as? List<*>
                ?: return null
            val normRects = ArrayList<RectF>()
            val textBuf = StringBuilder()
            for (tc in contents) {
                if (tc == null) continue
                val tcCls = tc.javaClass
                val t = tcCls.getMethod("getText").invoke(tc) as? String
                if (!t.isNullOrEmpty()) {
                    if (textBuf.isNotEmpty() && !textBuf.endsWith('\n') && !textBuf.endsWith(' ')) {
                        textBuf.append(' ')
                    }
                    textBuf.append(t)
                }
                val bList = tcCls.getMethod("getBounds").invoke(tc) as? List<*> ?: continue
                for (rObj in bList) {
                    when (rObj) {
                        is RectF -> normRects.add(
                            RectF(rObj.left / pw, rObj.top / ph, rObj.right / pw, rObj.bottom / ph)
                        )
                        is Rect -> normRects.add(
                            RectF(rObj.left / pw, rObj.top / ph, rObj.right / pw, rObj.bottom / ph)
                        )
                    }
                }
            }
            val finalText = textBuf.toString().trim()
            if (finalText.isEmpty() || normRects.isEmpty()) return null

            val firstRect = normRects.first()
            val lastRect = normRects.last()
            val startPt = runCatching {
                val startB = selCls.getMethod("getStart").invoke(selObj)
                val pt = startB?.javaClass?.getMethod("getPoint")?.invoke(startB) as? Point
                if (pt != null) PointF((pt.x / pw).coerceIn(0f, 1f), max(firstRect.bottom, pt.y / ph).coerceIn(0f, 1f))
                else null
            }.getOrNull() ?: PointF(firstRect.left.coerceIn(0f, 1f), firstRect.bottom.coerceIn(0f, 1f))

            val stopPt = runCatching {
                val stopB = selCls.getMethod("getStop").invoke(selObj)
                val pt = stopB?.javaClass?.getMethod("getPoint")?.invoke(stopB) as? Point
                if (pt != null) PointF((pt.x / pw).coerceIn(0f, 1f), max(lastRect.bottom, pt.y / ph).coerceIn(0f, 1f))
                else null
            }.getOrNull() ?: PointF(lastRect.right.coerceIn(0f, 1f), lastRect.bottom.coerceIn(0f, 1f))

            return PdfTextSelection(
                pageIndex = pageIndex,
                rects = normRects,
                startHandle = startPt,
                stopHandle = stopPt,
                text = finalText
            )
        }
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_VAULT_MODE = "vault_mode"
        private const val EXTRA_DISPLAY_NAME = "vault_display_name"
        const val PAGE_SEPARATOR_COLOR = 0xFF141414.toInt()
        private const val HIGHLIGHT_CURRENT = 0xB3FFC107.toInt()
        private const val HIGHLIGHT_OTHER = 0x59FFC107
        private const val HANDLE_NONE = 0
        private const val HANDLE_START = 1
        private const val HANDLE_STOP = 2
        private const val MENU_COPY = 1
        private const val MENU_SELECT_ALL = 2
        private const val MENU_SHARE = 3

        fun open(context: Context, item: FileItem, externalSession: Boolean = false) {
            val intent = Intent(context, PdfActivity::class.java)
                .putExtra(EXTRA_PATH, item.path)
                .putExtra(ExternalOpen.EXTRA_EXTERNAL_SESSION, externalSession)
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun openFromVault(context: Context, tempFile: File, displayName: String) {
            VaultManager.launchingInternalVaultViewer = true
            val intent = Intent(context, PdfActivity::class.java)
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

