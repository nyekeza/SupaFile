package com.supafile.app.engine

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Shared parser for OOXML (`.docx`, `.xlsx`, `.pptx`), OpenDocument, `.epub`, `.rtf`,
 * legacy Office (`.doc`, `.xls`, `.ppt`), and UTF-8/UTF-16 text, serving both [TextActivity]
 * and [DocSearch].
 */
object OfficeDocParser {

    internal const val MAX_TEXT_CHARS = 100_000
    internal const val MAX_PLAIN_BYTES = 4L * 1024 * 1024
    internal const val MAX_LEGACY_OFFICE_BYTES = 8L * 1024 * 1024
    internal const val ZIP_BUF_BYTES = 32 * 1024
    internal const val PREVIEW_PROSE_CHARS = 3_600
    internal const val PREVIEW_SHEET_ROWS = 45

    internal val ZIP_DOC_EXTS = setOf(
        "docx", "docm", "xlsx", "xlsm", "pptx", "pptm", "odt", "ods", "odp", "epub"
    )

    internal val LEGACY_OFFICE_EXTS = setOf("doc", "xls", "ppt")

    /**
     * Flattens structured [DocSearch.DocBlock] output into clean whitespace-normalized
     * text for SQLite FTS4 indexing — eliminating duplicate XML/RTF parsers.
     */
    fun extractIndexableStructuredText(
        file: File,
        ext: String,
        maxChars: Int = MAX_TEXT_CHARS,
        isCancelled: () -> Boolean = { false }
    ): String {
        if (isCancelled()) return ""
        val blocks = extractStructuredDocument(file, ext, maxChars) ?: return ""
        if (blocks.isEmpty() || isCancelled()) return ""
        val sb = StringBuilder(minOf(maxChars, 16_384))
        for (block in blocks) {
            if (isCancelled() || sb.length >= maxChars) break
            when (block) {
                is DocSearch.DocBlock.Prose -> {
                    if (block.text.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(block.text)
                    }
                }
                is DocSearch.DocBlock.Table -> {
                    if (!block.title.isNullOrBlank()) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(block.title)
                    }
                    for (row in block.rows) {
                        if (sb.length >= maxChars) break
                        var rowAny = false
                        for (cell in row) {
                            if (cell.isNotBlank()) {
                                sb.append(if (rowAny) '\t' else '\n').append(cell)
                                rowAny = true
                            }
                        }
                    }
                }
                DocSearch.DocBlock.PageBreak -> Unit
            }
        }
        return if (sb.length > maxChars) sb.substring(0, maxChars) else sb.toString()
    }

    /**
     * Extracts paragraphs, page/slide/sheet breaks, and structured tables; invokes [onPreviewReady]
     * as soon as the first viewport is parsed so [TextActivity] can paint while streaming continues.
     */
    fun extractStructuredDocument(
        file: File,
        extRaw: String,
        maxChars: Int = 260_000,
        onPreviewReady: ((List<DocSearch.DocBlock>) -> Unit)? = null
    ): List<DocSearch.DocBlock>? {
        if (!file.isFile || file.length() <= 0L) return null
        val ext = extRaw.lowercase(Locale.ROOT)
        val blocks = when (ext) {
            "docx", "docm" -> runCatching { OfficeStructuredExtractor.extractDocxStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "xlsx", "xlsm" -> runCatching { OfficeStructuredExtractor.extractXlsxStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "pptx", "pptm" -> runCatching { OfficeStructuredExtractor.extractPptxStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "odt", "ods", "odp" -> runCatching { OfficeStructuredExtractor.extractOdfStructured(file, ext, maxChars, onPreviewReady) }.getOrNull()
            "epub" -> runCatching { OfficeStructuredExtractor.extractEpubStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "rtf" -> runCatching { OfficeStructuredExtractor.extractRtfStructured(file, maxChars) }.getOrNull()
            "doc", "xls", "ppt" -> runCatching {
                val legacy = extractLegacyBinaryOffice(file).trim()
                if (legacy.isNotEmpty()) listOf(DocSearch.DocBlock.Prose(legacy.take(maxChars))) else null
            }.getOrNull()
            else -> null
        }
        return blocks?.takeIf { list -> list.any { it !is DocSearch.DocBlock.PageBreak } }
    }



    fun extractPlainText(file: File): String {
        val head = ByteArray(4)
        val headRead = FileInputStream(file).use { it.read(head) }
        if (headRead <= 0) return ""

        val charset: Charset
        val skipBytes: Int
        when {
            headRead >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte() -> {
                charset = StandardCharsets.UTF_16LE
                skipBytes = 2
            }
            headRead >= 2 && head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte() -> {
                charset = StandardCharsets.UTF_16BE
                skipBytes = 2
            }
            headRead >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte() -> {
                charset = StandardCharsets.UTF_8
                skipBytes = 3
            }
            else -> {
                charset = StandardCharsets.UTF_8
                skipBytes = 0
            }
        }

        FileInputStream(file).use { stream ->
            if (skipBytes > 0) stream.skip(skipBytes.toLong())
            InputStreamReader(stream, charset).use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                var checkedBinary = charset != StandardCharsets.UTF_8
                while (sb.length < MAX_TEXT_CHARS) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    if (!checkedBinary) {
                        checkedBinary = true
                        var nulCount = 0
                        val probe = minOf(n, 512)
                        for (i in 0 until probe) {
                            if (buf[i] == '\u0000') nulCount++
                        }
                        if (nulCount > 2) return ""
                    }
                    sb.append(buf, 0, n)
                }
                return sb.toString()
            }
        }
    }

    fun extractLegacyBinaryOffice(file: File): String {
        val capBytes = minOf(file.length(), MAX_LEGACY_OFFICE_BYTES).toInt()
        if (capBytes <= 0) return ""
        val bytes = ByteArray(capBytes)
        FileInputStream(file).use { fis ->
            var off = 0
            while (off < capBytes) {
                val r = fis.read(bytes, off, capBytes - off)
                if (r <= 0) break
                off += r
            }
        }
        val out = StringBuilder()
        val run = StringBuilder()
        for (b in bytes) {
            val u = b.toInt() and 0xFF
            if (u == 9 || u == 10 || u == 13 || u in 32..126) {
                run.append(u.toChar())
            } else {
                if (run.length >= 4) {
                    out.append(run).append(' ')
                    if (out.length >= MAX_TEXT_CHARS) break
                }
                run.setLength(0)
            }
        }
        if (run.length >= 4 && out.length < MAX_TEXT_CHARS) out.append(run).append(' ')

        if (out.length < MAX_TEXT_CHARS) {
            for (parity in 0..1) {
                run.setLength(0)
                var i = parity
                while (i + 1 < bytes.size && out.length < MAX_TEXT_CHARS) {
                    val lo = bytes[i].toInt() and 0xFF
                    val hi = bytes[i + 1].toInt() and 0xFF
                    if (hi == 0 && (lo == 9 || lo == 10 || lo == 13 || lo in 32..126)) {
                        run.append(lo.toChar())
                    } else {
                        if (run.length >= 5) out.append(run).append(' ')
                        run.setLength(0)
                    }
                    i += 2
                }
                if (run.length >= 5 && out.length < MAX_TEXT_CHARS) out.append(run).append(' ')
            }
        }
        return out.toString().replace(Regex("\\s+"), " ").trim()
    }
}

