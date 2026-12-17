package com.supafile.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Tests document provider path boundaries. */
class DocumentsProviderSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveSafePathAllowsValidDescendantsAndRoot() {
        val root = tempFolder.newFolder("internal_root")
        val downloads = File(root, "Download").apply { mkdirs() }
        val report = File(downloads, "report.pdf").apply { writeText("ok") }

        val resolvedRoot = SupaFileDocumentsProvider.resolveSafePath(root, "")
        assertNotNull(resolvedRoot)
        assertEquals(root.canonicalPath, resolvedRoot!!.canonicalPath)

        val resolvedReport = SupaFileDocumentsProvider.resolveSafePath(root, "Download/report.pdf")
        assertNotNull(resolvedReport)
        assertEquals(report.canonicalPath, resolvedReport!!.canonicalPath)

        val resolvedBackslash = SupaFileDocumentsProvider.resolveSafePath(root, "\\Download\\report.pdf")
        assertNotNull(resolvedBackslash)
        assertEquals(report.canonicalPath, resolvedBackslash!!.canonicalPath)
    }

    @Test
    fun resolveSafePathBlocksDotDotNullBytesAndSymlinkEscape() {
        val root = tempFolder.newFolder("storage_root")
        val privateDir = tempFolder.newFolder("app_private")
        val secret = File(privateDir, "remote_mounts.bin").apply { writeText("secret") }

        assertNull(SupaFileDocumentsProvider.resolveSafePath(root, "../app_private/remote_mounts.bin"))
        assertNull(SupaFileDocumentsProvider.resolveSafePath(root, "Download/../../app_private/remote_mounts.bin"))
        assertNull(SupaFileDocumentsProvider.resolveSafePath(root, "Download/bad\u0000name.txt"))

        val linkPath = File(root, "evil_link").toPath()
        val symlinkCreated = runCatching {
            Files.createSymbolicLink(linkPath, privateDir.toPath())
            true
        }.getOrDefault(false)

        if (symlinkCreated) {
            assertNull(SupaFileDocumentsProvider.resolveSafePath(root, "evil_link/remote_mounts.bin"))
            assertFalse(SupaFileDocumentsProvider.isCanonicalDescendant(root, secret))
        }
    }

    @Test
    fun canonicalDescendantRejectsSiblingPrefixCollision() {
        val base = tempFolder.newFolder("mnt")
        val volA = File(base, "sdcard").apply { mkdirs() }
        val volEvil = File(base, "sdcard_spoof").apply { mkdirs() }
        val evilFile = File(volEvil, "leak.txt").apply { writeText("x") }
        val legitFile = File(volA, "Music/song.flac").apply {
            parentFile?.mkdirs()
            writeText("audio")
        }

        assertTrue(SupaFileDocumentsProvider.isCanonicalDescendant(volA, volA))
        assertTrue(SupaFileDocumentsProvider.isCanonicalDescendant(volA, legitFile))
        assertFalse(SupaFileDocumentsProvider.isCanonicalDescendant(volA, volEvil))
        assertFalse(SupaFileDocumentsProvider.isCanonicalDescendant(volA, evilFile))
    }
}

