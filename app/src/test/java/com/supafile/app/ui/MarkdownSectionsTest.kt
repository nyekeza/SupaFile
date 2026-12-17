package com.supafile.app.ui

import org.junit.Assert.*
import org.junit.Test

/** Tests Markdown section boundaries. */
class MarkdownSectionsTest {
    @Test fun fencedCodeStaysFormattedAcrossChunks() {
        val code = "x😀z\n".repeat(15000)
        val parts = MarkdownSections.split("# Title\n~~~kotlin\n" + code + "~~~\nEnd\n", true)
        assertEquals("# Title\n", parts.first().text)
        assertEquals("End\n", parts.last().text)
        val codeParts = parts.filter { it.code }
        assertEquals(code, codeParts.joinToString("") { it.text })
        assertTrue(codeParts.all { it.text.length <= 8192 && it.text.count { c -> c == '\n' } <= 200 })
    }
    @Test fun plainTextRemainsUnchanged() {
        val text = "a".repeat(8191) + "😀" + "b".repeat(20000)
        assertEquals(text, MarkdownSections.split(text, false).joinToString("") { it.text })
        assertEquals(text, MarkdownSections.split(text, true).joinToString("") { it.text })
    }
}
