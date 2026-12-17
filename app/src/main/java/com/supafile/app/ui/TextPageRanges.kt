package com.supafile.app.ui

/** Small, lossless slices keep Android from laying out an entire large document at once. */
internal object TextPageRanges {
    const val PAGE_CHARS = 8_192
    private const val PAGE_LINES = 200
    fun needsPaging(text: String): Boolean {
        if (text.length > PAGE_CHARS) return true
        var lines = 0
        for (ch in text) if (ch == '\n' && ++lines >= PAGE_LINES) return true
        return false
    }
    fun starts(text: String): IntArray {
        val starts = ArrayList<Int>()
        var at = 0
        while (at < text.length) {
            starts.add(at)
            var end = (at + PAGE_CHARS).coerceAtMost(text.length)
            var lineCount = 0
            var i = at
            while (i < end) {
                if (text[i] == '\n' && ++lineCount >= PAGE_LINES) {
                    end = i + 1
                    break
                }
                i++
            }
            if (end < text.length && lineCount < PAGE_LINES) {
                var newline = end - 1
                val earliest = at + PAGE_CHARS / 2
                while (newline >= earliest && text[newline] != '\n') newline--
                if (newline >= earliest) end = newline + 1
                if (end < text.length && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
            }
            at = end
        }
        return starts.toIntArray()
    }
    fun firstOverlappingHit(hits: List<Int>, queryLength: Int, sectionStart: Int): Int {
        val first = sectionStart - queryLength + 1
        val found = hits.binarySearch(first)
        return if (found >= 0) found else -found - 1
    }
    fun pageFor(starts: IntArray, offset: Int): Int {
        val index = starts.binarySearch(offset)
        return (if (index >= 0) index else -index - 2).coerceIn(0, starts.lastIndex)
    }
}
