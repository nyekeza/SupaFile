package com.supafile.app.engine

import com.supafile.app.engine.DocumentTools.JpegPage
import com.supafile.app.engine.DocumentTools.NormalizedQuad
import com.supafile.app.engine.DocumentTools.PdfPageLayout
import com.supafile.app.engine.PdfOcrEngine.PdfTextRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Tests PDF search and crop calculations. */
class PdfSearchAndFreeCropTest {

    @Test
    fun textInputLayoutNeverUsesRawViewGroupLayoutParams() {
        val candidates = listOf(
            File("src/main/java"),
            File("app/src/main/java"),
            File("/home/user/SupaFile/app/src/main/java")
        )
        val srcRoot = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/java")

        val ktFiles = srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(ktFiles.size >= 80)

        val badPattern = Regex(
            """TextInputLayout\s*\([^)]*\)\s*\.apply\s*\{[\s\S]{0,650}?addView\s*\([^,]+,\s*ViewGroup\.LayoutParams\b"""
        )
        for (f in ktFiles) {
            val content = f.readText()
            assertFalse(
                "TextInputLayout.addView must use LinearLayout.LayoutParams in ${f.name}",
                badPattern.containsMatchIn(content)
            )
        }
    }

    @Test
    fun savedPdfEmbedsFrontLoadedSearchableTextLayerReadableByExtractor() {
        val bigJpeg = ByteArray(16_384) { idx ->
            when (idx) {
                0 -> 0xFF.toByte()
                1 -> 0xD8.toByte()
                16_382 -> 0xFF.toByte()
                16_383 -> 0xD9.toByte()
                else -> (idx and 0x7F).toByte()
            }
        }

        val page1Runs = listOf(
            PdfTextRun("INVOICE #2026-884", 0.10f, 0.08f, 0.56f, 0.13f),
            PdfTextRun("Customer: Chifundo Banda (Blantyre)", 0.10f, 0.18f, 0.78f, 0.22f),
            PdfTextRun("Total Due: $1,450.00 — Paid", 0.10f, 0.30f, 0.68f, 0.35f)
        )
        val page2Runs = listOf(
            PdfTextRun("Page 2 Warranty & Receipt Terms", 0.12f, 0.10f, 0.80f, 0.15f),
            PdfTextRun("Serial: SF-99310-MW", 0.12f, 0.22f, 0.54f, 0.26f)
        )

        val tempPdf = Files.createTempFile("supa_searchable_", ".pdf").toFile()
        try {
            val baos = ByteArrayOutputStream()
            DocumentTools.writeJpegPagesAsPdf(
                pages = listOf(
                    JpegPage(bigJpeg, pixelWidth = 1240, pixelHeight = 1754, textRuns = page1Runs),
                    JpegPage(bigJpeg, pixelWidth = 1240, pixelHeight = 1754, textRuns = page2Runs)
                ),
                layout = PdfPageLayout.A4_FIT,
                rawOut = baos
            )
            val bytes = baos.toByteArray()
            tempPdf.writeBytes(bytes)

            val latin = String(bytes, StandardCharsets.ISO_8859_1)
            val btPos = latin.indexOf("BT\n3 Tr\n")
            val firstJpegPos = latin.indexOf("/Filter /DCTDecode")
            assertTrue("Invisible 3 Tr text layer must be present", btPos > 0)
            assertTrue("Text streams must be front-loaded ahead of JPEG streams", btPos < firstJpegPos)

            val viewerPages = PdfTextExtractor.extractPdfPagesForViewer(tempPdf, expectedPages = 2)
            assertEquals(2, viewerPages.size)
            assertTrue(viewerPages[0].contains("INVOICE #2026-884"))
            assertTrue(viewerPages[0].contains("Chifundo Banda (Blantyre)"))
            assertTrue(viewerPages[0].contains("Total Due: $1,450.00 - Paid"))
            assertTrue(viewerPages[1].contains("Warranty & Receipt Terms"))
            assertTrue(viewerPages[1].contains("SF-99310-MW"))

            val fullIndexed = PdfTextExtractor.extractPdfText(tempPdf) { false }
            assertTrue(fullIndexed.contains("INVOICE #2026-884"))
            assertTrue(fullIndexed.contains("SF-99310-MW"))
        } finally {
            tempPdf.delete()
        }
    }

    @Test
    fun ocrRunMatcherAndPlainTextSynthesizerProduceAccurateBoxes() {
        val runs = listOf(
            PdfTextRun("Monthly Electricity Receipt", 0.10f, 0.20f, 0.70f, 0.25f),
            PdfTextRun("Meter Token 4491-8820", 0.10f, 0.32f, 0.60f, 0.37f)
        )
        val hits = PdfOcrEngine.findRunMatchBoxes(runs, "electricity")
        assertEquals(1, hits.size)
        val box = hits[0]
        assertTrue(box[0] > 0.22f && box[2] < 0.58f)
        assertEquals(0.20f, box[1], 1e-4f)
        assertEquals(0.25f, box[3], 1e-4f)

        val synth = PdfOcrEngine.synthesizeRunsFromPlainText("Line Alpha\nLine Beta\n")
        assertEquals(2, synth.size)
        assertEquals("Line Alpha", synth[0].text)
        assertEquals("Line Beta", synth[1].text)
        assertTrue(synth[0].normTop < synth[1].normTop)
    }

    @Test
    fun freeEdgePerspectiveWarpRectifiesSkewedQuadAndValidatesConvexity() {
        val validTrapezoid = NormalizedQuad(
            tlX = 0.18f, tlY = 0.12f,
            trX = 0.82f, trY = 0.15f,
            brX = 0.92f, brY = 0.88f,
            blX = 0.08f, blY = 0.85f
        )
        assertTrue(validTrapezoid.isValidConvex())
        assertFalse(validTrapezoid.isFullFrame)

        // Self-intersecting bowtie must be rejected
        val bowtie = NormalizedQuad(0.1f, 0.1f, 0.9f, 0.9f, 0.9f, 0.1f, 0.1f, 0.9f)
        assertFalse(bowtie.isValidConvex())

        // 4 clockwise 90° rotations return to exact original quad
        val r4 = validTrapezoid
            .rotate90Clockwise()
            .rotate90Clockwise()
            .rotate90Clockwise()
            .rotate90Clockwise()
        assertEquals(validTrapezoid.tlX, r4.tlX, 1e-5f)
        assertEquals(validTrapezoid.brY, r4.brY, 1e-5f)

        // Build synthetic 100x100 image with distinct corner colors at exact quad vertices
        val w = 100
        val h = 100
        val src = IntArray(w * h) { 0xFF202020.toInt() }
        val q = NormalizedQuad(0.20f, 0.10f, 0.80f, 0.20f, 0.90f, 0.90f, 0.10f, 0.80f)
        fun setPatch(nx: Float, ny: Float, color: Int) {
            val cx = (nx * (w - 1)).toInt()
            val cy = (ny * (h - 1)).toInt()
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val px = (cx + dx).coerceIn(0, w - 1)
                    val py = (cy + dy).coerceIn(0, h - 1)
                    src[py * w + px] = color
                }
            }
        }
        val red = 0xFFFF1020.toInt()
        val green = 0xFF10E040.toInt()
        val blue = 0xFF2060FF.toInt()
        val yellow = 0xFFFFE010.toInt()
        setPatch(q.tlX, q.tlY, red)
        setPatch(q.trX, q.trY, green)
        setPatch(q.brX, q.brY, blue)
        setPatch(q.blX, q.blY, yellow)

        val dstW = 60
        val dstH = 80
        val warped = DocumentTools.warpPerspectivePixels(src, w, h, q, dstW, dstH)
        assertEquals(red, warped[0])
        assertEquals(green, warped[dstW - 1])
        assertEquals(blue, warped[(dstH - 1) * dstW + (dstW - 1)])
        assertEquals(yellow, warped[(dstH - 1) * dstW])
    }

    @Test
    fun autoDetectDocumentQuadFindsBrightPaperOnDarkDesk() {
        val w = 160
        val h = 200
        val desk = 0xFF262320.toInt()
        val paper = 0xFFF4F2EC.toInt()
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            // Tilted trapezoid paper inside [28..132] x [24..176]
            val leftEdge = 28 + (y - 24) * 6 / 152
            val rightEdge = 132 - (y - 24) * 6 / 152
            if (y in 24..176 && x in leftEdge..rightEdge) paper else desk
        }

        val quad = DocumentTools.autoDetectDocumentQuad(pixels, w, h)
        assertTrue(quad.isValidConvex())
        assertFalse(quad.isFullFrame)
        assertTrue("Detected top-left X (${quad.tlX}) should hug paper left", quad.tlX in 0.12f..0.28f)
        assertTrue("Detected top-left Y (${quad.tlY}) should hug paper top", quad.tlY in 0.08f..0.20f)
        assertTrue("Detected bottom-right X (${quad.brX}) should hug paper right", quad.brX in 0.72f..0.88f)
        assertTrue("Detected bottom-right Y (${quad.brY}) should hug paper bottom", quad.brY in 0.80f..0.94f)
    }

    @Test
    fun streamlinedSaveAsPdfDefaultsAndCleanScanCropSpec() {
        val identity = DocumentTools.ImageCropSpec()
        assertTrue(identity.isIdentity)
        assertFalse(identity.hasGeometryChange)
        assertFalse(identity.cleanScan)

        val cleanOnly = DocumentTools.ImageCropSpec(cleanScan = true)
        assertFalse("cleanScan alone must mark ImageCropSpec as active", cleanOnly.isIdentity)
        assertFalse("cleanScan alone has no perspective/rotation geometry change", cleanOnly.hasGeometryChange)
        assertTrue(cleanOnly.cleanScan)

        val rotated = DocumentTools.ImageCropSpec(rotationQuarterTurns = 1)
        assertFalse(rotated.isIdentity)
        assertTrue(rotated.hasGeometryChange)

        assertEquals(2048, DocumentTools.PdfQuality.STANDARD.maxSidePx)
        assertEquals(82, DocumentTools.PdfQuality.STANDARD.jpegQuality)

        val layoutCandidates = listOf(
            File("src/main/res/layout/dialog_images_to_pdf.xml"),
            File("app/src/main/res/layout/dialog_images_to_pdf.xml"),
            File("/home/user/SupaFile/app/src/main/res/layout/dialog_images_to_pdf.xml")
        )
        val xml = (layoutCandidates.firstOrNull { it.isFile }
            ?: error("Could not locate dialog_images_to_pdf.xml")).readText()

        assertTrue(xml.contains("@+id/frame_pdf_single_preview"))
        assertTrue(xml.contains("@+id/recycler_pdf_pages"))
        assertTrue(xml.contains("@+id/edit_pdf_name"))
        assertTrue(xml.contains("@+id/chip_pdf_ocr_name"))
        assertTrue(xml.contains("@+id/btn_pdf_save"))

        assertFalse("Removed Page style chips must stay absent", xml.contains("chips_pdf_layout"))
        assertFalse("Removed Quality chips must stay absent", xml.contains("chips_pdf_quality"))
        assertFalse("Removed blind Clean scan chip must stay absent", xml.contains("chip_pdf_clean_scan"))
        assertFalse("Removed text-only Order rows must stay absent", xml.contains("container_pdf_order"))
    }
}


