package com.supafile.app.ui

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import com.supafile.app.engine.DocSearch
import com.supafile.app.model.FileUtils
import java.io.File
import java.io.FileInputStream
import java.nio.charset.Charset
import java.util.Locale

/**
 * Real slide/chapter section splitting, CSV/Markdown block parsing, BOM-aware
 * windowed text decoding, and rich `Spannable` typography engine for [TextActivity].
 */
internal object DocStylizer {

    private const val STYLE_RICH_LIMIT_CHARS = 180_000
    // Span insertion and TextView layout become disproportionately expensive on dense files.
    // Falling back to source text preserves every character and keeps search/editing usable.
    private const val STYLE_COMPLEXITY_LIMIT = 1_200
    private const val MARKDOWN_TABLE_CELL_LIMIT = 800
    private const val MARKDOWN_BLOCK_LIMIT = 100

    fun isStyleTooDense(raw: String): Boolean {
        var cost = 0
        for (ch in raw) {
            if (ch == '\n' || ch == '`') {
                if (++cost > STYLE_COMPLEXITY_LIMIT) return true
            }
        }
        return false
    }
    private val MD_SEP_CELL_REGEX = Regex("^:?-{2,}:?$")

    sealed class UiDocBlock {
        data class Prose(val text: String) : UiDocBlock()
        data class Table(val table: DocSearch.DocBlock.Table) : UiDocBlock()
        data class CodeBox(val text: String) : UiDocBlock()
    }

    /**
     * Streamed, BOM-aware text reader capped to [maxBytes] so multi-hundred-MB
     * `.log`/`.sql`/`.csv` files open in milliseconds without exhausting heap.
     */
    fun readSmartTextWindowed(file: File, maxBytes: Int): String = runCatching {
        val totalLen = file.length()
        if (totalLen <= 0L) return@runCatching ""
        val toRead = totalLen.coerceAtMost(maxBytes.toLong()).toInt()
        val buf = ByteArray(toRead)
        var offset = 0
        FileInputStream(file).use { input ->
            while (offset < toRead) {
                val n = input.read(buf, offset, toRead - offset)
                if (n <= 0) break
                offset += n
            }
        }
        val bytes = if (offset == buf.size) buf else buf.copyOf(offset)
        if (bytes.isEmpty()) return@runCatching ""
        val text = when {
            bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte() ->
                String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            bytes.size >= 2 &&
                bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xFE.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            bytes.size >= 2 &&
                bytes[0] == 0xFE.toByte() &&
                bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> {
                val utf8 = String(bytes, Charsets.UTF_8)
                val badLimit = if (totalLen > maxBytes) 3 else 0
                var replacements = 0
                for (i in utf8.indices) {
                    if (utf8[i] == '\uFFFD' && ++replacements > badLimit) break
                }
                if (replacements > badLimit) {
                    String(bytes, Charset.forName("ISO-8859-1"))
                } else {
                    utf8
                }
            }
        }
        val normalized = if (text.indexOf('\r') >= 0) {
            text.replace("\r\n", "\n").replace('\r', '\n')
        } else {
            text
        }
        if (totalLen > offset.toLong()) {
            val shown = FileUtils.formatSize(offset.toLong())
            val full = FileUtils.formatSize(totalLen)
            "$normalized\n\n─── Previewing first $shown of $full ───"
        } else {
            normalized
        }
    }.getOrElse { "" }

    fun parseCsvBlocks(raw: String, delim: Char): List<DocSearch.DocBlock>? {
        val lines = raw.split('\n')
        val parsedRows = ArrayList<List<String>>()
        var maxCols = 0
        for (ln in lines) {
            if (ln.isBlank() || ln.startsWith("─── Previewing")) continue
            val cells = parseDelimitedRow(ln, delim)
            if (cells.any { it.isNotBlank() }) {
                parsedRows.add(cells)
                if (cells.size > maxCols) maxCols = cells.size
            }
            // Large tables are cheaper and more complete in the plain-text viewer.
            // In particular, never silently discard rows or columns to fit the table UI.
            if (parsedRows.size > 700 || maxCols > 48 || parsedRows.size * maxCols > MARKDOWN_TABLE_CELL_LIMIT) return null
        }
        if (parsedRows.size < 2 || maxCols < 2) return null
        val cols = maxCols.coerceAtMost(48)
        val normalized = parsedRows.map { r -> List(cols) { c -> r.getOrNull(c).orEmpty() } }
        return listOf(DocSearch.DocBlock.Table(rows = normalized, hasHeader = true))
    }

    private fun parseDelimitedRow(line: String, delim: Char): List<String> {
        val out = ArrayList<String>(8)
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == delim && !inQuotes -> {
                    out.add(cur.toString().trim())
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
            i++
        }
        out.add(cur.toString().trim())
        return out
    }

    fun parseMarkdownUiBlocks(raw: String): List<UiDocBlock>? {
        val lines = raw.split('\n')
        val blocks = ArrayList<UiDocBlock>()
        val proseBuf = StringBuilder()
        var anyStructured = false
        var tableCells = 0
        var i = 0

        fun flushProse() {
            val proseText = proseBuf.toString().trim('\n')
            if (proseText.isNotBlank()) blocks.add(UiDocBlock.Prose(proseText))
            proseBuf.setLength(0)
        }

        fun splitPipeRow(line: String): List<String> {
            val trimmed = line.trim().removePrefix("|").removeSuffix("|")
            return trimmed.split('|').map { it.trim() }
        }

        fun isSeparatorLine(line: String): Boolean {
            val t = line.trim()
            if (!t.contains('|') || !t.contains('-')) return false
            val cells = splitPipeRow(t)
            return cells.size >= 2 && cells.all { it.isNotEmpty() && MD_SEP_CELL_REGEX.matches(it) }
        }

        while (i < lines.size) {
            // Do not build thousands of views/layouts for generated Markdown.
            if (blocks.size > MARKDOWN_BLOCK_LIMIT) return null
            val cur = lines[i]
            val curTrim = cur.trimStart()

            if (curTrim.startsWith("```")) {
                val fenceEnd = ((i + 1) until lines.size).firstOrNull {
                    lines[it].trimStart().startsWith("```")
                }
                if (fenceEnd != null && fenceEnd > i + 1) {
                    flushProse()
                    val codeBody = lines.subList(i + 1, fenceEnd).joinToString("\n").trimEnd()
                    if (codeBody.isNotEmpty()) {
                        blocks.add(UiDocBlock.CodeBox(codeBody))
                        anyStructured = true
                    }
                    i = fenceEnd + 1
                    continue
                }
            }

            if (cur.contains('|') && i + 1 < lines.size && isSeparatorLine(lines[i + 1])) {
                val headerCells = splitPipeRow(cur)
                if (headerCells.size >= 2) {
                    flushProse()
                    val tableRows = ArrayList<List<String>>()
                    tableRows.add(headerCells)
                    i += 2
                    while (i < lines.size && lines[i].trim().contains('|') && lines[i].isNotBlank()) {
                        tableRows.add(splitPipeRow(lines[i]))
                        i++
                    }
                    val widest = tableRows.maxOf { it.size }
                    // The structured renderer cannot represent more than 48 columns. Use
                    // source text instead of silently dropping cells or allocating huge tables.
                    if (widest > 48) return null
                    tableCells += tableRows.size * widest
                    if (tableCells > MARKDOWN_TABLE_CELL_LIMIT) return null
                    val cols = widest.coerceAtLeast(2)
                    val norm = tableRows.map { r -> List(cols) { c -> r.getOrNull(c).orEmpty() } }
                    blocks.add(UiDocBlock.Table(DocSearch.DocBlock.Table(rows = norm, hasHeader = true)))
                    anyStructured = true
                    continue
                }
            }

            if (proseBuf.isNotEmpty()) proseBuf.append('\n')
            proseBuf.append(cur)
            i++
        }
        if (!anyStructured) return null
        flushProse()
        return blocks
    }

    /**
     * Groups Office blocks into real slide/chapter cards when [splitCardsOnPageBreak]
     * is true (`.pptx`, `.odp`, `.epub`), or into natural continuous-scroll chunks
     * (without artificial line-counting cuts) for Word/Writer documents.
     */
    fun splitOfficeSections(
        blocks: List<DocSearch.DocBlock>,
        splitCardsOnPageBreak: Boolean
    ): List<List<UiDocBlock>> {
        val sections = ArrayList<ArrayList<UiDocBlock>>()
        var cur = ArrayList<UiDocBlock>()

        fun seal() {
            if (cur.isNotEmpty()) {
                sections.add(cur)
                cur = ArrayList()
            }
        }

        fun expandProse(text: String): List<UiDocBlock> {
            if (text.isBlank()) return emptyList()
            if (text.contains('|') || text.contains("```")) {
                parseMarkdownUiBlocks(text)?.let { return it }
            }
            if (splitCardsOnPageBreak || text.length <= 6_000) {
                return listOf(UiDocBlock.Prose(text.trim()))
            }
            // Chunk very long continuous prose along natural paragraph boundaries only for
            // smooth incremental frame mounting — never inserting artificial page cards.
            val out = ArrayList<UiDocBlock>()
            val buf = StringBuilder()
            for (para in text.split(Regex("\\n{2,}"))) {
                val p = para.trim()
                if (p.isEmpty()) continue
                if (buf.length + p.length > 5_000 && buf.isNotEmpty()) {
                    out.add(UiDocBlock.Prose(buf.toString()))
                    buf.setLength(0)
                }
                if (buf.isNotEmpty()) buf.append("\n\n")
                buf.append(p)
            }
            if (buf.isNotEmpty()) out.add(UiDocBlock.Prose(buf.toString()))
            return out
        }

        for (b in blocks) {
            when (b) {
                DocSearch.DocBlock.PageBreak -> {
                    if (splitCardsOnPageBreak) {
                        seal()
                    }
                }
                is DocSearch.DocBlock.Prose -> {
                    for (sub in expandProse(b.text)) {
                        cur.add(sub)
                        if (!splitCardsOnPageBreak) seal()
                    }
                }
                is DocSearch.DocBlock.Table -> {
                    if (b.rows.isNotEmpty()) {
                        cur.add(UiDocBlock.Table(b))
                        if (!splitCardsOnPageBreak) seal()
                    }
                }
            }
        }
        seal()
        if (sections.isEmpty()) {
            sections.add(arrayListOf(UiDocBlock.Prose("")))
        }
        return sections
    }

    fun isLikelyNumericCell(s: String): Boolean {
        if (s.isEmpty() || s.length > 24) return false
        var digits = 0
        for (ch in s) {
            when {
                ch in '0'..'9' -> digits++
                ch == '.' || ch == ',' || ch == '%' || ch == '+' || ch == '-' ||
                    ch == '$' || ch == '€' || ch == '£' || ch == '¥' || ch == ' ' -> Unit
                else -> return false
            }
        }
        return digits > 0
    }

    fun buildStyledDocument(
        raw: String,
        styleProse: Boolean,
        styleLogs: Boolean,
        colorPrimary: Int,
        colorMuted: Int,
        colorError: Int,
        colorWarn: Int,
        colorCodeBg: Int
    ): SpannableStringBuilder {
        if ((!styleProse && !styleLogs) || raw.length > STYLE_RICH_LIMIT_CHARS || isStyleTooDense(raw)) {
            return SpannableStringBuilder(raw)
        }
        val lines = raw.split('\n')
        val sb = SpannableStringBuilder()

        for (i in lines.indices) {
            if (i > 0) sb.append('\n')
            val line = lines[i]
            if (line.isEmpty()) continue

            val lineStart = sb.length
            if (styleProse) {
                val trimmed = line.trimStart()
                when {
                    trimmed.startsWith("# ") || trimmed.startsWith("## ") || trimmed.startsWith("### ") -> {
                        val level = trimmed.takeWhile { it == '#' }.length
                        val cleanHeading = trimmed.drop(level).trimStart()
                        sb.append(cleanHeading.ifEmpty { line })
                        val lineEnd = sb.length
                        val scale = when (level) {
                            1 -> 1.24f
                            2 -> 1.14f
                            else -> 1.06f
                        }
                        sb.setSpan(StyleSpan(Typeface.BOLD), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(RelativeSizeSpan(scale), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (level == 1) {
                            sb.setSpan(ForegroundColorSpan(colorPrimary), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                    (trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ")) &&
                        trimmed.length > 2 -> {
                        val indentLen = line.length - trimmed.length
                        if (indentLen > 0) sb.append(line, 0, indentLen)
                        val bulletStart = sb.length
                        sb.append("• ")
                        val bulletEnd = sb.length
                        sb.setSpan(ForegroundColorSpan(colorPrimary), bulletStart, bulletEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(StyleSpan(Typeface.BOLD), bulletStart, bulletEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        appendInlineTicks(sb, trimmed.substring(2), colorCodeBg)
                    }
                    trimmed.startsWith("> ") -> {
                        val barStart = sb.length
                        sb.append("▎ ")
                        val barEnd = sb.length
                        sb.setSpan(ForegroundColorSpan(colorPrimary), barStart, barEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        val quoteStart = sb.length
                        sb.append(trimmed.substring(2))
                        val quoteEnd = sb.length
                        sb.setSpan(StyleSpan(Typeface.ITALIC), quoteStart, quoteEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(ForegroundColorSpan(colorMuted), quoteStart, quoteEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    trimmed == "---" || trimmed == "***" || trimmed == "___" -> {
                        sb.append("────────────────────────")
                        sb.setSpan(ForegroundColorSpan(colorMuted), lineStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    else -> appendInlineTicks(sb, line, colorCodeBg)
                }
            } else {
                sb.append(line)
                val lineEnd = sb.length
                val upper = line.uppercase(Locale.ROOT)
                when {
                    upper.contains("ERROR") || upper.contains("FATAL") || upper.contains("EXCEPTION") ->
                        sb.setSpan(ForegroundColorSpan(colorError), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    upper.contains("WARN") ->
                        sb.setSpan(ForegroundColorSpan(colorWarn), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        return sb
    }

    private fun appendInlineTicks(sb: SpannableStringBuilder, text: String, codeBg: Int) {
        var idx = 0
        while (idx < text.length) {
            val ch = text[idx]
            if (ch == '`') {
                val close = text.indexOf('`', idx + 1)
                if (close > idx + 1) {
                    val start = sb.length
                    sb.append(text, idx + 1, close)
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(codeBg), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + 1
                    continue
                }
            } else if (ch == '*' || ch == '_') {
                val width = if (idx + 1 < text.length && text[idx + 1] == ch) 2 else 1
                val marker = if (width == 2) "$ch$ch" else "$ch"
                val close = text.indexOf(marker, idx + width)
                if (close > idx + width && !text[idx + width].isWhitespace() && !text[close - 1].isWhitespace()) {
                    val start = sb.length
                    sb.append(text, idx + width, close)
                    sb.setSpan(StyleSpan(if (width == 2) Typeface.BOLD else Typeface.ITALIC), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + width
                    continue
                }
            }
            sb.append(ch)
            idx++
        }
    }
}
