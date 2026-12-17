package com.supafile.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.supafile.app.R
import com.supafile.app.engine.DocumentTools
import com.supafile.app.engine.DocumentTools.ImageCropSpec
import com.supafile.app.engine.DocumentTools.NormalizedQuad
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.ThemeHelper
import java.io.File
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen interactive free-edge & 4-corner cropper shown before saving photos to PDF.
 * Lets users freely drag any corner (perspective quadrilateral) or any edge segment, auto-detect
 * paper borders, reset to full page, rotate 90°, and step across multiple selected photos.
 */
object PdfFreeCropDialog {

    fun show(
        activity: Activity,
        imageFiles: List<File>,
        initialIndex: Int = 0,
        initialSpecs: Map<String, ImageCropSpec>,
        onSaved: (Map<String, ImageCropSpec>) -> Unit
    ) {
        if (imageFiles.isEmpty() || activity.isFinishing || activity.isDestroyed) return

        val dp = activity.resources.displayMetrics.density
        fun px(v: Float): Int = (v * dp).roundToInt()

        val dialog = Dialog(activity, R.style.Theme_Supafile_Fullscreen)
        val win = dialog.window
        if (win != null) {
            WindowCompat.setDecorFitsSystemWindows(win, false)
            win.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            @Suppress("DEPRECATION")
            run {
                win.statusBarColor = Color.TRANSPARENT
                win.navigationBarColor = Color.TRANSPARENT
            }
            WindowCompat.getInsetsController(win, win.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }

        val accent = ThemeHelper.resolveColor(activity, "colorPrimary")
        val onAccent = ThemeHelper.resolveColor(activity, "colorOnPrimary")
        val canvasBg = -0xF2F0EC // #0D0F14 deep studio charcoal
        val barBg = -0xE9E6DF    // #161921 elevated dark toolbar

        val workingSpecs = HashMap<String, ImageCropSpec>(initialSpecs)
        var currentIndex = initialIndex.coerceIn(0, imageFiles.lastIndex)
        var loadGen = 0
        var rawBitmap: Bitmap? = null
        var cleanBitmap: Bitmap? = null

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvasBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // --- Top header bar ---
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(barBg)
            setPadding(px(8f), px(10f), px(12f), px(10f))
        }

        val btnClose = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setBackgroundResource(android.R.color.transparent)
            val pad = px(10f)
            setPadding(pad, pad, pad, pad)
            contentDescription = activity.getString(R.string.action_cancel)
        }
        topBar.addView(btnClose, LinearLayout.LayoutParams(px(42f), px(42f)))

        val centerCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(6f), 0, px(8f), 0)
        }
        val titleTv = TextView(activity).apply {
            text = activity.getString(R.string.pdf_crop_edges_title)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            paint.isFakeBoldText = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(activity).apply {
            text = activity.getString(R.string.pdf_crop_drag_hint)
            setTextColor(0xB8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        centerCol.addView(titleTv)
        centerCol.addView(subTv)
        topBar.addView(centerCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fun makeNavBtn(iconRes: Int): ImageButton = ImageButton(activity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x26FFFFFF)
            }
            val pad = px(7f)
            setPadding(pad, pad, pad, pad)
        }

        val btnPrev = makeNavBtn(R.drawable.ic_back)
        val btnNext = makeNavBtn(R.drawable.ic_forward)
        if (imageFiles.size > 1) {
            topBar.addView(
                btnPrev,
                LinearLayout.LayoutParams(px(34f), px(34f)).apply { marginEnd = px(6f) }
            )
            topBar.addView(
                btnNext,
                LinearLayout.LayoutParams(px(34f), px(34f)).apply { marginEnd = px(10f) }
            )
        }

        val filledAttr = ThemeHelper.resolveAttrId(activity, "materialButtonStyle")
        val btnDone = MaterialButton(activity, null, filledAttr).apply {
            text = activity.getString(R.string.pdf_crop_done_btn)
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(accent)
            setTextColor(onAccent)
            insetTop = 0
            insetBottom = 0
            minimumWidth = 0
            minWidth = 0
            setPadding(px(16f), 0, px(16f), 0)
        }
        topBar.addView(btnDone, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38f)))
        root.addView(
            topBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // --- Center interactive crop stage ---
        val stageFrame = FrameLayout(activity).apply {
            setBackgroundColor(canvasBg)
        }
        val cropView = FreeEdgeCropView(activity, accent)
        val spinner = ProgressBar(activity).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        }
        stageFrame.addView(
            cropView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        stageFrame.addView(
            spinner,
            FrameLayout.LayoutParams(px(32f), px(32f), Gravity.CENTER)
        )
        root.addView(stageFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // --- Bottom helper toolbar ---
        val bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(barBg)
            setPadding(px(12f), px(10f), px(12f), px(12f))
        }

        fun makeToolChip(iconRes: Int, labelRes: Int, onClick: () -> Unit): MaterialButton {
            val tonalAttr = ThemeHelper.resolveAttrId(activity, "materialButtonTonalStyle")
            return MaterialButton(activity, null, tonalAttr).apply {
                text = activity.getString(labelRes)
                isAllCaps = false
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                backgroundTintList = ColorStateList.valueOf(0x24FFFFFF)
                setIconResource(iconRes)
                iconTint = ColorStateList.valueOf(Color.WHITE)
                iconSize = px(17f)
                iconPadding = px(6f)
                insetTop = 0
                insetBottom = 0
                minimumWidth = 0
                minWidth = 0
                setPadding(px(13f), 0, px(14f), 0)
                setOnClickListener { onClick() }
            }
        }

        fun currentSpec(): ImageCropSpec {
            val f = imageFiles[currentIndex]
            return workingSpecs[f.absolutePath] ?: ImageCropSpec()
        }

        var btnAutoOrResetRef: MaterialButton? = null
        var btnCleanScanRef: MaterialButton? = null

        fun syncBottomToolsUi() {
            val isFull = cropView.quad.isFullFrame
            btnAutoOrResetRef?.apply {
                text = activity.getString(if (isFull) R.string.pdf_crop_auto_btn else R.string.pdf_crop_reset_btn)
                setIconResource(if (isFull) R.drawable.ic_crop else R.drawable.ic_refresh)
            }
            val cleanOn = currentSpec().cleanScan
            btnCleanScanRef?.apply {
                backgroundTintList = ColorStateList.valueOf(if (cleanOn) accent else 0x24FFFFFF)
                setTextColor(if (cleanOn) onAccent else Color.WHITE)
                iconTint = ColorStateList.valueOf(if (cleanOn) onAccent else Color.WHITE)
                setIconResource(if (cleanOn) R.drawable.ic_check else R.drawable.ic_doc)
            }
        }

        fun saveCurrentQuadIntoMap() {
            val f = imageFiles[currentIndex]
            val cur = currentSpec()
            val updated = ImageCropSpec(
                quad = cropView.quad,
                rotationQuarterTurns = cur.normalizedTurns,
                cleanScan = cur.cleanScan
            )
            if (updated.isIdentity) {
                workingSpecs.remove(f.absolutePath)
            } else {
                workingSpecs[f.absolutePath] = updated
            }
            syncBottomToolsUi()
        }

        fun recyclePreviousBitmaps(keepA: Bitmap? = null, keepB: Bitmap? = null, oldRaw: Bitmap?, oldClean: Bitmap?) {
            if (oldRaw != null && oldRaw !== keepA && oldRaw !== keepB && !oldRaw.isRecycled) {
                oldRaw.recycle()
            }
            if (oldClean != null && oldClean !== keepA && oldClean !== keepB && oldClean !== oldRaw && !oldClean.isRecycled) {
                oldClean.recycle()
            }
        }

        fun loadCurrentPage(overrideQuad: NormalizedQuad? = null) {
            val f = imageFiles[currentIndex]
            val spec = currentSpec()
            val targetQuad = overrideQuad ?: spec.quad
            if (imageFiles.size > 1) {
                titleTv.text = "${activity.getString(R.string.pdf_crop_edges_title)} · ${currentIndex + 1} / ${imageFiles.size}"
                subTv.text = f.name
                btnPrev.isEnabled = currentIndex > 0
                btnPrev.alpha = if (currentIndex > 0) 1f else 0.32f
                btnNext.isEnabled = currentIndex < imageFiles.lastIndex
                btnNext.alpha = if (currentIndex < imageFiles.lastIndex) 1f else 0.32f
            } else {
                titleTv.text = activity.getString(R.string.pdf_crop_edges_title)
                subTv.text = activity.getString(R.string.pdf_crop_drag_hint)
            }

            val myGen = ++loadGen
            spinner.visibility = View.VISIBLE
            val turns = spec.normalizedTurns
            val wantClean = spec.cleanScan
            AppExecutors.io {
                val decodedRaw = DocumentTools.decodeRotatedPreviewBitmap(f, turns, maxSidePx = 1680)
                val decodedClean = if (wantClean && decodedRaw != null) {
                    DocumentTools.renderCleanScanCopy(decodedRaw)
                } else {
                    null
                }
                activity.runOnUiThread {
                    if (!dialog.isShowing || myGen != loadGen) {
                        decodedRaw?.recycle()
                        decodedClean?.recycle()
                        return@runOnUiThread
                    }
                    spinner.visibility = View.GONE
                    val oldRaw = rawBitmap
                    val oldClean = cleanBitmap
                    rawBitmap = decodedRaw
                    cleanBitmap = decodedClean
                    val displayBmp = if (wantClean) (decodedClean ?: decodedRaw) else decodedRaw
                    cropView.setImageAndQuad(displayBmp, targetQuad)
                    syncBottomToolsUi()
                    recyclePreviousBitmaps(keepA = decodedRaw, keepB = decodedClean, oldRaw = oldRaw, oldClean = oldClean)
                }
            }
        }

        // Single smart toggle: "Auto edges" when full-frame -> "Reset" once cropped
        val btnAutoOrReset = makeToolChip(R.drawable.ic_crop, R.string.pdf_crop_auto_btn) {
            if (!cropView.quad.isFullFrame) {
                cropView.quad = NormalizedQuad.FULL
                saveCurrentQuadIntoMap()
                return@makeToolChip
            }
            val bmp = rawBitmap ?: return@makeToolChip
            if (bmp.isRecycled) return@makeToolChip
            val w = bmp.width
            val h = bmp.height
            val myGen = loadGen
            AppExecutors.io {
                val pixels = runCatching {
                    IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
                }.getOrNull() ?: return@io
                val detected = DocumentTools.autoDetectDocumentQuad(pixels, w, h)
                activity.runOnUiThread {
                    if (dialog.isShowing && myGen == loadGen) {
                        cropView.quad = detected
                        saveCurrentQuadIntoMap()
                    }
                }
            }
        }
        btnAutoOrResetRef = btnAutoOrReset

        // Live-preview Clean scan toggle (paper whitening + dark crisp ink)
        val btnCleanScan = makeToolChip(R.drawable.ic_doc, R.string.pdf_crop_clean_btn) {
            val f = imageFiles[currentIndex]
            val prev = currentSpec()
            val nextClean = !prev.cleanScan
            val updated = ImageCropSpec(
                quad = cropView.quad,
                rotationQuarterTurns = prev.normalizedTurns,
                cleanScan = nextClean
            )
            if (updated.isIdentity) {
                workingSpecs.remove(f.absolutePath)
            } else {
                workingSpecs[f.absolutePath] = updated
            }
            syncBottomToolsUi()

            val raw = rawBitmap ?: return@makeToolChip
            if (raw.isRecycled) return@makeToolChip
            val preservedQuad = cropView.quad
            if (!nextClean) {
                cropView.setImageAndQuad(raw, preservedQuad)
                return@makeToolChip
            }
            val cachedClean = cleanBitmap
            if (cachedClean != null && !cachedClean.isRecycled) {
                cropView.setImageAndQuad(cachedClean, preservedQuad)
                return@makeToolChip
            }
            val myGen = loadGen
            spinner.visibility = View.VISIBLE
            AppExecutors.io {
                val rendered = DocumentTools.renderCleanScanCopy(raw)
                activity.runOnUiThread {
                    if (!dialog.isShowing || myGen != loadGen) {
                        rendered?.recycle()
                        return@runOnUiThread
                    }
                    spinner.visibility = View.GONE
                    cleanBitmap = rendered
                    if (currentSpec().cleanScan && rendered != null) {
                        cropView.setImageAndQuad(rendered, cropView.quad)
                    }
                }
            }
        }
        btnCleanScanRef = btnCleanScan

        val btnRotate = makeToolChip(R.drawable.ic_rotate, R.string.pdf_crop_rotate_btn) {
            val f = imageFiles[currentIndex]
            val prev = currentSpec()
            val nextTurns = (prev.normalizedTurns + 1) % 4
            val rotatedQuad = cropView.quad.rotate90Clockwise()
            val updated = ImageCropSpec(
                quad = rotatedQuad,
                rotationQuarterTurns = nextTurns,
                cleanScan = prev.cleanScan
            )
            if (updated.isIdentity) {
                workingSpecs.remove(f.absolutePath)
            } else {
                workingSpecs[f.absolutePath] = updated
            }
            loadCurrentPage(overrideQuad = rotatedQuad)
        }

        bottomBar.addView(
            btnAutoOrReset,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38f)).apply { marginEnd = px(8f) }
        )
        bottomBar.addView(
            btnCleanScan,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38f)).apply { marginEnd = px(8f) }
        )
        bottomBar.addView(
            btnRotate,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38f))
        )
        root.addView(
            bottomBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        cropView.onQuadChanged = { saveCurrentQuadIntoMap() }

        btnPrev.setOnClickListener {
            if (currentIndex > 0) {
                saveCurrentQuadIntoMap()
                currentIndex--
                loadCurrentPage()
            }
        }
        btnNext.setOnClickListener {
            if (currentIndex < imageFiles.lastIndex) {
                saveCurrentQuadIntoMap()
                currentIndex++
                loadCurrentPage()
            }
        }
        btnClose.setOnClickListener { dialog.dismiss() }
        btnDone.setOnClickListener {
            saveCurrentQuadIntoMap()
            val result = HashMap(workingSpecs)
            dialog.dismiss()
            onSaved(result)
        }

        dialog.setOnDismissListener {
            loadGen++
            cropView.setImageAndQuad(null, NormalizedQuad.FULL)
            val oldRaw = rawBitmap
            val oldClean = cleanBitmap
            rawBitmap = null
            cleanBitmap = null
            recyclePreviousBitmaps(oldRaw = oldRaw, oldClean = oldClean)
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBar.setPadding(
                px(8f) + bars.left,
                px(10f) + bars.top,
                px(12f) + bars.right,
                px(10f)
            )
            bottomBar.setPadding(
                px(12f) + bars.left,
                px(10f),
                px(12f) + bars.right,
                px(12f) + bars.bottom
            )
            insets
        }

        dialog.setContentView(root)
        dialog.show()
        loadCurrentPage()
    }

    /**
     * Custom canvas view supporting independent 4-corner perspective dragging, 4-edge segment
     * sliding, whole-quad panning, system-gesture exclusion around handles, and a 2.5x loupe.
     */
    private class FreeEdgeCropView(
        context: Context,
        private val accentColor: Int
    ) : View(context) {

        private companion object {
            private const val MODE_NONE = -1
            private const val MODE_CORNER_TL = 0
            private const val MODE_CORNER_TR = 1
            private const val MODE_CORNER_BR = 2
            private const val MODE_CORNER_BL = 3
            private const val MODE_EDGE_TOP = 4
            private const val MODE_EDGE_RIGHT = 5
            private const val MODE_EDGE_BOTTOM = 6
            private const val MODE_EDGE_LEFT = 7
            private const val MODE_PAN_ALL = 8
        }

        private val dp = resources.displayMetrics.density
        private val stagePad = 26f * dp
        private val cornerHitRadius = 30f * dp
        private val edgeHitRadius = 24f * dp
        private val cornerDrawRadius = 10.5f * dp
        private val loupeRadius = 52f * dp

        private var bitmap: Bitmap? = null
        private val imgRect = RectF()
        private val drawMatrix = Matrix()
        private val loupeMatrix = Matrix()
        private val maskPath = Path()
        private val quadPath = Path()
        private val loupeClipPath = Path()

        var onQuadChanged: (() -> Unit)? = null

        var quad: NormalizedQuad = NormalizedQuad.FULL
            set(value) {
                field = if (value.isValidConvex()) value else NormalizedQuad.FULL
                updateGestureExclusions()
                invalidate()
            }

        private var dragMode: Int = MODE_NONE
        private var lastTouchX: Float = 0f
        private var lastTouchY: Float = 0f
        private var loupeImgNormX: Float = 0.5f
        private var loupeImgNormY: Float = 0.5f

        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x99000000.toInt()
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * dp
            color = Color.WHITE
        }
        private val borderAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * dp
            color = accentColor
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * dp
            color = 0x66FFFFFF
        }
        private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accentColor
        }
        private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * dp
            color = Color.WHITE
        }
        private val edgePillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val edgePillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * dp
            color = accentColor
        }
        private val loupeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * dp
            color = Color.WHITE
        }
        private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * dp
            color = accentColor
        }

        fun setImageAndQuad(bmp: Bitmap?, initialQuad: NormalizedQuad) {
            bitmap = bmp
            quad = if (initialQuad.isValidConvex()) initialQuad else NormalizedQuad.FULL
            recomputeImageBounds()
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            recomputeImageBounds()
        }

        private fun recomputeImageBounds() {
            val bmp = bitmap
            if (bmp == null || bmp.isRecycled || width <= 0 || height <= 0) {
                imgRect.setEmpty()
                return
            }
            val availW = (width - stagePad * 2f).coerceAtLeast(32f)
            val availH = (height - stagePad * 2f).coerceAtLeast(32f)
            val scale = min(availW / bmp.width.toFloat(), availH / bmp.height.toFloat())
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            val left = (width - dw) * 0.5f
            val top = (height - dh) * 0.5f
            imgRect.set(left, top, left + dw, top + dh)
            drawMatrix.reset()
            drawMatrix.postScale(scale, scale)
            drawMatrix.postTranslate(left, top)
            updateGestureExclusions()
        }

        private fun normToViewX(nx: Float): Float = imgRect.left + nx * imgRect.width()
        private fun normToViewY(ny: Float): Float = imgRect.top + ny * imgRect.height()

        private fun updateGestureExclusions() {
            if (imgRect.isEmpty || width <= 0 || height <= 0) return
            val pts = screenCorners()
            val excl = ArrayList<Rect>(8)
            val r = (34f * dp).roundToInt()
            for (i in 0..3) {
                val cx = pts[i * 2].roundToInt()
                val cy = pts[i * 2 + 1].roundToInt()
                excl.add(Rect(cx - r, cy - r, cx + r, cy + r))
                val j = (i + 1) and 3
                val mx = ((pts[i * 2] + pts[j * 2]) * 0.5f).roundToInt()
                val my = ((pts[i * 2 + 1] + pts[j * 2 + 1]) * 0.5f).roundToInt()
                excl.add(Rect(mx - r, my - r, mx + r, my + r))
            }
            systemGestureExclusionRects = excl
        }

        private fun screenCorners(): FloatArray = floatArrayOf(
            normToViewX(quad.tlX), normToViewY(quad.tlY),
            normToViewX(quad.trX), normToViewY(quad.trY),
            normToViewX(quad.brX), normToViewY(quad.brY),
            normToViewX(quad.blX), normToViewY(quad.blY)
        )

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = bitmap ?: return
            if (bmp.isRecycled || imgRect.isEmpty) return

            canvas.drawBitmap(bmp, drawMatrix, bmpPaint)

            val pts = screenCorners()
            quadPath.reset()
            quadPath.moveTo(pts[0], pts[1])
            quadPath.lineTo(pts[2], pts[3])
            quadPath.lineTo(pts[4], pts[5])
            quadPath.lineTo(pts[6], pts[7])
            quadPath.close()

            // Dim outside the 4-sided crop quadrilateral.
            maskPath.reset()
            maskPath.fillType = Path.FillType.EVEN_ODD
            maskPath.addRect(imgRect, Path.Direction.CW)
            maskPath.addPath(quadPath)
            canvas.drawPath(maskPath, dimPaint)

            // Draw bilinear 3x3 guide lines inside the quad while actively dragging.
            if (dragMode != MODE_NONE) {
                for (step in 1..2) {
                    val t = step / 3f
                    val lx = pts[0] + (pts[6] - pts[0]) * t
                    val ly = pts[1] + (pts[7] - pts[1]) * t
                    val rx = pts[2] + (pts[4] - pts[2]) * t
                    val ry = pts[3] + (pts[5] - pts[3]) * t
                    canvas.drawLine(lx, ly, rx, ry, gridPaint)

                    val tx = pts[0] + (pts[2] - pts[0]) * t
                    val ty = pts[1] + (pts[3] - pts[1]) * t
                    val bx = pts[6] + (pts[4] - pts[6]) * t
                    val by = pts[7] + (pts[5] - pts[7]) * t
                    canvas.drawLine(tx, ty, bx, by, gridPaint)
                }
            }

            canvas.drawPath(quadPath, borderPaint)
            canvas.drawPath(quadPath, borderAccentPaint)

            // Draw 4 rotatable edge midpoint pills so edge trimming is immediately obvious.
            val pillHalfW = 10f * dp
            val pillHalfH = 3.6f * dp
            val pillRect = RectF(-pillHalfW, -pillHalfH, pillHalfW, pillHalfH)
            for (i in 0..3) {
                val j = (i + 1) and 3
                val mx = (pts[i * 2] + pts[j * 2]) * 0.5f
                val my = (pts[i * 2 + 1] + pts[j * 2 + 1]) * 0.5f
                val deg = Math.toDegrees(
                    atan2((pts[j * 2 + 1] - pts[i * 2 + 1]).toDouble(), (pts[j * 2] - pts[i * 2]).toDouble())
                ).toFloat()
                canvas.save()
                canvas.translate(mx, my)
                canvas.rotate(deg)
                canvas.drawRoundRect(pillRect, pillHalfH, pillHalfH, edgePillFillPaint)
                canvas.drawRoundRect(pillRect, pillHalfH, pillHalfH, edgePillStrokePaint)
                canvas.restore()
            }

            // Draw 4 free corner handles.
            for (i in 0..3) {
                val cx = pts[i * 2]
                val cy = pts[i * 2 + 1]
                canvas.drawCircle(cx, cy, cornerDrawRadius, handleFillPaint)
                canvas.drawCircle(cx, cy, cornerDrawRadius, handleRingPaint)
            }

            // Draw 2.5x precision magnifier loupe when dragging a corner or edge.
            if (dragMode in MODE_CORNER_TL..MODE_EDGE_LEFT) {
                drawMagnifierLoupe(canvas, bmp)
            }
        }

        private fun drawMagnifierLoupe(canvas: Canvas, bmp: Bitmap) {
            val activeVx = normToViewX(loupeImgNormX)
            val activeVy = normToViewY(loupeImgNormY)
            val margin = 16f * dp
            val cx = if (activeVx < width * 0.46f && activeVy < height * 0.42f) {
                width - margin - loupeRadius
            } else {
                margin + loupeRadius
            }
            val cy = margin + loupeRadius

            canvas.save()
            loupeClipPath.reset()
            loupeClipPath.addCircle(cx, cy, loupeRadius, Path.Direction.CW)
            canvas.clipPath(loupeClipPath)
            canvas.drawColor(-0xF2F0EC)

            val viewScale = imgRect.width() / bmp.width.coerceAtLeast(1).toFloat()
            val zoom = 2.4f * viewScale
            val srcPxX = loupeImgNormX * bmp.width
            val srcPxY = loupeImgNormY * bmp.height
            loupeMatrix.reset()
            loupeMatrix.postTranslate(-srcPxX, -srcPxY)
            loupeMatrix.postScale(zoom, zoom)
            loupeMatrix.postTranslate(cx, cy)
            canvas.drawBitmap(bmp, loupeMatrix, bmpPaint)

            // Crosshair inside loupe
            val arm = 12f * dp
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crosshairPaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crosshairPaint)
            canvas.restore()

            canvas.drawCircle(cx, cy, loupeRadius, loupeBorderPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (imgRect.isEmpty) return false
            val x = event.x
            val y = event.y

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragMode = pickHitMode(x, y)
                    if (dragMode == MODE_NONE) return false
                    parent?.requestDisallowInterceptTouchEvent(true)
                    lastTouchX = x
                    lastTouchY = y
                    syncLoupeTarget(x, y)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragMode == MODE_NONE) return false
                    val dxNorm = (x - lastTouchX) / imgRect.width().coerceAtLeast(1f)
                    val dyNorm = (y - lastTouchY) / imgRect.height().coerceAtLeast(1f)
                    lastTouchX = x
                    lastTouchY = y
                    applyDragDelta(dxNorm, dyNorm)
                    syncLoupeTarget(x, y)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode != MODE_NONE) {
                        dragMode = MODE_NONE
                        onQuadChanged?.invoke()
                        invalidate()
                        return true
                    }
                }
            }
            return super.onTouchEvent(event)
        }

        private fun pickHitMode(x: Float, y: Float): Int {
            val pts = screenCorners()
            // 1. Check 4 corners first (highest priority).
            var bestCorner = MODE_NONE
            var bestCornerDist = cornerHitRadius
            for (i in 0..3) {
                val d = hypot(x - pts[i * 2], y - pts[i * 2 + 1])
                if (d <= bestCornerDist) {
                    bestCornerDist = d
                    bestCorner = i
                }
            }
            if (bestCorner != MODE_NONE) return bestCorner

            // 2. Check 4 edges (anywhere along the segment within `edgeHitRadius`).
            var bestEdge = MODE_NONE
            var bestEdgeDist = edgeHitRadius
            for (i in 0..3) {
                val j = (i + 1) and 3
                val d = pointToSegmentDist(x, y, pts[i * 2], pts[i * 2 + 1], pts[j * 2], pts[j * 2 + 1])
                if (d <= bestEdgeDist) {
                    bestEdgeDist = d
                    bestEdge = MODE_EDGE_TOP + i
                }
            }
            if (bestEdge != MODE_NONE) return bestEdge

            // 3. Check interior of the quad for whole-region panning.
            if (isPointInsideQuad(x, y, pts)) return MODE_PAN_ALL
            return MODE_NONE
        }

        private fun pointToSegmentDist(
            px: Float,
            py: Float,
            ax: Float,
            ay: Float,
            bx: Float,
            by: Float
        ): Float {
            val vx = bx - ax
            val vy = by - ay
            val len2 = vx * vx + vy * vy
            if (len2 < 1e-3f) return hypot(px - ax, py - ay)
            val t = (((px - ax) * vx + (py - ay) * vy) / len2).coerceIn(0f, 1f)
            return hypot(px - (ax + t * vx), py - (ay + t * vy))
        }

        private fun isPointInsideQuad(px: Float, py: Float, pts: FloatArray): Boolean {
            for (i in 0..3) {
                val j = (i + 1) and 3
                val ax = pts[j * 2] - pts[i * 2]
                val ay = pts[j * 2 + 1] - pts[i * 2 + 1]
                val bx = px - pts[i * 2]
                val by = py - pts[i * 2 + 1]
                if (ax * by - ay * bx < 0f) return false
            }
            return true
        }

        private fun applyDragDelta(dx: Float, dy: Float) {
            val q = quad
            fun tryApply(cand: NormalizedQuad): Boolean {
                if (cand.isValidConvex()) {
                    quad = cand
                    return true
                }
                return false
            }

            when (dragMode) {
                MODE_CORNER_TL -> {
                    val nx = (q.tlX + dx).coerceIn(0f, 1f)
                    val ny = (q.tlY + dy).coerceIn(0f, 1f)
                    if (!tryApply(q.copy(tlX = nx, tlY = ny))) {
                        if (!tryApply(q.copy(tlX = nx))) tryApply(q.copy(tlY = ny))
                    }
                }
                MODE_CORNER_TR -> {
                    val nx = (q.trX + dx).coerceIn(0f, 1f)
                    val ny = (q.trY + dy).coerceIn(0f, 1f)
                    if (!tryApply(q.copy(trX = nx, trY = ny))) {
                        if (!tryApply(q.copy(trX = nx))) tryApply(q.copy(trY = ny))
                    }
                }
                MODE_CORNER_BR -> {
                    val nx = (q.brX + dx).coerceIn(0f, 1f)
                    val ny = (q.brY + dy).coerceIn(0f, 1f)
                    if (!tryApply(q.copy(brX = nx, brY = ny))) {
                        if (!tryApply(q.copy(brX = nx))) tryApply(q.copy(brY = ny))
                    }
                }
                MODE_CORNER_BL -> {
                    val nx = (q.blX + dx).coerceIn(0f, 1f)
                    val ny = (q.blY + dy).coerceIn(0f, 1f)
                    if (!tryApply(q.copy(blX = nx, blY = ny))) {
                        if (!tryApply(q.copy(blX = nx))) tryApply(q.copy(blY = ny))
                    }
                }
                MODE_EDGE_TOP -> {
                    val cdx = dx.coerceIn(-min(q.tlX, q.trX), 1f - max(q.tlX, q.trX))
                    val cdy = dy.coerceIn(-min(q.tlY, q.trY), 1f - max(q.tlY, q.trY))
                    if (!tryApply(q.copy(tlX = q.tlX + cdx, tlY = q.tlY + cdy, trX = q.trX + cdx, trY = q.trY + cdy))) {
                        tryApply(q.copy(tlY = (q.tlY + cdy).coerceIn(0f, 1f), trY = (q.trY + cdy).coerceIn(0f, 1f)))
                    }
                }
                MODE_EDGE_RIGHT -> {
                    val cdx = dx.coerceIn(-min(q.trX, q.brX), 1f - max(q.trX, q.brX))
                    val cdy = dy.coerceIn(-min(q.trY, q.brY), 1f - max(q.trY, q.brY))
                    if (!tryApply(q.copy(trX = q.trX + cdx, trY = q.trY + cdy, brX = q.brX + cdx, brY = q.brY + cdy))) {
                        tryApply(q.copy(trX = (q.trX + cdx).coerceIn(0f, 1f), brX = (q.brX + cdx).coerceIn(0f, 1f)))
                    }
                }
                MODE_EDGE_BOTTOM -> {
                    val cdx = dx.coerceIn(-min(q.blX, q.brX), 1f - max(q.blX, q.brX))
                    val cdy = dy.coerceIn(-min(q.blY, q.brY), 1f - max(q.blY, q.brY))
                    if (!tryApply(q.copy(brX = q.brX + cdx, brY = q.brY + cdy, blX = q.blX + cdx, blY = q.blY + cdy))) {
                        tryApply(q.copy(brY = (q.brY + cdy).coerceIn(0f, 1f), blY = (q.blY + cdy).coerceIn(0f, 1f)))
                    }
                }
                MODE_EDGE_LEFT -> {
                    val cdx = dx.coerceIn(-min(q.tlX, q.blX), 1f - max(q.tlX, q.blX))
                    val cdy = dy.coerceIn(-min(q.tlY, q.blY), 1f - max(q.tlY, q.blY))
                    if (!tryApply(q.copy(tlX = q.tlX + cdx, tlY = q.tlY + cdy, blX = q.blX + cdx, blY = q.blY + cdy))) {
                        tryApply(q.copy(tlX = (q.tlX + cdx).coerceIn(0f, 1f), blX = (q.blX + cdx).coerceIn(0f, 1f)))
                    }
                }
                MODE_PAN_ALL -> {
                    val minX = min(min(q.tlX, q.trX), min(q.brX, q.blX))
                    val maxX = max(max(q.tlX, q.trX), max(q.brX, q.blX))
                    val minY = min(min(q.tlY, q.trY), min(q.brY, q.blY))
                    val maxY = max(max(q.tlY, q.trY), max(q.brY, q.blY))
                    val cdx = dx.coerceIn(-minX, 1f - maxX)
                    val cdy = dy.coerceIn(-minY, 1f - maxY)
                    tryApply(
                        NormalizedQuad(
                            q.tlX + cdx, q.tlY + cdy,
                            q.trX + cdx, q.trY + cdy,
                            q.brX + cdx, q.brY + cdy,
                            q.blX + cdx, q.blY + cdy
                        )
                    )
                }
            }
        }

        private fun syncLoupeTarget(touchX: Float, touchY: Float) {
            val q = quad
            when (dragMode) {
                MODE_CORNER_TL -> { loupeImgNormX = q.tlX; loupeImgNormY = q.tlY }
                MODE_CORNER_TR -> { loupeImgNormX = q.trX; loupeImgNormY = q.trY }
                MODE_CORNER_BR -> { loupeImgNormX = q.brX; loupeImgNormY = q.brY }
                MODE_CORNER_BL -> { loupeImgNormX = q.blX; loupeImgNormY = q.blY }
                MODE_EDGE_TOP -> {
                    loupeImgNormX = ((touchX - imgRect.left) / imgRect.width()).coerceIn(min(q.tlX, q.trX), max(q.tlX, q.trX))
                    loupeImgNormY = (q.tlY + q.trY) * 0.5f
                }
                MODE_EDGE_RIGHT -> {
                    loupeImgNormX = (q.trX + q.brX) * 0.5f
                    loupeImgNormY = ((touchY - imgRect.top) / imgRect.height()).coerceIn(min(q.trY, q.brY), max(q.trY, q.brY))
                }
                MODE_EDGE_BOTTOM -> {
                    loupeImgNormX = ((touchX - imgRect.left) / imgRect.width()).coerceIn(min(q.blX, q.brX), max(q.blX, q.brX))
                    loupeImgNormY = (q.blY + q.brY) * 0.5f
                }
                MODE_EDGE_LEFT -> {
                    loupeImgNormX = (q.tlX + q.blX) * 0.5f
                    loupeImgNormY = ((touchY - imgRect.top) / imgRect.height()).coerceIn(min(q.tlY, q.blY), max(q.tlY, q.blY))
                }
            }
        }
    }
}

