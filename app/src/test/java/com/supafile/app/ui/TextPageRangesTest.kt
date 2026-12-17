package com.supafile.app.ui

import org.junit.Assert.*
import org.junit.Test

/** Tests text paging ranges. */
class TextPageRangesTest {
    @Test fun matchesOverlappingChunksAreIncluded() {
        val hits = listOf(2, 9, 15, 21)
        assertEquals(1, TextPageRanges.firstOverlappingHit(hits, 4, 10))
        assertEquals(2, TextPageRanges.firstOverlappingHit(hits, 4, 15))
        assertEquals(4, TextPageRanges.firstOverlappingHit(hits, 4, 25))
        assertEquals(0, TextPageRanges.firstOverlappingHit(emptyList(), 4, 10))
    }
    @Test fun pagesPreserveContentAndBoundLayout() {
        for (text in listOf("x".repeat(100_000), "a\n".repeat(12_000), "😀".repeat(9_000))) {
            assertTrue(TextPageRanges.needsPaging(text))
            val starts = TextPageRanges.starts(text)
            val result = StringBuilder()
            for (i in starts.indices) {
                val start = starts[i]
                val end = starts.getOrElse(i + 1) { text.length }
                val page = text.substring(start, end)
                assertTrue(page.length <= TextPageRanges.PAGE_CHARS)
                assertTrue(page.count { it == '\n' } <= 200)
                assertEquals(i, TextPageRanges.pageFor(starts, start))
                if (start > 0) assertFalse(Character.isHighSurrogate(text[start - 1]) && Character.isLowSurrogate(text[start]))
                result.append(page)
            }
            assertEquals(text, result.toString())
        }
        assertFalse(TextPageRanges.needsPaging("small document"))
    }
}
