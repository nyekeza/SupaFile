package com.supafile.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Checks nested Trash restore path boundaries. */
class TrashPathRulesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun mapsNestedItemsAndRejectsSiblingPaths() {
        val base = temp.newFolder("storage")
        val trash = File(base, ".trashed-123-folder").apply { mkdirs() }
        val original = File(base, "folder")
        val child = File(trash, "nested/file.txt")
        assertEquals(File(original, "nested/file.txt").canonicalFile,
            TrashPathRules.originalPath(trash, original, child))
        assertEquals(original.canonicalFile, TrashPathRules.originalPath(trash, original, trash))
        assertNull(TrashPathRules.originalPath(trash, original, File(base, ".trashed-123-folder-other/file")))
    }

    @Test fun rejectsSourceAndDestinationSymlinkEscapes() {
        val base = temp.newFolder("links")
        val trash = File(base, "trash").apply { mkdirs() }
        val original = File(base, "original").apply { mkdirs() }
        val outside = File(base, "outside").apply { mkdirs() }
        Files.createSymbolicLink(File(trash, "escape").toPath(), outside.toPath())
        assertNull(TrashPathRules.originalPath(trash, original, File(trash, "escape/file")))
        Files.delete(File(trash, "escape").toPath())
        Files.createSymbolicLink(File(original, "escape").toPath(), outside.toPath())
        assertNull(TrashPathRules.originalPath(trash, original, File(trash, "escape/file")))
    }
}
