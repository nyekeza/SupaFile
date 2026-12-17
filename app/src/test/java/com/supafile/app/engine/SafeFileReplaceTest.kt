package com.supafile.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Tests safe file replacement and recovery. */
class SafeFileReplaceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun commitReplacesFile() {
        val old = temp.newFile("target").apply { writeText("old") }
        val staged = temp.newFile("staged").apply { writeText("new") }
        SafeFileReplace.commit(staged, old)
        assertEquals("new", old.readText())
        assertFalse(staged.exists())
        assertEquals(listOf("target"), temp.root.list()!!.toList())
    }

    @Test fun failedCommitRestoresOriginal() {
        val old = temp.newFile("target").apply { writeText("old") }
        val staged = temp.newFile("staged").apply { writeText("new") }
        try {
            SafeFileReplace.commit(staged, old) { from, to ->
                if (from == staged) false else from.renameTo(to)
            }
            throw AssertionError("Expected failure")
        } catch (_: IOException) { }
        assertEquals("old", old.readText())
        assertEquals("new", staged.readText())
    }

    @Test fun failedRestoreKeepsBackupAndStagedFile() {
        val old = temp.newFile("target").apply { writeText("old") }
        val staged = temp.newFile("staged").apply { writeText("new") }
        try {
            SafeFileReplace.commit(staged, old) { from, to ->
                if (from == old) from.renameTo(to) else false
            }
            throw AssertionError("Expected failure")
        } catch (_: IOException) { }
        assertFalse(old.exists())
        assertEquals("new", staged.readText())
        val backup = temp.root.listFiles()!!.single { it.name.startsWith(".supafile-backup-") }
        assertTrue(backup.isFile)
        assertEquals("old", backup.readText())
    }
    @Test fun thrownRenameAlsoRestoresOriginal() {
        val old = temp.newFile("target").apply { writeText("old") }
        val staged = temp.newFile("staged").apply { writeText("new") }
        try {
            SafeFileReplace.commit(staged, old) { from, to ->
                if (from == staged) throw SecurityException("blocked") else from.renameTo(to)
            }
            throw AssertionError("Expected failure")
        } catch (_: IOException) { }
        assertEquals("old", old.readText())
        assertEquals("new", staged.readText())
    }

    @Test fun createsDestinationWhenOriginalIsMissing() {
        val target = java.io.File(temp.root, "target")
        val staged = temp.newFile("staged").apply { writeText("new") }
        SafeFileReplace.commit(staged, target)
        assertEquals("new", target.readText())
        assertFalse(staged.exists())
    }
}
