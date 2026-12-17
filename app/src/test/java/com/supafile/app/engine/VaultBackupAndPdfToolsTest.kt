package com.supafile.app.engine

import com.supafile.app.engine.VaultBackup.BackupRecord
import com.supafile.app.engine.VaultBackup.RestoreOutcome
import com.supafile.app.model.FileItem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random

/** Tests vault backup and PDF tools. */
class VaultBackupAndPdfToolsTest {

    private fun fakeItem(name: String, isDir: Boolean = false): FileItem = FileItem(
        name = name,
        path = "/storage/emulated/0/Download/$name",
        isDirectory = isDir,
        size = 64_000L,
        lastModified = 1_765_020_000_000L,
        extension = FileItem.extensionOf(name)
    )

    @Test
    fun cleanDocumentScanWhitensShadowedAndTintedPaperWhilePreservingBlackAndBlueInk() {
        val w = 128
        val h = 128
        val pixels = IntArray(w * h)

        // Uneven lighting gradient: warm sunlit yellow on left -> dark desk shadow on right
        for (y in 0 until h) {
            for (x in 0 until w) {
                val t = x.toFloat() / (w - 1).toFloat()
                val r = (238f * (1f - t) + 132f * t).toInt()
                val g = (226f * (1f - t) + 136f * t).toInt()
                val b = (198f * (1f - t) + 144f * t).toInt()
                pixels[y * w + x] = (-0x1000000) or (r shl 16) or (g shl 8) or b
            }
        }

        // Draw dark text bar in the shadowed half (x = 92..108, y = 40..42)
        for (y in 40..42) {
            for (x in 92..108) {
                pixels[y * w + x] = (-0x1000000) or (24 shl 16) or (26 shl 8) or 28
            }
        }
        // Draw ballpoint blue signature stroke in the sunlit half (x = 24..40, y = 80..82)
        for (y in 80..82) {
            for (x in 24..40) {
                pixels[y * w + x] = (-0x1000000) or (28 shl 16) or (56 shl 8) or 172
            }
        }

        DocumentTools.cleanDocumentScanPixels(pixels, w, h)

        // Both sunlit yellow paper and shadowed gray paper snap to pure #FFFFFF
        assertEquals(-0x1, pixels[20 * w + 16])
        assertEquals(-0x1, pixels[20 * w + 112])

        // Black ink in the shadowed zone stays crisp dark
        val blackInk = pixels[41 * w + 100]
        val br = (blackInk ushr 16) and 0xFF
        val bg = (blackInk ushr 8) and 0xFF
        val bb = blackInk and 0xFF
        assertTrue("Expected dark black ink but got ($br,$bg,$bb)", br < 55 && bg < 55 && bb < 55)

        // Blue pen stroke keeps clear blue dominance
        val blueInk = pixels[81 * w + 32]
        val sr = (blueInk ushr 16) and 0xFF
        val sb = blueInk and 0xFF
        assertTrue("Expected blue ink dominance ($sr vs $sb)", sb > sr + 60)
    }

    @Test
    fun pageRangeParserAndPdfCombineSelectionRulesAreExact() {
        assertEquals(listOf(2), DocumentTools.parsePageRangeSpec("3", pageCount = 10))
        assertEquals(
            listOf(0, 2, 3, 4, 7),
            DocumentTools.parsePageRangeSpec(" 1, 3 - 5 , 3, 8 ", pageCount = 10)
        )
        assertNull(DocumentTools.parsePageRangeSpec("", pageCount = 10))
        assertNull(DocumentTools.parsePageRangeSpec("0", pageCount = 10))
        assertNull(DocumentTools.parsePageRangeSpec("1-11", pageCount = 10))
        assertNull(DocumentTools.parsePageRangeSpec("6-3", pageCount = 10))
        assertNull(DocumentTools.parsePageRangeSpec("abc", pageCount = 10))

        // Selection rules: 1 photo -> allowed; 1 PDF -> not redundant; 2 PDFs or PDF + photo -> allowed
        assertTrue(DocumentTools.canBuildPdfFromSelection(listOf(fakeItem("receipt.jpg"))))
        assertFalse(DocumentTools.canBuildPdfFromSelection(listOf(fakeItem("single.pdf"))))
        assertTrue(DocumentTools.canBuildPdfFromSelection(listOf(fakeItem("part1.pdf"), fakeItem("part2.pdf"))))
        assertTrue(DocumentTools.canBuildPdfFromSelection(listOf(fakeItem("cv.pdf"), fakeItem("id_card.heic"))))
        assertFalse(DocumentTools.canBuildPdfFromSelection(listOf(fakeItem("cv.pdf"), fakeItem("Folder", isDir = true))))
    }

    @Test
    fun supavaultBackupStreamsMultiChunkPayloadsSkipsDuplicatesAndRejectsTampering() {
        val rng = Random(20261206L)
        val largeBytes = ByteArray(600_000).also { rng.nextBytes(it) } // spans 3 x 256 KB GCM chunks
        val smallBytes = "Private Passport Number: MW-994812".toByteArray(Charsets.UTF_8)
        val emptyBytes = ByteArray(0)

        val records = listOf(
            BackupRecord("IDs", "/storage/emulated/0/Download", 0L, 100L, 200L, "", isFolderMarker = true),
            BackupRecord("scan_hd.jpg", "/storage/emulated/0/DCIM", largeBytes.size.toLong(), 300L, 400L, "IDs", isFolderMarker = false),
            BackupRecord("empty.txt", "/storage/emulated/0/Docs", 0L, 500L, 600L, "IDs", isFolderMarker = false),
            BackupRecord("passport.txt", "/storage/emulated/0/Docs", smallBytes.size.toLong(), 700L, 800L, "IDs", isFolderMarker = false)
        )
        val payloads = mapOf(1 to largeBytes, 2 to emptyBytes, 3 to smallBytes)

        val backupOut = ByteArrayOutputStream()
        val wrote = VaultBackup.writeBackupStream(
            rawOut = backupOut,
            records = records,
            password = "correct-horse-battery".toCharArray(),
            iterations = 4_000
        ) { idx, out ->
            out.write(payloads.getValue(idx))
            true
        }
        assertTrue(wrote)
        val backupBlob = backupOut.toByteArray()

        // 1. Full round-trip restore
        val restoredPayloads = HashMap<String, ByteArray>()
        val restoredFolders = ArrayList<String>()
        val resOk = VaultBackup.readBackupStream(
            rawIn = ByteArrayInputStream(backupBlob),
            password = "correct-horse-battery".toCharArray()
        ) { rec, stream ->
            if (rec.isFolderMarker) {
                restoredFolders.add(rec.originalName)
            } else {
                restoredPayloads[rec.originalName] = stream!!.readBytes()
            }
            true
        }
        assertEquals(RestoreOutcome.Success(restoredCount = 4, skippedDuplicates = 0), resOk)
        assertEquals(listOf("IDs"), restoredFolders)
        assertArrayEquals(largeBytes, restoredPayloads["scan_hd.jpg"])
        assertArrayEquals(emptyBytes, restoredPayloads["empty.txt"])
        assertArrayEquals(smallBytes, restoredPayloads["passport.txt"])

        // 2. Duplicate skipping across multi-chunk entry preserves exact stream alignment
        val secondPassNames = ArrayList<String>()
        val resSkip = VaultBackup.readBackupStream(
            rawIn = ByteArrayInputStream(backupBlob),
            password = "correct-horse-battery".toCharArray(),
            shouldSkipDuplicate = { it.originalName == "scan_hd.jpg" || it.isFolderMarker }
        ) { rec, stream ->
            secondPassNames.add(rec.originalName)
            val bytes = stream!!.readBytes()
            if (rec.originalName == "passport.txt") assertArrayEquals(smallBytes, bytes)
            true
        }
        assertEquals(RestoreOutcome.Success(restoredCount = 2, skippedDuplicates = 2), resSkip)
        assertEquals(listOf("empty.txt", "passport.txt"), secondPassNames)

        // 3. Wrong password fails fast on manifest GCM tag
        val resWrong = VaultBackup.readBackupStream(
            rawIn = ByteArrayInputStream(backupBlob),
            password = "wrong-password".toCharArray()
        ) { _, _ -> true }
        assertEquals(RestoreOutcome.WrongPassword, resWrong)

        // 4. Bit-flip inside encrypted file payload chunk fails GCM authentication
        val tampered = backupBlob.copyOf()
        tampered[tampered.size - 25] = (tampered[tampered.size - 25].toInt() xor 0x01).toByte()
        val resTampered = VaultBackup.readBackupStream(
            rawIn = ByteArrayInputStream(tampered),
            password = "correct-horse-battery".toCharArray()
        ) { _, stream ->
            stream?.readBytes()
            true
        }
        assertEquals(RestoreOutcome.InvalidOrCorrupt, resTampered)
    }
}

