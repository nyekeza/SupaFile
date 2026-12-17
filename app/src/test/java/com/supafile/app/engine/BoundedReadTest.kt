package com.supafile.app.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.StringReader

/** Tests bounded input reads. */
class BoundedReadTest {
    @Test fun acceptsCompleteBytesAtLimit() {
        val data = byteArrayOf(1, 2, 3)
        assertArrayEquals(data, BoundedRead.bytes(ByteArrayInputStream(data), data.size))
    }
    @Test fun rejectsBytesOverLimit() {
        assertNull(BoundedRead.bytes(ByteArrayInputStream(ByteArray(8193)), 8192))
    }
    @Test fun handlesEmptyAndZeroLimit() {
        assertArrayEquals(byteArrayOf(), BoundedRead.bytes(ByteArrayInputStream(byteArrayOf()), 0))
        assertNull(BoundedRead.bytes(ByteArrayInputStream(byteArrayOf(1)), 0))
    }
    @Test fun acceptsTextAtLimitAndRejectsOverflow() {
        assertEquals("hello", BoundedRead.text(StringReader("hello"), 5))
        assertNull(BoundedRead.text(StringReader("hello!"), 5))
    }
    @Test fun zipEntryIsBoundedByActualDecompressedBytes() {
        val raw = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(raw).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("large.txt"))
            zip.write(ByteArray(64 * 1024) { 65 })
            zip.closeEntry()
        }
        java.util.zip.ZipInputStream(ByteArrayInputStream(raw.toByteArray())).use { zip ->
            zip.nextEntry
            assertNull(BoundedRead.bytes(zip, 1024))
        }
    }
}
