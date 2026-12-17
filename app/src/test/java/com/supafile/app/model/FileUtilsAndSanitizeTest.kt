package com.supafile.app.model

import com.supafile.app.engine.FileOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Tests file utility and name sanitization behavior. */
class FileUtilsAndSanitizeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun formatSizeAndCategoryMappings() {
        assertEquals("0 B", FileUtils.formatSize(0L))
        assertEquals("512 B", FileUtils.formatSize(512L))
        assertEquals("1.0 KB", FileUtils.formatSize(1024L))

        assertEquals(Category.ARCHIVES, FileUtils.categoryOfExtension("7z"))
        assertEquals(Category.ARCHIVES, FileUtils.categoryOfExtension("rar"))
        assertEquals(Category.ARCHIVES, FileUtils.categoryOfExtension("zst"))
        assertEquals(Category.ARCHIVES, FileUtils.categoryOfExtension("tzst"))
        assertEquals(Category.ARCHIVES, FileUtils.categoryOfExtension("txz"))
        assertEquals(Category.ARCHIVES, FileUtils.categoryOfExtension("iso"))

        assertEquals("application/x-7z-compressed", FileUtils.mimeTypeOf("7z"))
        assertEquals("application/vnd.rar", FileUtils.mimeTypeOf("rar"))
        assertEquals("application/zstd", FileUtils.mimeTypeOf("zst"))
        assertEquals("application/x-xz", FileUtils.mimeTypeOf("xz"))
        assertEquals("application/x-iso9660-image", FileUtils.mimeTypeOf("iso"))
    }

    @Test
    fun relocatePathRespectsSegmentBoundaries() {
        val renames = listOf("/storage/emulated/0/Work" to "/storage/emulated/0/Archive2026")
        assertEquals(
            "/storage/emulated/0/Archive2026",
            FileUtils.relocatePath("/storage/emulated/0/Work", renames)
        )
        assertEquals(
            "/storage/emulated/0/Archive2026/q4/budget.xlsx",
            FileUtils.relocatePath("/storage/emulated/0/Work/q4/budget.xlsx", renames)
        )
        // Must NOT rewrite sibling folder "/Workstation"
        assertEquals(
            "/storage/emulated/0/Workstation/notes.md",
            FileUtils.relocatePath("/storage/emulated/0/Workstation/notes.md", renames)
        )
    }

    @Test
    fun uniqueFilePreservesCompoundTarExtensions() {
        val dir = tempFolder.newFolder("downloads")
        val existingTarZst = File(dir, "backup.tar.zst").apply { writeText("a") }
        val nextTarZst = FileUtils.uniqueFile(existingTarZst)
        assertEquals("backup (1).tar.zst", nextTarZst.name)

        val existingPdf = File(dir, "invoice.pdf").apply { writeText("b") }
        val nextPdf = FileUtils.uniqueFile(existingPdf)
        assertEquals("invoice (1).pdf", nextPdf.name)
    }

    @Test
    fun sanitizeNameAndTrashPredicates() {
        assertEquals("Project Plan2026", FileOps.sanitizeName("  Project:   Plan*?\"<>|2026.. "))
        assertEquals(".nomedia", FileOps.sanitizeName(".nomedia"))
        assertEquals("", FileOps.sanitizeName(".."))
        assertEquals("", FileOps.sanitizeName("///"))

        assertTrue(FileOps.isTrashDirName(".SupaFileTrash"))
        assertTrue(FileOps.isTrashDirName(".supafile_trash"))
        assertFalse(FileOps.isTrashDirName("Documents"))

        assertTrue(FileOps.isPendingOrTrashedName(".trashed-1799999999-photo.jpg"))
        assertTrue(FileOps.isPendingOrTrashedName(".pending-12345-video.mp4"))
        assertFalse(FileOps.isPendingOrTrashedName("photo.jpg"))
    }
}

