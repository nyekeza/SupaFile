package com.supafile.app.ui

/** Bounded source chunks; fence state survives chunk boundaries and long code blocks. */
internal object MarkdownSections {
    data class Section(val text: String, val code: Boolean)

    fun split(raw: String, markdown: Boolean): List<Section> {
        if (!markdown) return slices(raw, false)
        val result = ArrayList<Section>()
        val buf = StringBuilder()
        var code = false
        var fence = '\u0000'
        var fenceSize = 0
        var at = 0
        fun flush() {
            if (buf.isNotEmpty()) {
                result.addAll(slices(buf.toString(), code))
                buf.setLength(0)
            }
        }
        while (at < raw.length) {
            val newline = raw.indexOf('\n', at).let { if (it < 0) raw.length else it + 1 }
            val lineEnd = if (newline > at && raw[newline - 1] == '\n') newline - 1 else newline
            var start = at
            while (start < lineEnd && start - at < 4 && raw[start] == ' ') start++
            val ch = if (start < lineEnd) raw[start] else '\u0000'
            var endFence = start
            if (start - at <= 3 && (ch == '`' || ch == '~')) {
                while (endFence < lineEnd && raw[endFence] == ch) endFence++
            }
            val count = endFence - start
            val closing = code && ch == fence && count >= fenceSize && raw.substring(endFence, lineEnd).isBlank()
            val opening = !code && count >= 3
            if (opening || closing) {
                flush()
                if (opening) { code = true; fence = ch; fenceSize = count } else { code = false }
            } else {
                // Keep the buffer bounded even for exceptionally long lines.
                var pos = at
                while (pos < newline) {
                    var take = minOf(newline - pos, 8192 - buf.length)
                    if (pos + take < raw.length && take > 0 && Character.isHighSurrogate(raw[pos + take - 1]) && Character.isLowSurrogate(raw[pos + take])) take--
                    if (take == 0) { flush(); continue }
                    buf.append(raw, pos, pos + take)
                    pos += take
                    if (buf.length >= 8192) flush()
                }
            }
            at = newline
        }
        flush()
        return result
    }

    private fun slices(text: String, code: Boolean): List<Section> {
        val starts = TextPageRanges.starts(text)
        return starts.indices.map { i -> Section(text.substring(starts[i], starts.getOrElse(i + 1) { text.length }), code) }
    }
}
