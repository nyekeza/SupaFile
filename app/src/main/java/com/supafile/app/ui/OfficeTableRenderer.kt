package com.supafile.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.supafile.app.engine.DocSearch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Single-Canvas table and spreadsheet renderer for [TextActivity]. Pre-measures column widths
 * and row layouts off-thread, then draws only visible rows with search highlights and cell copy.
 */
internal object OfficeTableRenderer {

    private const val COLOR_BORDER = 0xFFCBD5E1.toInt()
    private const val COLOR_HEADER_BG = 0xFFF1F5F9.toInt()
    private const val COLOR_ZEBRA_BG = 0xFFF8FAFC.toInt()
    private const val COLOR_HEADER_TEXT = 0xFF0F172A.toInt()
    private const val COLOR_CELL_TEXT = 0xFF1E293B.toInt()

    sealed class SearchLeaf {
        data class Text(
            val view: TextView,
            val plainText: String,
            val parentHScroll: HorizontalScrollView?
        ) : SearchLeaf()

        data class TableGrid(
            val view: OfficeTableGridView,
            val prepared: PreparedTable,
            val parentHScroll: HorizontalScrollView?
        ) : SearchLeaf()
    }

    data class TableCellHighlight(
        val row: Int,
        val col: Int,
        val start: Int,
        val end: Int,
        var active: Boolean
    )

    class PreparedTable(
        val rows: List<List<String>>,
        val colCount: Int,
        val hasHeader: Boolean,
        val fontPx: Float,
        val face: Typeface,
        val headerFace: Typeface,
        val cellPadH: Int,
        val cellPadV: Int,
        val borderPx: Int,
        val gridGapPx: Int,
        val cornerPx: Float,
        val highlightCornerPx: Float,
        val colWidths: IntArray,
        val colLefts: IntArray,
        val rowTops: IntArray,
        val rowHeights: IntArray,
        val totalWidthPx: Int,
        val totalHeightPx: Int,
        val singleLineTextHeightPx: Int,
        val singleLineBaselinePx: Float,
        val numericFlags: BooleanArray,
        val singleLineWidths: FloatArray,
        val wrappedLayouts: Array<StaticLayout?>
    )

    class TableHorizontalScrollView(
        context: Context,
        private val isAnyTextSelected: () -> Boolean,
        private val currentZoomScale: () -> Float
    ) : HorizontalScrollView(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var axis = 0 // 0 = undecided, 1 = horizontal, 2 = vertical

        fun hasHorizontalOverflow(): Boolean {
            val child = getChildAt(0) ?: return false
            return child.width > width - paddingLeft - paddingRight
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (isAnyTextSelected()) return false
            if (!hasHorizontalOverflow()) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    axis = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (axis == 2) return false
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    val adx = abs(dx)
                    val ady = abs(dy)
                    if (axis == 0 && (adx > slop * 0.6f || ady > slop * 0.6f)) {
                        axis = if (ady >= adx * 0.85f) 2 else 1
                    }
                    if (axis == 2) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                    if (axis == 1 && currentZoomScale() <= 1.02f) {
                        val dir = if (dx < 0f) 1 else -1
                        parent?.requestDisallowInterceptTouchEvent(canScrollHorizontally(dir))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    axis = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (isAnyTextSelected()) return false
            if (!hasHorizontalOverflow()) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    axis = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    val adx = abs(dx)
                    val ady = abs(dy)
                    if (axis == 0 && (adx > slop * 0.6f || ady > slop * 0.6f)) {
                        axis = if (ady >= adx * 0.85f) 2 else 1
                    }
                    if (axis == 2) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return true
                    }
                    if (axis == 1 && currentZoomScale() <= 1.02f) {
                        val dir = if (dx < 0f) 1 else -1
                        parent?.requestDisallowInterceptTouchEvent(canScrollHorizontally(dir))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    axis = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    class OfficeTableGridView(
        context: Context,
        val prepared: PreparedTable,
        private val onSelectCell: (String) -> Unit
    ) : View(context) {

        private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = prepared.face
            textSize = prepared.fontPx
            color = COLOR_CELL_TEXT
        }
        private val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = prepared.headerFace
            textSize = prepared.fontPx
            color = COLOR_HEADER_TEXT
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = prepared.borderPx.toFloat()
            color = COLOR_BORDER
        }

        private val clipRect = Rect()
        private val cardRect = RectF()
        private val tmpRect = RectF()
        private val clipPath = Path()
        private var pathW = -1
        private var pathH = -1

        private var highlightsByRow: Map<Int, List<TableCellHighlight>> = emptyMap()
        private var passiveBgColor: Int = 0x99FDE047.toInt()
        private var activeBgColor: Int = 0xCCF59E0B.toInt()

        private var lastTouchX = 0f
        private var lastTouchY = 0f

        init {
            isClickable = true
            isLongClickable = true
            setOnLongClickListener {
                val cellText = hitTestCellText(lastTouchX, lastTouchY)
                if (!cellText.isNullOrBlank()) {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onSelectCell(cellText)
                    true
                } else {
                    false
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                lastTouchX = event.x
                lastTouchY = event.y
            }
            return super.onTouchEvent(event)
        }

        fun cellTopPx(row: Int): Int =
            prepared.rowTops.getOrElse(row.coerceIn(0, (prepared.rows.size - 1).coerceAtLeast(0))) { 0 }

        fun cellLeftPx(col: Int): Int =
            prepared.colLefts.getOrElse(col.coerceIn(0, (prepared.colCount - 1).coerceAtLeast(0))) { 0 }

        fun clearSearchHighlights() {
            if (highlightsByRow.isNotEmpty()) {
                highlightsByRow = emptyMap()
                invalidate()
            }
        }

        fun setSearchHighlights(
            hits: List<TableCellHighlight>,
            passiveColor: Int,
            activeColor: Int
        ) {
            passiveBgColor = passiveColor
            activeBgColor = activeColor
            if (hits.isEmpty()) {
                clearSearchHighlights()
                return
            }
            val map = HashMap<Int, MutableList<TableCellHighlight>>()
            for (h in hits) {
                map.getOrPut(h.row) { ArrayList(2) }.add(h)
            }
            highlightsByRow = map
            invalidate()
        }

        fun refreshHighlights() {
            if (highlightsByRow.isNotEmpty()) invalidate()
        }

        private fun hitTestCellText(x: Float, y: Float): String? {
            val rowCount = prepared.rows.size
            if (rowCount == 0) return null
            val yi = y.toInt()
            val r = findRowAtOrBefore(yi)
            if (r !in 0 until rowCount) return null
            if (yi < prepared.rowTops[r] || yi > prepared.rowTops[r] + prepared.rowHeights[r]) return null
            val xi = x.toInt()
            var foundCol = -1
            for (c in 0 until prepared.colCount) {
                val cl = prepared.colLefts[c]
                if (xi >= cl && xi <= cl + prepared.colWidths[c]) {
                    foundCol = c
                    break
                }
            }
            if (foundCol < 0) return null
            return prepared.rows[r].getOrNull(foundCol)?.takeIf { it.isNotBlank() }
        }

        private fun findRowAtOrBefore(y: Int): Int {
            val tops = prepared.rowTops
            var lo = 0
            var hi = tops.size - 1
            var ans = 0
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (tops[mid] <= y) {
                    ans = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return ans
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(prepared.totalWidthPx, prepared.totalHeightPx)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w <= 0 || h <= 0 || prepared.rows.isEmpty()) return

            if (w != pathW || h != pathH) {
                pathW = w
                pathH = h
                cardRect.set(0f, 0f, w.toFloat(), h.toFloat())
                clipPath.reset()
                clipPath.addRoundRect(cardRect, prepared.cornerPx, prepared.cornerPx, Path.Direction.CW)
            }

            if (!canvas.getClipBounds(clipRect)) {
                clipRect.set(0, 0, w, h)
            }

            val saveOuter = canvas.save()
            canvas.clipPath(clipPath)

            // Grid-line backdrop
            fillPaint.color = COLOR_BORDER
            canvas.drawRect(
                clipRect.left.toFloat(),
                clipRect.top.toFloat(),
                clipRect.right.toFloat(),
                clipRect.bottom.toFloat(),
                fillPaint
            )

            val rowCount = prepared.rows.size
            val colCount = prepared.colCount
            val firstRow = findRowAtOrBefore(clipRect.top.coerceAtLeast(0))
            var lastRow = findRowAtOrBefore(clipRect.bottom.coerceAtLeast(0))
            if (lastRow < rowCount - 1) lastRow++

            var firstCol = 0
            while (firstCol < colCount - 1 &&
                prepared.colLefts[firstCol] + prepared.colWidths[firstCol] < clipRect.left
            ) {
                firstCol++
            }
            var lastCol = firstCol
            while (lastCol < colCount - 1 && prepared.colLefts[lastCol] <= clipRect.right) {
                lastCol++
            }

            val padH = prepared.cellPadH
            val padV = prepared.cellPadV
            val singleH = prepared.singleLineTextHeightPx
            val singleBase = prepared.singleLineBaselinePx

            for (r in firstRow..lastRow) {
                val rTop = prepared.rowTops[r]
                val rH = prepared.rowHeights[r]
                if (rTop + rH < clipRect.top || rTop > clipRect.bottom) continue

                val isHeader = r == 0 && prepared.hasHeader
                val rowBg = when {
                    isHeader -> COLOR_HEADER_BG
                    r % 2 == 0 -> COLOR_ZEBRA_BG
                    else -> Color.WHITE
                }
                val paint = if (isHeader) headerPaint else bodyPaint
                val rowCells = prepared.rows[r]
                val rowHighlights = highlightsByRow[r]
                val baseIdx = r * colCount

                for (c in firstCol..lastCol) {
                    val cLeft = prepared.colLefts[c]
                    val cW = prepared.colWidths[c]
                    fillPaint.color = rowBg
                    canvas.drawRect(
                        cLeft.toFloat(),
                        rTop.toFloat(),
                        (cLeft + cW).toFloat(),
                        (rTop + rH).toFloat(),
                        fillPaint
                    )

                    val cellText = rowCells.getOrNull(c).orEmpty()
                    if (cellText.isEmpty()) continue

                    val flatIdx = baseIdx + c
                    val wrapped = prepared.wrappedLayouts[flatIdx]
                    val numeric = prepared.numericFlags[flatIdx]

                    if (wrapped != null) {
                        val tx = (cLeft + padH).toFloat()
                        val ty = if (numeric && wrapped.height < rH - padV * 2) {
                            rTop + (rH - wrapped.height) * 0.5f
                        } else {
                            (rTop + padV).toFloat()
                        }

                        if (rowHighlights != null) {
                            for (hl in rowHighlights) {
                                if (hl.col != c) continue
                                drawWrappedHighlight(canvas, wrapped, tx, ty, hl)
                            }
                        }

                        wrapped.paint.typeface = paint.typeface
                        wrapped.paint.color = paint.color
                        val s = canvas.save()
                        canvas.translate(tx, ty)
                        wrapped.draw(canvas)
                        canvas.restoreToCount(s)
                    } else {
                        val textTop = if (numeric) {
                            rTop + (rH - singleH) * 0.5f
                        } else {
                            (rTop + padV).toFloat()
                        }
                        val textLeft = if (numeric) {
                            val measured = prepared.singleLineWidths[flatIdx]
                            (cLeft + cW - padH - measured).coerceAtLeast((cLeft + padH).toFloat())
                        } else {
                            (cLeft + padH).toFloat()
                        }

                        if (rowHighlights != null) {
                            for (hl in rowHighlights) {
                                if (hl.col != c) continue
                                val sIdx = hl.start.coerceIn(0, cellText.length)
                                val eIdx = hl.end.coerceIn(sIdx, cellText.length)
                                if (eIdx > sIdx) {
                                    val x0 = textLeft + paint.measureText(cellText, 0, sIdx)
                                    val x1 = textLeft + paint.measureText(cellText, 0, eIdx)
                                    fillPaint.color = if (hl.active) activeBgColor else passiveBgColor
                                    tmpRect.set(x0 - 1f, textTop, x1 + 1f, textTop + singleH)
                                    canvas.drawRoundRect(
                                        tmpRect,
                                        prepared.highlightCornerPx,
                                        prepared.highlightCornerPx,
                                        fillPaint
                                    )
                                }
                            }
                        }

                        canvas.drawText(cellText, textLeft, textTop + singleBase, paint)
                    }
                }
            }

            canvas.restoreToCount(saveOuter)

            // Crisp outer rounded border
            val halfStroke = prepared.borderPx * 0.5f
            tmpRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)
            canvas.drawRoundRect(tmpRect, prepared.cornerPx, prepared.cornerPx, strokePaint)
        }

        private fun drawWrappedHighlight(
            canvas: Canvas,
            layout: StaticLayout,
            originX: Float,
            originY: Float,
            hl: TableCellHighlight
        ) {
            val len = layout.text.length
            val sIdx = hl.start.coerceIn(0, len)
            val eIdx = hl.end.coerceIn(sIdx, len)
            if (eIdx <= sIdx) return
            fillPaint.color = if (hl.active) activeBgColor else passiveBgColor
            val startLine = layout.getLineForOffset(sIdx)
            val endLine = layout.getLineForOffset((eIdx - 1).coerceAtLeast(sIdx))
            for (ln in startLine..endLine) {
                val ls = if (ln == startLine) sIdx else layout.getLineStart(ln)
                val le = if (ln == endLine) eIdx else layout.getLineVisibleEnd(ln)
                if (le <= ls) continue
                val hx0 = layout.getPrimaryHorizontal(ls)
                val hx1 = layout.getPrimaryHorizontal(le)
                val left = originX + min(hx0, hx1) - 1f
                val right = originX + max(hx0, hx1) + 1f
                val top = originY + layout.getLineTop(ln)
                val bottom = originY + layout.getLineBottom(ln)
                tmpRect.set(left, top, right, bottom)
                canvas.drawRoundRect(
                    tmpRect,
                    prepared.highlightCornerPx,
                    prepared.highlightCornerPx,
                    fillPaint
                )
            }
        }
    }

    fun buildCodeOrAsciiBoxView(
        context: Context,
        rawBoxText: String,
        fontSp: Float,
        outLeaves: MutableList<SearchLeaf>,
        topMarginPx: Int,
        minBoxWidthPx: Int,
        isAnyTextSelected: () -> Boolean,
        currentZoomScale: () -> Float,
        vaultMode: Boolean
    ): View {
        val density = context.resources.displayMetrics.density
        val dp = { v: Float -> (v * density).roundToInt().coerceAtLeast(1) }
        val borderPx = dp(1f)
        val cornerPx = 6f * density

        val hScroll = TableHorizontalScrollView(context, isAnyTextSelected, currentZoomScale).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = topMarginPx
                bottomMargin = dp(6f)
            }
            clipToPadding = false
            setPadding(dp(2f), dp(2f), dp(2f), dp(4f))
            isHorizontalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val boxCard = FrameLayout(context).apply {
            minimumWidth = (minBoxWidthPx - dp(4f)).coerceAtLeast(dp(180f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(COLOR_ZEBRA_BG)
            }
            foreground = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(Color.TRANSPARENT)
                setStroke(borderPx, COLOR_BORDER)
            }
            clipToOutline = true
        }

        val tv = TextView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp)
            setTextColor(COLOR_HEADER_TEXT)
            setLineSpacing(dp(3f).toFloat(), 1f)
            setHorizontallyScrolling(true)
            setTextIsSelectable(true)
            text = rawBoxText
        }
        SelectionActions.protectVault(tv, vaultMode)
        if (rawBoxText.isNotEmpty()) {
            outLeaves.add(SearchLeaf.Text(tv, rawBoxText, hScroll))
        }

        boxCard.addView(tv)
        hScroll.addView(boxCard)
        return hScroll
    }

    /**
     * Thread-safe background preparation of column geometry and cell layouts so UI mounting
     * takes `< 1 ms` regardless of row/column count.
     */
    fun prepareTable(
        dm: DisplayMetrics,
        table: DocSearch.DocBlock.Table,
        fontSp: Float,
        face: Typeface,
        availOuterWidthPx: Int
    ): PreparedTable {
        val density = dm.density
        val dp = { v: Float -> (v * density).roundToInt().coerceAtLeast(1) }
        val rows = table.rows
        val colCount = rows.maxOfOrNull { it.size }?.coerceAtLeast(1) ?: 1

        val tableFontSp: Float
        val cellPadH: Int
        val cellPadV: Int
        val minColPx: Int
        val maxColPx: Int
        when {
            colCount <= 2 -> {
                tableFontSp = (fontSp - 0.8f).coerceIn(11.5f, 13.5f)
                cellPadH = dp(8f)
                cellPadV = dp(6f)
                minColPx = dp(40f)
                maxColPx = dp(220f)
            }
            colCount == 3 -> {
                tableFontSp = (fontSp - 1.6f).coerceIn(11f, 12.6f)
                cellPadH = dp(7f)
                cellPadV = dp(5.5f)
                minColPx = dp(36f)
                maxColPx = dp(180f)
            }
            colCount == 4 -> {
                tableFontSp = (fontSp - 2.3f).coerceIn(10.5f, 11.8f)
                cellPadH = dp(6f)
                cellPadV = dp(5f)
                minColPx = dp(32f)
                maxColPx = dp(152f)
            }
            colCount == 5 -> {
                tableFontSp = (fontSp - 2.9f).coerceIn(10f, 11.2f)
                cellPadH = dp(5.5f)
                cellPadV = dp(4.5f)
                minColPx = dp(30f)
                maxColPx = dp(132f)
            }
            colCount == 6 -> {
                tableFontSp = (fontSp - 3.5f).coerceIn(9.5f, 10.6f)
                cellPadH = dp(5f)
                cellPadV = dp(4.5f)
                minColPx = dp(28f)
                maxColPx = dp(118f)
            }
            colCount <= 8 -> {
                tableFontSp = (fontSp - 4.0f).coerceIn(9.2f, 10.0f)
                cellPadH = dp(4.5f)
                cellPadV = dp(4f)
                minColPx = dp(26f)
                maxColPx = dp(108f)
            }
            else -> {
                tableFontSp = 9.5f
                cellPadH = dp(4.5f)
                cellPadV = dp(4f)
                minColPx = dp(32f)
                maxColPx = dp(104f)
            }
        }

        val fontPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, tableFontSp, dm)
        val headerFace = Typeface.create(face, Typeface.BOLD)
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = face
            textSize = fontPx
        }
        val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = headerFace
            textSize = fontPx
        }

        val natWidths = IntArray(colCount) { minColPx }
        val wordFloorWidths = IntArray(colCount) { minColPx }
        val wordCapPx = when {
            colCount <= 4 -> dp(82f)
            colCount <= 6 -> dp(68f)
            else -> dp(60f)
        }

        val sampleLimit = minOf(rows.size, 80)
        for (rIdx in 0 until sampleLimit) {
            val r = rows[rIdx]
            val isHdr = rIdx == 0 && table.hasHeader
            val p = if (isHdr) headerPaint else bodyPaint
            for (cIdx in 0 until minOf(r.size, colCount)) {
                val cellText = r[cIdx]
                if (cellText.isEmpty()) continue
                var longestLinePx = 0f
                var longestTokenPx = 0f
                for (ln in cellText.split('\n')) {
                    val w = p.measureText(ln)
                    if (w > longestLinePx) longestLinePx = w
                    for (tok in ln.split(' ', '\t', '-', '/', '_')) {
                        if (tok.isEmpty()) continue
                        val probe = if (tok.length > 12) tok.substring(0, 12) else tok
                        val tw = p.measureText(probe)
                        if (tw > longestTokenPx) longestTokenPx = tw
                    }
                }
                val needed = (longestLinePx.roundToInt() + cellPadH * 2 + dp(4f)).coerceIn(minColPx, maxColPx)
                if (needed > natWidths[cIdx]) natWidths[cIdx] = needed
                val floorNeeded = (longestTokenPx.roundToInt() + cellPadH * 2 + dp(3f)).coerceIn(minColPx, wordCapPx)
                if (floorNeeded > wordFloorWidths[cIdx]) wordFloorWidths[cIdx] = floorNeeded
            }
        }

        val borderPx = dp(1f)
        val availOuterWidth = (availOuterWidthPx - dp(2f)).coerceAtLeast(dp(200f))
        val gridGapPx = 1.coerceAtLeast((density * 0.8f).roundToInt())
        val availCellsWidth = (availOuterWidth - borderPx * 2 - gridGapPx * (colCount - 1)).coerceAtLeast(dp(160f))

        val colWidths = natWidths.copyOf()
        val natSum = natWidths.sum()
        val floorSum = wordFloorWidths.sum()
        val canFitOnScreen = colCount <= 8 &&
            colCount * minColPx <= availCellsWidth &&
            floorSum <= (availCellsWidth * 1.14f).roundToInt()

        if (natSum <= availCellsWidth) {
            val scale = availCellsWidth.toFloat() / natSum.coerceAtLeast(1).toFloat()
            for (i in colWidths.indices) {
                colWidths[i] = (natWidths[i] * scale).roundToInt().coerceAtLeast(minColPx)
            }
            val diff = availCellsWidth - colWidths.sum()
            if (diff != 0) {
                val widestIdx = colWidths.indices.maxByOrNull { colWidths[it] } ?: 0
                colWidths[widestIdx] = (colWidths[widestIdx] + diff).coerceAtLeast(minColPx)
            }
        } else if (canFitOnScreen) {
            val locked = BooleanArray(colCount)
            var remainingBudget = availCellsWidth
            val equalShare = availCellsWidth / colCount
            for (i in 0 until colCount) {
                if (natWidths[i] <= equalShare) {
                    colWidths[i] = natWidths[i]
                    locked[i] = true
                    remainingBudget -= colWidths[i]
                }
            }
            val flexIndices = (0 until colCount).filter { !locked[it] }
            if (flexIndices.isNotEmpty()) {
                val weights = DoubleArray(flexIndices.size) { idx ->
                    sqrt(natWidths[flexIndices[idx]].toDouble().coerceAtLeast(1.0))
                }
                val weightSum = weights.sum().coerceAtLeast(1.0)
                for ((k, cIdx) in flexIndices.withIndex()) {
                    val floorPx = wordFloorWidths[cIdx].coerceAtMost((availCellsWidth / colCount) + dp(8f))
                    val alloc = ((remainingBudget * (weights[k] / weightSum)).roundToInt()).coerceAtLeast(minColPx)
                    colWidths[cIdx] = max(alloc, min(floorPx, remainingBudget / flexIndices.size))
                }
                var over = colWidths.sum() - availCellsWidth
                while (over > 0) {
                    val widest = colWidths.indices.filter { colWidths[it] > minColPx }
                        .maxByOrNull { colWidths[it] } ?: break
                    val step = min(over, colWidths[widest] - minColPx).coerceAtLeast(1)
                    colWidths[widest] -= step
                    over -= step
                }
                val under = availCellsWidth - colWidths.sum()
                if (under > 0) {
                    val widest = colWidths.indices.maxByOrNull { colWidths[it] } ?: 0
                    colWidths[widest] += under
                }
            }
        } else {
            val wideCapPx = dp(96f)
            for (i in colWidths.indices) {
                colWidths[i] = colWidths[i].coerceIn(wordFloorWidths[i], max(wordFloorWidths[i], wideCapPx))
            }
        }

        val colLefts = IntArray(colCount)
        var xCursor = borderPx
        for (c in 0 until colCount) {
            colLefts[c] = xCursor
            xCursor += colWidths[c]
            if (c < colCount - 1) xCursor += gridGapPx
        }
        val totalWidthPx = xCursor + borderPx

        val fm = bodyPaint.fontMetrics
        val singleLineBaselinePx = -fm.ascent
        val singleLineTextHeightPx = (fm.descent - fm.ascent).roundToInt().coerceAtLeast(1)
        val minRowHeightPx = singleLineTextHeightPx + cellPadV * 2
        val lineSpacingExtraPx = (2f * density)

        val rowCount = rows.size
        val totalCells = rowCount * colCount
        val numericFlags = BooleanArray(totalCells)
        val singleLineWidths = FloatArray(totalCells)
        val wrappedLayouts = arrayOfNulls<StaticLayout>(totalCells)
        val rowTops = IntArray(rowCount)
        val rowHeights = IntArray(rowCount)

        // Conservative char count guaranteed to fit on a single line without JNI measureText
        val safeCharsByCol = IntArray(colCount) { c ->
            val innerW = (colWidths[c] - cellPadH * 2).coerceAtLeast(dp(12f))
            (innerW / (fontPx * 0.72f)).toInt().coerceAtLeast(1)
        }
        val innerColWidths = IntArray(colCount) { c ->
            (colWidths[c] - cellPadH * 2).coerceAtLeast(dp(12f))
        }

        val headerAfterGapPx = dp(1.5f)
        var yCursor = borderPx
        for (r in 0 until rowCount) {
            rowTops[r] = yCursor
            val isHdr = r == 0 && table.hasHeader
            val paint = if (isHdr) headerPaint else bodyPaint
            val rowCells = rows[r]
            var rowH = minRowHeightPx
            val baseIdx = r * colCount

            for (c in 0 until colCount) {
                val raw = rowCells.getOrNull(c).orEmpty()
                if (raw.isEmpty()) continue
                val idx = baseIdx + c
                val numeric = !isHdr && DocStylizer.isLikelyNumericCell(raw)
                numericFlags[idx] = numeric
                val innerW = innerColWidths[c]
                val hasNewline = raw.indexOf('\n') >= 0

                if (!hasNewline && raw.length <= safeCharsByCol[c]) {
                    if (numeric) {
                        singleLineWidths[idx] = paint.measureText(raw)
                    }
                    continue
                }

                if (!hasNewline) {
                    val measured = paint.measureText(raw)
                    if (measured <= innerW) {
                        if (numeric) singleLineWidths[idx] = measured
                        continue
                    }
                }

                val sl = StaticLayout.Builder.obtain(raw, 0, raw.length, paint, innerW)
                    .setAlignment(if (numeric) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(lineSpacingExtraPx, 1f)
                    .setIncludePad(false)
                    .build()
                wrappedLayouts[idx] = sl
                val neededH = sl.height + cellPadV * 2
                if (neededH > rowH) rowH = neededH
            }

            rowHeights[r] = rowH
            yCursor += rowH
            if (r < rowCount - 1) {
                yCursor += if (r == 0 && table.hasHeader) headerAfterGapPx else gridGapPx
            }
        }
        val totalHeightPx = yCursor + borderPx

        return PreparedTable(
            rows = rows,
            colCount = colCount,
            hasHeader = table.hasHeader,
            fontPx = fontPx,
            face = face,
            headerFace = headerFace,
            cellPadH = cellPadH,
            cellPadV = cellPadV,
            borderPx = borderPx,
            gridGapPx = gridGapPx,
            cornerPx = 6f * density,
            highlightCornerPx = 3f * density,
            colWidths = colWidths,
            colLefts = colLefts,
            rowTops = rowTops,
            rowHeights = rowHeights,
            totalWidthPx = totalWidthPx,
            totalHeightPx = totalHeightPx,
            singleLineTextHeightPx = singleLineTextHeightPx,
            singleLineBaselinePx = singleLineBaselinePx,
            numericFlags = numericFlags,
            singleLineWidths = singleLineWidths,
            wrappedLayouts = wrappedLayouts
        )
    }

    /**
     * Mounts a pre-measured [PreparedTable] in `< 1 ms` using just 2 Views
     * (`TableHorizontalScrollView` + `OfficeTableGridView`).
     */
    fun mountPreparedTableView(
        context: Context,
        prepared: PreparedTable,
        spreadsheetMode: Boolean,
        outLeaves: MutableList<SearchLeaf>,
        topMarginPx: Int,
        isAnyTextSelected: () -> Boolean,
        currentZoomScale: () -> Float,
        onSelectCell: (String) -> Unit
    ): View {
        val density = context.resources.displayMetrics.density
        val dp = { v: Float -> (v * density).roundToInt().coerceAtLeast(1) }
        val edgePadH = if (spreadsheetMode) dp(10f) else dp(2f)

        val hScroll = TableHorizontalScrollView(context, isAnyTextSelected, currentZoomScale).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = topMarginPx
                bottomMargin = dp(8f)
            }
            clipToPadding = false
            setPadding(edgePadH, dp(4f), edgePadH, dp(8f))
            isHorizontalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val gridView = OfficeTableGridView(context, prepared, onSelectCell).apply {
            layoutParams = FrameLayout.LayoutParams(
                prepared.totalWidthPx,
                prepared.totalHeightPx
            )
        }

        outLeaves.add(SearchLeaf.TableGrid(gridView, prepared, hScroll))
        hScroll.addView(gridView)
        return hScroll
    }
}

