package com.supafile.app.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Checks conflict-safe merging when the original folder already exists. */
class TrashFolderMergeTest {
    @get:Rule val temp = TemporaryFolder()

    private fun unique(file: File): File {
        var n = 1
        var candidate = file
        while (candidate.exists()) candidate = File(file.parentFile, "${file.name} (${n++})")
        return candidate
    }

    @Test fun mergesFoldersWithoutOverwritingFiles() {
        val src = temp.newFolder("trash")
        val dst = temp.newFolder("original")
        File(src, "nested").mkdir()
        File(dst, "nested").mkdir()
        File(src, "nested/existing.txt").writeText("trash")
        File(dst, "nested/existing.txt").writeText("original")
        File(src, "nested/other.txt").writeText("other")
        val result = TrashFolderMerge.merge(src, dst, ::unique)
        assertTrue(result.renamedConflicts)
        assertFalse(src.exists())
        assertEquals("original", File(dst, "nested/existing.txt").readText())
        assertEquals("trash", File(dst, "nested/existing.txt (1)").readText())
        assertEquals("other", File(dst, "nested/other.txt").readText())
    }

    @Test fun doesNotFollowDestinationSymlink() {
        val src = temp.newFolder("source")
        val dst = temp.newFolder("dest")
        val other = temp.newFolder("other")
        File(src, "link").mkdir()
        File(src, "link/file").writeText("safe")
        Files.createSymbolicLink(File(dst, "link").toPath(), other.toPath())
        TrashFolderMerge.merge(src, dst, ::unique)
        assertFalse(File(other, "file").exists())
        assertTrue(File(dst, "link (1)/file").isFile)
    }
}
