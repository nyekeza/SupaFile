package com.supafile.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.supafile.app.util.ThemeHelper
import kotlin.math.roundToInt

/**
 * Draggable fast-scroll thumb for file lists (`LIST_ACCENT`) and document readers (`PAPER_GRIP`),
 * intercepting touches only when directly over the visible thumb.
 */
class FastScroller private constructor(
    private val container: FrameLayout,
    private val mode: Mode,
    private val stateProvider: () -> ScrollState?,
    private val onScrubFraction: (Float) -> String?
) {

    enum class Mode { LIST_ACCENT, PAPER_GRIP }

    data class ScrollState(
        val canScroll: Boolean,
        val fraction: Float
    )

    private val ctx: Context = container.context
    private val density: Float = ctx.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density).roundToInt()

    private val isPaperGrip = mode == Mode.PAPER_GRIP
    private val thumbWidthIdlePx = dp(if (isPaperGrip) 20f else 6f)
    private val thumbWidthDragPx = dp(if (isPaperGrip) 23f else 8f)
    private val thumbHeightPx = dp(48f)
    private val touchStripWidthPx = dp(if (isPaperGrip) 40f else 32f)
    private val hitSlopYPx = dp(21f)
    private val idleTimeoutMs = if (isPaperGrip) 1700L else 1300L

    private var topInsetPx: Int = dp(if (isPaperGrip) 10f else 8f)
    private var bottomInsetPx: Int = dp(if (isPaperGrip) 16f else 96f)

    private val handler = Handler(Looper.getMainLooper())
    private var isDragging: Boolean = false
    private var thumbTopY: Float = topInsetPx.toFloat()

    private val gripThumb: HandleThumbView? = if (isPaperGrip) HandleThumbView(ctx) else null

    private val thumbView: View = if (gripThumb != null) {
        gripThumb.apply { elevation = dp(3f).toFloat() }
    } else {
        val colorPrimary = ThemeHelper.resolveColor(container, "colorPrimary", 0xFF4F34C6.toInt())
        View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(100f).toFloat()
                setColor(colorPrimary)
            }
            elevation = dp(2f).toFloat()
        }
    }

    private val touchTrack = FrameLayout(ctx).apply {
        clipChildren = false
        clipToPadding = false
        alpha = 0f
        visibility = View.GONE
        addView(
            thumbView,
            FrameLayout.LayoutParams(thumbWidthIdlePx, thumbHeightPx).apply {
                gravity = Gravity.END or Gravity.TOP
                marginEnd = dp(if (isPaperGrip) 5f else 4f)
            }
        )
    }

    private val bubbleView = TextView(ctx).apply {
        val bgColor = if (isPaperGrip) {
            0xEB1E293B.toInt()
        } else {
            ThemeHelper.resolveColor(container, "colorPrimaryContainer", 0xFFE6DEFF.toInt())
        }
        val fgColor = if (isPaperGrip) {
            Color.WHITE
        } else {
            ThemeHelper.resolveColor(container, "colorOnPrimaryContainer", 0xFF190265.toInt())
        }
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(if (isPaperGrip) 99f else 18f).toFloat()
            setColor(bgColor)
        }
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isPaperGrip) 12.5f else 14f)
        typeface = if (isPaperGrip) {
            Typeface.create("sans-serif-medium", Typeface.BOLD)
        } else {
            Typeface.DEFAULT_BOLD
        }
        gravity = Gravity.CENTER
        minWidth = dp(46f)
        val vPad = dp(if (isPaperGrip) 6f else 8f)
        setPadding(dp(14f), vPad, dp(14f), vPad)
        elevation = dp(4f).toFloat()
        maxLines = 1
        alpha = 0f
        visibility = View.GONE
    }

    private val hideRunnable = Runnable {
        if (!isDragging) {
            touchTrack.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction {
                    if (!isDragging && touchTrack.alpha < 0.05f) {
                        touchTrack.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    init {
        container.addView(
            bubbleView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.END or Gravity.TOP
                marginEnd = dp(if (isPaperGrip) 36f else 42f)
            }
        )
        container.addView(
            touchTrack,
            FrameLayout.LayoutParams(
                touchStripWidthPx,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                gravity = Gravity.END
            }
        )
        wireTouch()
    }

    fun setTrackInsets(topPx: Int, bottomPx: Int) {
        topInsetPx = topPx.coerceAtLeast(dp(6f))
        bottomInsetPx = bottomPx.coerceAtLeast(dp(6f))
        if (!isDragging) {
            notifyScrolled(active = false)
        }
    }

    fun hideImmediate() {
        isDragging = false
        handler.removeCallbacks(hideRunnable)
        touchTrack.animate().cancel()
        bubbleView.animate().cancel()
        touchTrack.alpha = 0f
        touchTrack.visibility = View.GONE
        bubbleView.alpha = 0f
        bubbleView.visibility = View.GONE
    }

    fun showBriefly() {
        container.post { notifyScrolled(active = true) }
    }

    fun notifyScrolled(active: Boolean = true) {
        if (isDragging) return
        val st = stateProvider()
        if (st == null || !st.canScroll) {
            touchTrack.visibility = View.GONE
            bubbleView.visibility = View.GONE
            return
        }
        val (minTop, maxTop) = trackBounds()
        placeThumb(minTop + st.fraction.coerceIn(0f, 1f) * (maxTop - minTop))

        if (active) {
            if (touchTrack.visibility != View.VISIBLE) {
                touchTrack.alpha = 0f
                touchTrack.visibility = View.VISIBLE
            }
            touchTrack.animate().cancel()
            touchTrack.alpha = if (isPaperGrip) 0.96f else 0.92f
            scheduleHide()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireTouch() {
        touchTrack.setOnTouchListener { _, ev ->
            val st = stateProvider()
            if (st == null || !st.canScroll) return@setOnTouchListener false

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (ev.pointerCount > 1 ||
                        touchTrack.visibility != View.VISIBLE ||
                        touchTrack.alpha < 0.08f
                    ) {
                        return@setOnTouchListener false
                    }
                    val hitMin = thumbTopY - hitSlopYPx
                    val hitMax = thumbTopY + thumbHeightPx + hitSlopYPx
                    if (ev.y < hitMin || ev.y > hitMax) {
                        return@setOnTouchListener false
                    }
                    isDragging = true
                    handler.removeCallbacks(hideRunnable)
                    touchTrack.parent?.requestDisallowInterceptTouchEvent(true)
                    gripThumb?.setGrabbed(true)
                    setThumbWidth(thumbWidthDragPx)
                    touchTrack.animate().cancel()
                    touchTrack.alpha = 1f
                    scrubAt(ev.y)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (isDragging) finishDrag()
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isDragging) return@setOnTouchListener false
                    scrubAt(ev.y)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isDragging) return@setOnTouchListener false
                    finishDrag()
                    true
                }
                else -> false
            }
        }
    }

    private fun finishDrag() {
        isDragging = false
        gripThumb?.setGrabbed(false)
        setThumbWidth(thumbWidthIdlePx)
        bubbleView.animate()
            .alpha(0f)
            .setDuration(150L)
            .withEndAction {
                if (!isDragging) bubbleView.visibility = View.GONE
            }
            .start()
        scheduleHide()
    }

    private fun setThumbWidth(widthPx: Int) {
        val lp = thumbView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != widthPx) {
            lp.width = widthPx
            thumbView.layoutParams = lp
        }
    }

    private fun trackBounds(): Pair<Float, Float> {
        val h = touchTrack.height.takeIf { it > 0 } ?: container.height
        val minTop = topInsetPx.toFloat()
        val maxTop = (h - bottomInsetPx - thumbHeightPx).toFloat().coerceAtLeast(minTop)
        return minTop to maxTop
    }

    private fun scrubAt(touchY: Float) {
        val (minTop, maxTop) = trackBounds()
        val span = (maxTop - minTop).coerceAtLeast(1f)
        val clampedY = (touchY - thumbHeightPx * 0.5f).coerceIn(minTop, maxTop)
        val fraction = ((clampedY - minTop) / span).coerceIn(0f, 1f)
        placeThumb(clampedY)

        val label = onScrubFraction(fraction)?.trim().orEmpty()
        if (label.isNotEmpty()) {
            bubbleView.text = label
            if (bubbleView.visibility != View.VISIBLE) {
                bubbleView.animate().cancel()
                bubbleView.visibility = View.VISIBLE
                bubbleView.alpha = 1f
            }
            val bh = bubbleView.height.takeIf { it > 0 } ?: dp(34f)
            val maxBy = (maxTop + thumbHeightPx - bh).coerceAtLeast(minTop)
            bubbleView.translationY = (clampedY + (thumbHeightPx - bh) * 0.5f).coerceIn(minTop, maxBy)
        } else {
            bubbleView.visibility = View.GONE
        }
    }

    private fun placeThumb(y: Float) {
        thumbTopY = y
        thumbView.translationY = y
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, idleTimeoutMs)
    }

    private class HandleThumbView(context: Context) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val rect = RectF()
        private var grabbed = false

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xD91E293B.toInt()
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * d
            color = 0x36FFFFFF
        }
        private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.8f * d
            color = 0xF2FFFFFF.toInt()
        }

        fun setGrabbed(active: Boolean) {
            if (grabbed != active) {
                grabbed = active
                bgPaint.color = if (active) 0xFF0F172A.toInt() else 0xD91E293B.toInt()
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val inset = 0.5f * d
            rect.set(inset, inset, w - inset, h - inset)
            val r = w * 0.5f
            canvas.drawRoundRect(rect, r, r, bgPaint)
            canvas.drawRoundRect(rect, r, r, borderPaint)

            val gripHalfW = (w * 0.24f).coerceAtLeast(3f * d)
            val cx = w * 0.5f
            val cy = h * 0.5f
            val gap = 2.8f * d
            canvas.drawLine(cx - gripHalfW, cy - gap, cx + gripHalfW, cy - gap, gripPaint)
            canvas.drawLine(cx - gripHalfW, cy + gap, cx + gripHalfW, cy + gap, gripPaint)
        }
    }

    companion object {
        private const val MIN_ITEMS = 35

        fun attach(
            recyclerView: RecyclerView,
            labelForPosition: (Int) -> String?
        ): FastScroller? {
            val frame = recyclerView.parent as? FrameLayout ?: return null
            val minScrollablePx = (48f * recyclerView.resources.displayMetrics.density).roundToInt()
            val scroller = FastScroller(
                container = frame,
                mode = Mode.LIST_ACCENT,
                stateProvider = {
                    val count = recyclerView.adapter?.itemCount ?: 0
                    if (count < MIN_ITEMS) {
                        ScrollState(canScroll = false, fraction = 0f)
                    } else {
                        val scrollable = recyclerView.computeVerticalScrollRange() -
                            recyclerView.computeVerticalScrollExtent()
                        if (scrollable <= minScrollablePx) {
                            ScrollState(canScroll = false, fraction = 0f)
                        } else {
                            val frac = (recyclerView.computeVerticalScrollOffset().toFloat() /
                                scrollable.toFloat()).coerceIn(0f, 1f)
                            ScrollState(canScroll = true, fraction = frac)
                        }
                    }
                },
                onScrubFraction = { fraction ->
                    val count = recyclerView.adapter?.itemCount ?: 0
                    if (count <= 0) {
                        null
                    } else {
                        val targetPos = (fraction * (count - 1)).roundToInt().coerceIn(0, count - 1)
                        val lm = recyclerView.layoutManager
                        if (lm is LinearLayoutManager) {
                            lm.scrollToPositionWithOffset(targetPos, 0)
                        } else {
                            recyclerView.scrollToPosition(targetPos)
                        }
                        labelForPosition(targetPos)
                    }
                }
            )
            recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    scroller.notifyScrolled(active = dy != 0)
                }
            })
            return scroller
        }

        fun attachDocument(
            container: FrameLayout,
            stateProvider: () -> ScrollState?,
            onScrubFraction: (Float) -> String?
        ): FastScroller = FastScroller(
            container = container,
            mode = Mode.PAPER_GRIP,
            stateProvider = stateProvider,
            onScrubFraction = onScrubFraction
        )

        fun attachToScrollView(
            container: FrameLayout,
            scrollView: ScrollView,
            isEnabled: () -> Boolean = { true }
        ): FastScroller {
            val minScrollablePx = (110f * container.resources.displayMetrics.density).roundToInt()
            return FastScroller(
                container = container,
                mode = Mode.PAPER_GRIP,
                stateProvider = {
                    if (!isEnabled()) {
                        ScrollState(canScroll = false, fraction = 0f)
                    } else {
                        val child = scrollView.getChildAt(0)
                        val parentSpace = (scrollView.height - scrollView.paddingTop - scrollView.paddingBottom).coerceAtLeast(1)
                        val maxScroll = ((child?.height ?: 0) - parentSpace).coerceAtLeast(0)
                        if (maxScroll < minScrollablePx) {
                            ScrollState(canScroll = false, fraction = 0f)
                        } else {
                            val frac = (scrollView.scrollY.toFloat() / maxScroll.toFloat()).coerceIn(0f, 1f)
                            ScrollState(canScroll = true, fraction = frac)
                        }
                    }
                },
                onScrubFraction = { fraction ->
                    val child = scrollView.getChildAt(0)
                    val parentSpace = (scrollView.height - scrollView.paddingTop - scrollView.paddingBottom).coerceAtLeast(1)
                    val maxScroll = ((child?.height ?: 0) - parentSpace).coerceAtLeast(0)
                    scrollView.scrollTo(0, (fraction * maxScroll).roundToInt())
                    "${(fraction * 100f).roundToInt()}%"
                }
            )
        }
    }
}

