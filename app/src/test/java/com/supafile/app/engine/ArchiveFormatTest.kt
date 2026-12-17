package com.supafile.app.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** Tests archive format detection. */
class ArchiveFormatTest {
    @Test fun addsSelectedSuffix() {
        assertEquals("photos.7z", ArchiveFormat.SEVEN_Z.fileName("photos"))
        assertEquals("photos.tar.gz", ArchiveFormat.TAR_GZ.fileName("photos"))
    }
    @Test fun switchesCompoundSuffixAndKeepsCaseOfAlreadySelectedSuffix() {
        assertEquals("photos.7z", ArchiveFormat.SEVEN_Z.fileName("photos.tar.gz"))
        assertEquals("photos.ZIP", ArchiveFormat.ZIP.fileName("photos.ZIP"))
        assertEquals("Archive.tar", ArchiveFormat.TAR.fileName("  "))
    }
    @Test fun creationOptionsStayFocused() {
        assertEquals(listOf("ZIP", "7z", "TAR", "TAR.GZ"), ArchiveFormat.entries.map { it.label })
    }
}
