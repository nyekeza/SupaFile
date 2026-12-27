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

    /**
     * Clockwise normalized `[0..1]` quadrilateral `(TL, TR, BR, BL)` in upright image space
     * supporting both free 4-corner perspective cropping and straight edge trimming.
     */
    typealias NormalizedQuad = ScanGeometry.NormalizedQuad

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
    ): Triple<IntArray, Int, Int> = ScanGeometry.rotatePixelsQuarterTurns(srcPixels, srcW, srcH, quarterTurns)

    fun computeWarpedDimensions(
        srcW: Int,
        srcH: Int,
        quad: NormalizedQuad,
        maxSidePx: Int
    ): Pair<Int, Int> = ScanGeometry.computeWarpedDimensions(srcW, srcH, quad, maxSidePx)

    fun warpPerspectivePixels(
        srcPixels: IntArray,
        srcW: Int,
        srcH: Int,
        quad: NormalizedQuad,
        dstW: Int,
        dstH: Int
    ): IntArray = ScanGeometry.warpPerspectivePixels(srcPixels, srcW, srcH, quad, dstW, dstH)

    fun autoDetectDocumentQuad(pixels: IntArray, width: Int, height: Int): NormalizedQuad =
        ScanGeometry.autoDetectDocumentQuad(pixels, width, height)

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

    fun cleanDocumentScanPixels(pixels: IntArray, width: Int, height: Int) =
        ScanGeometry.cleanDocumentScanPixels(pixels, width, height)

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

