package com.supafile.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.OverScroller
import androidx.core.view.ViewCompat
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pinch-to-zoom, animated double-tap zoom, inertial pan, and edge-swipe pager handoff
 * for [ImageView]. Uses a stationary outer [FrameLayout] for touch capture so child
 * `scaleX`/`translationX` updates never feed back into [MotionEvent] coordinates.
 */
object ZoomTouch {

    internal const val MIN_PINCH_SCALE = 0.85f
    internal const val MAX_SCALE = 6f
    private const val DOUBLE_TAP_SCALE = 2.5f
    private const val EPSILON = 1.01f

    internal data class TransformState(
        val scale: Float,
        val panX: Float,
        val panY: Float
    )

    fun isZoomed(view: View): Boolean = resolvePage(view)?.isZoomed == true

    fun reset(view: View) {
        resolvePage(view)?.resetImmediate()
    }

    fun wrap(
        image: ImageView,
        onZoom: (Boolean) -> Unit = {},
        onTap: () -> Unit = {}
    ): FrameLayout = ZoomPageLayout(image, onZoom, onTap)

    private fun resolvePage(view: View): ZoomPageLayout? =
        (view as? ZoomPageLayout) ?: (view.parent as? ZoomPageLayout)

    internal fun computeMaxPan(
        viewWidth: Int,
        viewHeight: Int,
        drawableWidth: Int,
        drawableHeight: Int,
        scale: Float
    ): Pair<Float, Float> {
        if (viewWidth <= 0 || viewHeight <= 0 || scale <= 1f) return 0f to 0f
        val vw = viewWidth.toFloat()
        val vh = viewHeight.toFloat()
        val (contentW, contentH) = if (drawableWidth > 0 && drawableHeight > 0) {
            val fit = min(vw / drawableWidth.toFloat(), vh / drawableHeight.toFloat())
            (drawableWidth * fit) to (drawableHeight * fit)
        } else {
            vw to vh
        }
        val maxX = max((contentW * scale - vw) / 2f, 0f)
        val maxY = max((contentH * scale - vh) / 2f, 0f)
        return maxX to maxY
    }

    internal fun stepPinchZoom(
        curScale: Float,
        curPanX: Float,
        curPanY: Float,
        scaleFactor: Float,
        focusX: Float,
        focusY: Float,
        prevFocusX: Float,
        prevFocusY: Float,
        viewWidth: Int,
        viewHeight: Int,
        minScale: Float = MIN_PINCH_SCALE,
        maxScale: Float = MAX_SCALE
    ): TransformState {
        if (viewWidth <= 0 || viewHeight <= 0 || curScale <= 0f) {
            return TransformState(curScale, curPanX, curPanY)
        }
        val safeFactor = if (scaleFactor.isFinite() && scaleFactor > 0f) scaleFactor else 1f
        val nextScale = (curScale * safeFactor).coerceIn(minScale, maxScale)
        val ratio = nextScale / curScale
        val focusDx = focusX - prevFocusX
        val focusDy = focusY - prevFocusY
        val focusOffsetX = focusX - viewWidth / 2f
        val focusOffsetY = focusY - viewHeight / 2f
        val nextPanX = (curPanX + focusDx - focusOffsetX) * ratio + focusOffsetX
        val nextPanY = (curPanY + focusDy - focusOffsetY) * ratio + focusOffsetY
        return TransformState(nextScale, nextPanX, nextPanY)
    }

    internal fun remainingPointerIndex(pointerCount: Int, liftedIndex: Int): Int =
        if (pointerCount <= 1) 0 else if (liftedIndex == 0) 1 else 0

    private class ZoomPageLayout(
        private val image: ImageView,
        private val onZoom: (Boolean) -> Unit,
        private val onTap: () -> Unit
    ) : FrameLayout(image.context) {

        private var currentScale = 1f
        private var panX = 0f
        private var panY = 0f
        private var prevFocusX = 0f
        private var prevFocusY = 0f
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var lastTouchX = 0f
        private var lastTouchY = 0f
        private var inMultiTouchGesture = false
        private var zoomAnim: ValueAnimator? = null

        private val vc = ViewConfiguration.get(context)
        private val touchSlop = vc.scaledTouchSlop
        private val minFling = vc.scaledMinimumFlingVelocity
        private val maxFling = vc.scaledMaximumFlingVelocity
        private val flingScroller = OverScroller(context)
        private var velocityTracker: VelocityTracker? = null
        private var lastFlingX = 0
        private var lastFlingY = 0

        val isZoomed: Boolean get() = currentScale > EPSILON

        private val flingRunnable = object : Runnable {
            override fun run() {
                if (!flingScroller.computeScrollOffset() || !isZoomed) return
                val cx = flingScroller.currX
                val cy = flingScroller.currY
                val dx = (cx - lastFlingX).toFloat()
                val dy = (cy - lastFlingY).toFloat()
                lastFlingX = cx
                lastFlingY = cy
                val prevX = panX
                val prevY = panY
                panX += dx
                panY += dy
                clampCurrentPan()
                applyImageTransform()
                if (abs(panX - prevX) < 0.05f && abs(panY - prevY) < 0.05f &&
                    (abs(dx) > 0.5f || abs(dy) > 0.5f)
                ) {
                    flingScroller.forceFinished(true)
                    return
                }
                ViewCompat.postOnAnimation(this@ZoomPageLayout, this)
            }
        }

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    cancelAnimations()
                    inMultiTouchGesture = true
                    prevFocusX = detector.focusX
                    prevFocusY = detector.focusY
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val next = stepPinchZoom(
                        curScale = currentScale,
                        curPanX = panX,
                        curPanY = panY,
                        scaleFactor = detector.scaleFactor,
                        focusX = detector.focusX,
                        focusY = detector.focusY,
                        prevFocusX = prevFocusX,
                        prevFocusY = prevFocusY,
                        viewWidth = width,
                        viewHeight = height
                    )
                    prevFocusX = detector.focusX
                    prevFocusY = detector.focusY
                    currentScale = next.scale
                    if (currentScale >= 1f) {
                        panX = next.panX
                        panY = next.panY
                        clampCurrentPan()
                    } else {
                        // Gentle elastic centering when pinching slightly below 1.0x.
                        panX = next.panX * 0.5f
                        panY = next.panY * 0.5f
                    }
                    applyImageTransform()
                    onZoom(isZoomed)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (currentScale <= EPSILON) {
                        animateZoomTo(1f, width / 2f, height / 2f)
                    } else {
                        clampCurrentPan()
                        applyImageTransform()
                        onZoom(true)
                    }
                }
            }
        ).apply {
            isQuickScaleEnabled = false
        }

        private val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!inMultiTouchGesture && !scaleDetector.isInProgress) {
                        onTap()
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (isZoomed) {
                        animateZoomTo(1f, width / 2f, height / 2f)
                    } else {
                        animateZoomTo(DOUBLE_TAP_SCALE, e.x, e.y)
                    }
                    return true
                }
            }
        )

        init {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipChildren = true
            isClickable = true
            addView(
                image,
                LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        fun resetImmediate() {
            cancelAnimations()
            currentScale = 1f
            panX = 0f
            panY = 0f
            applyImageTransform()
            onZoom(false)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                clampCurrentPan()
                applyImageTransform()
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.pointerCount > 1) {
                inMultiTouchGesture = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)

            if (velocityTracker == null) velocityTracker = VelocityTracker.obtain()
            velocityTracker?.addMovement(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopFling()
                    inMultiTouchGesture = false
                    activePointerId = event.getPointerId(0)
                    lastTouchX = event.getX(0)
                    lastTouchY = event.getY(0)
                    // Unzoomed single-finger swipes pass straight to ViewPager2.
                    parent?.requestDisallowInterceptTouchEvent(isZoomed)
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    stopFling()
                    inMultiTouchGesture = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    val liftedIndex = event.actionIndex
                    val liftedId = event.getPointerId(liftedIndex)
                    if (liftedId == activePointerId) {
                        val nextIdx = remainingPointerIndex(event.pointerCount, liftedIndex)
                        activePointerId = event.getPointerId(nextIdx)
                        lastTouchX = event.getX(nextIdx)
                        lastTouchY = event.getY(nextIdx)
                    } else {
                        val idx = event.findPointerIndex(activePointerId)
                        if (idx >= 0) {
                            lastTouchX = event.getX(idx)
                            lastTouchY = event.getY(idx)
                        }
                    }
                    // Discard pinch-release finger velocity so lifting fingers never flings the image.
                    velocityTracker?.clear()
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1 && !scaleDetector.isInProgress && zoomAnim?.isRunning != true) {
                        val idx = event.findPointerIndex(activePointerId)
                        if (idx >= 0) {
                            val x = event.getX(idx)
                            val y = event.getY(idx)
                            val dx = x - lastTouchX
                            val dy = y - lastTouchY
                            lastTouchX = x
                            lastTouchY = y

                            if (isZoomed) {
                                val (maxX, _) = maxPanBounds(currentScale)
                                val atRightEdge = dx < -touchSlop / 3f && panX <= -maxX + 1.5f
                                val atLeftEdge = dx > touchSlop / 3f && panX >= maxX - 1.5f
                                if (!inMultiTouchGesture && abs(dx) > abs(dy) * 1.15f &&
                                    (atRightEdge || atLeftEdge)
                                ) {
                                    parent?.requestDisallowInterceptTouchEvent(false)
                                } else {
                                    parent?.requestDisallowInterceptTouchEvent(true)
                                    panX += dx
                                    panY += dy
                                    clampCurrentPan()
                                    applyImageTransform()
                                }
                            }
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (zoomAnim?.isRunning == true) {
                        // Let the active double-tap zoom animation finish undisturbed.
                    } else if (currentScale < 1f) {
                        animateZoomTo(1f, width / 2f, height / 2f)
                    } else if (isZoomed && !inMultiTouchGesture) {
                        velocityTracker?.let { vt ->
                            vt.computeCurrentVelocity(1000, maxFling.toFloat())
                            val vx = vt.xVelocity
                            val vy = vt.yVelocity
                            if (abs(vx) >= minFling || abs(vy) >= minFling) {
                                lastFlingX = 0
                                lastFlingY = 0
                                flingScroller.fling(
                                    0, 0,
                                    (vx * 1.15f).roundToInt(),
                                    (vy * 1.15f).roundToInt(),
                                    -150_000, 150_000,
                                    -150_000, 150_000
                                )
                                ViewCompat.postOnAnimation(this, flingRunnable)
                            }
                        }
                    }
                    finishGesture()
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (currentScale < 1f) {
                        resetImmediate()
                    }
                    finishGesture()
                }
            }
            return true
        }

        private fun finishGesture() {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            inMultiTouchGesture = false
            velocityTracker?.recycle()
            velocityTracker = null
            parent?.requestDisallowInterceptTouchEvent(false)
            onZoom(isZoomed)
        }

        private fun animateZoomTo(targetScale: Float, focusX: Float, focusY: Float) {
            cancelAnimations()
            val startScale = currentScale
            val startPanX = panX
            val startPanY = panY
            val (endPanX, endPanY) = if (targetScale <= EPSILON || width <= 0 || height <= 0) {
                0f to 0f
            } else {
                val focusOffsetX = focusX - width / 2f
                val focusOffsetY = focusY - height / 2f
                val ratio = targetScale / startScale.coerceAtLeast(0.5f)
                val rawX = (startPanX - focusOffsetX) * ratio + focusOffsetX
                val rawY = (startPanY - focusOffsetY) * ratio + focusOffsetY
                val (maxX, maxY) = maxPanBounds(targetScale)
                rawX.coerceIn(-maxX, maxX) to rawY.coerceIn(-maxY, maxY)
            }
            zoomAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 200L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    currentScale = startScale + (targetScale - startScale) * f
                    panX = startPanX + (endPanX - startPanX) * f
                    panY = startPanY + (endPanY - startPanY) * f
                    applyImageTransform()
                    onZoom(isZoomed)
                }
                start()
            }
        }

        private fun maxPanBounds(scale: Float): Pair<Float, Float> {
            val d = image.drawable
            return computeMaxPan(
                viewWidth = width,
                viewHeight = height,
                drawableWidth = d?.intrinsicWidth ?: 0,
                drawableHeight = d?.intrinsicHeight ?: 0,
                scale = scale
            )
        }

        private fun clampCurrentPan() {
            val (maxX, maxY) = maxPanBounds(currentScale)
            panX = panX.coerceIn(-maxX, maxX)
            panY = panY.coerceIn(-maxY, maxY)
        }

        private fun applyImageTransform() {
            if (image.width > 0 && image.height > 0) {
                image.pivotX = image.width / 2f
                image.pivotY = image.height / 2f
            }
            image.scaleX = currentScale
            image.scaleY = currentScale
            image.translationX = panX
            image.translationY = panY
        }

        private fun stopFling() {
            if (!flingScroller.isFinished) {
                flingScroller.forceFinished(true)
            }
            removeCallbacks(flingRunnable)
        }

        private fun cancelAnimations() {
            zoomAnim?.cancel()
            zoomAnim = null
            stopFling()
        }
    }
}

/**
 * Shared 1.0x–4.0x pinch-to-zoom, animated double-tap zoom, and 120Hz 2D `OverScroller`
 * inertial viewport wrapper used by both [PdfActivity] and [TextActivity].
 */
class ZoomableViewportFrame(
    context: Context,
    private val target: View,
    private val doubleTapScale: Float = 2.3f,
    private val isBypassed: () -> Boolean = { false },
    private val isSelectionBlockingPan: () -> Boolean = { false },
    private val onStopTargetScroll: () -> Unit = {},
    private val findHorizontalScrollerAtPoint: ((Float, Float, Float, Float, Float) -> HorizontalScrollView?)? = null,
    private val onZoomSettled: (Float) -> Unit = {},
    private val onTransformChanged: () -> Unit = {},
    private val onSingleTapScreen: (Float, Float) -> Unit = { _, _ -> },
    private val onLongPressScreen: (Float, Float) -> Unit = { _, _ -> },
    private val hitTestHandle: (Float, Float) -> Int = { _, _ -> 0 },
    private val onDragHandleScreen: (Int, Float, Float) -> Unit = { _, _, _ -> }
) : FrameLayout(context) {

    var currentScale: Float = 1f
        private set
    val currentPanX: Float get() = panX
    val currentPanY: Float get() = panY

    private var panX: Float = 0f
    private var panY: Float = 0f
    private var scrollCarryY: Float = 0f
    private var scrollCarryX: Float = 0f
    private var touchedHScroll: HorizontalScrollView? = null
    private var zoomAnim: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private val vc = ViewConfiguration.get(context)
    private val touchSlop = (vc.scaledTouchSlop * 0.7f).coerceAtLeast(3f)
    private val minFlingVelocity = vc.scaledMinimumFlingVelocity
    private val maxFlingVelocity = vc.scaledMaximumFlingVelocity
    private var velocityTracker: VelocityTracker? = null
    private val flingScroller = OverScroller(context)
    private var lastFlingX = 0
    private var lastFlingY = 0

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDraggingZoomed = false
    private var draggingHandle: Int = 0

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (!flingScroller.computeScrollOffset() || currentScale <= 1.01f || isBypassed()) {
                onZoomSettled(currentScale)
                return
            }
            val cx = flingScroller.currX
            val cy = flingScroller.currY
            val dx = (cx - lastFlingX).toFloat()
            val dy = (cy - lastFlingY).toFloat()
            lastFlingX = cx
            lastFlingY = cy
            val moved = stepZoomedDelta(dx, dy)
            if (!moved && (abs(dx) > 0.5f || abs(dy) > 0.5f)) {
                flingScroller.forceFinished(true)
                onZoomSettled(currentScale)
                return
            }
            ViewCompat.postOnAnimation(this@ZoomableViewportFrame, this)
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (isBypassed()) return false
                zoomAnim?.cancel()
                stopZoomFling()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (isBypassed()) return false
                val prev = currentScale
                val next = (prev * detector.scaleFactor).coerceIn(1f, 4f)
                if (abs(next - prev) < 0.0005f) return false
                val focusOffsetX = detector.focusX - width / 2f
                val focusOffsetY = detector.focusY - height / 2f
                val ratio = next / prev
                panX = (panX - focusOffsetX) * ratio + focusOffsetX
                panY = (panY - focusOffsetY) * ratio + focusOffsetY
                currentScale = next
                applyTransform()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                if (currentScale < 1.03f) {
                    animateZoomTo(1f, width / 2f, height / 2f)
                } else {
                    onZoomSettled(currentScale)
                }
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!isBypassed()) onSingleTapScreen(e.x, e.y)
                return false
            }

            override fun onLongPress(e: MotionEvent) {
                if (!isBypassed() && !scaleDetector.isInProgress && !isDraggingZoomed && draggingHandle == 0) {
                    onLongPressScreen(e.x, e.y)
                }
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isBypassed()) return false
                val dest = if (currentScale > 1.25f) 1f else doubleTapScale
                animateZoomTo(dest, e.x, e.y)
                return true
            }
        }
    )

    init {
        clipChildren = true
        addView(
            target,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    fun resetZoomImmediate() {
        zoomAnim?.cancel()
        stopZoomFling()
        currentScale = 1f
        panX = 0f
        panY = 0f
        scrollCarryY = 0f
        scrollCarryX = 0f
        applyTransform()
    }

    fun animateResetZoom() {
        animateZoomTo(1f, width / 2f, height / 2f)
    }

    private fun animateZoomTo(targetScale: Float, focusX: Float, focusY: Float) {
        zoomAnim?.cancel()
        stopZoomFling()
        val startScale = currentScale
        val startPanX = panX
        val startPanY = panY
        val focusOffsetX = focusX - width / 2f
        val focusOffsetY = focusY - height / 2f
        val (endPanX, endPanY) = if (targetScale <= 1.001f) {
            0f to 0f
        } else {
            val ratio = targetScale / startScale.coerceAtLeast(1f)
            clampPanX((startPanX - focusOffsetX) * ratio + focusOffsetX, targetScale) to
                clampPanY((startPanY - focusOffsetY) * ratio + focusOffsetY, targetScale)
        }
        zoomAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 210L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                currentScale = startScale + (targetScale - startScale) * f
                panX = startPanX + (endPanX - startPanX) * f
                panY = startPanY + (endPanY - startPanY) * f
                applyTransform()
            }
            start()
        }
        postDelayed({ onZoomSettled(targetScale) }, 230L)
    }

    private fun clampPanX(candidate: Float, scale: Float): Float {
        if (scale <= 1f || width <= 0) return 0f
        val edgePad = 24f * density * (scale - 1f).coerceIn(0f, 1.5f)
        val maxPan = (width * (scale - 1f)) / 2f + edgePad
        return candidate.coerceIn(-maxPan, maxPan)
    }

    private fun clampPanY(candidate: Float, scale: Float): Float {
        if (scale <= 1f || height <= 0) return 0f
        val edgePad = 24f * density * (scale - 1f).coerceIn(0f, 1.5f)
        val maxPan = (height * (scale - 1f)) / 2f + edgePad
        return candidate.coerceIn(-maxPan, maxPan)
    }

    private fun applyTransform() {
        panX = clampPanX(panX, currentScale)
        panY = clampPanY(panY, currentScale)
        target.pivotX = width / 2f
        target.pivotY = height / 2f
        target.scaleX = currentScale
        target.scaleY = currentScale
        target.translationX = panX
        target.translationY = panY
        onTransformChanged()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }

    private fun stopZoomFling() {
        if (!flingScroller.isFinished) flingScroller.forceFinished(true)
        removeCallbacks(flingRunnable)
    }

    private fun stepZoomedDelta(dx: Float, dy: Float): Boolean {
        val prevPanX = panX
        val prevPanY = panY
        val activeHScroll = touchedHScroll?.takeIf { it.isAttachedToWindow }

        var remDx = dx
        if (remDx > 0f && panX < 0f) {
            val recover = min(remDx, -panX)
            panX += recover
            remDx -= recover
        } else if (remDx < 0f && panX > 0f) {
            val recover = max(remDx, -panX)
            panX += recover
            remDx -= recover
        }

        var scrolledHoriz = false
        if (abs(remDx) > 0.05f && activeHScroll != null) {
            val canLeft = activeHScroll.canScrollHorizontally(-1)
            val canRight = activeHScroll.canScrollHorizontally(1)
            if ((remDx > 0f && canLeft) || (remDx < 0f && canRight)) {
                scrollCarryX += (-remDx / currentScale)
                val stepX = scrollCarryX.toInt()
                if (stepX != 0) {
                    scrollCarryX -= stepX
                    activeHScroll.scrollBy(stepX, 0)
                }
                scrolledHoriz = true
                remDx = 0f
            }
        }
        if (abs(remDx) > 0.05f) {
            panX = clampPanX(panX + remDx, currentScale)
        }

        var remDy = dy
        if (remDy > 0f && panY < 0f) {
            val recover = min(remDy, -panY)
            panY += recover
            remDy -= recover
        } else if (remDy < 0f && panY > 0f) {
            val recover = max(remDy, -panY)
            panY += recover
            remDy -= recover
        }

        var scrolledVert = false
        if (abs(remDy) > 0.05f) {
            val canUp = target.canScrollVertically(-1)
            val canDown = target.canScrollVertically(1)
            if ((remDy > 0f && canUp) || (remDy < 0f && canDown)) {
                scrollCarryY += (-remDy / currentScale)
                val stepY = scrollCarryY.toInt()
                if (stepY != 0) {
                    scrollCarryY -= stepY
                    target.scrollBy(0, stepY)
                }
                scrolledVert = true
            } else {
                panY = clampPanY(panY + remDy, currentScale)
            }
        }
        applyTransform()
        return scrolledVert || scrolledHoriz || abs(panX - prevPanX) > 0.05f || abs(panY - prevPanY) > 0.05f
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isBypassed()) return super.dispatchTouchEvent(ev)

        if (ev.actionMasked == MotionEvent.ACTION_DOWN && ev.pointerCount == 1) {
            val h = hitTestHandle(ev.x, ev.y)
            if (h != 0) {
                stopZoomFling()
                onStopTargetScroll()
                draggingHandle = h
                activePointerId = ev.getPointerId(0)
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
        }
        if (draggingHandle != 0) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx >= 0) onDragHandleScreen(draggingHandle, ev.getX(idx), ev.getY(idx))
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    draggingHandle = 0
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    return true
                }
            }
        }

        gestureDetector.onTouchEvent(ev)
        scaleDetector.onTouchEvent(ev)

        if (scaleDetector.isInProgress || ev.pointerCount > 1) {
            stopZoomFling()
            isDraggingZoomed = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            target.dispatchTouchEvent(cancel)
            cancel.recycle()
            return true
        }

        if (currentScale <= 1.01f) {
            stopZoomFling()
            return super.dispatchTouchEvent(ev)
        }

        if (isSelectionBlockingPan()) {
            stopZoomFling()
            isDraggingZoomed = false
            return super.dispatchTouchEvent(ev)
        }

        if (velocityTracker == null) velocityTracker = VelocityTracker.obtain()
        velocityTracker?.addMovement(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val wasFlinging = !flingScroller.isFinished
                stopZoomFling()
                onStopTargetScroll()
                scrollCarryY = 0f
                scrollCarryX = 0f
                activePointerId = ev.getPointerId(0)
                lastTouchX = ev.x
                lastTouchY = ev.y
                touchedHScroll = findHorizontalScrollerAtPoint?.invoke(ev.x, ev.y, currentScale, panX, panY)
                isDraggingZoomed = wasFlinging
                if (!wasFlinging) super.dispatchTouchEvent(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = ev.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    val x = ev.getX(idx)
                    val y = ev.getY(idx)
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    if (!isDraggingZoomed && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDraggingZoomed = true
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        target.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (isDraggingZoomed) {
                        lastTouchX = x
                        lastTouchY = y
                        stepZoomedDelta(dx, dy)
                        return true
                    }
                    return super.dispatchTouchEvent(ev)
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasDragging = isDraggingZoomed
                isDraggingZoomed = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                if (wasDragging) {
                    var startedFling = false
                    velocityTracker?.let { vt ->
                        vt.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                        val vx = vt.xVelocity
                        val vy = vt.yVelocity
                        if (abs(vx) >= minFlingVelocity || abs(vy) >= minFlingVelocity) {
                            val boost = 1f + ((currentScale - 1f) * 0.30f).coerceIn(0f, 0.80f)
                            lastFlingX = 0
                            lastFlingY = 0
                            scrollCarryY = 0f
                            scrollCarryX = 0f
                            flingScroller.fling(
                                0, 0,
                                (vx * boost).roundToInt(),
                                (vy * boost).roundToInt(),
                                -250_000, 250_000,
                                -500_000, 500_000
                            )
                            startedFling = true
                            ViewCompat.postOnAnimation(this, flingRunnable)
                        }
                    }
                    if (!startedFling) onZoomSettled(currentScale)
                    velocityTracker?.recycle()
                    velocityTracker = null
                    return true
                }
                velocityTracker?.recycle()
                velocityTracker = null
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_CANCEL -> {
                stopZoomFling()
                isDraggingZoomed = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                velocityTracker?.recycle()
                velocityTracker = null
                return super.dispatchTouchEvent(ev)
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}

