package com.supafile.app.engine

import com.supafile.app.model.FileItem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater

/** Tests duplicate detection and productivity features. */
class Tier3FeaturesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun winZipAes256CreateInspectExtractWrongPasswordAndHmacTamper() {
        val srcRoot = tempFolder.newFolder("vault_export")
        val subEmpty = File(srcRoot, "empty_sub").apply { mkdirs() }
        assertTrue(subEmpty.isDirectory)

        val utf8Text = "Confidential Q4 Report 🔒 — Crème brûlée & 東京".toByteArray(StandardCharsets.UTF_8)
        File(srcRoot, "notes_🚀.txt").writeBytes(utf8Text)
        File(srcRoot, "zero.bin").writeBytes(ByteArray(0))
        val largePayload = ByteArray(72 * 1024) { ((it * 31 + 7) and 0xFF).toByte() }
        File(srcRoot, "nested/data.bin").apply {
            parentFile?.mkdirs()
            writeBytes(largePayload)
        }

        val outDir = tempFolder.newFolder("zip_out")
        val pw = "SupaSecret#2026!".toCharArray()

        val zipDeflated = FileOps.compress(
            items = listOf(FileItem.fromFile(srcRoot)),
            destDir = outDir,
            name = "protected_deflate",
            level = Deflater.DEFAULT_COMPRESSION,
            password = pw
        )
        assertNotNull(zipDeflated)
        assertTrue(zipDeflated!!.isFile)

        // Inspect sees encrypted flag + all entries
        val inspectRes = Archives.inspect(zipDeflated)
        assertTrue(inspectRes is Archives.LoadResult.Ok)
        val summary = (inspectRes as Archives.LoadResult.Ok).summary
        assertTrue(summary.hasEncrypted)
        assertEquals(3, summary.fileCount)

        // 1. Extraction without password fails with passwordRequired
        val noPwOut = Archives.extract(zipDeflated, tempFolder.newFolder("ext_nopw"), password = null)
        assertTrue(noPwOut.encryptedError)
        assertTrue(noPwOut.passwordRequired)

        // 2. Extraction with wrong password fails with wrongPassword
        val badPwOut = Archives.extract(
            zipDeflated,
            tempFolder.newFolder("ext_badpw"),
            password = "WrongPassword123".toCharArray()
        )
        assertTrue(badPwOut.encryptedError)
        assertTrue(badPwOut.wrongPassword)

        // 3. Extraction with right password recovers every file & empty directory byte-for-byte
        val okDest = tempFolder.newFolder("ext_ok")
        val okOut = Archives.extract(zipDeflated, okDest, password = pw)
        assertFalse(okOut.encryptedError)
        assertEquals(3, okOut.filesExtracted)
        assertTrue(File(okDest, "vault_export/empty_sub").isDirectory)
        assertArrayEquals(utf8Text, File(okDest, "vault_export/notes_🚀.txt").readBytes())
        assertEquals(0L, File(okDest, "vault_export/zero.bin").length())
        assertArrayEquals(largePayload, File(okDest, "vault_export/nested/data.bin").readBytes())

        // 4. Store mode (NO_COMPRESSION) + AES-256 also round-trips cleanly
        val zipStored = FileOps.compress(
            items = listOf(FileItem.fromFile(File(srcRoot, "notes_🚀.txt"))),
            destDir = outDir,
            name = "protected_store",
            level = Deflater.NO_COMPRESSION,
            password = pw
        )
        assertNotNull(zipStored)
        val storeDest = tempFolder.newFolder("ext_store")
        val storeOut = Archives.extract(zipStored!!, storeDest, password = pw)
        assertEquals(1, storeOut.filesExtracted)
        assertArrayEquals(utf8Text, File(storeDest, "notes_🚀.txt").readBytes())

        // 5. Flipping 1 ciphertext byte triggers HMAC-SHA1 tamper rejection
        val cd = ZipDecrypt.readCentralDirectory(zipStored).single()
        RandomAccessFile(zipStored, "rw").use { raf ->
            // Seek past local header + 16-byte salt + 2-byte verify into ciphertext body
            val flipPos = cd.localHeaderOffset + 30L + cd.name.toByteArray(StandardCharsets.UTF_8).size + 11L + 18L
            raf.seek(flipPos)
            val orig = raf.read()
            raf.seek(flipPos)
            raf.write(orig xor 0x55)
        }
        val tamperedOut = Archives.extract(zipStored, tempFolder.newFolder("ext_tampered"), password = pw)
        assertEquals(0, tamperedOut.filesExtracted)
        assertNotNull(tamperedOut.errorMessage)
    }

    @Test
    fun folderMergeOnCopySeparatesFolderAndFilePoliciesAndSupportsSafeUndo() {
        val srcParent = tempFolder.newFolder("src_parent")
        val dstParent = tempFolder.newFolder("dst_parent")

        // Pre-existing destination folder tree
        val existingPhotos = File(dstParent, "Photos").apply { mkdirs() }
        val existing2025 = File(existingPhotos, "2025/a.jpg").apply {
            parentFile?.mkdirs()
            writeText("old-2025")
        }
        val existingShared = File(existingPhotos, "shared.txt").apply {
            writeText("keep-existing")
        }

        // Incoming folder with overlapping subfolder + 1 colliding file + 1 new file
        val incomingPhotos = File(srcParent, "Photos").apply { mkdirs() }
        File(incomingPhotos, "2025/b.jpg").apply {
            parentFile?.mkdirs()
            writeText("new-2025-b")
        }
        File(incomingPhotos, "2026/c.jpg").apply {
            parentFile?.mkdirs()
            writeText("new-2026-c")
        }
        File(incomingPhotos, "shared.txt").apply {
            writeText("incoming-replacement")
        }

        val queriesSeen = ArrayList<Boolean>()
        val created = FileOps.copyTo(
            items = listOf(FileItem.fromFile(incomingPhotos)),
            destDir = dstParent,
            onConflict = { q ->
                queriesSeen.add(q.isFolderCollision)
                if (q.isFolderCollision) {
                    // Merge folders (even with applyToAll = true, file policy remains separate!)
                    Archives.ConflictDecision(Archives.ConflictPolicy.OVERWRITE, applyToAll = true)
                } else {
                    // Keep both on colliding inner file
                    Archives.ConflictDecision(Archives.ConflictPolicy.KEEP_BOTH, applyToAll = true)
                }
            }
        )

        // Saw 1 folder conflict (Photos) + 1 inner file conflict (Photos/shared.txt)
        assertEquals(listOf(true, false), queriesSeen)
        assertEquals("old-2025", existing2025.readText())
        assertEquals("keep-existing", existingShared.readText())
        assertEquals("new-2025-b", File(existingPhotos, "2025/b.jpg").readText())
        assertEquals("new-2026-c", File(existingPhotos, "2026/c.jpg").readText())
        assertEquals("incoming-replacement", File(existingPhotos, "shared (1).txt").readText())

        // Undo removes ONLY newly merged items; pre-existing files & folder survive intact!
        FileOps.deletePaths(created)
        assertTrue(existingPhotos.isDirectory)
        assertEquals("old-2025", existing2025.readText())
        assertEquals("keep-existing", existingShared.readText())
        assertFalse(File(existingPhotos, "2025/b.jpg").exists())
        assertFalse(File(existingPhotos, "2026").exists())
        assertFalse(File(existingPhotos, "shared (1).txt").exists())
    }

    @Test
    fun folderMergeOnMoveDeletesSourceOnlyWhenAllChildrenMovedAndSupportsUndo() {
        val srcParent = tempFolder.newFolder("move_src")
        val dstParent = tempFolder.newFolder("move_dst")

        val dstDocs = File(dstParent, "Docs").apply { mkdirs() }
        File(dstDocs, "readme.md").writeText("dst-readme")

        // Case 1: Skip colliding file -> source folder retains skipped file!
        val srcDocs1 = File(srcParent, "Docs").apply { mkdirs() }
        File(srcDocs1, "readme.md").writeText("src-readme")
        File(srcDocs1, "spec.md").writeText("src-spec")

        val moves1 = FileOps.moveTo(
            items = listOf(FileItem.fromFile(srcDocs1)),
            destDir = dstParent,
            onConflict = { q ->
                if (q.isFolderCollision) {
                    Archives.ConflictDecision(Archives.ConflictPolicy.OVERWRITE, applyToAll = true)
                } else {
                    Archives.ConflictDecision(Archives.ConflictPolicy.SKIP, applyToAll = true)
                }
            }
        )
        assertEquals(1, moves1.size)
        assertEquals("src-spec", File(dstDocs, "spec.md").readText())
        assertEquals("dst-readme", File(dstDocs, "readme.md").readText())
        // Source folder still exists because readme.md was skipped!
        assertTrue(File(srcDocs1, "readme.md").isFile)

        // Undo moves spec.md back to srcDocs1
        FileOps.movePathsBack(moves1)
        assertTrue(File(srcDocs1, "spec.md").isFile)
        assertFalse(File(dstDocs, "spec.md").exists())

        // Case 2: No colliding files -> source folder is cleanly removed after merge!
        File(srcDocs1, "readme.md").delete()
        val moves2 = FileOps.moveTo(
            items = listOf(FileItem.fromFile(srcDocs1)),
            destDir = dstParent,
            onConflict = { q ->
                Archives.ConflictDecision(Archives.ConflictPolicy.OVERWRITE, applyToAll = true)
            }
        )
        assertEquals(1, moves2.size)
        assertFalse(srcDocs1.exists())
        assertEquals("src-spec", File(dstDocs, "spec.md").readText())
    }
}

