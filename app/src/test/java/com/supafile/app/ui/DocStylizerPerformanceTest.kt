package com.supafile.app.ui

import org.junit.Assert.*
import org.junit.Test

/** Tests document styling limits. */
class DocStylizerPerformanceTest {
    @Test fun denseMarkdownUsesSimpleRendering() {
        assertFalse(DocStylizer.isStyleTooDense("# Heading\nSome text"))
        assertTrue(DocStylizer.isStyleTooDense("# Heading\n".repeat(1202)))
        assertTrue(DocStylizer.isStyleTooDense("`x`".repeat(601)))
    }

    @Test fun complexTablesFallBackInsteadOfTruncating() {
        assertNotNull(DocStylizer.parseMarkdownUiBlocks("| a | b |\n|---|---|\n| c | d |"))
        assertNull(DocStylizer.parseMarkdownUiBlocks("| a | b |\n|---|---|\n" + "| c | d |\n".repeat(500)))
        assertNotNull(DocStylizer.parseCsvBlocks("a,b\nc,d", ','))
        assertNull(DocStylizer.parseCsvBlocks("a,b\n" + "c,d\n".repeat(500), ','))
        assertNull(DocStylizer.parseCsvBlocks((1..49).joinToString(",") + "\n" + (1..49).joinToString(","), ','))
    }
}
