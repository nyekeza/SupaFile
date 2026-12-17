package com.supafile.app.engine

import com.supafile.app.engine.DocumentTools.JpegPage
import com.supafile.app.engine.DocumentTools.PdfPageLayout
import com.supafile.app.engine.DocumentTools.ShrinkPreset
import com.supafile.app.model.FileItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/** Tests document tools and filename suggestions. */
class DocumentToolsAndNamerTest {

    private fun fakeFileItem(name: String, size: Long = 100_000L, isDir: Boolean = false): FileItem =
        FileItem(
            name = name,
            path = "/storage/emulated/0/Download/$name",
            isDirectory = isDir,
            size = size,
            lastModified = 1_765_020_000_000L, // Dec 2025/2026 epoch
            extension = FileItem.extensionOf(name)
        )

    @Test
    fun pdfWriterProducesValidPdf14WithExactXrefByteOffsetsAndLayoutBoxes() {
        val fakeJpeg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        val fakeJpeg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 8, 7, 6, 5, 4, 0xFF.toByte(), 0xD9.toByte())
        val pages = listOf(
            JpegPage(fakeJpeg1, pixelWidth = 1200, pixelHeight = 1600),
            JpegPage(fakeJpeg2, pixelWidth = 1920, pixelHeight = 1080)
        )

        val baos = ByteArrayOutputStream()
        DocumentTools.writeJpegPagesAsPdf(pages, PdfPageLayout.A4_FIT, baos)
        val bytes = baos.toByteArray()
        val latin = String(bytes, StandardCharsets.ISO_8859_1)

        assertTrue(latin.startsWith("%PDF-1.4\n"))
        assertTrue(latin.contains("/Count 2"))
        assertTrue(latin.contains("/Filter /DCTDecode /Length ${fakeJpeg1.size}"))
        assertTrue(latin.contains("/Filter /DCTDecode /Length ${fakeJpeg2.size}"))
        // Portrait page 1 -> 595 x 842; Landscape page 2 -> 842 x 595
        assertTrue(latin.contains("/MediaBox [0 0 595.00 842.00]"))
        assertTrue(latin.contains("/MediaBox [0 0 842.00 595.00]"))

        // Parse xref table and verify every single object offset points to `<id> 0 obj\n`.
        val startXrefIdx = latin.lastIndexOf("startxref\n")
        assertTrue(startXrefIdx > 0)
        val xrefPos = latin.substring(startXrefIdx + "startxref\n".length)
            .lineSequence().first().trim().toInt()
        assertEquals("xref\n", latin.substring(xrefPos, xrefPos + 5))

        val xrefLines = latin.substring(xrefPos).lines()
        assertEquals("0 9", xrefLines[1].trim())
        assertTrue(xrefLines[2].startsWith("0000000000 65535 f"))
        for (objId in 1..8) {
            val row = xrefLines[2 + objId]
            val offset = row.substring(0, 10).toInt()
            val headerAtOffset = latin.substring(offset, offset + "$objId 0 obj\n".length)
            assertEquals("$objId 0 obj\n", headerAtOffset)
        }
    }

    @Test
    fun formatEligibilityAndShrinkPresetsBehavePredictably() {
        assertTrue(DocumentTools.isJpegConvertible(fakeFileItem("IMG_0042.HEIC")))
        assertTrue(DocumentTools.isJpegConvertible(fakeFileItem("sticker.webp")))
        assertTrue(DocumentTools.isJpegConvertible(fakeFileItem("scan.png")))
        assertFalse(DocumentTools.isJpegConvertible(fakeFileItem("already.jpg")))
        assertFalse(DocumentTools.isJpegConvertible(fakeFileItem("already.jpeg")))
        assertFalse(DocumentTools.isJpegConvertible(fakeFileItem("statement.pdf")))

        assertTrue(DocumentTools.isPdfConvertibleImage(fakeFileItem("already.jpg")))
        assertTrue(DocumentTools.isPdfConvertibleImage(fakeFileItem("IMG_0042.HEIC")))
        assertFalse(DocumentTools.isPdfConvertibleImage(fakeFileItem("statement.pdf")))
        assertFalse(DocumentTools.isPdfConvertibleImage(fakeFileItem("Folder", isDir = true)))

        assertTrue(DocumentTools.isShrinkable(fakeFileItem("statement.pdf")))
        assertTrue(DocumentTools.isShrinkable(fakeFileItem("photo.jpg")))
        assertFalse(DocumentTools.isShrinkable(fakeFileItem("movie.mp4")))

        // Strict decimal-safe byte caps for portals
        assertTrue(ShrinkPreset.UNDER_500_KB.targetMaxBytes(4_000_000L) <= 500_000L)
        assertTrue(ShrinkPreset.UNDER_2_MB.targetMaxBytes(8_000_000L) <= 2_000_000L)
        assertEquals(ShrinkPreset.UNDER_2_MB, DocumentTools.defaultShrinkPresetFor(5_200_000L))
        assertEquals(ShrinkPreset.UNDER_500_KB, DocumentTools.defaultShrinkPresetFor(1_250_000L))
        assertEquals(ShrinkPreset.HALF_SIZE, DocumentTools.defaultShrinkPresetFor(350_000L))
    }

    @Test
    fun smartFileNamerExtractsCleanHeadingsAndCrypticFallbacksWithoutNoise() {
        val rawInvoiceText = """
            Scanned with CamScanner
            Page 1 of 3
            https://www.srwb.mw
            SOUTHERN REGION WATER BOARD
            TAX INVOICE & STATEMENT
            Account: 0019283749283
        """.trimIndent()

        val suggestions = SmartFileNamer.buildSuggestions(
            rawText = rawInvoiceText,
            currentStem = "DOC-20261206-WA0019",
            extension = "pdf",
            lastModifiedMs = 1_796_558_400_000L
        )
        assertEquals(3, suggestions.size)
        assertEquals("Southern Region Water Board", suggestions[0])
        assertEquals("TAX Invoice & Statement", suggestions[1])
        assertEquals("Southern Region Water Board - Dec 6 2026", suggestions[2])

        // Preserves acronyms like CV / ID and strips "Microsoft Word - " boilerplate
        val cvSuggestions = SmartFileNamer.buildSuggestions(
            rawText = "Microsoft Word - CV - Chifundo Banda.docx\nBlantyre, Malawi",
            currentStem = "1733491823912",
            extension = "pdf",
            lastModifiedMs = 0L
        )
        assertTrue(cvSuggestions.first().startsWith("CV - Chifundo Banda"))

        // Cryptic screenshot & WhatsApp photo fallbacks when no text exists
        val shotSuggestions = SmartFileNamer.buildSuggestions(
            rawText = "",
            currentStem = "Screenshot_20261206-142210_Chrome",
            extension = "png",
            lastModifiedMs = 0L
        )
        assertEquals(listOf("Chrome Screenshot - Dec 6 2026"), shotSuggestions)

        val waPhotoSuggestions = SmartFileNamer.buildSuggestions(
            rawText = "",
            currentStem = "IMG-20261206-WA0004",
            extension = "jpg",
            lastModifiedMs = 0L
        )
        assertTrue(waPhotoSuggestions.contains("Photo - Dec 6 2026"))
        assertTrue(waPhotoSuggestions.contains("WhatsApp Photo - Dec 6 2026"))

        // Already-clean non-document filename stays quiet (zero noise)
        val cleanPhoto = SmartFileNamer.buildSuggestions(
            rawText = "",
            currentStem = "Family Portrait",
            extension = "jpg",
            lastModifiedMs = 1_796_558_400_000L
        )
        assertTrue(cleanPhoto.isEmpty())
    }
}

