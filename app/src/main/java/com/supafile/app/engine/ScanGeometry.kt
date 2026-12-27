package com.supafile.app.engine

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure bitmap-geometry helpers extracted from the [DocumentTools] god file: rotation,
 * perspective warp, document-quad detection and scan cleanup. All functions work on
 * raw `IntArray` pixels with no Android/IO/Context coupling so they stay trivially
 * testable. [DocumentTools] re-exports this API for existing callers.
 */
object ScanGeometry {

    data class NormalizedQuad(
        val tlX: Float,
        val tlY: Float,
        val trX: Float,
        val trY: Float,
        val brX: Float,
        val brY: Float,
        val blX: Float,
        val blY: Float
    ) {
        companion object {
            val FULL = NormalizedQuad(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        }

        val isFullFrame: Boolean
            get() = abs(tlX) <= 0.002f && abs(tlY) <= 0.002f &&
                abs(trX - 1f) <= 0.002f && abs(trY) <= 0.002f &&
                abs(brX - 1f) <= 0.002f && abs(brY - 1f) <= 0.002f &&
                abs(blX) <= 0.002f && abs(blY - 1f) <= 0.002f

        val isAxisAligned: Boolean
            get() = abs(tlY - trY) <= 0.002f &&
                abs(blY - brY) <= 0.002f &&
                abs(tlX - blX) <= 0.002f &&
                abs(trX - brX) <= 0.002f

        /** True iff all 4 corners lie inside `[0..1]` and form a strictly convex clockwise quad. */
        fun isValidConvex(minSideNorm: Float = 0.04f, minAreaNorm: Float = 0.008f): Boolean {
            val xs = floatArrayOf(tlX, trX, brX, blX)
            val ys = floatArrayOf(tlY, trY, brY, blY)
            for (i in 0..3) {
                if (!xs[i].isFinite() || !ys[i].isFinite()) return false
                if (xs[i] < -0.0001f || xs[i] > 1.0001f || ys[i] < -0.0001f || ys[i] > 1.0001f) return false
            }
            var area2 = 0f
            for (i in 0..3) {
                val j = (i + 1) and 3
                val k = (i + 2) and 3
                val ax = xs[j] - xs[i]
                val ay = ys[j] - ys[i]
                if (hypot(ax, ay) < minSideNorm) return false
                val bx = xs[k] - xs[j]
                val by = ys[k] - ys[j]
                // In top-down (+x right, +y down) coords, clockwise turns have positive cross product.
                val cross = ax * by - ay * bx
                if (cross <= 1e-4f) return false
                area2 += xs[i] * ys[j] - xs[j] * ys[i]
            }
            return (area2 * 0.5f) >= minAreaNorm
        }

        /** Maps this quad when the underlying image is rotated `90°` clockwise. */
        fun rotate90Clockwise(): NormalizedQuad = NormalizedQuad(
            tlX = (1f - blY).coerceIn(0f, 1f),
            tlY = blX.coerceIn(0f, 1f),
            trX = (1f - tlY).coerceIn(0f, 1f),
            trY = tlX.coerceIn(0f, 1f),
            brX = (1f - trY).coerceIn(0f, 1f),
            brY = trX.coerceIn(0f, 1f),
            blX = (1f - brY).coerceIn(0f, 1f),
            blY = brX.coerceIn(0f, 1f)
        )
    }
    fun rotatePixelsQuarterTurns(
        srcPixels: IntArray,
        srcW: Int,
        srcH: Int,
        quarterTurns: Int
    ): Triple<IntArray, Int, Int> {
        val t = ((quarterTurns % 4) + 4) % 4
        if (t == 0 || srcW <= 0 || srcH <= 0) return Triple(srcPixels, srcW, srcH)
        return when (t) {
            1 -> {
                val outW = srcH
                val outH = srcW
                val dst = IntArray(outW * outH)
                for (y in 0 until srcH) {
                    val row = y * srcW
                    val dstX = srcH - 1 - y
                    for (x in 0 until srcW) {
                        dst[x * outW + dstX] = srcPixels[row + x]
                    }
                }
                Triple(dst, outW, outH)
            }
            2 -> {
                val n = srcW * srcH
                val dst = IntArray(n)
                for (i in 0 until n) {
                    dst[n - 1 - i] = srcPixels[i]
                }
                Triple(dst, srcW, srcH)
            }
            else -> {
                val outW = srcH
                val outH = srcW
                val dst = IntArray(outW * outH)
                for (y in 0 until srcH) {
                    val row = y * srcW
                    for (x in 0 until srcW) {
                        dst[(srcW - 1 - x) * outW + y] = srcPixels[row + x]
                    }
                }
                Triple(dst, outW, outH)
            }
        }
    }

    /** Computes natural rectified `(width, height)` in pixels for [quad] capped to [maxSidePx]. */
    fun computeWarpedDimensions(
        srcW: Int,
        srcH: Int,
        quad: NormalizedQuad,
        maxSidePx: Int
    ): Pair<Int, Int> {
        val w = srcW.coerceAtLeast(1).toFloat()
        val h = srcH.coerceAtLeast(1).toFloat()
        val x0 = quad.tlX * w; val y0 = quad.tlY * h
        val x1 = quad.trX * w; val y1 = quad.trY * h
        val x2 = quad.brX * w; val y2 = quad.brY * h
        val x3 = quad.blX * w; val y3 = quad.blY * h

        val topW = hypot(x1 - x0, y1 - y0)
        val botW = hypot(x2 - x3, y2 - y3)
        val leftH = hypot(x3 - x0, y3 - y0)
        val rightH = hypot(x2 - x1, y2 - y1)

        var outW = max(topW, botW).coerceAtLeast(16f)
        var outH = max(leftH, rightH).coerceAtLeast(16f)
        val longest = max(outW, outH)
        if (maxSidePx > 0 && longest > maxSidePx) {
            val scale = maxSidePx.toFloat() / longest
            outW *= scale
            outH *= scale
        }
        return outW.roundToInt().coerceAtLeast(8) to outH.roundToInt().coerceAtLeast(8)
    }

    /**
     * Exact 8-DOF projective homography mapping unit square `[0,1]^2` onto [quad] in `(srcW x srcH)`
     * with bilinear sub-pixel interpolation across `ARGB_8888` [srcPixels].
     */
    fun warpPerspectivePixels(
        srcPixels: IntArray,
        srcW: Int,
        srcH: Int,
        quad: NormalizedQuad,
        dstW: Int,
        dstH: Int
    ): IntArray {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return IntArray(0)
        val maxX = (srcW - 1).coerceAtLeast(0).toDouble()
        val maxY = (srcH - 1).coerceAtLeast(0).toDouble()

        val x0 = quad.tlX.coerceIn(0f, 1f) * maxX
        val y0 = quad.tlY.coerceIn(0f, 1f) * maxY
        val x1 = quad.trX.coerceIn(0f, 1f) * maxX
        val y1 = quad.trY.coerceIn(0f, 1f) * maxY
        val x2 = quad.brX.coerceIn(0f, 1f) * maxX
        val y2 = quad.brY.coerceIn(0f, 1f) * maxY
        val x3 = quad.blX.coerceIn(0f, 1f) * maxX
        val y3 = quad.blY.coerceIn(0f, 1f) * maxY

        val dx1 = x1 - x2; val dy1 = y1 - y2
        val dx2 = x3 - x2; val dy2 = y3 - y2
        val sx = x0 - x1 + x2 - x3
        val sy = y0 - y1 + y2 - y3
        val det = dx1 * dy2 - dx2 * dy1

        val g: Double
        val h: Double
        if ((abs(sx) < 1e-6 && abs(sy) < 1e-6) || abs(det) < 1e-9) {
            g = 0.0
            h = 0.0
        } else {
            g = (sx * dy2 - sy * dx2) / det
            h = (dx1 * sy - dy1 * sx) / det
        }
        val a = x1 - x0 + g * x1
        val b = x3 - x0 + h * x3
        val c = x0
        val d = y1 - y0 + g * y1
        val e = y3 - y0 + h * y3
        val f = y0

        val dst = IntArray(dstW * dstH)
        val invW = if (dstW > 1) 1.0 / (dstW - 1).toDouble() else 0.0
        val invH = if (dstH > 1) 1.0 / (dstH - 1).toDouble() else 0.0
        val limitX = (srcW - 1).coerceAtLeast(0)
        val limitY = (srcH - 1).coerceAtLeast(0)

        for (py in 0 until dstH) {
            val v = py * invH
            val bv = b * v + c
            val ev = e * v + f
            val hv = h * v + 1.0
            val dstRow = py * dstW

            for (px in 0 until dstW) {
                val u = px * invW
                val denom = g * u + hv
                val invD = if (abs(denom) > 1e-9) 1.0 / denom else 1.0
                val sxPos = ((a * u + bv) * invD).coerceIn(0.0, maxX)
                val syPos = ((d * u + ev) * invD).coerceIn(0.0, maxY)

                val ix0 = sxPos.toInt().coerceIn(0, limitX)
                val iy0 = syPos.toInt().coerceIn(0, limitY)
                val ix1 = min(limitX, ix0 + 1)
                val iy1 = min(limitY, iy0 + 1)

                val fx = ((sxPos - ix0) * 256.0).toInt().coerceIn(0, 256)
                val fy = ((syPos - iy0) * 256.0).toInt().coerceIn(0, 256)
                val ifx = 256 - fx
                val ify = 256 - fy

                val w00 = ifx * ify
                val w10 = fx * ify
                val w01 = ifx * fy
                val w11 = fx * fy

                val c00 = srcPixels[iy0 * srcW + ix0]
                val c10 = srcPixels[iy0 * srcW + ix1]
                val c01 = srcPixels[iy1 * srcW + ix0]
                val c11 = srcPixels[iy1 * srcW + ix1]

                val r = (((c00 ushr 16 and 0xFF) * w00 +
                    (c10 ushr 16 and 0xFF) * w10 +
                    (c01 ushr 16 and 0xFF) * w01 +
                    (c11 ushr 16 and 0xFF) * w11) + 32768) ushr 16
                val gr = (((c00 ushr 8 and 0xFF) * w00 +
                    (c10 ushr 8 and 0xFF) * w10 +
                    (c01 ushr 8 and 0xFF) * w01 +
                    (c11 ushr 8 and 0xFF) * w11) + 32768) ushr 16
                val bl = (((c00 and 0xFF) * w00 +
                    (c10 and 0xFF) * w10 +
                    (c01 and 0xFF) * w01 +
                    (c11 and 0xFF) * w11) + 32768) ushr 16

                dst[dstRow + px] = (-0x1000000) or
                    (r.coerceIn(0, 255) shl 16) or
                    (gr.coerceIn(0, 255) shl 8) or
                    bl.coerceIn(0, 255)
            }
        }
        return dst
    }

    /**
     * Estimates a clean document quadrilateral on `ARGB_8888` [pixels]: detects bright paper
     * resting on a darker/colored desk (including skewed trapezoid perspective) or trims uniform
     * top/bottom/side letterbox bars on screenshots.
     */
    fun autoDetectDocumentQuad(pixels: IntArray, width: Int, height: Int): NormalizedQuad {
        if (width < 24 || height < 24 || pixels.size < width * height) {
            return NormalizedQuad(0.05f, 0.05f, 0.95f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f)
        }
        val step = max(1, max(width, height) / 220)
        val sw = (width + step - 1) / step
        val sh = (height + step - 1) / step
        if (sw < 12 || sh < 12) {
            return NormalizedQuad(0.05f, 0.05f, 0.95f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f)
        }

        val rBuf = IntArray(sw * sh)
        val gBuf = IntArray(sw * sh)
        val bBuf = IntArray(sw * sh)
        val luma = IntArray(sw * sh)
        for (sy in 0 until sh) {
            val py = min(height - 1, sy * step)
            val row = py * width
            val sRow = sy * sw
            for (sx in 0 until sw) {
                val px = min(width - 1, sx * step)
                val c = pixels[row + px]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                rBuf[sRow + sx] = r
                gBuf[sRow + sx] = g
                bBuf[sRow + sx] = b
                luma[sRow + sx] = (r * 77 + g * 150 + b * 29) ushr 8
            }
        }

        // Sample outer 4% perimeter vs center 40% interior to detect paper-on-desk contrast.
        var borderR = 0L; var borderG = 0L; var borderB = 0L; var borderCnt = 0
        val rimX = max(1, sw / 24)
        val rimY = max(1, sh / 24)
        for (sy in 0 until sh) {
            for (sx in 0 until sw) {
                if (sx < rimX || sx >= sw - rimX || sy < rimY || sy >= sh - rimY) {
                    val idx = sy * sw + sx
                    borderR += rBuf[idx]; borderG += gBuf[idx]; borderB += bBuf[idx]
                    borderCnt++
                }
            }
        }
        val avgBr = (borderR / borderCnt.coerceAtLeast(1)).toInt()
        val avgBg = (borderG / borderCnt.coerceAtLeast(1)).toInt()
        val avgBb = (borderB / borderCnt.coerceAtLeast(1)).toInt()
        val borderLuma = (avgBr * 77 + avgBg * 150 + avgBb * 29) ushr 8

        var centerLumaSum = 0L; var centerCnt = 0
        for (sy in (sh * 3 / 10) until (sh * 7 / 10)) {
            for (sx in (sw * 3 / 10) until (sw * 7 / 10)) {
                centerLumaSum += luma[sy * sw + sx]
                centerCnt++
            }
        }
        val centerLuma = (centerLumaSum / centerCnt.coerceAtLeast(1)).toInt()

        val lumaGap = centerLuma - borderLuma
        val distThresh = max(28, lumaGap / 2)

        fun isForeground(idx: Int): Boolean {
            val dr = abs(rBuf[idx] - avgBr)
            val dg = abs(gBuf[idx] - avgBg)
            val db = abs(bBuf[idx] - avgBb)
            val colorDiff = dr + dg + db
            return if (lumaGap >= 24) {
                luma[idx] >= borderLuma + max(18, lumaGap * 42 / 100) || colorDiff >= distThresh * 3
            } else {
                colorDiff >= 66
            }
        }

        // Fit left/right edges across middle horizontal bands and top/bottom across vertical bands
        // so tilted trapezoid pages snap to their true 4 corners.
        fun fitLine(ts: FloatArray, vs: FloatArray, n: Int): Pair<Float, Float>? {
            if (n < 2) return null
            var sumT = 0f; var sumV = 0f; var sumTT = 0f; var sumTV = 0f
            for (i in 0 until n) {
                sumT += ts[i]; sumV += vs[i]
                sumTT += ts[i] * ts[i]; sumTV += ts[i] * vs[i]
            }
            val denom = n * sumTT - sumT * sumT
            if (abs(denom) < 1e-5f) return 0f to (sumV / n)
            val slope = (n * sumTV - sumT * sumV) / denom
            val intercept = (sumV - slope * sumT) / n
            return slope to intercept
        }

        val bands = 8
        val leftT = FloatArray(bands); val leftV = FloatArray(bands); var leftN = 0
        val rightT = FloatArray(bands); val rightV = FloatArray(bands); var rightN = 0
        for (b in 0 until bands) {
            val sy = ((sh * (0.20f + 0.60f * b / (bands - 1)))).roundToInt().coerceIn(1, sh - 2)
            val row = sy * sw
            var lx = -1
            for (sx in 0 until sw - 2) {
                if (isForeground(row + sx) && isForeground(row + sx + 1)) { lx = sx; break }
            }
            var rx = -1
            for (sx in sw - 1 downTo 2) {
                if (isForeground(row + sx) && isForeground(row + sx - 1)) { rx = sx; break }
            }
            if (lx >= 0 && rx > lx + sw / 6) {
                val t = sy.toFloat() / (sh - 1).toFloat()
                leftT[leftN] = t; leftV[leftN] = lx.toFloat() / (sw - 1).toFloat(); leftN++
                rightT[rightN] = t; rightV[rightN] = rx.toFloat() / (sw - 1).toFloat(); rightN++
            }
        }

        val topT = FloatArray(bands); val topV = FloatArray(bands); var topN = 0
        val botT = FloatArray(bands); val botV = FloatArray(bands); var botN = 0
        for (b in 0 until bands) {
            val sx = ((sw * (0.20f + 0.60f * b / (bands - 1)))).roundToInt().coerceIn(1, sw - 2)
            var ty = -1
            for (sy in 0 until sh - 2) {
                if (isForeground(sy * sw + sx) && isForeground((sy + 1) * sw + sx)) { ty = sy; break }
            }
            var by = -1
            for (sy in sh - 1 downTo 2) {
                if (isForeground(sy * sw + sx) && isForeground((sy - 1) * sw + sx)) { by = sy; break }
            }
            if (ty >= 0 && by > ty + sh / 6) {
                val t = sx.toFloat() / (sw - 1).toFloat()
                topT[topN] = t; topV[topN] = ty.toFloat() / (sh - 1).toFloat(); topN++
                botT[botN] = t; botV[botN] = by.toFloat() / (sh - 1).toFloat(); botN++
            }
        }

        val lLine = fitLine(leftT, leftV, leftN)
        val rLine = fitLine(rightT, rightV, rightN)
        val tLine = fitLine(topT, topV, topN)
        val bLine = fitLine(botT, botV, botN)

        if (lLine != null && rLine != null && tLine != null && bLine != null) {
            // Intersect x = mL*y + cL with y = mT*x + cT: x*(1 - mL*mT) = mL*cT + cL
            fun intersect(vLine: Pair<Float, Float>, hLine: Pair<Float, Float>): Pair<Float, Float>? {
                val (mV, cV) = vLine
                val (mH, cH) = hLine
                val d = 1f - mV * mH
                if (abs(d) < 1e-4f) return null
                val x = (mV * cH + cV) / d
                val y = mH * x + cH
                return x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
            }
            val tl = intersect(lLine, tLine)
            val tr = intersect(rLine, tLine)
            val br = intersect(rLine, bLine)
            val bl = intersect(lLine, bLine)
            if (tl != null && tr != null && br != null && bl != null) {
                val candidate = NormalizedQuad(
                    tl.first, tl.second,
                    tr.first, tr.second,
                    br.first, br.second,
                    bl.first, bl.second
                )
                if (candidate.isValidConvex(minSideNorm = 0.14f, minAreaNorm = 0.12f) && !candidate.isFullFrame) {
                    return candidate
                }
            }
        }

        return NormalizedQuad(0.04f, 0.04f, 0.96f, 0.04f, 0.96f, 0.96f, 0.04f, 0.96f)
    }

    fun cleanDocumentScanPixels(pixels: IntArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return
        val tile = 16
        val gw = (width + tile - 1) / tile
        val gh = (height + tile - 1) / tile
        val n = gw * gh
        var bgR = IntArray(n)
        var bgG = IntArray(n)
        var bgB = IntArray(n)

        for (ty in 0 until gh) {
            val y0 = ty * tile
            val y1 = min(height, y0 + tile)
            for (tx in 0 until gw) {
                val x0 = tx * tile
                val x1 = min(width, x0 + tile)
                var sumR = 0; var sumG = 0; var sumB = 0
                var maxR = 0; var maxG = 0; var maxB = 0
                var cnt = 0
                var y = y0
                while (y < y1) {
                    val row = y * width
                    var x = x0
                    while (x < x1) {
                        val c = pixels[row + x]
                        val r = (c ushr 16) and 0xFF
                        val g = (c ushr 8) and 0xFF
                        val b = c and 0xFF
                        sumR += r; sumG += g; sumB += b
                        if (r > maxR) maxR = r
                        if (g > maxG) maxG = g
                        if (b > maxB) maxB = b
                        cnt++
                        x += 2
                    }
                    y += 2
                }
                val idx = ty * gw + tx
                if (cnt > 0) {
                    bgR[idx] = ((maxR * 2 + sumR / cnt) / 3).coerceAtLeast(68)
                    bgG[idx] = ((maxG * 2 + sumG / cnt) / 3).coerceAtLeast(68)
                    bgB[idx] = ((maxB * 2 + sumB / cnt) / 3).coerceAtLeast(68)
                } else {
                    bgR[idx] = 240; bgG[idx] = 240; bgB[idx] = 240
                }
            }
        }

        fun blurGrid(src: IntArray): IntArray {
            val tmp = IntArray(n)
            val dst = IntArray(n)
            for (ty in 0 until gh) {
                val row = ty * gw
                for (tx in 0 until gw) {
                    var s = 0; var c = 0
                    for (dx in -2..2) {
                        val nx = (tx + dx).coerceIn(0, gw - 1)
                        s += src[row + nx]; c++
                    }
                    tmp[row + tx] = s / c
                }
            }
            for (ty in 0 until gh) {
                for (tx in 0 until gw) {
                    var s = 0; var c = 0
                    for (dy in -2..2) {
                        val ny = (ty + dy).coerceIn(0, gh - 1)
                        s += tmp[ny * gw + tx]; c++
                    }
                    dst[ty * gw + tx] = s / c
                }
            }
            return dst
        }

        repeat(2) {
            bgR = blurGrid(bgR)
            bgG = blurGrid(bgG)
            bgB = blurGrid(bgB)
        }

        val maxGx = (gw - 1).coerceAtLeast(0)
        val maxGy = (gh - 1).coerceAtLeast(0)
        for (y in 0 until height) {
            val fy = ((y - tile / 2).toFloat() / tile).coerceIn(0f, maxGy.toFloat())
            val gy0 = fy.toInt()
            val gy1 = min(maxGy, gy0 + 1)
            val wy = ((fy - gy0) * 256f).toInt()
            val iwy = 256 - wy
            val row0 = gy0 * gw
            val row1 = gy1 * gw
            val pixRow = y * width

            for (x in 0 until width) {
                val fx = ((x - tile / 2).toFloat() / tile).coerceIn(0f, maxGx.toFloat())
                val gx0 = fx.toInt()
                val gx1 = min(maxGx, gx0 + 1)
                val wx = ((fx - gx0) * 256f).toInt()
                val iwx = 256 - wx

                val w00 = iwx * iwy
                val w10 = wx * iwy
                val w01 = iwx * wy
                val w11 = wx * wy

                val lr = ((bgR[row0 + gx0] * w00 + bgR[row0 + gx1] * w10 + bgR[row1 + gx0] * w01 + bgR[row1 + gx1] * w11) ushr 16).coerceAtLeast(68)
                val lg = ((bgG[row0 + gx0] * w00 + bgG[row0 + gx1] * w10 + bgG[row1 + gx0] * w01 + bgG[row1 + gx1] * w11) ushr 16).coerceAtLeast(68)
                val lb = ((bgB[row0 + gx0] * w00 + bgB[row0 + gx1] * w10 + bgB[row1 + gx0] * w01 + bgB[row1 + gx1] * w11) ushr 16).coerceAtLeast(68)

                val p = pixels[pixRow + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF

                val nr = min(255, (r * 255) / lr)
                val ng = min(255, (g * 255) / lg)
                val nb = min(255, (b * 255) / lb)

                if (nr >= 216 && ng >= 216 && nb >= 216) {
                    pixels[pixRow + x] = -0x1 // 0xFFFFFFFF pure white paper
                } else {
                    val cr = (((nr - 216) * 320) / 256 + 216).coerceIn(0, 255)
                    val cg = (((ng - 216) * 320) / 256 + 216).coerceIn(0, 255)
                    val cb = (((nb - 216) * 320) / 256 + 216).coerceIn(0, 255)
                    pixels[pixRow + x] = (-0x1000000) or (cr shl 16) or (cg shl 8) or cb
                }
            }
        }
    }
}
