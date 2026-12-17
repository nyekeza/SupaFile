package com.supafile.app.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.max

/**
 * Zero-dependency PDF text & layout extractor supporting Flate streams, PNG predictors,
 * PDF 1.5 `/ObjStm` object streams, `/ToUnicode` CMaps, `/Encoding` `/Differences`,
 * and `BT..ET` text-positioning operators.
 */
object PdfTextExtractor {

    private const val MAX_TEXT_CHARS = 100_000
    private const val MAX_PDF_SCAN_BYTES = 12 * 1024 * 1024
    private const val MAX_PDF_STREAM_BYTES = 524_288

    // --------------------------------------------------- Fast Byte-Skipping PDF

    private class ParsedCMap(
        val map: Map<Int, String>,
        val codeBytes: Int
    )

    private class ParsedFont(
        val cmap: ParsedCMap?,
        val differences: Map<Int, String>?,
        val isTwoByteHint: Boolean
    )

    private class StreamRecord(
        val objNum: Int,
        val dict: String,
        val dataStart: Int,
        val dataEnd: Int,
        var cachedData: ByteArray? = null
    )

    private val OBJ_START_RE = Regex("(\\d+)\\s+\\d+\\s+obj\\b")
    private val TO_UNICODE_REF_RE = Regex("/ToUnicode\\s+(\\d+)\\s+\\d+\\s+R")
    private val ENCODING_REF_RE = Regex("/Encoding\\s+(\\d+)\\s+\\d+\\s+R")
    private val RESOURCES_REF_RE = Regex("/Resources\\s+(\\d+)\\s+\\d+\\s+R")
    private val PARENT_REF_RE = Regex("/Parent\\s+(\\d+)\\s+\\d+\\s+R")
    private val FONT_DICT_REF_RE = Regex("/Font\\s+(\\d+)\\s+\\d+\\s+R")
    private val FONT_ENTRY_REF_RE = Regex("/([^\\s/<>\\[\\]()]+)\\s+(\\d+)\\s+\\d+\\s+R")
    private val FONT_INLINE_RE = Regex("/([^\\s/<>\\[\\]()]+)\\s*<<")
    private val CONTENTS_SINGLE_RE = Regex("/Contents\\s+(\\d+)\\s+\\d+\\s+R")
    private val CONTENTS_ARRAY_RE = Regex("/Contents\\s*\\[([^\\]]*)\\]")
    private val OBJ_REF_RE = Regex("(\\d+)\\s+\\d+\\s+R")
    private val DIRECT_LENGTH_RE = Regex("/Length\\s+(\\d+)(?!\\s+\\d+\\s+R)\\b")
    private val OBJSTM_N_RE = Regex("/N\\s+(\\d+)")
    private val OBJSTM_FIRST_RE = Regex("/First\\s+(\\d+)")
    private val PREDICTOR_RE = Regex("/Predictor\\s+(\\d+)")
    private val COLUMNS_RE = Regex("/Columns\\s+(\\d+)")
    private val TYPE_PAGE_RE = Regex("/Type\\s*/Page(?![A-Za-z])")
    private val SUBTYPE_FORM_RE = Regex("/Subtype\\s*/Form(?![A-Za-z])")
    private val BFCHAR_HEX_RE = Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>")

    fun extractPdfPagesForViewer(file: File, expectedPages: Int): List<String> {
        if (expectedPages <= 0 || !file.isFile) return emptyList()
        val pages = extractPdfPageListInternal(
            file = file,
            maxScanBytes = 24L * 1024L * 1024L,
            maxTotalChars = 480_000,
            preserveNewlines = true
        ) { false }
        if (pages.isEmpty()) return emptyList()
        if (pages.size == expectedPages) return pages
        return List(expectedPages) { p ->
            val lo = (p * pages.size) / expectedPages
            val hi = maxOf(lo + 1, ((p + 1) * pages.size) / expectedPages)
            pages.subList(lo.coerceAtMost(pages.size), hi.coerceAtMost(pages.size)).joinToString("\n\n")
        }
    }

    fun extractPdfText(file: File, isCancelled: () -> Boolean): String {
        val pages = extractPdfPageListInternal(
            file = file,
            maxScanBytes = MAX_PDF_SCAN_BYTES.toLong(),
            maxTotalChars = MAX_TEXT_CHARS,
            preserveNewlines = false,
            isCancelled = isCancelled
        )
        return pages.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    /** Fast first-page newline-preserving scan (`<= 768 KB`) for 1-tap Rename title suggestions. */
    fun extractFirstPagesForTitle(file: File): String {
        if (!file.isFile) return ""
        val pages = extractPdfPageListInternal(
            file = file,
            maxScanBytes = 768L * 1024L,
            maxTotalChars = 4_000,
            preserveNewlines = true
        ) { false }
        return pages.take(2).joinToString("\n")
    }

    private fun extractPdfPageListInternal(
        file: File,
        maxScanBytes: Long,
        maxTotalChars: Int,
        preserveNewlines: Boolean,
        isCancelled: () -> Boolean
    ): List<String> {
        val scanLen = minOf(file.length(), maxScanBytes).toInt()
        if (scanLen <= 16) return emptyList()
        val bytes = ByteArray(scanLen)
        var readTotal = 0
        FileInputStream(file).use { fis ->
            while (readTotal < scanLen) {
                val r = fis.read(bytes, readTotal, scanLen - readTotal)
                if (r <= 0) break
                readTotal += r
            }
        }
        if (readTotal <= 16 || isCancelled()) return emptyList()
        val rawLatin = String(bytes, 0, readTotal, StandardCharsets.ISO_8859_1)

        val streamsByObj = HashMap<Int, StreamRecord>()
        val allStreams = ArrayList<StreamRecord>()
        val streamByteRanges = ArrayList<IntRange>()
        val objBodies = HashMap<Int, String>()

        // 1. Fast `indexOf` stream locator (jumps straight over megabytes of image/font binary streams!)
        var cursor = 0
        var syntheticStreamId = -1
        while (cursor < readTotal) {
            if (isCancelled()) return emptyList()
            val sIdx = rawLatin.indexOf("stream", cursor)
            if (sIdx < 0) break

            if (sIdx > 0) {
                val prevCh = rawLatin[sIdx - 1]
                if (prevCh.isLetterOrDigit() || prevCh == '/' || prevCh == '_') {
                    cursor = sIdx + 6
                    continue
                }
            }
            var back = sIdx - 1
            while (back >= 0 && rawLatin[back].isWhitespace()) back--
            if (back < 1 || rawLatin[back] != '>' || rawLatin[back - 1] != '>') {
                cursor = sIdx + 6
                continue
            }
            var afterKw = sIdx + 6
            while (afterKw < readTotal && (bytes[afterKw] == ' '.code.toByte() || bytes[afterKw] == '\t'.code.toByte())) {
                afterKw++
            }
            if (afterKw >= readTotal) break
            val eolByte = bytes[afterKw]
            val dataStart = when {
                eolByte == '\r'.code.toByte() && afterKw + 1 < readTotal && bytes[afterKw + 1] == '\n'.code.toByte() -> afterKw + 2
                eolByte == '\n'.code.toByte() || eolByte == '\r'.code.toByte() -> afterKw + 1
                else -> {
                    cursor = sIdx + 6
                    continue
                }
            }

            val searchObjFrom = (sIdx - 1536).coerceAtLeast(0)
            val headerSlice = rawLatin.substring(searchObjFrom, sIdx)
            val lastObjMatch = OBJ_START_RE.findAll(headerSlice).lastOrNull()
            val objNum = lastObjMatch?.groupValues?.get(1)?.toIntOrNull() ?: syntheticStreamId--
            val dictText = if (lastObjMatch != null) {
                headerSlice.substring(lastObjMatch.range.last + 1)
            } else {
                headerSlice
            }

            var endIdx = -1
            val directLen = DIRECT_LENGTH_RE.find(dictText)?.groupValues?.get(1)?.toIntOrNull()
            if (directLen != null && directLen >= 0 && dataStart + directLen <= readTotal) {
                val probeStart = dataStart + directLen
                val probeEnd = (probeStart + 24).coerceAtMost(readTotal)
                val probeIdx = rawLatin.indexOf("endstream", probeStart)
                if (probeIdx in probeStart..probeEnd) {
                    endIdx = probeIdx
                }
            }
            if (endIdx < 0) {
                endIdx = rawLatin.indexOf("endstream", dataStart)
            }
            if (endIdx < 0) break

            var dataEnd = endIdx
            while (dataEnd > dataStart && (bytes[dataEnd - 1] == '\n'.code.toByte() || bytes[dataEnd - 1] == '\r'.code.toByte())) {
                dataEnd--
            }

            val rec = StreamRecord(objNum = objNum, dict = dictText, dataStart = dataStart, dataEnd = dataEnd)
            allStreams.add(rec)
            if (objNum > 0) {
                streamsByObj[objNum] = rec
                objBodies[objNum] = dictText
            }
            streamByteRanges.add(dataStart..(endIdx + 9))
            cursor = endIdx + 9
        }

        // 2. Non-regex `indexOf(" obj")` object scanner that leaps over binary stream ranges in O(1)!
        var objCursor = 0
        var rangeIdx = 0
        while (objCursor < readTotal) {
            while (rangeIdx < streamByteRanges.size && streamByteRanges[rangeIdx].last < objCursor) {
                rangeIdx++
            }
            if (rangeIdx < streamByteRanges.size && objCursor in streamByteRanges[rangeIdx]) {
                objCursor = streamByteRanges[rangeIdx].last + 1
                continue
            }
            val objKw = rawLatin.indexOf(" obj", objCursor)
            if (objKw < 0) break
            while (rangeIdx < streamByteRanges.size && streamByteRanges[rangeIdx].last < objKw) {
                rangeIdx++
            }
            if (rangeIdx < streamByteRanges.size && objKw in streamByteRanges[rangeIdx]) {
                objCursor = streamByteRanges[rangeIdx].last + 1
                continue
            }
            val afterObj = objKw + 4
            if (afterObj < readTotal && rawLatin[afterObj].isLetterOrDigit()) {
                objCursor = afterObj
                continue
            }
            // Parse `<objNum> <genNum>` immediately preceding ` obj`
            var p = objKw - 1
            while (p >= 0 && (rawLatin[p] == ' ' || rawLatin[p] == '\t')) p--
            val genEnd = p + 1
            while (p >= 0 && rawLatin[p].isDigit()) p--
            if (p + 1 < genEnd && p >= 0 && rawLatin[p].isWhitespace()) {
                while (p >= 0 && rawLatin[p].isWhitespace()) p--
                val idEnd = p + 1
                while (p >= 0 && rawLatin[p].isDigit()) p--
                val idStart = p + 1
                if (idStart < idEnd && (p < 0 || !rawLatin[p].isLetterOrDigit())) {
                    val parsedId = rawLatin.substring(idStart, idEnd).toIntOrNull()
                    if (parsedId != null && !objBodies.containsKey(parsedId)) {
                        val endObj = rawLatin.indexOf("endobj", afterObj)
                        val bodyEnd = if (endObj > afterObj) minOf(endObj, afterObj + 8192) else minOf(readTotal, afterObj + 4096)
                        objBodies[parsedId] = rawLatin.substring(afterObj, bodyEnd)
                        objCursor = bodyEnd
                        continue
                    }
                }
            }
            objCursor = afterObj
        }

        fun decodeStream(rec: StreamRecord): ByteArray? {
            rec.cachedData?.let { return it }
            val len = rec.dataEnd - rec.dataStart
            if (len <= 0 || len > MAX_PDF_STREAM_BYTES) return null
            val d = rec.dict
            if (d.contains("/Subtype /Image") || d.contains("/Subtype/Image") ||
                d.contains("/FontFile") || d.contains("/Metadata") ||
                d.contains("/Type /XRef") || d.contains("/Type/XRef")
            ) {
                return null
            }
            val isFlate = d.contains("/FlateDecode") || d.contains("/Fl")
            var decoded = if (isFlate) {
                inflatePdfStream(bytes, rec.dataStart, len)
            } else {
                bytes.copyOfRange(rec.dataStart, rec.dataEnd)
            }
            if (decoded != null && isFlate) {
                val pred = PREDICTOR_RE.find(d)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                if (pred >= 10) {
                    val cols = COLUMNS_RE.find(d)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    decoded = unapplyPngPredictor(decoded, cols)
                }
            }
            rec.cachedData = decoded
            return decoded
        }

        // 3. Unpack PDF 1.5+ `/ObjStm` compressed object streams
        for (rec in allStreams) {
            if (isCancelled()) return emptyList()
            if (rec.dict.contains("/ObjStm")) {
                val data = decodeStream(rec) ?: continue
                val nCount = OBJSTM_N_RE.find(rec.dict)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val firstOff = OBJSTM_FIRST_RE.find(rec.dict)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (firstOff <= 0 || firstOff >= data.size || nCount <= 0) continue
                val text = String(data, StandardCharsets.ISO_8859_1)
                val headerTokens = text.substring(0, firstOff).trim().split(Regex("\\s+"))
                val pairs = ArrayList<Pair<Int, Int>>(nCount)
                var ti = 0
                while (ti + 1 < headerTokens.size && pairs.size < nCount) {
                    val subObj = headerTokens[ti].toIntOrNull()
                    val relOff = headerTokens[ti + 1].toIntOrNull()
                    if (subObj != null && relOff != null && firstOff + relOff < text.length) {
                        pairs.add(subObj to (firstOff + relOff))
                    }
                    ti += 2
                }
                for (pi in pairs.indices) {
                    val (subObj, absStart) = pairs[pi]
                    val absEnd = if (pi + 1 < pairs.size) pairs[pi + 1].second else text.length
                    if (absEnd > absStart && !objBodies.containsKey(subObj)) {
                        objBodies[subObj] = text.substring(absStart, absEnd)
                    }
                }
            }
        }

        // 4. Parse `/ToUnicode` CMap streams per font object
        val cmapsByObj = HashMap<Int, ParsedCMap>()
        for (rec in allStreams) {
            if (isCancelled()) return emptyList()
            if (rec.dict.contains("/ObjStm")) continue
            val data = decodeStream(rec) ?: continue
            val latin = String(data, StandardCharsets.ISO_8859_1)
            if (latin.contains("beginbfchar") || latin.contains("beginbfrange")) {
                val parsed = parseCMapStream(latin)
                if (parsed.map.isNotEmpty()) {
                    cmapsByObj[rec.objNum] = parsed
                }
            }
        }

        // 5. Build per-font decoders
        val fontsByObj = HashMap<Int, ParsedFont>()

        fun buildFontFromBody(body: String): ParsedFont {
            val toUniObj = TO_UNICODE_REF_RE.find(body)?.groupValues?.get(1)?.toIntOrNull()
            val cmap = if (toUniObj != null) {
                cmapsByObj[toUniObj] ?: streamsByObj[toUniObj]?.let { sr ->
                    decodeStream(sr)?.let { d ->
                        parseCMapStream(String(d, StandardCharsets.ISO_8859_1)).takeIf { it.map.isNotEmpty() }
                            ?.also { cmapsByObj[toUniObj] = it }
                    }
                }
            } else null

            val encObj = ENCODING_REF_RE.find(body)?.groupValues?.get(1)?.toIntOrNull()
            val encText = if (encObj != null) objBodies[encObj] ?: body else body
            val diffs = parseEncodingDifferences(encText)
            val twoByte = body.contains("/Identity-H") || body.contains("/Identity-V") || body.contains("/Type0")
            return ParsedFont(cmap = cmap, differences = diffs, isTwoByteHint = twoByte)
        }

        fun resolveFont(fontObj: Int): ParsedFont? {
            fontsByObj[fontObj]?.let { return it }
            val body = objBodies[fontObj] ?: return null
            return buildFontFromBody(body).also { fontsByObj[fontObj] = it }
        }

        fun parseFontEntriesFromInner(inner: String, map: MutableMap<String, ParsedFont>) {
            for (m in FONT_ENTRY_REF_RE.findAll(inner)) {
                val tag = m.groupValues[1]
                val fObj = m.groupValues[2].toIntOrNull() ?: continue
                if (tag != "ToUnicode" && tag != "Encoding" && tag != "FontDescriptor" && tag != "BaseFont") {
                    resolveFont(fObj)?.let { map[tag] = it }
                }
            }
            for (m in FONT_INLINE_RE.findAll(inner)) {
                val tag = m.groupValues[1]
                if (map.containsKey(tag) || tag == "Font" || tag == "Encoding") continue
                val subOpen = inner.indexOf("<<", m.range.first)
                if (subOpen >= 0) {
                    val subDict = extractBalancedDict(inner, subOpen)
                    if (subDict.contains("/ToUnicode") || subDict.contains("/Differences") || subDict.contains("/Subtype")) {
                        map[tag] = buildFontFromBody(subDict)
                    }
                }
            }
        }

        fun extractFontMapFromDict(dictText: String): Map<String, ParsedFont> {
            val map = HashMap<String, ParsedFont>()
            val fontDictObj = FONT_DICT_REF_RE.find(dictText)?.groupValues?.get(1)?.toIntOrNull()
            if (fontDictObj != null) {
                objBodies[fontDictObj]?.let { fb -> parseFontEntriesFromInner(fb, map) }
            }
            var searchIdx = 0
            while (true) {
                val fPos = dictText.indexOf("/Font", searchIdx)
                if (fPos < 0) break
                val afterFont = fPos + 5
                if (afterFont < dictText.length && dictText[afterFont].isLetter()) {
                    searchIdx = afterFont
                    continue
                }
                val openDict = dictText.indexOf("<<", afterFont)
                if (openDict < 0 || openDict > afterFont + 24) {
                    searchIdx = afterFont
                    continue
                }
                val inner = extractBalancedDict(dictText, openDict)
                parseFontEntriesFromInner(inner, map)
                searchIdx = openDict + inner.length
            }
            return map
        }

        val globalFonts = HashMap<String, ParsedFont>()
        for ((_, body) in objBodies) {
            if (body.contains("/Font")) {
                for ((tag, pf) in extractFontMapFromDict(body)) {
                    globalFonts.putIfAbsent(tag, pf)
                }
            }
        }

        fun resolvePageFonts(pageObj: Int): Map<String, ParsedFont> {
            val merged = HashMap<String, ParsedFont>()
            var curObj: Int? = pageObj
            var hops = 0
            while (curObj != null && hops < 6) {
                hops++
                val body = objBodies[curObj] ?: break
                val resObj = RESOURCES_REF_RE.find(body)?.groupValues?.get(1)?.toIntOrNull()
                if (resObj != null) {
                    objBodies[resObj]?.let { rb ->
                        for ((k, v) in extractFontMapFromDict(rb)) merged.putIfAbsent(k, v)
                    }
                }
                for ((k, v) in extractFontMapFromDict(body)) merged.putIfAbsent(k, v)
                curObj = PARENT_REF_RE.find(body)?.groupValues?.get(1)?.toIntOrNull()
            }
            return merged
        }

        // 6. Execute page content streams up to maxTotalChars
        val pagesOut = ArrayList<String>()
        var totalChars = 0
        val consumedStreams = HashSet<Int>()
        val allCmapsList = cmapsByObj.values.toList()

        fun normalizePage(sb: StringBuilder): String =
            if (preserveNewlines) {
                sb.toString()
                    .replace(Regex("[ \\t]+\\n"), "\n")
                    .replace(Regex("\\n{3,}"), "\n\n")
                    .replace(Regex("[ \\t]{2,}"), " ")
                    .trim()
            } else {
                sb.toString().replace(Regex("\\s+"), " ").trim()
            }

        val pageObjIds = objBodies.entries
            .filter { (_, b) -> TYPE_PAGE_RE.containsMatchIn(b) }
            .map { it.key }
            .sorted()

        for (pageObj in pageObjIds) {
            if (isCancelled() || totalChars >= maxTotalChars) break
            val body = objBodies[pageObj] ?: continue
            val contentIds = ArrayList<Int>()
            val arrMatch = CONTENTS_ARRAY_RE.find(body)
            if (arrMatch != null) {
                for (rm in OBJ_REF_RE.findAll(arrMatch.groupValues[1])) {
                    rm.groupValues[1].toIntOrNull()?.let { contentIds.add(it) }
                }
            } else {
                CONTENTS_SINGLE_RE.find(body)?.groupValues?.get(1)?.toIntOrNull()?.let { contentIds.add(it) }
            }
            if (contentIds.isEmpty()) continue
            val pageFonts = resolvePageFonts(pageObj)
            val pageBuf = StringBuilder()

            for (cid in contentIds) {
                if (totalChars + pageBuf.length >= maxTotalChars) break
                val rec = streamsByObj[cid] ?: continue
                consumedStreams.add(rec.objNum)
                val data = decodeStream(rec) ?: continue
                parsePdfTextOperators(data, pageBuf, maxTotalChars - totalChars, pageFonts, globalFonts, allCmapsList)
                if (pageBuf.isNotEmpty() && pageBuf.last() != '\n' && pageBuf.last() != ' ') {
                    pageBuf.append(if (preserveNewlines) '\n' else ' ')
                }
            }
            val cleanPage = normalizePage(pageBuf)
            pagesOut.add(cleanPage)
            totalChars += cleanPage.length
        }

        for (rec in allStreams) {
            if (isCancelled() || totalChars >= maxTotalChars) break
            if (rec.objNum in consumedStreams || rec.objNum in cmapsByObj || rec.dict.contains("/ObjStm")) continue
            val data = decodeStream(rec) ?: continue
            val latin = String(data, StandardCharsets.ISO_8859_1)
            val isForm = SUBTYPE_FORM_RE.containsMatchIn(rec.dict)
            val looksLikeContent = (latin.contains("BT") && latin.contains("ET")) ||
                (isForm && (latin.contains("Tj") || latin.contains("TJ")))
            if (looksLikeContent) {
                val formFonts = if (rec.objNum > 0) resolvePageFonts(rec.objNum) else emptyMap()
                val streamBuf = StringBuilder()
                parsePdfTextOperators(data, streamBuf, maxTotalChars - totalChars, formFonts, globalFonts, allCmapsList)
                val clean = normalizePage(streamBuf)
                if (clean.isNotEmpty()) {
                    pagesOut.add(clean)
                    totalChars += clean.length
                }
            }
        }

        return pagesOut
    }

    private fun extractBalancedDict(text: String, openIdx: Int): String {
        var i = openIdx
        var depth = 0
        val n = text.length
        while (i + 1 < n) {
            if (text[i] == '<' && text[i + 1] == '<') {
                depth++
                i += 2
            } else if (text[i] == '>' && text[i + 1] == '>') {
                depth--
                i += 2
                if (depth <= 0) return text.substring(openIdx, i)
            } else {
                i++
            }
        }
        return text.substring(openIdx)
    }

    private fun parseEncodingDifferences(encText: String): Map<Int, String>? {
        val dIdx = encText.indexOf("/Differences")
        if (dIdx < 0) return null
        val openBr = encText.indexOf('[', dIdx + 12)
        if (openBr < 0) return null
        val closeBr = encText.indexOf(']', openBr + 1)
        if (closeBr < 0) return null
        val body = encText.substring(openBr + 1, closeBr)
        val map = HashMap<Int, String>()
        var code = 0
        var i = 0
        val n = body.length
        while (i < n) {
            while (i < n && body[i].isWhitespace()) i++
            if (i >= n) break
            if (body[i] == '/') {
                i++
                val start = i
                while (i < n && !body[i].isWhitespace() && body[i] != '/' && body[i] != ']') i++
                val glyphName = body.substring(start, i)
                glyphNameToUnicode(glyphName)?.let { map[code] = it }
                code++
            } else if (body[i].isDigit()) {
                val start = i
                while (i < n && body[i].isDigit()) i++
                body.substring(start, i).toIntOrNull()?.let { code = it }
            } else {
                i++
            }
        }
        return map.takeIf { it.isNotEmpty() }
    }

    private fun glyphNameToUnicode(name: String): String? {
        if (name.length == 1 && name[0].code in 33..126) return name
        return when (name) {
            "space", "nbspace" -> " "
            "fi" -> "fi"
            "fl" -> "fl"
            "ff" -> "ff"
            "ffi" -> "ffi"
            "ffl" -> "ffl"
            "hyphen", "minus", "endash", "emdash", "softhyphen" -> "-"
            "period" -> "."
            "comma" -> ","
            "colon" -> ":"
            "semicolon" -> ";"
            "exclamation", "exclam" -> "!"
            "question" -> "?"
            "slash", "fraction" -> "/"
            "parenleft" -> "("
            "parenright" -> ")"
            "bracketleft" -> "["
            "bracketright" -> "]"
            "braceleft" -> "{"
            "braceright" -> "}"
            "quoteleft", "quoteright", "quotesingle" -> "'"
            "quotedblleft", "quotedblright", "quotedbl" -> "\""
            "ampersand" -> "&"
            "at" -> "@"
            "numbersign" -> "#"
            "dollar" -> "$"
            "percent" -> "%"
            "asterisk" -> "*"
            "plus" -> "+"
            "equal" -> "="
            "underscore" -> "_"
            "zero" -> "0"
            "one" -> "1"
            "two" -> "2"
            "three" -> "3"
            "four" -> "4"
            "five" -> "5"
            "six" -> "6"
            "seven" -> "7"
            "eight" -> "8"
            "nine" -> "9"
            else -> {
                if (name.startsWith("uni") && name.length >= 7) {
                    val sb = StringBuilder()
                    var k = 3
                    while (k + 4 <= name.length) {
                        val cp = name.substring(k, k + 4).toIntOrNull(16) ?: break
                        sb.append(cp.toChar())
                        k += 4
                    }
                    sb.toString().takeIf { it.isNotEmpty() }
                } else if (name.startsWith("u") && name.length in 5..7) {
                    name.substring(1).toIntOrNull(16)?.let { safeCodePointString(it) }
                } else null
            }
        }
    }

    private fun parseCMapStream(cmap: String): ParsedCMap {
        val outMap = HashMap<Int, String>()
        var twoByteCount = 0
        var oneByteCount = 0

        var pos = 0
        while (true) {
            val s = cmap.indexOf("beginbfchar", pos)
            if (s < 0) break
            val e = cmap.indexOf("endbfchar", s + 11)
            if (e < 0) break
            val block = cmap.substring(s + 11, e)
            for (m in BFCHAR_HEX_RE.findAll(block)) {
                val srcHex = m.groupValues[1]
                val dstHex = m.groupValues[2]
                if (srcHex.length >= 4) twoByteCount++ else oneByteCount++
                val code = srcHex.toIntOrNull(16) ?: continue
                val str = decodeCmapHexTarget(dstHex)
                if (str.isNotEmpty()) outMap[code] = str
            }
            pos = e + 9
        }

        pos = 0
        while (true) {
            val s = cmap.indexOf("beginbfrange", pos)
            if (s < 0) break
            val e = cmap.indexOf("endbfrange", s + 12)
            if (e < 0) break
            parseBfRangeBlock(cmap.substring(s + 12, e), outMap) { hexLen ->
                if (hexLen >= 4) twoByteCount++ else oneByteCount++
            }
            pos = e + 10
        }

        val width = if (twoByteCount >= oneByteCount && twoByteCount > 0) 2 else 1
        return ParsedCMap(outMap, width)
    }

    private fun parseBfRangeBlock(
        block: String,
        outMap: MutableMap<Int, String>,
        onSrcHexLen: (Int) -> Unit
    ) {
        var i = 0
        val n = block.length

        fun nextHexToken(): String? {
            while (i < n && block[i].isWhitespace()) i++
            if (i >= n || block[i] != '<') return null
            i++
            val start = i
            while (i < n && block[i] != '>') i++
            val hex = block.substring(start, i).trim()
            if (i < n && block[i] == '>') i++
            return hex
        }

        while (i < n) {
            while (i < n && block[i].isWhitespace()) i++
            if (i >= n) break
            if (block[i] != '<') {
                i++
                continue
            }
            val loHex = nextHexToken() ?: break
            val hiHex = nextHexToken() ?: break
            onSrcHexLen(loHex.length)
            val lo = loHex.toIntOrNull(16) ?: continue
            val hi = hiHex.toIntOrNull(16) ?: continue
            while (i < n && block[i].isWhitespace()) i++
            if (i >= n) break

            if (block[i] == '[') {
                i++
                var cur = lo
                while (i < n && block[i] != ']') {
                    while (i < n && block[i].isWhitespace()) i++
                    if (i < n && block[i] == ']') break
                    if (block[i] == '<') {
                        val dstHex = nextHexToken() ?: break
                        if (cur <= hi && (cur - lo) <= 1024) {
                            val str = decodeCmapHexTarget(dstHex)
                            if (str.isNotEmpty()) outMap[cur] = str
                        }
                        cur++
                    } else {
                        i++
                    }
                }
                if (i < n && block[i] == ']') i++
            } else if (block[i] == '<') {
                val baseHex = nextHexToken() ?: break
                val baseStr = decodeCmapHexTarget(baseHex)
                if (baseStr.isNotEmpty() && hi >= lo && (hi - lo) <= 1024) {
                    val prefix = baseStr.substring(0, baseStr.length - 1)
                    val lastChar = baseStr.last().code
                    for (offset in 0..(hi - lo)) {
                        val nextCode = lastChar + offset
                        if (nextCode in 1..0xFFFF) {
                            outMap[lo + offset] = prefix + nextCode.toChar()
                        }
                    }
                }
            } else {
                i++
            }
        }
    }

    private fun decodeCmapHexTarget(hex: String): String {
        val clean = hex.replace(Regex("\\s+"), "")
        if (clean.isEmpty()) return ""
        val padded = if (clean.length % 2 == 1) "0$clean" else clean
        val bytes = ByteArray(padded.length / 2)
        for (i in bytes.indices) {
            bytes[i] = (padded.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: 0).toByte()
        }
        return if (bytes.size >= 2 && bytes.size % 2 == 0) {
            String(bytes, StandardCharsets.UTF_16BE).replace("\u0000", "")
        } else {
            String(bytes, StandardCharsets.ISO_8859_1).replace("\u0000", "")
        }
    }

    private fun inflatePdfStream(src: ByteArray, offset: Int, length: Int): ByteArray? {
        for (nowrap in booleanArrayOf(false, true)) {
            val inf = Inflater(nowrap)
            try {
                inf.setInput(src, offset, length)
                val bos = ByteArrayOutputStream(minOf(length * 3, 131_072))
                val buf = ByteArray(8192)
                var total = 0
                while (!inf.finished() && total < 1_500_000) {
                    val n = inf.inflate(buf)
                    if (n <= 0) break
                    bos.write(buf, 0, n)
                    total += n
                }
                if (bos.size() > 0) return bos.toByteArray()
            } catch (_: Exception) {
            } finally {
                inf.end()
            }
        }
        return null
    }

    private fun unapplyPngPredictor(data: ByteArray, columns: Int): ByteArray {
        val stride = columns.coerceAtLeast(1) + 1
        if (data.size < stride) return data
        val rows = data.size / stride
        val out = ByteArray(rows * columns)
        val prev = ByteArray(columns)
        var inOff = 0
        var outOff = 0
        for (r in 0 until rows) {
            val filter = data[inOff].toInt() and 0xFF
            inOff++
            for (c in 0 until columns) {
                val raw = data[inOff + c].toInt() and 0xFF
                val left = if (c > 0) out[outOff + c - 1].toInt() and 0xFF else 0
                val up = prev[c].toInt() and 0xFF
                val v = when (filter) {
                    1 -> (raw + left) and 0xFF
                    2 -> (raw + up) and 0xFF
                    3 -> (raw + ((left + up) ushr 1)) and 0xFF
                    else -> raw
                }
                out[outOff + c] = v.toByte()
                prev[c] = v.toByte()
            }
            inOff += columns
            outOff += columns
        }
        return out
    }

    private fun parsePdfTextOperators(
        stream: ByteArray,
        out: StringBuilder,
        cap: Int,
        pageFonts: Map<String, ParsedFont>,
        globalFonts: Map<String, ParsedFont>,
        fallbackCmaps: List<ParsedCMap>
    ) {
        val s = String(stream, StandardCharsets.ISO_8859_1)
        var i = 0
        val n = s.length
        var inArray = false

        var currentFont: ParsedFont? = null
        var lastSlashName: String? = null
        var fontSize = 11.0
        var hasTmPos = false
        var lastTmX = 0.0
        var lastTmY = 0.0
        var charsSinceMove = 0

        val numStack = DoubleArray(8)
        var numCount = 0
        fun pushNum(v: Double) {
            if (numCount < numStack.size) {
                numStack[numCount++] = v
            } else {
                System.arraycopy(numStack, 1, numStack, 0, numStack.size - 1)
                numStack[numStack.size - 1] = v
            }
        }

        fun ensureSpace() {
            if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
        }

        while (i < n && out.length < cap) {
            val c = s[i]
            when {
                c == '%' -> {
                    while (i < n && s[i] != '\n' && s[i] != '\r') i++
                }
                c == '[' -> {
                    inArray = true
                    i++
                }
                c == ']' -> {
                    inArray = false
                    i++
                }
                c == '/' -> {
                    i++
                    val start = i
                    while (i < n && !s[i].isWhitespace() &&
                        s[i] != '/' && s[i] != '(' && s[i] != '<' && s[i] != '[' && s[i] != ']'
                    ) {
                        i++
                    }
                    lastSlashName = s.substring(start, i)
                }
                c == '(' -> {
                    i++
                    var depth = 1
                    val lit = ByteArrayOutputStream(64)
                    while (i < n && depth > 0) {
                        val ch = s[i]
                        if (ch == '\\' && i + 1 < n) {
                            i++
                            val esc = s[i]
                            when (esc) {
                                'n' -> lit.write('\n'.code)
                                'r' -> lit.write('\r'.code)
                                't' -> lit.write('\t'.code)
                                'b' -> lit.write('\b'.code)
                                'f' -> lit.write(12)
                                '(', ')', '\\' -> lit.write(esc.code)
                                '\r' -> if (i + 1 < n && s[i + 1] == '\n') i++
                                '\n' -> { /* line continuation */ }
                                in '0'..'7' -> {
                                    var oct = esc - '0'
                                    var count = 1
                                    while (count < 3 && i + 1 < n && s[i + 1] in '0'..'7') {
                                        i++
                                        oct = (oct shl 3) + (s[i] - '0')
                                        count++
                                    }
                                    lit.write(oct and 0xFF)
                                }
                                else -> lit.write(esc.code and 0xFF)
                            }
                        } else if (ch == '(') {
                            depth++
                            lit.write('('.code)
                        } else if (ch == ')') {
                            depth--
                            if (depth > 0) lit.write(')'.code)
                        } else {
                            lit.write(ch.code and 0xFF)
                        }
                        i++
                    }
                    val before = out.length
                    appendDecodedPdfBytes(lit.toByteArray(), out, currentFont, fallbackCmaps)
                    charsSinceMove += (out.length - before).coerceAtLeast(0)
                }
                c == '<' -> {
                    if (i + 1 < n && s[i + 1] == '<') {
                        i += 2
                    } else {
                        i++
                        val hex = ByteArrayOutputStream(64)
                        var hi = -1
                        while (i < n && s[i] != '>') {
                            val d = Character.digit(s[i], 16)
                            if (d >= 0) {
                                if (hi < 0) hi = d else {
                                    hex.write((hi shl 4) or d)
                                    hi = -1
                                }
                            }
                            i++
                        }
                        if (hi >= 0) hex.write(hi shl 4)
                        if (i < n && s[i] == '>') i++
                        val before = out.length
                        appendDecodedPdfBytes(hex.toByteArray(), out, currentFont, fallbackCmaps)
                        charsSinceMove += (out.length - before).coerceAtLeast(0)
                    }
                }
                c == '-' || c == '+' || c == '.' || c in '0'..'9' -> {
                    val start = i
                    if (c == '-' || c == '+') i++
                    var hasDigit = false
                    while (i < n && (s[i] in '0'..'9' || s[i] == '.')) {
                        if (s[i] in '0'..'9') hasDigit = true
                        i++
                    }
                    if (hasDigit) {
                        val v = s.substring(start, i).toDoubleOrNull()
                        if (v != null) {
                            if (inArray) {
                                if (v <= -100.0) ensureSpace()
                            } else {
                                pushNum(v)
                            }
                        }
                    } else if (i == start) {
                        i++
                    }
                }
                c.isLetter() || c == '\'' || c == '"' || c == '*' -> {
                    val start = i
                    i++
                    while (i < n && (s[i].isLetterOrDigit() || s[i] == '*' || s[i] == '_')) i++
                    val op = s.substring(start, i)
                    when (op) {
                        "Tf" -> {
                            val tag = lastSlashName
                            if (tag != null) {
                                currentFont = pageFonts[tag] ?: globalFonts[tag]
                            }
                            if (numCount >= 1) {
                                val sz = abs(numStack[numCount - 1])
                                if (sz > 0.1) fontSize = sz
                            }
                            numCount = 0
                        }
                        "Td", "TD" -> {
                            if (numCount >= 2) {
                                val tx = numStack[numCount - 2]
                                val ty = numStack[numCount - 1]
                                val expectedEnd = charsSinceMove * fontSize * 0.45
                                if (abs(ty) > fontSize * 0.22 || tx < -fontSize * 0.3 ||
                                    (charsSinceMove > 0 && tx - expectedEnd > fontSize * 0.18)
                                ) {
                                    ensureSpace()
                                }
                                if (hasTmPos) {
                                    lastTmX += tx
                                    lastTmY += ty
                                }
                            } else {
                                ensureSpace()
                            }
                            charsSinceMove = 0
                            numCount = 0
                        }
                        "Tm" -> {
                            if (numCount >= 6) {
                                val a = abs(numStack[numCount - 6])
                                val d = abs(numStack[numCount - 3])
                                val e = numStack[numCount - 2]
                                val f = numStack[numCount - 1]
                                val effSize = max(max(a, d), fontSize).coerceAtLeast(1.0)
                                if (hasTmPos) {
                                    val expectedEndX = lastTmX + charsSinceMove * effSize * 0.45
                                    if (abs(f - lastTmY) > effSize * 0.22 ||
                                        e < lastTmX - effSize * 0.3 ||
                                        (charsSinceMove > 0 && e - expectedEndX > effSize * 0.18)
                                    ) {
                                        ensureSpace()
                                    }
                                }
                                hasTmPos = true
                                lastTmX = e
                                lastTmY = f
                            } else {
                                ensureSpace()
                            }
                            charsSinceMove = 0
                            numCount = 0
                        }
                        "BT" -> {
                            hasTmPos = false
                            charsSinceMove = 0
                            numCount = 0
                        }
                        "T*", "ET", "'", "\"" -> {
                            ensureSpace()
                            charsSinceMove = 0
                            numCount = 0
                        }
                        else -> {
                            numCount = 0
                        }
                    }
                }
                else -> i++
            }
        }
    }

    private fun appendDecodedPdfBytes(
        raw: ByteArray,
        out: StringBuilder,
        font: ParsedFont?,
        fallbackCmaps: List<ParsedCMap>
    ) {
        if (raw.isEmpty()) return

        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            out.append(String(raw, 2, raw.size - 2, StandardCharsets.UTF_16BE).replace("\u0000", ""))
            return
        }

        val cmap = font?.cmap
        if (cmap != null && cmap.map.isNotEmpty()) {
            val tmp = StringBuilder(raw.size)
            val hits = countAndDecodeCmap(raw, tmp, cmap, strictTwoByte = font.isTwoByteHint)
            if (hits > 0 && tmp.isNotEmpty()) {
                out.append(tmp)
                return
            }
        }

        val diffs = font?.differences
        if (diffs != null && diffs.isNotEmpty()) {
            for (b in raw) {
                val u = b.toInt() and 0xFF
                val mapped = diffs[u]
                if (mapped != null) {
                    out.append(mapped)
                } else if (u == 9 || u == 10 || u == 13 || u in 32..126 || u >= 160) {
                    out.append(u.toChar())
                }
            }
            return
        }

        val hasNulBytes = raw.any { it == 0.toByte() }
        if ((hasNulBytes || font?.isTwoByteHint == true) && fallbackCmaps.isNotEmpty()) {
            var bestText: String? = null
            var bestHits = 0
            for (cand in fallbackCmaps) {
                val tmp = StringBuilder(raw.size)
                val hits = countAndDecodeCmap(raw, tmp, cand)
                if (hits > bestHits) {
                    bestHits = hits
                    bestText = tmp.toString()
                }
            }
            if (bestHits > 0 && bestText != null) {
                out.append(bestText)
                return
            }
        }

        for (b in raw) {
            val u = b.toInt() and 0xFF
            if (u == 9 || u == 10 || u == 13 || u in 32..126 || u >= 160) {
                out.append(u.toChar())
            }
        }
    }

    private fun countAndDecodeCmap(
        raw: ByteArray,
        out: StringBuilder,
        cmap: ParsedCMap,
        strictTwoByte: Boolean = false
    ): Int {
        if ((cmap.codeBytes == 2 || strictTwoByte) && raw.size >= 2 && raw.size % 2 == 0) {
            var hits = 0
            var idx = 0
            while (idx + 1 < raw.size) {
                val code = ((raw[idx].toInt() and 0xFF) shl 8) or (raw[idx + 1].toInt() and 0xFF)
                val mapped = cmap.map[code]
                if (mapped != null) {
                    out.append(mapped)
                    hits++
                } else if (!strictTwoByte && code in 32..126) {
                    out.append(code.toChar())
                }
                idx += 2
            }
            if (hits > 0 || strictTwoByte) return hits
        }
        var hits1 = 0
        out.setLength(0)
        for (b in raw) {
            val code = b.toInt() and 0xFF
            val mapped = cmap.map[code]
            if (mapped != null) {
                out.append(mapped)
                hits1++
            } else if (code in 32..126) {
                out.append(code.toChar())
            }
        }
        return hits1
    }

    private fun safeCodePointString(cp: Int): String =
        if (cp in 1..0x10FFFF) String(Character.toChars(cp)) else " "
}

