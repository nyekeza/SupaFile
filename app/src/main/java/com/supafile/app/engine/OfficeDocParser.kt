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
    private const val ZIP_BUF_BYTES = 32 * 1024
    private const val PREVIEW_PROSE_CHARS = 3_600
    private const val PREVIEW_SHEET_ROWS = 45

    internal val ZIP_DOC_EXTS = setOf(
        "docx", "docm", "xlsx", "xlsm", "pptx", "pptm", "odt", "ods", "odp", "epub"
    )

    internal val LEGACY_OFFICE_EXTS = setOf("doc", "xls", "ppt")

    private fun bufferedEntryStream(zip: ZipFile, entry: ZipEntry): InputStream =
        BufferedInputStream(zip.getInputStream(entry), ZIP_BUF_BYTES)

    private fun localTag(raw: String?): String {
        if (raw == null) return ""
        val colon = raw.indexOf(':')
        return if (colon < 0) raw else raw.substring(colon + 1)
    }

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

    private fun isEpubChapterEntry(entryName: String): Boolean {
        val n = entryName.lowercase(Locale.ROOT)
        return (n.endsWith(".xhtml") || n.endsWith(".html") || n.endsWith(".htm")) &&
            !n.contains("toc.") && !n.contains("nav.")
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
            "docx", "docm" -> runCatching { extractDocxStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "xlsx", "xlsm" -> runCatching { extractXlsxStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "pptx", "pptm" -> runCatching { extractPptxStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "odt", "ods", "odp" -> runCatching { extractOdfStructured(file, ext, maxChars, onPreviewReady) }.getOrNull()
            "epub" -> runCatching { extractEpubStructured(file, maxChars, onPreviewReady) }.getOrNull()
            "rtf" -> runCatching { extractRtfStructured(file, maxChars) }.getOrNull()
            "doc", "xls", "ppt" -> runCatching {
                val legacy = extractLegacyBinaryOffice(file).trim()
                if (legacy.isNotEmpty()) listOf(DocSearch.DocBlock.Prose(legacy.take(maxChars))) else null
            }.getOrNull()
            else -> null
        }
        return blocks?.takeIf { list -> list.any { it !is DocSearch.DocBlock.PageBreak } }
    }

    private fun appendPageBreak(out: MutableList<DocSearch.DocBlock>) {
        if (out.isNotEmpty() && out.last() !is DocSearch.DocBlock.PageBreak) {
            out.add(DocSearch.DocBlock.PageBreak)
        }
    }

    private fun flushProseBuf(prose: StringBuilder, out: MutableList<DocSearch.DocBlock>) {
        val t = prose.toString().trim()
        if (t.isNotEmpty()) out.add(DocSearch.DocBlock.Prose(t))
        prose.setLength(0)
    }

    private fun snapshotWithLiveProse(
        out: List<DocSearch.DocBlock>,
        prose: StringBuilder
    ): List<DocSearch.DocBlock>? {
        val live = prose.toString().trim()
        if (out.isEmpty() && live.isEmpty()) return null
        val snap = ArrayList<DocSearch.DocBlock>(out.size + 1)
        snap.addAll(out)
        if (live.isNotEmpty()) snap.add(DocSearch.DocBlock.Prose(live))
        return snap.takeIf { list -> list.any { it !is DocSearch.DocBlock.PageBreak } }
    }

    private fun normalizeTableRows(rawRows: List<List<String>>): List<List<String>> {
        val nonEmpty = rawRows.filter { row -> row.any { it.isNotBlank() } }
        if (nonEmpty.isEmpty()) return emptyList()
        var maxCols = 0
        for (r in nonEmpty) {
            var lastNonBlank = -1
            for (i in r.indices) if (r[i].isNotBlank()) lastNonBlank = i
            val effective = (lastNonBlank + 1).coerceAtLeast(minOf(r.size, 1))
            if (effective > maxCols) maxCols = effective
        }
        maxCols = maxCols.coerceIn(1, 48)
        return nonEmpty.take(800).map { r ->
            List(maxCols) { c -> r.getOrNull(c)?.trim().orEmpty() }
        }
    }

    private fun extractDocxStructured(
        file: File,
        maxChars: Int,
        onPreviewReady: ((List<DocSearch.DocBlock>) -> Unit)?
    ): List<DocSearch.DocBlock> {
        val out = ArrayList<DocSearch.DocBlock>()
        val prose = StringBuilder()
        var totalChars = 0
        var pageBreaksSeen = 0
        var previewSent = onPreviewReady == null

        fun maybeEmitPreview() {
            if (previewSent) return
            if (totalChars >= PREVIEW_PROSE_CHARS ||
                (pageBreaksSeen >= 2 && totalChars >= 900) ||
                (out.any { it is DocSearch.DocBlock.Table } && totalChars >= 1_200)
            ) {
                val snap = snapshotWithLiveProse(out, prose)
                if (snap != null) {
                    previewSent = true
                    onPreviewReady?.invoke(snap)
                }
            }
        }

        ZipFile(file).use { zip ->
            val docEntry = zip.getEntry("word/document.xml")
                ?: zip.entries().asSequence().firstOrNull {
                    it.name.equals("word/document.xml", ignoreCase = true)
                }
                ?: return emptyList()
            bufferedEntryStream(zip, docEntry).use { ins ->
                val xpp = Xml.newPullParser()
                xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                xpp.setInput(ins, "UTF-8")

                val para = StringBuilder()
                val cellBuf = StringBuilder()
                var headingPrefix = ""
                var isListItem = false
                var inText = false

                var tableDepth = 0
                val tableRows = ArrayList<List<String>>()
                var currentRow: ArrayList<String>? = null
                var currentCellSpan = 1

                var ev = xpp.eventType
                while (ev != XmlPullParser.END_DOCUMENT && totalChars < maxChars) {
                    when (ev) {
                        XmlPullParser.START_TAG -> {
                            when (localTag(xpp.name)) {
                                "tbl" -> {
                                    if (tableDepth == 0) {
                                        flushProseBuf(prose, out)
                                        tableRows.clear()
                                    }
                                    tableDepth++
                                }
                                "tr" -> if (tableDepth == 1) {
                                    currentRow = ArrayList()
                                }
                                "tc" -> if (tableDepth == 1) {
                                    cellBuf.setLength(0)
                                    currentCellSpan = 1
                                }
                                "gridSpan" -> if (tableDepth == 1) {
                                    val spanVal = (0 until xpp.attributeCount)
                                        .firstOrNull { xpp.getAttributeName(it).endsWith("val") }
                                        ?.let { xpp.getAttributeValue(it)?.toIntOrNull() }
                                        ?: 1
                                    currentCellSpan = spanVal.coerceIn(1, 12)
                                }
                                "p" -> {
                                    para.setLength(0)
                                    headingPrefix = ""
                                    isListItem = false
                                }
                                "pStyle" -> {
                                    val styleVal = (0 until xpp.attributeCount)
                                        .firstOrNull { xpp.getAttributeName(it).endsWith("val") }
                                        ?.let { xpp.getAttributeValue(it) }
                                        ?.lowercase(Locale.ROOT)
                                        .orEmpty()
                                    headingPrefix = when {
                                        styleVal.contains("title") || styleVal == "heading1" || styleVal == "1" -> "# "
                                        styleVal == "heading2" || styleVal == "2" -> "## "
                                        styleVal.startsWith("heading") -> "### "
                                        else -> headingPrefix
                                    }
                                }
                                "numPr" -> isListItem = true
                                "t" -> inText = true
                                "tab" -> para.append('\t')
                                "lastRenderedPageBreak" -> if (tableDepth == 0) {
                                    val cleanBefore = para.toString().trim()
                                    if (cleanBefore.isNotEmpty()) {
                                        if (prose.isNotEmpty()) prose.append("\n\n")
                                        when {
                                            headingPrefix.isNotEmpty() -> prose.append(headingPrefix).append(cleanBefore)
                                            isListItem -> prose.append("• ").append(cleanBefore)
                                            else -> prose.append(cleanBefore)
                                        }
                                        totalChars += cleanBefore.length
                                        para.setLength(0)
                                        headingPrefix = ""
                                    }
                                    flushProseBuf(prose, out)
                                    appendPageBreak(out)
                                    pageBreaksSeen++
                                    maybeEmitPreview()
                                }
                                "br" -> {
                                    val brType = (0 until xpp.attributeCount)
                                        .firstOrNull { xpp.getAttributeName(it).endsWith("type") }
                                        ?.let { xpp.getAttributeValue(it) }
                                        ?.lowercase(Locale.ROOT)
                                    if (brType == "page" && tableDepth == 0) {
                                        val cleanBefore = para.toString().trim()
                                        if (cleanBefore.isNotEmpty()) {
                                            if (prose.isNotEmpty()) prose.append("\n\n")
                                            when {
                                                headingPrefix.isNotEmpty() -> prose.append(headingPrefix).append(cleanBefore)
                                                isListItem -> prose.append("• ").append(cleanBefore)
                                                else -> prose.append(cleanBefore)
                                            }
                                            totalChars += cleanBefore.length
                                            para.setLength(0)
                                            headingPrefix = ""
                                        }
                                        flushProseBuf(prose, out)
                                        appendPageBreak(out)
                                        pageBreaksSeen++
                                        maybeEmitPreview()
                                    } else {
                                        para.append('\n')
                                    }
                                }
                                "cr" -> para.append('\n')
                            }
                        }
                        XmlPullParser.TEXT -> {
                            if (inText) para.append(xpp.text)
                        }
                        XmlPullParser.END_TAG -> {
                            when (localTag(xpp.name)) {
                                "t" -> inText = false
                                "p" -> {
                                    val clean = para.toString().trim()
                                    if (tableDepth > 0) {
                                        if (clean.isNotEmpty()) {
                                            if (cellBuf.isNotEmpty()) cellBuf.append('\n')
                                            cellBuf.append(clean)
                                        }
                                    } else if (clean.isNotEmpty()) {
                                        if (prose.isNotEmpty()) prose.append("\n\n")
                                        when {
                                            headingPrefix.isNotEmpty() -> prose.append(headingPrefix).append(clean)
                                            isListItem -> prose.append("• ").append(clean)
                                            else -> prose.append(clean)
                                        }
                                        totalChars += clean.length
                                        maybeEmitPreview()
                                    }
                                }
                                "tc" -> if (tableDepth == 1) {
                                    val txt = cellBuf.toString().trim()
                                    currentRow?.add(txt)
                                    for (s in 1 until currentCellSpan) currentRow?.add("")
                                    totalChars += txt.length
                                }
                                "tr" -> if (tableDepth == 1) {
                                    currentRow?.let { tableRows.add(it) }
                                    currentRow = null
                                }
                                "tbl" -> {
                                    if (tableDepth > 0) tableDepth--
                                    if (tableDepth == 0) {
                                        val norm = normalizeTableRows(tableRows)
                                        if (norm.isNotEmpty()) {
                                            out.add(DocSearch.DocBlock.Table(rows = norm, hasHeader = norm.size > 1))
                                        }
                                        tableRows.clear()
                                        maybeEmitPreview()
                                    }
                                }
                            }
                        }
                    }
                    ev = xpp.next()
                }
            }
        }
        flushProseBuf(prose, out)
        return out
    }

    private fun extractXlsxStructured(
        file: File,
        maxChars: Int,
        onPreviewReady: ((List<DocSearch.DocBlock>) -> Unit)?
    ): List<DocSearch.DocBlock> {
        val out = ArrayList<DocSearch.DocBlock>()
        var totalChars = 0
        var previewSent = onPreviewReady == null

        ZipFile(file).use { zip ->
            val sheetNames = ArrayList<String>()
            zip.getEntry("xl/workbook.xml")?.let { wbEntry ->
                bufferedEntryStream(zip, wbEntry).use { ins ->
                    val xpp = Xml.newPullParser()
                    xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                    xpp.setInput(ins, "UTF-8")
                    var ev = xpp.eventType
                    while (ev != XmlPullParser.END_DOCUMENT) {
                        if (ev == XmlPullParser.START_TAG && localTag(xpp.name) == "sheet") {
                            val nm = (0 until xpp.attributeCount)
                                .firstOrNull { xpp.getAttributeName(it).endsWith("name") }
                                ?.let { xpp.getAttributeValue(it) }
                                .orEmpty()
                            if (nm.isNotEmpty()) sheetNames.add(nm)
                        }
                        ev = xpp.next()
                    }
                }
            }

            val sheets = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith("xl/worksheets/sheet", true) && it.name.endsWith(".xml", true) }
                .sortedBy {
                    it.name.substringAfterLast("sheet").substringBefore('.').toIntOrNull() ?: 999
                }
                .toList()
            if (sheets.isEmpty()) return emptyList()

            val sharedStrings = ArrayList<String>(512)
            val ssEntry = zip.getEntry("xl/sharedStrings.xml")
            if (ssEntry != null) {
                bufferedEntryStream(zip, ssEntry).use { ssIns ->
                    val ssXpp = Xml.newPullParser()
                    ssXpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                    ssXpp.setInput(ssIns, "UTF-8")
                    val siBuf = StringBuilder()
                    var inSi = false
                    var inT = false
                    var ev = ssXpp.eventType

                    fun advanceSharedStrings(stopCount: Int) {
                        while (ev != XmlPullParser.END_DOCUMENT && sharedStrings.size < stopCount) {
                            when (ev) {
                                XmlPullParser.START_TAG -> when (localTag(ssXpp.name)) {
                                    "si" -> {
                                        inSi = true
                                        siBuf.setLength(0)
                                    }
                                    "t" -> if (inSi) inT = true
                                }
                                XmlPullParser.TEXT -> if (inT) siBuf.append(ssXpp.text)
                                XmlPullParser.END_TAG -> when (localTag(ssXpp.name)) {
                                    "t" -> inT = false
                                    "si" -> {
                                        inSi = false
                                        sharedStrings.add(siBuf.toString())
                                    }
                                }
                            }
                            ev = ssXpp.next()
                        }
                    }

                    // If sharedStrings.xml is massive, peek first 5,000 strings to paint Sheet 1's
                    // first 40 rows in < 15 ms before parsing the remainder of sharedStrings.xml!
                    val hugeSharedStrings = !previewSent && ssEntry.size > 160_000L
                    if (hugeSharedStrings) {
                        advanceSharedStrings(5_000)
                        if (ev != XmlPullParser.END_DOCUMENT) {
                            val quickRows = ArrayList<List<String>>(PREVIEW_SHEET_ROWS)
                            var missingHighIndex = false
                            bufferedEntryStream(zip, sheets[0]).use { sIns ->
                                val sXpp = Xml.newPullParser()
                                sXpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                                sXpp.setInput(sIns, "UTF-8")
                                var curRow: ArrayList<String>? = null
                                var cellType = ""
                                var cellColIdx = -1
                                var inVal = false
                                val valBuf = StringBuilder()
                                var sEv = sXpp.eventType
                                while (sEv != XmlPullParser.END_DOCUMENT &&
                                    quickRows.size < PREVIEW_SHEET_ROWS &&
                                    !missingHighIndex
                                ) {
                                    when (sEv) {
                                        XmlPullParser.START_TAG -> when (localTag(sXpp.name)) {
                                            "row" -> curRow = ArrayList()
                                            "c" -> {
                                                cellType = ""
                                                cellColIdx = -1
                                                valBuf.setLength(0)
                                                for (a in 0 until sXpp.attributeCount) {
                                                    when (localTag(sXpp.getAttributeName(a))) {
                                                        "t" -> cellType = sXpp.getAttributeValue(a).orEmpty()
                                                        "r" -> cellColIdx = parseExcelColIndex(sXpp.getAttributeValue(a).orEmpty())
                                                    }
                                                }
                                            }
                                            "v", "t" -> if (curRow != null) inVal = true
                                        }
                                        XmlPullParser.TEXT -> if (inVal) valBuf.append(sXpp.text)
                                        XmlPullParser.END_TAG -> when (localTag(sXpp.name)) {
                                            "v", "t" -> inVal = false
                                            "c" -> {
                                                val row = curRow
                                                if (row != null) {
                                                    val rawVal = valBuf.toString().trim()
                                                    val resolved = if (cellType == "s") {
                                                        val idx = rawVal.toIntOrNull() ?: -1
                                                        if (idx >= sharedStrings.size) {
                                                            missingHighIndex = true
                                                            ""
                                                        } else {
                                                            sharedStrings.getOrElse(idx) { rawVal }
                                                        }
                                                    } else {
                                                        rawVal
                                                    }
                                                    val targetCol = if (cellColIdx in 0..47) cellColIdx else row.size
                                                    while (row.size < targetCol) row.add("")
                                                    if (targetCol < row.size) row[targetCol] = resolved else row.add(resolved)
                                                }
                                            }
                                            "row" -> {
                                                curRow?.let { quickRows.add(it) }
                                                curRow = null
                                            }
                                        }
                                    }
                                    sEv = sXpp.next()
                                }
                            }
                            if (!missingHighIndex) {
                                val normPreview = normalizeTableRows(quickRows)
                                if (normPreview.isNotEmpty()) {
                                    val firstTitle = sheetNames.getOrNull(0)?.takeIf { sheets.size > 1 }
                                    previewSent = true
                                    onPreviewReady?.invoke(
                                        listOf(
                                            DocSearch.DocBlock.Table(
                                                title = firstTitle,
                                                rows = normPreview,
                                                hasHeader = normPreview.size > 1
                                            )
                                        )
                                    )
                                }
                            }
                        }
                    }
                    advanceSharedStrings(Int.MAX_VALUE)
                }
            }

            sheets.forEachIndexed { sheetIdx, entry ->
                if (totalChars >= maxChars) return@forEachIndexed
                val rawRows = ArrayList<List<String>>()
                val sheetTitle = sheetNames.getOrNull(sheetIdx)?.takeIf { sheets.size > 1 }

                bufferedEntryStream(zip, entry).use { ins ->
                    val xpp = Xml.newPullParser()
                    xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                    xpp.setInput(ins, "UTF-8")

                    var curRow: ArrayList<String>? = null
                    var cellType = ""
                    var cellColIdx = -1
                    var inVal = false
                    val valBuf = StringBuilder()

                    var ev = xpp.eventType
                    while (ev != XmlPullParser.END_DOCUMENT && rawRows.size < 650 && totalChars < maxChars) {
                        when (ev) {
                            XmlPullParser.START_TAG -> when (localTag(xpp.name)) {
                                "row" -> curRow = ArrayList()
                                "c" -> {
                                    cellType = ""
                                    cellColIdx = -1
                                    valBuf.setLength(0)
                                    for (a in 0 until xpp.attributeCount) {
                                        when (localTag(xpp.getAttributeName(a))) {
                                            "t" -> cellType = xpp.getAttributeValue(a).orEmpty()
                                            "r" -> cellColIdx = parseExcelColIndex(xpp.getAttributeValue(a).orEmpty())
                                        }
                                    }
                                }
                                "v", "t" -> if (curRow != null) inVal = true
                            }
                            XmlPullParser.TEXT -> if (inVal) valBuf.append(xpp.text)
                            XmlPullParser.END_TAG -> when (localTag(xpp.name)) {
                                "v", "t" -> inVal = false
                                "c" -> {
                                    val row = curRow
                                    if (row != null) {
                                        val rawVal = valBuf.toString().trim()
                                        val resolved = if (cellType == "s") {
                                            val idx = rawVal.toIntOrNull() ?: -1
                                            sharedStrings.getOrElse(idx) { rawVal }
                                        } else {
                                            rawVal
                                        }
                                        val targetCol = if (cellColIdx in 0..47) cellColIdx else row.size
                                        while (row.size < targetCol) row.add("")
                                        if (targetCol < row.size) row[targetCol] = resolved else row.add(resolved)
                                        totalChars += resolved.length
                                    }
                                }
                                "row" -> {
                                    curRow?.let { rawRows.add(it) }
                                    curRow = null
                                    if (!previewSent && sheetIdx == 0 && rawRows.size == PREVIEW_SHEET_ROWS) {
                                        val normPreview = normalizeTableRows(rawRows)
                                        if (normPreview.isNotEmpty()) {
                                            previewSent = true
                                            onPreviewReady?.invoke(
                                                listOf(
                                                    DocSearch.DocBlock.Table(
                                                        title = sheetTitle,
                                                        rows = normPreview,
                                                        hasHeader = normPreview.size > 1
                                                    )
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        ev = xpp.next()
                    }
                }
                val norm = normalizeTableRows(rawRows)
                if (norm.isNotEmpty()) {
                    if (out.isNotEmpty()) appendPageBreak(out)
                    out.add(DocSearch.DocBlock.Table(title = sheetTitle, rows = norm, hasHeader = norm.size > 1))
                    if (!previewSent && sheetIdx == 0 && sheets.size > 1) {
                        previewSent = true
                        onPreviewReady?.invoke(ArrayList(out))
                    }
                }
            }
        }
        return out
    }

    private fun extractPptxStructured(
        file: File,
        maxChars: Int,
        onPreviewReady: ((List<DocSearch.DocBlock>) -> Unit)?
    ): List<DocSearch.DocBlock> {
        val out = ArrayList<DocSearch.DocBlock>()
        var totalChars = 0
        var previewSent = onPreviewReady == null

        ZipFile(file).use { zip ->
            val slides = zip.entries().asSequence()
                .filter {
                    !it.isDirectory &&
                        it.name.startsWith("ppt/slides/slide", ignoreCase = true) &&
                        it.name.endsWith(".xml", ignoreCase = true)
                }
                .sortedBy {
                    it.name.substringAfterLast("slide").substringBefore('.').toIntOrNull() ?: 9999
                }
                .toList()

            for ((slideIdx, entry) in slides.withIndex()) {
                if (totalChars >= maxChars) break
                if (out.isNotEmpty()) appendPageBreak(out)

                val prose = StringBuilder()
                prose.append("# Slide ").append(slideIdx + 1)
                var firstShapePara = true

                bufferedEntryStream(zip, entry).use { ins ->
                    val xpp = Xml.newPullParser()
                    xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                    xpp.setInput(ins, "UTF-8")

                    val para = StringBuilder()
                    val cellBuf = StringBuilder()
                    var inText = false
                    var tableDepth = 0
                    val tableRows = ArrayList<List<String>>()
                    var curRow: ArrayList<String>? = null

                    var ev = xpp.eventType
                    while (ev != XmlPullParser.END_DOCUMENT && totalChars < maxChars) {
                        when (ev) {
                            XmlPullParser.START_TAG -> when (localTag(xpp.name)) {
                                "tbl" -> {
                                    if (tableDepth == 0) {
                                        flushProseBuf(prose, out)
                                        tableRows.clear()
                                    }
                                    tableDepth++
                                }
                                "tr" -> if (tableDepth == 1) curRow = ArrayList()
                                "tc" -> if (tableDepth == 1) cellBuf.setLength(0)
                                "p" -> para.setLength(0)
                                "t" -> inText = true
                                "br" -> para.append('\n')
                            }
                            XmlPullParser.TEXT -> if (inText) para.append(xpp.text)
                            XmlPullParser.END_TAG -> when (localTag(xpp.name)) {
                                "t" -> inText = false
                                "p" -> {
                                    val clean = para.toString().trim()
                                    if (tableDepth > 0) {
                                        if (clean.isNotEmpty()) {
                                            if (cellBuf.isNotEmpty()) cellBuf.append('\n')
                                            cellBuf.append(clean)
                                        }
                                    } else if (clean.isNotEmpty()) {
                                        prose.append("\n\n")
                                        if (firstShapePara) {
                                            prose.append("## ").append(clean)
                                            firstShapePara = false
                                        } else {
                                            prose.append("• ").append(clean)
                                        }
                                        totalChars += clean.length
                                    }
                                }
                                "tc" -> if (tableDepth == 1) {
                                    val txt = cellBuf.toString().trim()
                                    curRow?.add(txt)
                                    totalChars += txt.length
                                }
                                "tr" -> if (tableDepth == 1) {
                                    curRow?.let { tableRows.add(it) }
                                    curRow = null
                                }
                                "tbl" -> {
                                    if (tableDepth > 0) tableDepth--
                                    if (tableDepth == 0) {
                                        val norm = normalizeTableRows(tableRows)
                                        if (norm.isNotEmpty()) {
                                            out.add(DocSearch.DocBlock.Table(rows = norm, hasHeader = norm.size > 1))
                                        }
                                        tableRows.clear()
                                    }
                                }
                            }
                        }
                        ev = xpp.next()
                    }
                }
                flushProseBuf(prose, out)
                if (!previewSent && slideIdx >= 1 && slides.size > 2 && out.isNotEmpty()) {
                    previewSent = true
                    onPreviewReady?.invoke(ArrayList(out))
                }
            }
        }
        return out
    }

    private fun parseExcelColIndex(cellRef: String): Int {
        var col = 0
        var anyLetter = false
        for (ch in cellRef) {
            if (ch in 'A'..'Z') {
                anyLetter = true
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                anyLetter = true
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return if (anyLetter) col - 1 else -1
    }

    private fun extractOdfStructured(
        file: File,
        ext: String,
        maxChars: Int,
        onPreviewReady: ((List<DocSearch.DocBlock>) -> Unit)?
    ): List<DocSearch.DocBlock> {
        val out = ArrayList<DocSearch.DocBlock>()
        val prose = StringBuilder()
        var totalChars = 0
        var slideCounter = 0
        var previewSent = onPreviewReady == null

        fun maybeEmitPreview(force: Boolean = false) {
            if (previewSent) return
            if (force || totalChars >= PREVIEW_PROSE_CHARS) {
                val snap = snapshotWithLiveProse(out, prose)
                if (snap != null) {
                    previewSent = true
                    onPreviewReady?.invoke(snap)
                }
            }
        }

        ZipFile(file).use { zip ->
            val entry = zip.getEntry("content.xml") ?: return emptyList()
            bufferedEntryStream(zip, entry).use { ins ->
                val xpp = Xml.newPullParser()
                xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                xpp.setInput(ins, "UTF-8")

                val para = StringBuilder()
                val cellBuf = StringBuilder()
                var depthPara = 0
                var headingLevel = 0

                var tableDepth = 0
                var tableTitle: String? = null
                val tableRows = ArrayList<List<String>>()
                var curRow: ArrayList<String>? = null
                var cellRepeat = 1

                var ev = xpp.eventType
                while (ev != XmlPullParser.END_DOCUMENT && totalChars < maxChars) {
                    when (ev) {
                        XmlPullParser.START_TAG -> when (localTag(xpp.name)) {
                            "page" -> if (ext == "odp" && tableDepth == 0) {
                                flushProseBuf(prose, out)
                                if (slideCounter >= 2) maybeEmitPreview(force = true)
                                if (slideCounter > 0) appendPageBreak(out)
                                slideCounter++
                                val pageName = (0 until xpp.attributeCount)
                                    .firstOrNull { xpp.getAttributeName(it).endsWith("name") }
                                    ?.let { xpp.getAttributeValue(it) }
                                    ?.takeIf { it.isNotBlank() }
                                prose.append("# ").append(pageName ?: "Slide $slideCounter")
                            }
                            "table" -> {
                                if (tableDepth == 0) {
                                    flushProseBuf(prose, out)
                                    if (ext == "ods" && out.isNotEmpty()) appendPageBreak(out)
                                    tableRows.clear()
                                    tableTitle = (0 until xpp.attributeCount)
                                        .firstOrNull { xpp.getAttributeName(it).endsWith("name") }
                                        ?.let { xpp.getAttributeValue(it) }
                                }
                                tableDepth++
                            }
                            "table-row" -> if (tableDepth == 1) curRow = ArrayList()
                            "table-cell" -> if (tableDepth == 1) {
                                cellBuf.setLength(0)
                                val rep = (0 until xpp.attributeCount)
                                    .firstOrNull { xpp.getAttributeName(it).endsWith("number-columns-repeated") }
                                    ?.let { xpp.getAttributeValue(it)?.toIntOrNull() }
                                    ?: 1
                                cellRepeat = rep.coerceIn(1, 32)
                            }
                            "h" -> {
                                if (depthPara == 0) {
                                    para.setLength(0)
                                    val lvl = (0 until xpp.attributeCount)
                                        .firstOrNull { xpp.getAttributeName(it).endsWith("outline-level") }
                                        ?.let { xpp.getAttributeValue(it)?.toIntOrNull() }
                                        ?: 1
                                    headingLevel = lvl.coerceIn(1, 3)
                                }
                                depthPara++
                            }
                            "p" -> {
                                if (depthPara == 0) {
                                    para.setLength(0)
                                    headingLevel = 0
                                }
                                depthPara++
                            }
                            "tab" -> if (depthPara > 0) para.append('\t')
                            "line-break" -> if (depthPara > 0) para.append('\n')
                            "s" -> if (depthPara > 0) para.append(' ')
                        }
                        XmlPullParser.TEXT -> if (depthPara > 0) para.append(xpp.text)
                        XmlPullParser.END_TAG -> when (localTag(xpp.name)) {
                            "h", "p" -> {
                                if (depthPara > 0) depthPara--
                                if (depthPara == 0) {
                                    val clean = para.toString().trim()
                                    if (tableDepth > 0) {
                                        if (clean.isNotEmpty()) {
                                            if (cellBuf.isNotEmpty()) cellBuf.append('\n')
                                            cellBuf.append(clean)
                                        }
                                    } else if (clean.isNotEmpty()) {
                                        if (prose.isNotEmpty()) prose.append("\n\n")
                                        if (headingLevel > 0) prose.append("#".repeat(headingLevel)).append(' ')
                                        prose.append(clean)
                                        totalChars += clean.length
                                        if (ext == "odt") maybeEmitPreview()
                                    }
                                }
                            }
                            "table-cell" -> if (tableDepth == 1) {
                                val txt = cellBuf.toString().trim()
                                val r = curRow
                                if (r != null && r.size < 48) {
                                    val count = if (txt.isEmpty()) cellRepeat.coerceAtMost(8) else cellRepeat
                                    repeat(count) {
                                        if (r.size < 48) r.add(txt)
                                    }
                                    totalChars += txt.length
                                }
                            }
                            "table-row" -> if (tableDepth == 1) {
                                curRow?.let { if (tableRows.size < 700) tableRows.add(it) }
                                curRow = null
                                if (!previewSent && ext == "ods" && out.isEmpty() && tableRows.size == PREVIEW_SHEET_ROWS) {
                                    val normPreview = normalizeTableRows(tableRows)
                                    if (normPreview.isNotEmpty()) {
                                        previewSent = true
                                        onPreviewReady?.invoke(
                                            listOf(
                                                DocSearch.DocBlock.Table(
                                                    title = tableTitle,
                                                    rows = normPreview,
                                                    hasHeader = normPreview.size > 1
                                                )
                                            )
                                        )
                                    }
                                }
                            }
                            "table" -> {
                                if (tableDepth > 0) tableDepth--
                                if (tableDepth == 0) {
                                    val norm = normalizeTableRows(tableRows)
                                    if (norm.isNotEmpty()) {
                                        out.add(DocSearch.DocBlock.Table(title = tableTitle, rows = norm, hasHeader = norm.size > 1))
                                        if (ext == "ods") maybeEmitPreview(force = true)
                                        else maybeEmitPreview()
                                    }
                                    tableRows.clear()
                                }
                            }
                        }
                    }
                    ev = xpp.next()
                }
            }
        }
        flushProseBuf(prose, out)
        return out
    }

    private fun extractEpubStructured(
        file: File,
        maxChars: Int,
        onPreviewReady: ((List<DocSearch.DocBlock>) -> Unit)?
    ): List<DocSearch.DocBlock> {
        val out = ArrayList<DocSearch.DocBlock>()
        var totalChars = 0
        var previewSent = onPreviewReady == null
        val tableRegex = Regex("<table\\b[^>]*>([\\s\\S]*?)</table>", RegexOption.IGNORE_CASE)
        val trRegex = Regex("<tr\\b[^>]*>([\\s\\S]*?)</tr>", RegexOption.IGNORE_CASE)
        val cellRegex = Regex("<(th|td)\\b[^>]*>([\\s\\S]*?)</\\1>", RegexOption.IGNORE_CASE)
        val styleScript = Regex("<(script|style|head)\\b[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE)

        fun cleanHtmlFragment(raw: String, preserveHeadings: Boolean): String {
            var s = raw
            if (preserveHeadings) {
                s = s.replace(Regex("<h1\\b[^>]*>", RegexOption.IGNORE_CASE), "\n\n# ")
                    .replace(Regex("<h2\\b[^>]*>", RegexOption.IGNORE_CASE), "\n\n## ")
                    .replace(Regex("<h[3-6]\\b[^>]*>", RegexOption.IGNORE_CASE), "\n\n### ")
                    .replace(Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE), "\n• ")
            }
            return s.replace(Regex("<br\\b[^>]*/?>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("</?(?:p|div|tr|blockquote|section|article)\\b[^>]*>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("<[^>]+>"), "")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
        }

        ZipFile(file).use { zip ->
            val chapters = zip.entries().asSequence()
                .filter { !it.isDirectory && isEpubChapterEntry(it.name) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
                .toList()

            val prose = StringBuilder()
            for ((chIdx, ch) in chapters.withIndex()) {
                if (totalChars >= maxChars) break
                if (prose.isNotEmpty() || out.isNotEmpty()) {
                    flushProseBuf(prose, out)
                    appendPageBreak(out)
                }
                // ZIP entry metadata can be misleading; limit the actual decoded chapter.
                // Reject oversized chapters rather than presenting silently truncated text.
                val chapter = bufferedEntryStream(zip, ch).use { input ->
                    input.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                        BoundedRead.text(reader, 4 * 1024 * 1024)
                    }
                } ?: throw java.io.IOException("EPUB chapter is too large to display safely")
                val raw = chapter.replace(styleScript, "")

                var cursor = 0
                for (m in tableRegex.findAll(raw)) {
                    if (m.range.first > cursor) {
                        val before = cleanHtmlFragment(raw.substring(cursor, m.range.first), true)
                        for (line in before.lines()) {
                            val t = line.trim()
                            if (t.isNotEmpty()) {
                                if (prose.isNotEmpty()) prose.append("\n\n")
                                prose.append(t)
                                totalChars += t.length
                            }
                        }
                    }
                    flushProseBuf(prose, out)

                    val rows = ArrayList<List<String>>()
                    var hasTh = false
                    for (tr in trRegex.findAll(m.groupValues[1])) {
                        val cells = ArrayList<String>()
                        for (c in cellRegex.findAll(tr.groupValues[1])) {
                            if (c.groupValues[1].equals("th", true)) hasTh = true
                            val ct = cleanHtmlFragment(c.groupValues[2], false).trim()
                            cells.add(ct)
                            totalChars += ct.length
                        }
                        if (cells.isNotEmpty()) rows.add(cells)
                    }
                    val norm = normalizeTableRows(rows)
                    if (norm.isNotEmpty()) {
                        out.add(DocSearch.DocBlock.Table(rows = norm, hasHeader = hasTh || norm.size > 1))
                    }
                    cursor = m.range.last + 1
                }

                if (cursor < raw.length) {
                    val tail = cleanHtmlFragment(raw.substring(cursor), true)
                    for (line in tail.lines()) {
                        val t = line.trim()
                        if (t.isNotEmpty()) {
                            if (prose.isNotEmpty()) prose.append("\n\n")
                            prose.append(t)
                            totalChars += t.length
                        }
                    }
                }

                if (!previewSent && chIdx < chapters.lastIndex && (totalChars >= PREVIEW_PROSE_CHARS || chIdx >= 1)) {
                    val snap = snapshotWithLiveProse(out, prose)
                    if (snap != null) {
                        previewSent = true
                        onPreviewReady?.invoke(snap)
                    }
                }
            }
            flushProseBuf(prose, out)
        }
        return out
    }

    private fun extractRtfStructured(file: File, maxChars: Int): List<DocSearch.DocBlock> {
        val raw = extractPlainText(file)
        if (raw.isEmpty()) return emptyList()
        val withMarkers = raw
            .replace(Regex("\\{\\\\\\*\\\\[^{}]+\\}"), "")
            .replace(Regex("\\{\\\\(?:fonttbl|colortbl|stylesheet|info)[^{}]*(?:\\{[^{}]*\\}[^{}]*)*\\}"), "")
            .replace(Regex("\\\\u(-?\\d+)\\??")) { m ->
                val code = m.groupValues[1].toIntOrNull() ?: 32
                val unsigned = if (code < 0) code + 65536 else code
                if (unsigned in 1..0xFFFF) unsigned.toChar().toString() else " "
            }
            .replace(Regex("\\\\'[0-9a-fA-F]{2}")) { m ->
                val code = m.value.substring(2).toIntOrNull(16) ?: 32
                code.toChar().toString()
            }
            .replace(Regex("\\\\page\\b ?"), "\u000C")
            .replace(Regex("\\\\cell\\b ?"), "\u001F")
            .replace(Regex("\\\\row\\b ?"), "\u001E")
            .replace(Regex("\\\\par\\b ?"), "\n\n")
            .replace(Regex("\\\\line\\b ?"), "\n")
            .replace(Regex("\\\\tab\\b ?"), "\t")
            .replace(Regex("\\\\[a-zA-Z]+-?\\d* ?"), "")
            .replace("{", "")
            .replace("}", "")

        val out = ArrayList<DocSearch.DocBlock>()
        val prose = StringBuilder()
        val pendingRows = ArrayList<List<String>>()
        for (chunk in withMarkers.split('\u001E')) {
            if (chunk.contains('\u001F')) {
                val cells = chunk.split('\u001F').dropLastWhile { it.isBlank() }.map { it.trim() }
                if (cells.isNotEmpty()) pendingRows.add(cells)
            } else {
                if (pendingRows.isNotEmpty()) {
                    flushProseBuf(prose, out)
                    val norm = normalizeTableRows(pendingRows)
                    if (norm.isNotEmpty()) out.add(DocSearch.DocBlock.Table(rows = norm, hasHeader = norm.size > 1))
                    pendingRows.clear()
                }
                val pages = chunk.split('\u000C')
                pages.forEachIndexed { pIdx, subPage ->
                    if (pIdx > 0) {
                        flushProseBuf(prose, out)
                        appendPageBreak(out)
                    }
                    val t = subPage.replace(Regex("[ \\t]+\\n"), "\n").replace(Regex("\\n{3,}"), "\n\n").trim()
                    if (t.isNotEmpty()) {
                        if (prose.isNotEmpty()) prose.append("\n\n")
                        prose.append(t)
                    }
                }
            }
            if (prose.length >= maxChars) break
        }
        if (pendingRows.isNotEmpty()) {
            flushProseBuf(prose, out)
            val norm = normalizeTableRows(pendingRows)
            if (norm.isNotEmpty()) out.add(DocSearch.DocBlock.Table(rows = norm, hasHeader = norm.size > 1))
        }
        flushProseBuf(prose, out)
        return out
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

