package com.supafile.app.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.supafile.app.R
import com.supafile.app.engine.DocumentTools
import com.supafile.app.engine.DocumentTools.StampPlacement
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight zero-dependency PDF Sign & Fill studio attached inside [PdfActivity]:
 * - Smooth quadratic Bézier finger-signature pad (`Blue` / `Black` ink + private reusable signature).
 * - One-tap local date or custom text stamp.
 * - Aspect-locked drag & corner-resize placement across any page, saved to `<name>_signed.pdf`.
 */
class PdfSignController(
    private val activity: Activity,
    private val hostContainer: FrameLayout,
    private val pdfFile: File,
    private val pageCount: Int,
    initialPageIndex: Int,
    private val onClosed: () -> Unit
) {
    private data class MutableStamp(
        val pageIndex: Int,
        val bitmap: Bitmap,
        var normLeft: Float,
        var normTop: Float,
        var normWidth: Float,
        var normHeight: Float,
        val stampText: String? = null
    )

    private companion object {
        private const val INK_BLUE = -0xE1C576 // #1E3A8A classic ballpoint blue
        private const val INK_BLACK = -0xEEEFEE // #111012 deep ink black
        private const val SAVED_SIG_FILENAME = "supa_saved_signature.png"
    }

    private val dp = activity.resources.displayMetrics.density
    private fun px(v: Float): Int = (v * dp).roundToInt()

    private var activePage: Int = initialPageIndex.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    private val stamps = ArrayList<MutableStamp>()
    private var selectedStamp: MutableStamp? = null
    private var previewBitmap: Bitmap? = null
    private var previewGen: Int = 0
    private var closed = false

    private val rootOverlay: LinearLayout
    private val pageLabel: TextView
    private val btnPrevPage: ImageButton
    private val btnNextPage: ImageButton
    private val btnSavePdf: MaterialButton
    private val stageView: StampStageView

    val isActive: Boolean get() = !closed && rootOverlay.parent != null

    init {
        val surface = ThemeHelper.resolveColor(activity, "colorSurface")
        val surfaceHigh = ThemeHelper.resolveColor(activity, "colorSurfaceContainerHigh")
        val onSurface = ThemeHelper.resolveColor(activity, "colorOnSurface")
        val onVariant = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")
        val accent = ThemeHelper.resolveColor(activity, "colorPrimary")

        rootOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            isClickable = true
            isFocusable = true
        }

        // Top studio bar: Close | < Page X / Y > | Save PDF
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(surfaceHigh)
            setPadding(px(8f), px(6f), px(12f), px(6f))
        }
        val btnClose = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(onSurface)
            setBackgroundResource(android.R.color.transparent)
            contentDescription = activity.getString(R.string.action_cancel)
            setOnClickListener { dismiss() }
        }
        topBar.addView(btnClose, LinearLayout.LayoutParams(px(40f), px(40f)))

        val pagerBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        btnPrevPage = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_chevron_right)
            rotation = 180f
            imageTintList = ColorStateList.valueOf(onVariant)
            setBackgroundResource(android.R.color.transparent)
            setOnClickListener { switchPage(activePage - 1) }
        }
        pageLabel = TextView(activity).apply {
            setTextColor(onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            paint.isFakeBoldText = true
            setPadding(px(6f), 0, px(6f), 0)
        }
        btnNextPage = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = ColorStateList.valueOf(onVariant)
            setBackgroundResource(android.R.color.transparent)
            setOnClickListener { switchPage(activePage + 1) }
        }
        pagerBox.addView(btnPrevPage, LinearLayout.LayoutParams(px(34f), px(34f)))
        pagerBox.addView(pageLabel)
        pagerBox.addView(btnNextPage, LinearLayout.LayoutParams(px(34f), px(34f)))
        topBar.addView(pagerBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val filledAttr = ThemeHelper.resolveAttrId(activity, "materialButtonStyle")
        val tonalAttr = ThemeHelper.resolveAttrId(activity, "materialButtonTonalStyle")
        btnSavePdf = MaterialButton(activity, null, filledAttr).apply {
            text = activity.getString(R.string.pdf_save_go)
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            minHeight = px(36f)
            minimumHeight = px(36f)
            setPadding(px(14f), 0, px(14f), 0)
            setOnClickListener { saveSignedCopy() }
        }
        topBar.addView(btnSavePdf, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36f)))
        rootOverlay.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Hint strip
        val hintTv = TextView(activity).apply {
            text = activity.getString(R.string.pdf_sign_drag_hint)
            setTextColor(onVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(px(12f), px(6f), px(12f), px(2f))
        }
        rootOverlay.addView(hintTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Interactive page & stamp stage
        stageView = StampStageView(activity, accent)
        rootOverlay.addView(stageView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom bar: + Signature | + Text / Date
        val bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(surfaceHigh)
            setPadding(px(14f), px(10f), px(14f), px(12f))
        }
        val btnAddSig = MaterialButton(activity, null, tonalAttr).apply {
            text = activity.getString(R.string.pdf_sign_add_sig_btn)
            isAllCaps = false
            setIconResource(R.drawable.ic_edit)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = px(6f)
            setOnClickListener { showCreateStampSheet(startInTextMode = false) }
        }
        val btnAddText = MaterialButton(activity, null, tonalAttr).apply {
            text = activity.getString(R.string.pdf_sign_add_text_btn)
            isAllCaps = false
            setIconResource(R.drawable.ic_add)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = px(6f)
            setOnClickListener { showCreateStampSheet(startInTextMode = true) }
        }
        bottomBar.addView(btnAddSig, LinearLayout.LayoutParams(0, px(44f), 1f).apply { marginEnd = px(8f) })
        bottomBar.addView(btnAddText, LinearLayout.LayoutParams(0, px(44f), 1f))
        rootOverlay.addView(bottomBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        ViewCompat.setOnApplyWindowInsetsListener(rootOverlay) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(px(8f), sys.top + px(6f), px(12f), px(6f))
            bottomBar.setPadding(px(14f), px(10f), px(14f), sys.bottom + px(12f))
            insets
        }

        hostContainer.addView(
            rootOverlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        ViewCompat.requestApplyInsets(rootOverlay)
        syncHeaderState()
        loadPagePreview(activePage)
        showCreateStampSheet(startInTextMode = false)
    }

    fun dismiss() {
        if (closed) return
        closed = true
        hostContainer.removeView(rootOverlay)
        previewBitmap?.recycle()
        previewBitmap = null
        val distinct = stamps.map { it.bitmap }.distinct()
        stamps.clear()
        distinct.forEach { if (!it.isRecycled) it.recycle() }
        onClosed()
    }

    private fun switchPage(next: Int) {
        if (next !in 0 until pageCount || next == activePage) return
        activePage = next
        selectedStamp = stamps.lastOrNull { it.pageIndex == activePage }
        syncHeaderState()
        loadPagePreview(activePage)
    }

    private fun syncHeaderState() {
        pageLabel.text = "${activePage + 1} / ${pageCount.coerceAtLeast(1)}"
        val hasPrev = activePage > 0
        val hasNext = activePage < pageCount - 1
        btnPrevPage.visibility = if (pageCount > 1) View.VISIBLE else View.INVISIBLE
        btnNextPage.visibility = if (pageCount > 1) View.VISIBLE else View.INVISIBLE
        btnPrevPage.isEnabled = hasPrev
        btnPrevPage.alpha = if (hasPrev) 1f else 0.28f
        btnNextPage.isEnabled = hasNext
        btnNextPage.alpha = if (hasNext) 1f else 0.28f
        val canSave = stamps.isNotEmpty()
        btnSavePdf.isEnabled = canSave
        btnSavePdf.alpha = if (canSave) 1f else 0.45f
    }

    private fun loadPagePreview(targetPage: Int) {
        val gen = ++previewGen
        AppExecutors.io {
            val bmp = DocumentTools.renderPdfPagePreview(pdfFile, targetPage, maxSidePx = 1560)
            activity.runOnUiThread {
                if (closed || gen != previewGen) {
                    bmp?.recycle()
                    return@runOnUiThread
                }
                val old = previewBitmap
                previewBitmap = bmp
                if (old != null && old !== bmp) old.recycle()
                stageView.invalidate()
            }
        }
    }

    private fun placeBitmapOnActivePage(
        bmp: Bitmap,
        defaultNormWidth: Float,
        stampText: String? = null
    ) {
        val pageBmp = previewBitmap
        val pageAspect = if (pageBmp != null && pageBmp.height > 0) {
            pageBmp.width.toFloat() / pageBmp.height.toFloat()
        } else 0.707f // portrait A4 fallback
        val bmpAspect = bmp.width.coerceAtLeast(1).toFloat() / bmp.height.coerceAtLeast(1).toFloat()
        val nw = defaultNormWidth.coerceIn(0.10f, 0.78f)
        val nh = ((nw * pageAspect) / bmpAspect).coerceIn(0.025f, 0.45f)

        val samePageCount = stamps.count { it.pageIndex == activePage }
        val shift = (samePageCount % 5) * 0.035f
        val nl = (0.5f - nw * 0.5f + shift).coerceIn(0.04f, (1f - nw - 0.04f).coerceAtLeast(0.04f))
        val nt = (0.68f - nh * 0.5f + shift).coerceIn(0.04f, (1f - nh - 0.04f).coerceAtLeast(0.04f))

        val placed = MutableStamp(activePage, bmp, nl, nt, nw, nh, stampText)
        stamps.add(placed)
        selectedStamp = placed
        syncHeaderState()
        stageView.invalidate()
    }

    private fun showCreateStampSheet(startInTextMode: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        val sheet = BottomSheetDialog(activity)

        val surface = ThemeHelper.resolveColor(activity, "colorSurface")
        val surfaceLow = ThemeHelper.resolveColor(activity, "colorSurfaceContainerLow")
        val onSurface = ThemeHelper.resolveColor(activity, "colorOnSurface")
        val onVariant = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            setPadding(px(18f), px(14f), px(18f), px(18f))
        }
        SheetChrome.clearNavigationBar(panel)

        // Mode switcher: Draw signature | Text / Date
        val modeGroup = ChipGroup(activity).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val chipDraw = Chip(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.pdf_sign_tab_draw)
            isCheckable = true
        }
        val chipText = Chip(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.pdf_sign_tab_text)
            isCheckable = true
        }
        modeGroup.addView(chipDraw)
        modeGroup.addView(chipText)
        panel.addView(modeGroup)

        // Ink color selector: Blue ink | Black ink
        var activeInkColor = INK_BLUE
        val inkGroup = ChipGroup(activity).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val chipBlue = Chip(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.pdf_sign_ink_blue)
            isCheckable = true
            isChecked = true
        }
        val chipBlack = Chip(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.pdf_sign_ink_black)
            isCheckable = true
        }
        inkGroup.addView(chipBlue)
        inkGroup.addView(chipBlack)
        panel.addView(inkGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(4f) })

        // --- Draw signature container ---
        val drawBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val sigPad = SignaturePadView(activity, activeInkColor).apply {
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(Color.WHITE)
                setStroke(px(1.2f).coerceAtLeast(1), 0x33000000)
            }
        }
        drawBox.addView(
            sigPad,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(176f)).apply { topMargin = px(8f) }
        )

        val drawSubRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(6f), 0, 0)
        }
        val tonalAttr = ThemeHelper.resolveAttrId(activity, "materialButtonTonalStyle")
        val filledAttr = ThemeHelper.resolveAttrId(activity, "materialButtonStyle")

        val btnClear = MaterialButton(activity, null, tonalAttr).apply {
            text = activity.getString(R.string.pdf_sign_clear)
            isAllCaps = false
            minHeight = px(36f)
            minimumHeight = px(36f)
            insetTop = 0; insetBottom = 0
            setOnClickListener { sigPad.clear() }
        }
        drawSubRow.addView(btnClear)

        val savedFile = File(activity.filesDir, SAVED_SIG_FILENAME)
        if (savedFile.isFile && savedFile.length() > 0L) {
            val btnReuse = MaterialButton(activity, null, tonalAttr).apply {
                text = activity.getString(R.string.pdf_sign_reuse_saved)
                isAllCaps = false
                minHeight = px(36f)
                minimumHeight = px(36f)
                insetTop = 0; insetBottom = 0
                setOnClickListener {
                    val decoded = runCatching { BitmapFactory.decodeFile(savedFile.absolutePath) }.getOrNull()
                    if (decoded != null) {
                        sheet.dismiss()
                        placeBitmapOnActivePage(decoded, defaultNormWidth = 0.34f)
                    }
                }
            }
            drawSubRow.addView(btnReuse, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = px(8f)
            })
        }
        drawBox.addView(drawSubRow)
        panel.addView(drawBox)

        // --- Text / Date container ---
        val textBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val radius = 14f * dp
        val editStamp = TextInputEditText(activity).apply {
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(onSurface)
        }
        val tilStamp = SafeTextInputLayout(activity).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_FILLED
            boxBackgroundColor = surfaceLow
            boxStrokeWidth = 0
            boxStrokeWidthFocused = 0
            setBoxCornerRadii(radius, radius, radius, radius)
            hint = activity.getString(R.string.pdf_sign_text_hint)
            addView(
                editStamp,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        textBox.addView(tilStamp, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(8f) })

        val todayFormatted = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date())
        val chipToday = Chip(activity).apply {
            text = activity.getString(R.string.pdf_sign_today_chip, todayFormatted)
            setOnClickListener {
                editStamp.setText(todayFormatted)
                editStamp.setSelection(todayFormatted.length)
            }
        }
        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(6f), 0, 0)
            addView(chipToday)
        }
        textBox.addView(quickRow)
        panel.addView(textBox)

        // Primary Place button
        val btnPlace = MaterialButton(activity, null, filledAttr).apply {
            text = activity.getString(R.string.pdf_sign_place_btn)
            isAllCaps = false
        }
        panel.addView(
            btnPlace,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(46f)).apply { topMargin = px(12f) }
        )

        var inTextMode = startInTextMode
        fun syncModeUi() {
            drawBox.visibility = if (inTextMode) View.GONE else View.VISIBLE
            textBox.visibility = if (inTextMode) View.VISIBLE else View.GONE
            if (inTextMode && editStamp.text.isNullOrBlank()) {
                editStamp.setText(todayFormatted)
                editStamp.setSelection(todayFormatted.length)
            }
        }

        modeGroup.check(if (startInTextMode) chipText.id else chipDraw.id)
        syncModeUi()

        modeGroup.setOnCheckedStateChangeListener { _, checked ->
            inTextMode = checked.firstOrNull() == chipText.id
            syncModeUi()
        }
        inkGroup.setOnCheckedStateChangeListener { _, checked ->
            activeInkColor = if (checked.firstOrNull() == chipBlack.id) INK_BLACK else INK_BLUE
            sigPad.setInkColor(activeInkColor)
        }

        btnPlace.setOnClickListener {
            if (inTextMode) {
                val txt = editStamp.text?.toString()?.trim().orEmpty()
                if (txt.isEmpty()) return@setOnClickListener
                val bmp = renderCrispTextBitmap(txt, activeInkColor) ?: return@setOnClickListener
                sheet.dismiss()
                val widthNorm = (0.14f + txt.length * 0.014f).coerceIn(0.16f, 0.62f)
                placeBitmapOnActivePage(bmp, defaultNormWidth = widthNorm, stampText = txt)
            } else {
                val cropped = sigPad.exportCroppedBitmap()
                if (cropped == null) {
                    Notify.show(activity, activity.getString(R.string.pdf_sign_empty_pad), iconRes = R.drawable.ic_edit)
                    return@setOnClickListener
                }
                // Cache latest signature privately inside app-internal filesDir for 1-tap reuse
                AppExecutors.io {
                    runCatching {
                        val copy = cropped.copy(Bitmap.Config.ARGB_8888, false)
                        if (copy != null) {
                            FileOutputStream(savedFile).use { copy.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            copy.recycle()
                        }
                    }
                }
                sheet.dismiss()
                placeBitmapOnActivePage(cropped, defaultNormWidth = 0.34f)
            }
        }

        sheet.setContentView(panel)
        sheet.show()
    }

    private fun renderCrispTextBitmap(text: String, inkColor: Int): Bitmap? {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = inkColor
            textSize = 76f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val lines = text.lines().filter { it.isNotBlank() }.ifEmpty { return null }
        val fm = paint.fontMetrics
        val lineH = (fm.descent - fm.ascent) * 1.12f
        val maxW = lines.maxOf { paint.measureText(it) }.coerceAtLeast(32f)
        val pad = 18f
        val bw = (maxW + pad * 2f).roundToInt().coerceIn(48, 2400)
        val bh = (lineH * lines.size + pad * 2f).roundToInt().coerceIn(36, 1200)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        var y = pad - fm.ascent
        for (line in lines) {
            canvas.drawText(line, pad, y, paint)
            y += lineH
        }
        return bmp
    }

    private fun saveSignedCopy() {
        if (stamps.isEmpty()) return
        val specs = stamps.map { s ->
            val safeBmp = s.bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: s.bitmap
            StampPlacement(
                s.pageIndex,
                safeBmp,
                s.normLeft,
                s.normTop,
                s.normWidth,
                s.normHeight,
                s.stampText
            )
        }
        val outDir = DocumentTools.resolveWritableOutputDir(activity, pdfFile)
        val baseStem = pdfFile.nameWithoutExtension.ifBlank { "Document" }
        val signedStem = "${baseStem}_signed"
        val appCtx = activity.applicationContext
        val busy = DialogCard.busy(activity, activity.getString(R.string.pdf_sign_saving))

        AppExecutors.io {
            val saved = try {
                DocumentTools.saveStampedPdf(
                    context = appCtx,
                    sourcePdf = pdfFile,
                    stamps = specs,
                    destDir = outDir,
                    rawPdfName = signedStem
                )
            } finally {
                specs.forEach { sp ->
                    if (sp.bitmap !== stamps.firstOrNull()?.bitmap && !sp.bitmap.isRecycled) {
                        // Recycle cloned bitmaps only
                        if (stamps.none { it.bitmap === sp.bitmap }) sp.bitmap.recycle()
                    }
                }
            }
            activity.runOnUiThread {
                runCatching { busy?.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                BrowseFragment.invalidateDirSnapshots()
                if (saved != null) {
                    dismiss()
                    val createdItem = FileItem.fromFile(saved)
                    Notify.show(
                        context = activity,
                        message = activity.getString(
                            R.string.pdf_saved_done,
                            saved.name,
                            FileUtils.formatSize(saved.length())
                        ),
                        actionLabel = activity.getString(R.string.action_open),
                        iconRes = R.drawable.ic_file_pdf
                    ) {
                        PdfActivity.open(activity, createdItem, externalSession = false)
                    }
                } else {
                    Notify.show(activity, activity.getString(R.string.pdf_save_failed), error = true)
                }
            }
        }
    }

    /** Custom finger signature pad with quadratic Bézier smoothing and ink-bounds auto-crop. */
    private class SignaturePadView(context: Context, initialColor: Int) : View(context) {
        private data class Stroke(val path: Path, val color: Int)

        private val strokes = ArrayList<Stroke>()
        private var currentColor: Int = initialColor
        private var activePath: Path? = null
        private var lastX = 0f
        private var lastY = 0f

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 3.2f * resources.displayMetrics.density
        }
        private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x22000000
            style = Paint.Style.STROKE
            strokeWidth = 1f * resources.displayMetrics.density
            pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        }

        fun setInkColor(color: Int) {
            currentColor = color
            for (s in strokes) {
                // Re-tint current pad session so switching Blue/Black updates immediately
                strokes[strokes.indexOf(s)] = s.copy(color = color)
            }
            invalidate()
        }

        fun clear() {
            strokes.clear()
            activePath = null
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val baseY = height * 0.76f
            val padX = width * 0.08f
            canvas.drawLine(padX, baseY, width - padX, baseY, baselinePaint)
            for (s in strokes) {
                strokePaint.color = s.color
                canvas.drawPath(s.path, strokePaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val p = Path().apply { moveTo(x, y) }
                    activePath = p
                    strokes.add(Stroke(p, currentColor))
                    lastX = x
                    lastY = y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val p = activePath ?: return false
                    val midX = (lastX + x) * 0.5f
                    val midY = (lastY + y) * 0.5f
                    p.quadTo(lastX, lastY, midX, midY)
                    lastX = x
                    lastY = y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val p = activePath
                    if (p != null) {
                        p.lineTo(x + 0.2f, y + 0.2f)
                        activePath = null
                        invalidate()
                    }
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    activePath = null
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        /** Renders strokes at 2x resolution and trims empty transparent margins tightly. */
        fun exportCroppedBitmap(): Bitmap? {
            if (strokes.isEmpty() || width <= 0 || height <= 0) return null
            val scale = 2f
            val bw = (width * scale).roundToInt().coerceAtLeast(1)
            val bh = (height * scale).roundToInt().coerceAtLeast(1)
            val full = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(full)
            canvas.scale(scale, scale)
            for (s in strokes) {
                strokePaint.color = s.color
                canvas.drawPath(s.path, strokePaint)
            }

            val pixels = IntArray(bw * bh)
            full.getPixels(pixels, 0, bw, 0, 0, bw, bh)
            var minX = bw; var minY = bh; var maxX = -1; var maxY = -1
            for (py in 0 until bh) {
                val row = py * bw
                for (px in 0 until bw) {
                    if ((pixels[row + px] ushr 24) > 12) {
                        if (px < minX) minX = px
                        if (px > maxX) maxX = px
                        if (py < minY) minY = py
                        if (py > maxY) maxY = py
                    }
                }
            }
            if (maxX < minX || maxY < minY) {
                full.recycle()
                return null
            }
            val margin = (10 * resources.displayMetrics.density).roundToInt()
            val cx0 = (minX - margin).coerceAtLeast(0)
            val cy0 = (minY - margin).coerceAtLeast(0)
            val cx1 = (maxX + margin).coerceAtMost(bw - 1)
            val cy1 = (maxY + margin).coerceAtMost(bh - 1)
            val cropped = Bitmap.createBitmap(full, cx0, cy0, (cx1 - cx0 + 1).coerceAtLeast(1), (cy1 - cy0 + 1).coerceAtLeast(1))
            if (cropped !== full) full.recycle()
            return cropped
        }
    }

    /** Interactive PDF page stage supporting drag-to-move, corner-resize, and tap-to-delete. */
    private inner class StampStageView(context: Context, accentColor: Int) : View(context) {
        private val pageRect = RectF()
        private val tmpRect = RectF()
        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val cardShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x22000000
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * dp
            pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
        }
        private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.FILL
        }
        private val deleteFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = -0x29CFCE // warm coral-red delete pill
            style = Paint.Style.FILL
        }
        private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.8f * dp
        }

        private var dragMode = 0 // 0 = none, 1 = move, 2 = resize
        private var downX = 0f
        private var downY = 0f
        private var startNormLeft = 0f
        private var startNormTop = 0f
        private var startNormWidth = 0f
        private var startNormHeight = 0f

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pb = previewBitmap ?: return
            val pad = 14f * dp
            val availW = (width - pad * 2f).coerceAtLeast(1f)
            val availH = (height - pad * 2f).coerceAtLeast(1f)
            val scale = min(availW / pb.width, availH / pb.height)
            val dw = pb.width * scale
            val dh = pb.height * scale
            val dl = (width - dw) * 0.5f
            val dt = (height - dh) * 0.5f
            pageRect.set(dl, dt, dl + dw, dt + dh)

            canvas.drawRoundRect(
                pageRect.left - 2f * dp,
                pageRect.top + 2f * dp,
                pageRect.right + 2f * dp,
                pageRect.bottom + 4f * dp,
                4f * dp,
                4f * dp,
                cardShadowPaint
            )
            canvas.drawBitmap(pb, null, pageRect, bmpPaint)

            for (st in stamps) {
                if (st.pageIndex != activePage || st.bitmap.isRecycled) continue
                stampRectOnScreen(st, tmpRect)
                canvas.drawBitmap(st.bitmap, null, tmpRect, bmpPaint)
                if (st === selectedStamp) {
                    val inset = -4f * dp
                    tmpRect.inset(inset, inset)
                    canvas.drawRoundRect(tmpRect, 6f * dp, 6f * dp, borderPaint)

                    // Top-right delete badge (×)
                    val delR = 11f * dp
                    val delCx = tmpRect.right
                    val delCy = tmpRect.top
                    canvas.drawCircle(delCx, delCy, delR, deleteFillPaint)
                    val g = 4f * dp
                    canvas.drawLine(delCx - g, delCy - g, delCx + g, delCy + g, glyphPaint)
                    canvas.drawLine(delCx + g, delCy - g, delCx - g, delCy + g, glyphPaint)

                    // Bottom-right resize handle (⤡)
                    val resR = 11f * dp
                    val resCx = tmpRect.right
                    val resCy = tmpRect.bottom
                    canvas.drawCircle(resCx, resCy, resR, handleFillPaint)
                    canvas.drawLine(resCx - g, resCy - g, resCx + g, resCy + g, glyphPaint)
                }
            }
        }

        private fun stampRectOnScreen(st: MutableStamp, out: RectF) {
            val pw = pageRect.width()
            val ph = pageRect.height()
            out.set(
                pageRect.left + st.normLeft * pw,
                pageRect.top + st.normTop * ph,
                pageRect.left + (st.normLeft + st.normWidth) * pw,
                pageRect.top + (st.normTop + st.normHeight) * ph
            )
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (pageRect.width() <= 1f || pageRect.height() <= 1f) return false
            val x = event.x
            val y = event.y
            val hitRadius = 22f * dp

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val sel = selectedStamp?.takeIf { it.pageIndex == activePage }
                    if (sel != null) {
                        stampRectOnScreen(sel, tmpRect)
                        tmpRect.inset(-4f * dp, -4f * dp)
                        // Delete badge hit
                        if (hypot(x - tmpRect.right, y - tmpRect.top) <= hitRadius) {
                            stamps.remove(sel)
                            if (stamps.none { it.bitmap === sel.bitmap } && !sel.bitmap.isRecycled) {
                                sel.bitmap.recycle()
                            }
                            selectedStamp = stamps.lastOrNull { it.pageIndex == activePage }
                            syncHeaderState()
                            invalidate()
                            return true
                        }
                        // Resize handle hit
                        if (hypot(x - tmpRect.right, y - tmpRect.bottom) <= hitRadius) {
                            parent?.requestDisallowInterceptTouchEvent(true)
                            dragMode = 2
                            downX = x; downY = y
                            startNormLeft = sel.normLeft
                            startNormTop = sel.normTop
                            startNormWidth = sel.normWidth
                            startNormHeight = sel.normHeight
                            return true
                        }
                    }

                    // Hit-test stamps top-down
                    val hit = stamps.lastOrNull { st ->
                        if (st.pageIndex != activePage) false
                        else {
                            stampRectOnScreen(st, tmpRect)
                            tmpRect.inset(-8f * dp, -8f * dp)
                            tmpRect.contains(x, y)
                        }
                    }
                    selectedStamp = hit
                    invalidate()
                    if (hit != null) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        dragMode = 1
                        downX = x; downY = y
                        startNormLeft = hit.normLeft
                        startNormTop = hit.normTop
                        startNormWidth = hit.normWidth
                        startNormHeight = hit.normHeight
                        return true
                    }
                    dragMode = 0
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val sel = selectedStamp ?: return false
                    val pw = pageRect.width().coerceAtLeast(1f)
                    val ph = pageRect.height().coerceAtLeast(1f)
                    val dxNorm = (x - downX) / pw
                    val dyNorm = (y - downY) / ph
                    if (dragMode == 1) {
                        sel.normLeft = (startNormLeft + dxNorm).coerceIn(0f, (1f - sel.normWidth).coerceAtLeast(0f))
                        sel.normTop = (startNormTop + dyNorm).coerceIn(0f, (1f - sel.normHeight).coerceAtLeast(0f))
                        invalidate()
                        return true
                    } else if (dragMode == 2) {
                        val aspect = startNormHeight / startNormWidth.coerceAtLeast(0.01f)
                        val maxW = (1f - sel.normLeft).coerceAtLeast(0.06f)
                        val maxH = (1f - sel.normTop).coerceAtLeast(0.02f)
                        var nw = (startNormWidth + dxNorm).coerceIn(0.06f, min(0.88f, maxW))
                        var nh = nw * aspect
                        if (nh > maxH) {
                            nh = maxH
                            nw = (nh / aspect).coerceAtLeast(0.06f)
                        }
                        if (abs(nw - sel.normWidth) > 0.001f) {
                            sel.normWidth = nw
                            sel.normHeight = nh
                            invalidate()
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragMode = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}

