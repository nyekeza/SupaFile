package com.supafile.app.engine

import com.supafile.app.ui.ZoomTouch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Tests image zoom and pan calculations. */
class ImageZoomMathTest {

    @Test
    fun pinchZoomKeepsFocalImagePointLockedWithoutFeedbackOscillation() {
        val vw = 1080
        val vh = 2400
        val cx = vw / 2f
        val cy = vh / 2f

        // Pick an off-center point on the unzoomed image under initial finger focus (780, 700).
        var focusX = 780f
        var focusY = 700f
        val imageLocalX = focusX - cx // +240px right of center at 1.0x
        val imageLocalY = focusY - cy // -500px above center at 1.0x

        var scale = 1f
        var panX = 0f
        var panY = 0f

        // Simulate 15 frames of simultaneous pinch-in (1.06x/frame) + two-finger drift (-4px, +6px/frame).
        for (frame in 1..15) {
            val prevFx = focusX
            val prevFy = focusY
            focusX -= 4f
            focusY += 6f
            val next = ZoomTouch.stepPinchZoom(
                curScale = scale,
                curPanX = panX,
                curPanY = panY,
                scaleFactor = 1.06f,
                focusX = focusX,
                focusY = focusY,
                prevFocusX = prevFx,
                prevFocusY = prevFy,
                viewWidth = vw,
                viewHeight = vh
            )
            assertTrue("Scale must increase monotonically on frame $frame", next.scale > scale)
            scale = next.scale
            panX = next.panX
            panY = next.panY

            // The tracked image point must remain directly under the current two-finger focus.
            val screenXOfTrackedPoint = cx + panX + imageLocalX * scale
            val screenYOfTrackedPoint = cy + panY + imageLocalY * scale
            assertEquals(focusX, screenXOfTrackedPoint, 0.02f)
            assertEquals(focusY, screenYOfTrackedPoint, 0.02f)
        }
    }

    @Test
    fun maxPanRespectsFitCenterLetterboxBounds() {
        // 4:3 landscape image (1600x1200) inside 1080x2400 portrait screen -> displayed 1080x810.
        val (maxXAt15, maxYAt15) = ZoomTouch.computeMaxPan(
            viewWidth = 1080,
            viewHeight = 2400,
            drawableWidth = 1600,
            drawableHeight = 1200,
            scale = 1.5f
        )
        assertEquals(270f, maxXAt15, 0.01f)
        // 810 * 1.5 = 1215 < 2400, so vertical pan must stay locked at 0 instead of drifting into letterbox bars.
        assertEquals(0f, maxYAt15, 0.01f)

        // At 3.5x zoom: 810 * 3.5 = 2835 > 2400 -> vertical pan unlocks to (2835 - 2400) / 2 = 217.5px.
        val (_, maxYAt35) = ZoomTouch.computeMaxPan(
            viewWidth = 1080,
            viewHeight = 2400,
            drawableWidth = 1600,
            drawableHeight = 1200,
            scale = 3.5f
        )
        assertTrue(abs(maxYAt35 - 217.5f) < 0.05f)
    }

    @Test
    fun remainingPointerSelectionAvoidsLiftedIndexZeroJump() {
        // When pointer 0 lifts out of 2 pointers, pointer 1 must be chosen as the surviving finger.
        assertEquals(1, ZoomTouch.remainingPointerIndex(pointerCount = 2, liftedIndex = 0))
        // When pointer 1 lifts out of 2 pointers, pointer 0 remains active.
        assertEquals(0, ZoomTouch.remainingPointerIndex(pointerCount = 2, liftedIndex = 1))
    }
}

