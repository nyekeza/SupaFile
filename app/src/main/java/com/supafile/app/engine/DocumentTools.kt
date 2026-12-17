package com.supafile.app.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Environment
import android.os.ParcelFileDescriptor
import com.supafile.app.engine.PdfOcrEngine.PdfTextRun
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline everyday document & image utilities:
 * 1. Combine photos and/or PDFs into one `/DCTDecode` PDF with free 4-corner/edge perspective
 *    cropping, optional Clean Scan paper whitening, and an invisible searchable `3 Tr` text layer.
 * 2. Extract selected pages or composite drawn signatures / date stamps onto a PDF copy while
 *    preserving searchable text.
 * 3. Shrink oversized photos or PDFs under strict upload limits (`< 500 KB`, `< 2 MB`, `~50%`).
 * 4. Convert `.heic` / `.webp` / `.png` / `.avif` photos into universally accepted `.jpg` files.
 */
object DocumentTools {

    private val RASTER_IMAGE_EXTS = setOf(
        "jpg", "jpeg", "jpe", "jfif", "png", "webp", "bmp", "gif",
        "heic", "heif", "hif", "avif", "tif", "tiff"
    )

    private val NON_JPEG_CONVERTIBLE_EXTS = setOf(
        "heic", "heif", "hif", "avif", "webp", "png", "bmp", "gif", "tif", "tiff"
    )

    enum class PdfPageLayout {
        A4_FIT,
        ORIGINAL_FIT
    }

    enum class PdfQuality(val maxSidePx: Int, val jpegQuality: Int) {
        SMALL(maxSidePx = 1360, jpegQuality = 68),
        STANDARD(maxSidePx = 2048, jpegQuality = 82),
        HIGH(maxSidePx = 2560, jpegQuality = 88)
    }

    enum class ShrinkPreset {
        /** Targets `<= 490,000` bytes so both decimal `500 KB` and binary `500 KiB` portals accept it. */
        UNDER_500_KB,
        /** Targets `<= 1,960,000` bytes so both decimal `2 MB` and binary `2 MiB` portals accept it. */
        UNDER_2_MB,
        /** Targets `<= 50%` of the source file's byte size while keeping clean readability. */
        HALF_SIZE;

        fun targetMaxBytes(sourceBytes: Long): Long = when (this) {
            UNDER_500_KB -> 490_000L
            UNDER_2_MB -> 1_960_000L
            HALF_SIZE -> (sourceBytes / 2L).coerceAtLeast(32_000L)
        }
    }

    sealed class ShrinkResult {
        data class Saved(val file: File, val beforeBytes: Long, val afterBytes: Long) : ShrinkResult()
        data class AlreadyUnderLimit(val currentBytes: Long) : ShrinkResult()
        data class AlreadyCompact(val currentBytes: Long) : ShrinkResult()
        object PasswordProtected : ShrinkResult()
        object Failed : ShrinkResult()
    }

    /**
     * Clockwise normalized `[0..1]` quadrilateral `(TL, TR, BR, BL)` in upright image space
     * supporting both free 4-corner perspective cropping and straight edge trimming.
     */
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

    /** Per-image crop, rotation, & paper-whitening settings chosen before saving to PDF. */
    data class ImageCropSpec(
        val quad: NormalizedQuad = NormalizedQuad.FULL,
        val rotationQuarterTurns: Int = 0,
        val cleanScan: Boolean = false
    ) {
        val normalizedTurns: Int
            get() = ((rotationQuarterTurns % 4) + 4) % 4

        val hasGeometryChange: Boolean
            get() = normalizedTurns != 0 || !quad.isFullFrame

        val isIdentity: Boolean
            get() = !hasGeometryChange && !cleanScan
    }

    data class JpegPage(
        val jpegBytes: ByteArray,
        val pixelWidth: Int,
        val pixelHeight: Int,
        val textRuns: List<PdfTextRun> = emptyList()
    )

    data class PageBox(
        val pageW: Float,
        val pageH: Float,
        val drawW: Float,
        val drawH: Float,
        val offsetX: Float,
        val offsetY: Float
    )

    /** Normalized `[0..1]` placement of a signature or text/date bitmap onto a `0`-based PDF page. */
    data class StampPlacement(
        val pageIndex: Int,
        val bitmap: Bitmap,
        val normLeft: Float,
        val normTop: Float,
        val normWidth: Float,
        val normHeight: Float,
        val text: String? = null
    )

    fun isPdfFile(item: FileItem): Boolean {
        if (item.isDirectory || item.path.startsWith("archive://")) return false
        val ext = item.extension.lowercase(Locale.ROOT).ifEmpty { FileItem.extensionOf(item.name) }
        return ext == "pdf"
    }

    fun isPdfConvertibleImage(item: FileItem): Boolean {
        if (item.isDirectory || item.path.startsWith("archive://")) return false
        val ext = item.extension.lowercase(Locale.ROOT).ifEmpty { FileItem.extensionOf(item.name) }
        return ext in RASTER_IMAGE_EXTS
    }

    fun isPdfCombinable(item: FileItem): Boolean =
        isPdfConvertibleImage(item) || isPdfFile(item)

    /** True for 1+ photos, 2+ PDFs, or any mix of PDFs and photos. */
    fun canBuildPdfFromSelection(items: List<FileItem>): Boolean =
        items.isNotEmpty() &&
            items.all { isPdfCombinable(it) } &&
            (items.size >= 2 || !isPdfFile(items[0]))

    fun isJpegConvertible(item: FileItem): Boolean {
        if (item.isDirectory || item.path.startsWith("archive://")) return false
        val ext = item.extension.lowercase(Locale.ROOT).ifEmpty { FileItem.extensionOf(item.name) }
        return ext in NON_JPEG_CONVERTIBLE_EXTS
    }

    fun isShrinkable(item: FileItem): Boolean {
        if (item.isDirectory || item.path.startsWith("archive://")) return false
        val ext = item.extension.lowercase(Locale.ROOT).ifEmpty { FileItem.extensionOf(item.name) }
        return ext in RASTER_IMAGE_EXTS || ext == "pdf"
    }

    fun defaultShrinkPresetFor(maxSourceBytes: Long): ShrinkPreset = when {
        maxSourceBytes > 2_000_000L -> ShrinkPreset.UNDER_2_MB
        maxSourceBytes > 500_000L -> ShrinkPreset.UNDER_500_KB
        else -> ShrinkPreset.HALF_SIZE
    }

    fun resolveWritableOutputDir(context: Context, sourceFile: File): File {
        val appCtx = context.applicationContext
        val cacheRoot = appCtx.cacheDir.absolutePath
        val filesRoot = appCtx.filesDir.absolutePath
        val parent = sourceFile.parentFile
        if (parent != null &&
            parent.isDirectory &&
            parent.canWrite() &&
            !parent.absolutePath.startsWith(cacheRoot) &&
            !parent.absolutePath.startsWith(filesRoot)
        ) {
            return parent
        }
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        FileUtils.ensureDir(downloads)
        return downloads
    }

    /**
     * Parses a 1-based user page range string (e.g. `"3"`, `"1-4"`, `"1, 3-5, 8"`) into
     * deduplicated `0`-based page indices within `0 until pageCount`, or `null` if invalid.
     */
    fun parsePageRangeSpec(spec: String, pageCount: Int): List<Int>? {
        if (pageCount <= 0) return null
        val tokens = spec.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        val seen = LinkedHashSet<Int>()
        for (tok in tokens) {
            val dash = tok.indexOf('-')
            if (dash < 0) {
                val p = tok.toIntOrNull() ?: return null
                if (p < 1 || p > pageCount) return null
                seen.add(p - 1)
            } else {
                val start = tok.substring(0, dash).trim().toIntOrNull() ?: return null
                val end = tok.substring(dash + 1).trim().toIntOrNull() ?: return null
                if (start < 1 || end < start || end > pageCount) return null
                for (p in start..end) seen.add(p - 1)
            }
        }
        return if (seen.isEmpty()) null else seen.toList()
    }

    // --------------------------------------------------- Free-Edge / Perspective Crop

    /** Rotates `ARGB_8888` [srcPixels] by `0..3` clockwise `90°` turns (`pure-JVM` safe). */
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

    /** Decodes [file] upright and applies `0..3` clockwise `90°` turns for the interactive cropper. */
    fun decodeRotatedPreviewBitmap(
        file: File,
        rotationQuarterTurns: Int,
        maxSidePx: Int = 1680
    ): Bitmap? {
        val base = decodeUprightOpaqueBitmap(file, maxSidePx) ?: return null
        val turns = ((rotationQuarterTurns % 4) + 4) % 4
        if (turns == 0) return base
        val w = base.width
        val h = base.height
        val src = IntArray(w * h)
        base.getPixels(src, 0, w, 0, 0, w, h)
        base.recycle()
        val (rot, rw, rh) = rotatePixelsQuarterTurns(src, w, h, turns)
        return Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888).apply {
            setPixels(rot, 0, rw, 0, 0, rw, rh)
        }
    }

    /** Renders a small rectified preview thumbnail reflecting [spec] (crop, rotation, & cleanScan). */
    fun renderCroppedPreviewBitmap(
        file: File,
        spec: ImageCropSpec?,
        maxSidePx: Int = 360
    ): Bitmap? {
        val base = decodeUprightOpaqueBitmap(file, maxSidePx) ?: return null
        return if (spec == null || spec.isIdentity) {
            base
        } else {
            applyCropSpecToBitmap(base, spec, maxSidePx, applySpecCleanScan = true)
        }
    }

    /** Produces a Clean-Scan whitened copy of [src] without recycling [src] (for live cropper preview). */
    fun renderCleanScanCopy(src: Bitmap): Bitmap? {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        cleanDocumentScanPixels(pixels, w, h)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }

    /** Extracts a 1-tap suggested document title stem from [imageFile] via lightweight OCR. */
    fun suggestOcrStemForImage(
        context: Context,
        imageFile: File,
        spec: ImageCropSpec? = null
    ): String? {
        val bmp = renderCroppedPreviewBitmap(imageFile, spec, maxSidePx = 1080) ?: return null
        return try {
            val runs = PdfOcrEngine.recognizeTextRuns(context.applicationContext, bmp)
            if (runs.isEmpty()) return null
            val sample = runs.take(18).joinToString("\n") { it.text }
            val heading = SmartFileNamer.extractHeadingsFromText(sample).firstOrNull() ?: return null
            FileOps.sanitizeName(heading).takeIf { it.length >= 3 }
        } catch (_: Throwable) {
            null
        } finally {
            bmp.recycle()
        }
    }

    private fun applyCropSpecToBitmap(
        src: Bitmap,
        spec: ImageCropSpec,
        maxSidePx: Int,
        applySpecCleanScan: Boolean = false
    ): Bitmap {
        if (spec.isIdentity) return src
        val w0 = src.width
        val h0 = src.height
        var pixels = IntArray(w0 * h0)
        src.getPixels(pixels, 0, w0, 0, 0, w0, h0)
        src.recycle()

        var curW = w0
        var curH = h0
        val turns = spec.normalizedTurns
        if (turns != 0) {
            val rotated = rotatePixelsQuarterTurns(pixels, curW, curH, turns)
            pixels = rotated.first
            curW = rotated.second
            curH = rotated.third
        }

        val quad = if (spec.quad.isValidConvex()) spec.quad else NormalizedQuad.FULL
        if (!quad.isFullFrame) {
            val (dstW, dstH) = computeWarpedDimensions(curW, curH, quad, maxSidePx)
            pixels = warpPerspectivePixels(pixels, curW, curH, quad, dstW, dstH)
            curW = dstW
            curH = dstH
        }

        if (applySpecCleanScan && spec.cleanScan) {
            cleanDocumentScanPixels(pixels, curW, curH)
        }

        return Bitmap.createBitmap(curW, curH, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, curW, 0, 0, curW, curH)
        }
    }

    /**
     * Removes uneven desk shadows and warm indoor color casts from photographed paper in-place
     * on `ARGB_8888` [pixels]: estimates a smooth `16x16` per-channel paper illumination field,
     * normalizes pixels against local paper brightness, snaps `>= 85%` paper to `#FFFFFF`, and
     * crisps dark ink and colored stamps.
     */
    /**
     * Renders the first page of [pdfFile] onto an opaque white thumbnail bitmap for
     * visual page strips in Save/Combine PDF.
     */
    fun renderPdfCoverBitmap(pdfFile: File, maxSidePx: Int = 360): Bitmap? {
        if (!pdfFile.isFile || !pdfFile.canRead()) return null
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (renderer.pageCount <= 0) return null
                    renderer.openPage(0).use { page ->
                        val pw = page.width.coerceAtLeast(1)
                        val ph = page.height.coerceAtLeast(1)
                        val scale = (maxSidePx.toFloat() / max(pw, ph).toFloat()).coerceIn(0.1f, 3f)
                        val tw = (pw * scale).roundToInt().coerceAtLeast(1)
                        val th = (ph * scale).roundToInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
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

    /** Computes exact PDF page MediaBox and centered placement in PDF points (`72 pt/in`). */
    fun computePageBox(pixelWidth: Int, pixelHeight: Int, layout: PdfPageLayout): PageBox {
        val w = pixelWidth.coerceAtLeast(1).toFloat()
        val h = pixelHeight.coerceAtLeast(1).toFloat()
        return when (layout) {
            PdfPageLayout.A4_FIT -> {
                val landscape = w > h * 1.12f
                val pageW = if (landscape) 842f else 595f
                val pageH = if (landscape) 595f else 842f
                val margin = 24f
                val availW = pageW - margin * 2f
                val availH = pageH - margin * 2f
                val scale = min(availW / w, availH / h)
                val drawW = w * scale
                val drawH = h * scale
                PageBox(
                    pageW = pageW,
                    pageH = pageH,
                    drawW = drawW,
                    drawH = drawH,
                    offsetX = (pageW - drawW) * 0.5f,
                    offsetY = (pageH - drawH) * 0.5f
                )
            }
            PdfPageLayout.ORIGINAL_FIT -> {
                val maxPt = 842f
                val scale = min(1f, maxPt / max(w, h))
                val pageW = (w * scale).coerceAtLeast(72f)
                val pageH = (h * scale).coerceAtLeast(72f)
                PageBox(
                    pageW = pageW,
                    pageH = pageH,
                    drawW = pageW,
                    drawH = pageH,
                    offsetX = 0f,
                    offsetY = 0f
                )
            }
        }
    }

    /**
     * Writes [pages] into a standards-compliant PDF 1.4 stream using `/DCTDecode` for images and
     * an invisible `3 Tr` positioned text layer (`BT ... ET`) front-loaded ahead of image streams
     * so `PdfRenderer.Page.searchText`, long-press selection, and `DocSearch` all work instantly.
     */
    fun writeJpegPagesAsPdf(
        pages: List<JpegPage>,
        layout: PdfPageLayout,
        rawOut: OutputStream
    ) {
        require(pages.isNotEmpty()) { "At least one page is required" }
        val out = CountingOutputStream(BufferedOutputStream(rawOut, 32 * 1024))
        val pageCount = pages.size
        val totalObjs = 3 + pageCount * 3
        val offsets = LongArray(totalObjs)

        fun writeLatin1(s: String) {
            out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
        }

        fun fmtPt(v: Float): String = String.format(Locale.US, "%.2f", v)

        writeLatin1("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")

        offsets[1] = out.bytesWritten
        writeLatin1("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        val kids = (0 until pageCount).joinToString(" ") { "${3 + it * 2} 0 R" }
        offsets[2] = out.bytesWritten
        writeLatin1("2 0 obj\n<< /Type /Pages /Kids [$kids] /Count $pageCount >>\nendobj\n")

        // Front-load all Page + Contents (including `3 Tr` text streams) before bulky JPEG objects.
        for ((i, p) in pages.withIndex()) {
            val pageObj = 3 + i * 2
            val contentObj = 4 + i * 2
            val imgObj = 3 + pageCount * 2 + i
            val box = computePageBox(p.pixelWidth, p.pixelHeight, layout)
            val hasText = p.textRuns.isNotEmpty()

            val resourcesDict = if (hasText) {
                "/Resources << /ProcSet [/PDF /Text /ImageC] " +
                    "/Font << /F1 << /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >> >> " +
                    "/XObject << /Im0 $imgObj 0 R >> >>"
            } else {
                "/Resources << /ProcSet [/PDF /ImageC] /XObject << /Im0 $imgObj 0 R >> >>"
            }

            offsets[pageObj] = out.bytesWritten
            writeLatin1(
                "$pageObj 0 obj\n" +
                    "<< /Type /Page /Parent 2 0 R " +
                    "/MediaBox [0 0 ${fmtPt(box.pageW)} ${fmtPt(box.pageH)}] " +
                    "$resourcesDict " +
                    "/Contents $contentObj 0 R >>\n" +
                    "endobj\n"
            )

            val contentBuilder = StringBuilder(256 + p.textRuns.size * 64)
            contentBuilder.append(
                "q ${fmtPt(box.drawW)} 0 0 ${fmtPt(box.drawH)} ${fmtPt(box.offsetX)} ${fmtPt(box.offsetY)} cm /Im0 Do Q\n"
            )
            if (hasText) {
                appendInvisibleTextLayer(contentBuilder, p.textRuns, box)
            }
            val contentBytes = contentBuilder.toString().toByteArray(StandardCharsets.ISO_8859_1)
            offsets[contentObj] = out.bytesWritten
            writeLatin1("$contentObj 0 obj\n<< /Length ${contentBytes.size} >>\nstream\n")
            out.write(contentBytes)
            writeLatin1("endstream\nendobj\n")
        }

        for ((i, p) in pages.withIndex()) {
            val imgObj = 3 + pageCount * 2 + i
            offsets[imgObj] = out.bytesWritten
            writeLatin1(
                "$imgObj 0 obj\n" +
                    "<< /Type /XObject /Subtype /Image " +
                    "/Width ${p.pixelWidth.coerceAtLeast(1)} /Height ${p.pixelHeight.coerceAtLeast(1)} " +
                    "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                    "/Filter /DCTDecode /Length ${p.jpegBytes.size} >>\n" +
                    "stream\n"
            )
            out.write(p.jpegBytes)
            writeLatin1("\nendstream\nendobj\n")
        }

        val xrefOffset = out.bytesWritten
        writeLatin1("xref\n0 $totalObjs\n")
        writeLatin1("0000000000 65535 f \r\n")
        for (id in 1 until totalObjs) {
            writeLatin1(String.format(Locale.US, "%010d 00000 n \r\n", offsets[id]))
        }
        writeLatin1(
            "trailer\n<< /Size $totalObjs /Root 1 0 R >>\n" +
                "startxref\n$xrefOffset\n%%EOF\n"
        )
        out.flush()
    }

    private fun appendInvisibleTextLayer(
        sb: StringBuilder,
        runs: List<PdfTextRun>,
        box: PageBox
    ) {
        fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)
        sb.append("BT\n3 Tr\n")
        for (run in runs) {
            val winAnsi = sanitizeWinAnsiText(run.text)
            if (winAnsi.isEmpty()) continue
            val nl = run.normLeft.coerceIn(0f, 0.995f)
            val nr = run.normRight.coerceIn(nl + 0.004f, 1f)
            val nt = run.normTop.coerceIn(0f, 0.995f)
            val nb = run.normBottom.coerceIn(nt + 0.004f, 1f)

            val xLeft = box.offsetX + nl * box.drawW
            val xRight = box.offsetX + nr * box.drawW
            val yTop = box.offsetY + (1f - nt) * box.drawH
            val yBottom = box.offsetY + (1f - nb) * box.drawH

            val boxW = (xRight - xLeft).coerceAtLeast(2f)
            val boxH = (yTop - yBottom).coerceAtLeast(3f)
            val fontSize = (boxH * 0.84f).coerceIn(4f, 140f)
            val baselineY = yBottom + boxH * 0.18f
            val naturalW = estimateHelveticaWidthUnits(winAnsi) * fontSize
            val tzPct = if (naturalW > 0.5f) {
                ((boxW / naturalW) * 100f).coerceIn(35f, 280f)
            } else {
                100f
            }

            sb.append("/F1 ").append(fmt(fontSize)).append(" Tf ")
                .append(fmt(tzPct)).append(" Tz ")
                .append("1 0 0 1 ").append(fmt(xLeft)).append(' ').append(fmt(baselineY)).append(" Tm (")
            appendEscapedPdfLiteral(sb, winAnsi)
            sb.append(") Tj\n")
        }
        sb.append("ET\n")
    }

    private fun estimateHelveticaWidthUnits(s: String): Float {
        var units = 0f
        for (c in s) {
            units += when (c) {
                ' ', '.', ',', ':', ';', '!', '|', '\'', 'i', 'l', 'I', 'j', 'f', 't', 'r' -> 0.29f
                'm', 'w', 'M', 'W', '@', '%' -> 0.84f
                in 'A'..'Z' -> 0.67f
                in '0'..'9' -> 0.56f
                else -> 0.52f
            }
        }
        return units
    }

    private fun sanitizeWinAnsiText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '\r', '\n', '\t', '\u00A0' -> if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
                '\u2018', '\u2019', '\u201A', '\u2032' -> sb.append('\'')
                '\u201C', '\u201D', '\u201E', '\u2033' -> sb.append('"')
                '\u2013', '\u2014', '\u2212' -> sb.append('-')
                '\u2026' -> sb.append("...")
                '\u2022' -> sb.append('\u0095')
                '\u20AC' -> sb.append('\u0080')
                '\u2122' -> sb.append('\u0099')
                in '\u0020'..'\u007E', in '\u00A1'..'\u00FF' -> sb.append(ch)
                else -> {
                    val decomp = java.text.Normalizer.normalize(ch.toString(), java.text.Normalizer.Form.NFD)
                    for (dc in decomp) {
                        if (dc in '\u0020'..'\u007E' || dc in '\u00A1'..'\u00FF') sb.append(dc)
                    }
                }
            }
        }
        return sb.toString().trim()
    }

    private fun appendEscapedPdfLiteral(sb: StringBuilder, winAnsi: String) {
        for (ch in winAnsi) {
            when (ch) {
                '\\', '(', ')' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
    }

    /** Creates one multi-page PDF from [imageFiles] and indexes the result. */
    fun createPdfFromImages(
        context: Context,
        imageFiles: List<File>,
        destDir: File,
        rawPdfName: String,
        layout: PdfPageLayout,
        quality: PdfQuality,
        cleanScan: Boolean = false,
        cropSpecs: Map<String, ImageCropSpec> = emptyMap(),
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int) -> Unit = {}
    ): File? = createCombinedPdf(
        context = context,
        sourceFiles = imageFiles,
        destDir = destDir,
        rawPdfName = rawPdfName,
        layout = layout,
        quality = quality,
        cleanScan = cleanScan,
        cropSpecs = cropSpecs,
        cancelled = cancelled,
        onProgress = onProgress
    )

    /**
     * Combines 1+ photos and/or existing `.pdf` documents in order into one unified searchable PDF.
     * Applies per-photo [cropSpecs] (free 4-corner/edge perspective crop & rotation) before
     * optional [cleanScan] paper whitening and on-device OCR text-layer extraction.
     */
    fun createCombinedPdf(
        context: Context,
        sourceFiles: List<File>,
        destDir: File,
        rawPdfName: String,
        layout: PdfPageLayout,
        quality: PdfQuality,
        cleanScan: Boolean = false,
        cropSpecs: Map<String, ImageCropSpec> = emptyMap(),
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int) -> Unit = {}
    ): File? {
        if (sourceFiles.isEmpty()) return null
        FileUtils.ensureDir(destDir)
        val cleanStem = FileOps.sanitizeName(rawPdfName.removeSuffix(".pdf").removeSuffix(".PDF"))
            .ifEmpty { "Document" }
        val targetFile = FileUtils.uniqueFile(File(destDir, "$cleanStem.pdf"))
        val tempFile = File(destDir, ".supa_pdf_${System.nanoTime()}.tmp")

        val estimatedPages = sourceFiles.sumOf { f ->
            if (f.extension.equals("pdf", ignoreCase = true)) countPdfPagesSafe(f).coerceAtLeast(1) else 1
        }.coerceAtLeast(1)

        val perPageMaxBytes: Long? = if (quality == PdfQuality.SMALL) {
            (920_000L / estimatedPages).coerceIn(65_000L, 460_000L)
        } else null

        val pages = ArrayList<JpegPage>(estimatedPages)
        var donePages = 0
        try {
            for (src in sourceFiles) {
                if (cancelled.get()) return null
                if (src.extension.equals("pdf", ignoreCase = true)) {
                    val pfd = ParcelFileDescriptor.open(src, ParcelFileDescriptor.MODE_READ_ONLY)
                    try {
                        PdfRenderer(pfd).use { renderer ->
                            val count = renderer.pageCount
                            if (count <= 0) return null
                            val digitalTexts = DocSearch.extractPdfPagesForViewer(src, count)
                            for (i in 0 until count) {
                                if (cancelled.get()) return null
                                onProgress(((donePages * 100) / estimatedPages).coerceIn(0, 95))
                                renderer.openPage(i).use { page ->
                                    val encoded = if (perPageMaxBytes != null) {
                                        renderPdfPageUnderBudget(
                                            context = context,
                                            page = page,
                                            ptW = page.width.coerceAtLeast(1),
                                            ptH = page.height.coerceAtLeast(1),
                                            startMaxSide = quality.maxSidePx,
                                            budgetBytes = perPageMaxBytes,
                                            digitalText = digitalTexts.getOrNull(i).orEmpty(),
                                            runOcr = count <= 16,
                                            cancelled = cancelled
                                        )
                                    } else {
                                        renderPdfPageAtQuality(
                                            context = context,
                                            page = page,
                                            maxSidePx = quality.maxSidePx,
                                            jpegQuality = quality.jpegQuality,
                                            digitalText = digitalTexts.getOrNull(i).orEmpty(),
                                            runOcr = count <= 16,
                                            cancelled = cancelled
                                        )
                                    }
                                    pages.add(encoded)
                                }
                                donePages++
                            }
                        }
                    } finally {
                        runCatching { pfd.close() }
                    }
                } else {
                    onProgress(((donePages * 100) / estimatedPages).coerceIn(0, 95))
                    val spec = cropSpecs[src.absolutePath]
                    val page = encodeImageForPdfPage(
                        context = context,
                        sourceFile = src,
                        quality = quality,
                        maxBytes = perPageMaxBytes,
                        cleanScan = cleanScan,
                        cropSpec = spec,
                        cancelled = cancelled
                    ) ?: return null
                    pages.add(page)
                    donePages++
                }
            }
            if (pages.isEmpty() || cancelled.get()) return null
            FileOutputStream(tempFile).use { fos ->
                writeJpegPagesAsPdf(pages, layout, fos)
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            indexAndScanCreated(context, destDir, targetFile)
            return targetFile
        } catch (_: Throwable) {
            return null
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /** Extracts `0`-based [pageIndices] from [sourcePdf] into a standalone searchable PDF. */
    fun extractPdfPages(
        context: Context,
        sourcePdf: File,
        pageIndices: List<Int>,
        destDir: File,
        rawPdfName: String,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int) -> Unit = {}
    ): File? {
        if (!sourcePdf.isFile || pageIndices.isEmpty()) return null
        FileUtils.ensureDir(destDir)
        val cleanStem = FileOps.sanitizeName(rawPdfName.removeSuffix(".pdf").removeSuffix(".PDF"))
            .ifEmpty { "Extracted_Pages" }
        val targetFile = FileUtils.uniqueFile(File(destDir, "$cleanStem.pdf"))
        val tempFile = File(destDir, ".supa_ext_${System.nanoTime()}.tmp")

        val pfd = runCatching {
            ParcelFileDescriptor.open(sourcePdf, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull() ?: return null

        try {
            PdfRenderer(pfd).use { renderer ->
                val count = renderer.pageCount
                val valid = pageIndices.filter { it in 0 until count }
                if (valid.isEmpty()) return null
                val digitalTexts = DocSearch.extractPdfPagesForViewer(sourcePdf, count)
                val pages = ArrayList<JpegPage>(valid.size)
                for ((idx, pageIndex) in valid.withIndex()) {
                    if (cancelled.get()) return null
                    onProgress(((idx * 100) / valid.size).coerceIn(0, 95))
                    renderer.openPage(pageIndex).use { page ->
                        pages.add(
                            renderPdfPageAtQuality(
                                context = context,
                                page = page,
                                maxSidePx = 2160,
                                jpegQuality = 85,
                                digitalText = digitalTexts.getOrNull(pageIndex).orEmpty(),
                                runOcr = valid.size <= 16,
                                cancelled = cancelled
                            )
                        )
                    }
                }
                if (cancelled.get()) return null
                FileOutputStream(tempFile).use { fos ->
                    writeJpegPagesAsPdf(pages, PdfPageLayout.ORIGINAL_FIT, fos)
                }
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            indexAndScanCreated(context, destDir, targetFile)
            return targetFile
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { pfd.close() }
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /** Renders a single PDF page onto an opaque white bitmap for interactive Sign / Fill placement. */
    fun renderPdfPagePreview(pdfFile: File, pageIndex: Int, maxSidePx: Int = 1560): Bitmap? {
        if (!pdfFile.isFile) return null
        val pfd = runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull() ?: return null
        return try {
            PdfRenderer(pfd).use { renderer ->
                if (pageIndex !in 0 until renderer.pageCount) return null
                renderer.openPage(pageIndex).use { page ->
                    val pw = page.width.coerceAtLeast(1)
                    val ph = page.height.coerceAtLeast(1)
                    val scale = maxSidePx.toFloat() / max(pw, ph).toFloat()
                    val bw = (pw * scale).roundToInt().coerceAtLeast(1)
                    val bh = (ph * scale).roundToInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { pfd.close() }
        }
    }

    /**
     * Composites placed [stamps] (signatures, dates, text) onto their target pages at print DPI
     * while preserving searchable page & stamp text, writing a new `<name>_signed.pdf` copy.
     */
    fun saveStampedPdf(
        context: Context,
        sourcePdf: File,
        stamps: List<StampPlacement>,
        destDir: File,
        rawPdfName: String,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int) -> Unit = {}
    ): File? {
        if (!sourcePdf.isFile || stamps.isEmpty()) return null
        FileUtils.ensureDir(destDir)
        val cleanStem = FileOps.sanitizeName(rawPdfName.removeSuffix(".pdf").removeSuffix(".PDF"))
            .ifEmpty { "Signed_Document" }
        val targetFile = FileUtils.uniqueFile(File(destDir, "$cleanStem.pdf"))
        val tempFile = File(destDir, ".supa_sign_${System.nanoTime()}.tmp")
        val byPage = stamps.groupBy { it.pageIndex }
        val stampPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val pfd = runCatching {
            ParcelFileDescriptor.open(sourcePdf, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull() ?: return null

        try {
            PdfRenderer(pfd).use { renderer ->
                val count = renderer.pageCount
                if (count <= 0) return null
                val digitalTexts = DocSearch.extractPdfPagesForViewer(sourcePdf, count)
                val pages = ArrayList<JpegPage>(count)
                for (i in 0 until count) {
                    if (cancelled.get()) return null
                    onProgress(((i * 100) / count).coerceIn(0, 95))
                    val pageStamps = byPage[i]
                    val maxSide = if (pageStamps != null) 2240 else 1920
                    val jpegQ = if (pageStamps != null) 88 else 82
                    renderer.openPage(i).use { page ->
                        val pw = page.width.coerceAtLeast(1)
                        val ph = page.height.coerceAtLeast(1)
                        val scale = maxSide.toFloat() / max(pw, ph).toFloat()
                        val bw = (pw * scale).roundToInt().coerceAtLeast(1)
                        val bh = (ph * scale).roundToInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                        try {
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val baseRuns = resolvePageTextRuns(
                                context = context,
                                renderedBmp = bmp,
                                digitalText = digitalTexts.getOrNull(i).orEmpty(),
                                runOcr = count <= 16,
                                cancelled = cancelled
                            ).toMutableList()

                            if (pageStamps != null) {
                                val canvas = Canvas(bmp)
                                for (st in pageStamps) {
                                    if (!st.bitmap.isRecycled) {
                                        val dst = RectF(
                                            st.normLeft * bw,
                                            st.normTop * bh,
                                            (st.normLeft + st.normWidth) * bw,
                                            (st.normTop + st.normHeight) * bh
                                        )
                                        canvas.drawBitmap(st.bitmap, null, dst, stampPaint)
                                    }
                                    val stTxt = st.text?.replace('\n', ' ')?.trim().orEmpty()
                                    if (stTxt.isNotEmpty()) {
                                        baseRuns.add(
                                            PdfTextRun(
                                                text = stTxt,
                                                normLeft = st.normLeft.coerceIn(0f, 0.99f),
                                                normTop = st.normTop.coerceIn(0f, 0.99f),
                                                normRight = (st.normLeft + st.normWidth).coerceIn(0.01f, 1f),
                                                normBottom = (st.normTop + st.normHeight).coerceIn(0.01f, 1f)
                                            )
                                        )
                                    }
                                }
                            }
                            val baos = ByteArrayOutputStream(229_376)
                            if (!bmp.compress(Bitmap.CompressFormat.JPEG, jpegQ, baos)) return null
                            pages.add(JpegPage(baos.toByteArray(), bw, bh, baseRuns))
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
                if (cancelled.get()) return null
                FileOutputStream(tempFile).use { fos ->
                    writeJpegPagesAsPdf(pages, PdfPageLayout.ORIGINAL_FIT, fos)
                }
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            indexAndScanCreated(context, destDir, targetFile)
            return targetFile
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { pfd.close() }
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /** Converts a non-JPEG image (`.heic`, `.webp`, `.png`, etc.) into a crisp sRGB `.jpg`. */
    fun convertImageToJpg(context: Context, sourceFile: File, destDir: File? = null): File? {
        if (!sourceFile.isFile) return null
        val outDir = destDir ?: resolveWritableOutputDir(context, sourceFile)
        FileUtils.ensureDir(outDir)
        val stem = FileOps.sanitizeName(sourceFile.nameWithoutExtension).ifEmpty { "Photo" }
        val targetFile = FileUtils.uniqueFile(File(outDir, "$stem.jpg"))
        val tempFile = File(outDir, ".supa_jpg_${System.nanoTime()}.tmp")
        return try {
            val bmp = decodeUprightOpaqueBitmap(sourceFile, maxSidePx = 4096) ?: return null
            try {
                FileOutputStream(tempFile).use { fos ->
                    BufferedOutputStream(fos, 32 * 1024).use { bos ->
                        if (!bmp.compress(Bitmap.CompressFormat.JPEG, 92, bos)) return null
                    }
                }
            } finally {
                bmp.recycle()
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            indexAndScanCreated(context, outDir, targetFile)
            targetFile
        } catch (_: Throwable) {
            null
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /** Shrinks an image or PDF into a new `*_small` copy strictly within [preset]'s byte target. */
    fun shrinkFile(
        context: Context,
        sourceFile: File,
        preset: ShrinkPreset,
        destDir: File? = null,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int) -> Unit = {}
    ): ShrinkResult {
        if (!sourceFile.isFile) return ShrinkResult.Failed
        val beforeBytes = sourceFile.length()
        if (beforeBytes <= 0L) return ShrinkResult.Failed
        val targetBytes = preset.targetMaxBytes(beforeBytes)
        if (preset != ShrinkPreset.HALF_SIZE && beforeBytes <= targetBytes) {
            return ShrinkResult.AlreadyUnderLimit(beforeBytes)
        }
        val outDir = destDir ?: resolveWritableOutputDir(context, sourceFile)
        FileUtils.ensureDir(outDir)
        val ext = sourceFile.extension.lowercase(Locale.ROOT)
        return if (ext == "pdf") {
            shrinkPdfFile(context, sourceFile, outDir, beforeBytes, targetBytes, cancelled, onProgress)
        } else {
            shrinkImageFile(context, sourceFile, outDir, beforeBytes, targetBytes)
        }
    }

    private fun shrinkImageFile(
        context: Context,
        sourceFile: File,
        outDir: File,
        beforeBytes: Long,
        targetBytes: Long
    ): ShrinkResult {
        val stem = FileOps.sanitizeName(sourceFile.nameWithoutExtension).ifEmpty { "Photo" }
        val targetFile = FileUtils.uniqueFile(File(outDir, "${stem}_small.jpg"))
        val startMaxSide = when {
            targetBytes <= 500_000L -> 1600
            targetBytes <= 2_000_000L -> 2240
            else -> 2560
        }
        val encoded = encodeImageUnderBudget(
            context = null,
            sourceFile = sourceFile,
            startMaxSide = startMaxSide,
            targetBytes = targetBytes,
            cleanScan = false,
            cropSpec = null,
            extractOcr = false,
            cancelled = AtomicBoolean(false)
        ) ?: return ShrinkResult.Failed
        if (encoded.jpegBytes.size.toLong() >= beforeBytes) {
            return ShrinkResult.AlreadyCompact(beforeBytes)
        }
        return try {
            FileOutputStream(targetFile).use { it.write(encoded.jpegBytes) }
            indexAndScanCreated(context, outDir, targetFile)
            ShrinkResult.Saved(targetFile, beforeBytes, targetFile.length())
        } catch (_: Throwable) {
            targetFile.delete()
            ShrinkResult.Failed
        }
    }

    private fun shrinkPdfFile(
        context: Context,
        sourceFile: File,
        outDir: File,
        beforeBytes: Long,
        targetBytes: Long,
        cancelled: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): ShrinkResult {
        val pfd = runCatching {
            ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull() ?: return ShrinkResult.Failed

        val renderer = try {
            PdfRenderer(pfd)
        } catch (_: SecurityException) {
            runCatching { pfd.close() }
            return ShrinkResult.PasswordProtected
        } catch (_: Throwable) {
            runCatching { pfd.close() }
            return ShrinkResult.Failed
        }

        val tempFile = File(outDir, ".supa_shrink_${System.nanoTime()}.tmp")
        try {
            val count = renderer.pageCount
            if (count <= 0) return ShrinkResult.Failed
            val digitalTexts = DocSearch.extractPdfPagesForViewer(sourceFile, count)
            val overheadReserve = (2400L + count * 900L).coerceAtMost(targetBytes / 4L)
            val perPageBudget = ((targetBytes - overheadReserve) / count.coerceAtLeast(1))
                .coerceAtLeast(28_000L)

            val initialMaxSide = when {
                perPageBudget < 75_000L -> 1050
                perPageBudget < 160_000L -> 1360
                perPageBudget < 350_000L -> 1750
                else -> 2100
            }

            val pages = ArrayList<JpegPage>(count)
            for (i in 0 until count) {
                if (cancelled.get()) return ShrinkResult.Failed
                onProgress(((i * 100) / count).coerceIn(0, 95))
                val page = renderer.openPage(i)
                try {
                    val pw = page.width.coerceAtLeast(1)
                    val ph = page.height.coerceAtLeast(1)
                    val encoded = renderPdfPageUnderBudget(
                        context = context,
                        page = page,
                        ptW = pw,
                        ptH = ph,
                        startMaxSide = initialMaxSide,
                        budgetBytes = perPageBudget,
                        digitalText = digitalTexts.getOrNull(i).orEmpty(),
                        runOcr = count <= 12,
                        cancelled = cancelled
                    )
                    pages.add(encoded)
                } finally {
                    page.close()
                }
            }
            if (cancelled.get()) return ShrinkResult.Failed

            FileOutputStream(tempFile).use { fos ->
                writeJpegPagesAsPdf(pages, PdfPageLayout.ORIGINAL_FIT, fos)
            }
            val afterBytes = tempFile.length()
            if (afterBytes <= 0L || afterBytes >= beforeBytes) {
                tempFile.delete()
                return ShrinkResult.AlreadyCompact(beforeBytes)
            }
            val stem = FileOps.sanitizeName(sourceFile.nameWithoutExtension).ifEmpty { "Document" }
            val targetFile = FileUtils.uniqueFile(File(outDir, "${stem}_small.pdf"))
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            indexAndScanCreated(context, outDir, targetFile)
            return ShrinkResult.Saved(targetFile, beforeBytes, targetFile.length())
        } catch (_: Throwable) {
            return ShrinkResult.Failed
        } finally {
            runCatching { renderer.close() }
            runCatching { pfd.close() }
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private fun countPdfPagesSafe(file: File): Int {
        val pfd = runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull() ?: return 1
        return try {
            PdfRenderer(pfd).use { it.pageCount.coerceAtLeast(1) }
        } catch (_: Throwable) {
            1
        } finally {
            runCatching { pfd.close() }
        }
    }

    private fun resolvePageTextRuns(
        context: Context?,
        renderedBmp: Bitmap,
        digitalText: String,
        runOcr: Boolean,
        cancelled: AtomicBoolean
    ): List<PdfTextRun> {
        val ocrRuns = if (runOcr && context != null) {
            PdfOcrEngine.recognizeTextRuns(context, renderedBmp, cancelled)
        } else {
            emptyList()
        }
        val cleanDigital = digitalText.trim()
        if (ocrRuns.isEmpty()) {
            return if (cleanDigital.isNotEmpty()) {
                PdfOcrEngine.synthesizeRunsFromPlainText(cleanDigital)
            } else {
                emptyList()
            }
        }
        if (cleanDigital.isEmpty()) return ocrRuns

        // Ensure any digital PDF lines omitted by visual OCR remain searchable too.
        val ocrJoined = ocrRuns.joinToString(" ") { it.text }.lowercase(Locale.ROOT)
        val missingLines = cleanDigital.lines()
            .map { it.trim() }
            .filter { line ->
                line.length >= 3 && !ocrJoined.contains(line.take(18).lowercase(Locale.ROOT))
            }
        if (missingLines.isEmpty()) return ocrRuns
        val extra = PdfOcrEngine.synthesizeRunsFromPlainText(missingLines.joinToString("\n"))
        return ocrRuns + extra
    }

    private fun renderPdfPageAtQuality(
        context: Context?,
        page: PdfRenderer.Page,
        maxSidePx: Int,
        jpegQuality: Int,
        digitalText: String,
        runOcr: Boolean,
        cancelled: AtomicBoolean
    ): JpegPage {
        val ptW = page.width.coerceAtLeast(1)
        val ptH = page.height.coerceAtLeast(1)
        val scale = maxSidePx.toFloat() / max(ptW, ptH).toFloat()
        val bmpW = (ptW * scale).roundToInt().coerceAtLeast(1)
        val bmpH = (ptH * scale).roundToInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val runs = resolvePageTextRuns(context, bmp, digitalText, runOcr, cancelled)
            val baos = ByteArrayOutputStream(196_608)
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            return JpegPage(baos.toByteArray(), bmpW, bmpH, runs)
        } finally {
            bmp.recycle()
        }
    }

    private fun renderPdfPageUnderBudget(
        context: Context?,
        page: PdfRenderer.Page,
        ptW: Int,
        ptH: Int,
        startMaxSide: Int,
        budgetBytes: Long,
        digitalText: String,
        runOcr: Boolean,
        cancelled: AtomicBoolean
    ): JpegPage {
        var maxSide = startMaxSide
        var best: JpegPage? = null
        var cachedRuns: List<PdfTextRun>? = null
        val qualities = intArrayOf(78, 66, 54, 42)
        repeat(3) {
            val scale = maxSide.toFloat() / max(ptW, ptH).toFloat()
            val bmpW = (ptW * scale).roundToInt().coerceAtLeast(1)
            val bmpH = (ptH * scale).roundToInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            try {
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val runs = cachedRuns ?: resolvePageTextRuns(context, bmp, digitalText, runOcr, cancelled)
                    .also { cachedRuns = it }
                for (q in qualities) {
                    val baos = ByteArrayOutputStream(min(budgetBytes.toInt(), 262_144))
                    bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)
                    val bytes = baos.toByteArray()
                    val candidate = JpegPage(bytes, bmpW, bmpH, runs)
                    best = candidate
                    if (bytes.size <= budgetBytes) return candidate
                }
            } finally {
                bmp.recycle()
            }
            maxSide = (maxSide * 0.74f).roundToInt().coerceAtLeast(620)
        }
        return best!!
    }

    private fun applyCleanScanToBitmap(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        cleanDocumentScanPixels(pixels, w, h)
        val out = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { src.recycle() }
        }
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun encodeImageForPdfPage(
        context: Context?,
        sourceFile: File,
        quality: PdfQuality,
        maxBytes: Long?,
        cleanScan: Boolean,
        cropSpec: ImageCropSpec?,
        cancelled: AtomicBoolean
    ): JpegPage? {
        if (maxBytes != null) {
            return encodeImageUnderBudget(
                context = context,
                sourceFile = sourceFile,
                startMaxSide = quality.maxSidePx,
                targetBytes = maxBytes,
                cleanScan = cleanScan,
                cropSpec = cropSpec,
                extractOcr = true,
                cancelled = cancelled
            )
        }
        val decodeCap = if (cropSpec != null && cropSpec.hasGeometryChange) {
            max(quality.maxSidePx, 2560)
        } else {
            quality.maxSidePx
        }
        val raw = decodeUprightOpaqueBitmap(sourceFile, decodeCap) ?: return null
        val cropped = if (cropSpec != null && cropSpec.hasGeometryChange) {
            applyCropSpecToBitmap(raw, cropSpec, quality.maxSidePx)
        } else {
            raw
        }
        val effectiveClean = cleanScan || (cropSpec?.cleanScan == true)
        val bmp = if (effectiveClean) applyCleanScanToBitmap(cropped) else cropped
        return try {
            val runs = PdfOcrEngine.recognizeTextRuns(context, bmp, cancelled)
            val baos = ByteArrayOutputStream(196_608)
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality.jpegQuality, baos)) return null
            JpegPage(baos.toByteArray(), bmp.width, bmp.height, runs)
        } finally {
            bmp.recycle()
        }
    }

    private fun encodeImageUnderBudget(
        context: Context?,
        sourceFile: File,
        startMaxSide: Int,
        targetBytes: Long,
        cleanScan: Boolean,
        cropSpec: ImageCropSpec?,
        extractOcr: Boolean,
        cancelled: AtomicBoolean
    ): JpegPage? {
        var maxSide = startMaxSide
        var best: JpegPage? = null
        var cachedRuns: List<PdfTextRun>? = null
        val effectiveClean = cleanScan || (cropSpec?.cleanScan == true)
        val qualities = intArrayOf(84, 74, 64, 52, 40)
        repeat(4) {
            val decodeCap = if (cropSpec != null && cropSpec.hasGeometryChange) {
                max(maxSide, 2240)
            } else {
                maxSide
            }
            val raw = decodeUprightOpaqueBitmap(sourceFile, decodeCap) ?: return best
            val cropped = if (cropSpec != null && cropSpec.hasGeometryChange) {
                applyCropSpecToBitmap(raw, cropSpec, maxSide)
            } else {
                raw
            }
            val bmp = if (effectiveClean) applyCleanScanToBitmap(cropped) else cropped
            try {
                val runs = cachedRuns ?: (if (extractOcr) {
                    PdfOcrEngine.recognizeTextRuns(context, bmp, cancelled)
                } else {
                    emptyList()
                }).also { cachedRuns = it }

                for (q in qualities) {
                    val baos = ByteArrayOutputStream(131_072)
                    if (!bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)) continue
                    val bytes = baos.toByteArray()
                    val candidate = JpegPage(bytes, bmp.width, bmp.height, runs)
                    best = candidate
                    if (bytes.size <= targetBytes) return candidate
                }
                if (max(bmp.width, bmp.height) <= 560) return best
                maxSide = (min(maxSide, max(bmp.width, bmp.height)) * 0.75f)
                    .roundToInt()
                    .coerceAtLeast(520)
            } finally {
                bmp.recycle()
            }
        }
        return best
    }

    /**
     * Decodes [file] with hardware EXIF auto-orientation and sRGB conversion via [ImageDecoder],
     * compositing translucent pixels onto clean white paper so JPEG output has no black fringes.
     */
    private fun decodeUprightOpaqueBitmap(file: File, maxSidePx: Int): Bitmap? {
        val decoded: Bitmap = runCatching {
            val src = ImageDecoder.createSource(file)
            ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
                runCatching { decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB)) }
                val w = info.size.width.coerceAtLeast(1)
                val h = info.size.height.coerceAtLeast(1)
                val longest = max(w, h)
                if (longest > maxSidePx) {
                    val ratio = maxSidePx.toFloat() / longest.toFloat()
                    decoder.setTargetSize(
                        (w * ratio).roundToInt().coerceAtLeast(1),
                        (h * ratio).roundToInt().coerceAtLeast(1)
                    )
                }
            }
        }.getOrNull() ?: decodeFallbackBitmapFactory(file, maxSidePx) ?: return null

        if (!decoded.hasAlpha()) return decoded

        val opaque = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(opaque)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(decoded, 0f, 0f, null)
        decoded.recycle()
        return opaque
    }

    private fun decodeFallbackBitmapFactory(file: File, maxSidePx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (max(w / sample, h / sample) > maxSidePx * 2) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val longest = max(raw.width, raw.height)
        if (longest <= maxSidePx) return raw
        val ratio = maxSidePx.toFloat() / longest.toFloat()
        val scaled = Bitmap.createScaledBitmap(
            raw,
            (raw.width * ratio).roundToInt().coerceAtLeast(1),
            (raw.height * ratio).roundToInt().coerceAtLeast(1),
            true
        )
        if (scaled !== raw) raw.recycle()
        scaled
    }.getOrNull()

    private fun indexAndScanCreated(context: Context, dir: File, created: File) {
        val appCtx = context.applicationContext
        DocSearch.indexSingleFileNow(appCtx, created)
        Repo.indexDirectory(appCtx, dir)
        FileOps.notifyTrashBatch(appCtx, listOf(created.absolutePath))
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}

