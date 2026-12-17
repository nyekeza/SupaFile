package com.supafile.app.engine

import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Extracts up to 3 clean, human-readable filename suggestions when renaming documents or
 * cryptically named files (`DOC-20261206-WA0019.pdf`, `IMG-20261206-WA0004.jpg`, `Screenshot_...`).
 */
object SmartFileNamer {

    private const val MAX_SUGGESTIONS = 3
    private const val MAX_CANDIDATE_CHARS = 48

    private val PRESERVED_ACRONYMS = setOf(
        "ID", "CV", "HR", "IT", "AI", "UI", "UX", "QA", "PR", "PO", "NDA", "SLA", "MOU",
        "PDF", "JPG", "PNG", "ZIP", "APK", "USB", "PIN", "OTP", "TIN", "VAT", "TAX",
        "USD", "EUR", "GBP", "MWK", "ZAR", "KES", "NGN", "INR", "II", "III", "IV"
    )

    private val GENERIC_DOC_TITLES = setOf(
        "untitled", "document", "document1", "doc1", "presentation", "presentation1",
        "book1", "workbook", "sheet1", "slide 1", "microsoft word", "powerpoint presentation",
        "confidential", "draft", "original", "copy", "page 1", "scan", "scanned document"
    )

    private val SCANNER_WATERMARK_RE = Regex(
        "(?i)\\b(camscanner|tapscanner|adobe scan|clear scanner|vflat|microsoft lens|wps office)\\b"
    )
    private val URL_OR_EMAIL_RE = Regex("(?i)(https?://|www\\.|\\S+@\\S+\\.[a-z]{2,})")
    private val PAGE_INDICATOR_RE = Regex("(?i)^(?:page\\s*)?\\d+\\s*(?:of|/)\\s*\\d+$|^-+\\s*\\d+\\s*-+$")
    private val CRYPTIC_WA_RE = Regex("(?i)^(DOC|IMG|VID|AUD|PTT|STK)-(\\d{8})-WA\\d+.*$")
    private val CRYPTIC_SCREENSHOT_RE = Regex("(?i)^Screenshot[_-](\\d{4})[-_]?(\\d{2})[-_]?(\\d{2})(?:[_-]\\d{4,6})?(?:[_-]([A-Za-z0-9 ._-]+))?$")
    private val CRYPTIC_CAM_RE = Regex("(?i)^(PXL|IMG|VID|DSC|MVIMG|SCAN|DOC)[_-](\\d{4})(\\d{2})(\\d{2}).*$")
    private val CRYPTIC_WA_VERBOSE_RE = Regex("(?i)^WhatsApp\\s+(Image|Video|Audio|Document)\\s+(\\d{4})-(\\d{2})-(\\d{2}).*$")
    private val CRYPTIC_EPOCH_OR_HASH_RE = Regex("^(?:\\d{10,17}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}|[0-9a-fA-F]{16,64})$")
    private val EMBEDDED_YMD_RE = Regex("(20\\d{2})[-_]?([01]\\d)[-_]?([0-3]\\d)")
    private val XML_DC_TITLE_RE = Regex("<(?:dc:)?title[^>]*>([^<]+)</(?:dc:)?title>", RegexOption.IGNORE_CASE)

    /** Returns up to 3 collision-free filename stem suggestions (without extension) for [item]. */
    fun suggestNames(item: FileItem, parentDir: File?): List<String> {
        if (item.isDirectory || item.path.startsWith("archive://")) return emptyList()
        val file = File(item.path)
        val dotIdx = item.name.lastIndexOf('.')
        val currentStem = if (dotIdx > 0) item.name.substring(0, dotIdx) else item.name
        val ext = if (dotIdx > 0 && dotIdx < item.name.length - 1) {
            item.name.substring(dotIdx + 1)
        } else {
            item.extension
        }

        val extractedText = if (file.isFile && file.canRead()) {
            extractQuickTitleText(file, ext.lowercase(Locale.ROOT))
        } else ""

        val rawCandidates = buildSuggestions(
            rawText = extractedText,
            currentStem = currentStem,
            extension = ext,
            lastModifiedMs = item.lastModified.takeIf { it > 0L } ?: file.lastModified()
        )
        if (rawCandidates.isEmpty()) return emptyList()

        val suffix = if (ext.isNotBlank()) ".$ext" else ""
        return rawCandidates.filter { stem ->
            parentDir == null || !File(parentDir, "$stem$suffix").exists()
        }.take(MAX_SUGGESTIONS)
    }

    /** Pure, deterministic suggestion builder exercised directly by unit tests. */
    internal fun buildSuggestions(
        rawText: String,
        currentStem: String,
        extension: String,
        lastModifiedMs: Long
    ): List<String> {
        val out = ArrayList<String>(4)
        val seenLower = HashSet<String>(6)
        seenLower.add(currentStem.trim().lowercase(Locale.ROOT))

        fun tryAdd(rawCandidate: String?) {
            if (rawCandidate.isNullOrBlank()) return
            val clean = FileOps.sanitizeName(rawCandidate)
            if (clean.length < 3) return
            val key = clean.lowercase(Locale.ROOT)
            if (seenLower.add(key)) {
                out.add(clean)
            }
        }

        val dateBadge = resolveDateBadge(currentStem, lastModifiedMs)
        val textHeadings = extractHeadingsFromText(rawText)

        if (textHeadings.isNotEmpty()) {
            val primary = textHeadings[0]
            tryAdd(primary)
            if (textHeadings.size >= 2) {
                tryAdd(textHeadings[1])
            }
            if (dateBadge != null && !containsYearOrMonth(primary)) {
                val dated = trimToWordBoundary("$primary - $dateBadge", MAX_CANDIDATE_CHARS)
                tryAdd(dated)
            }
            if (textHeadings.size >= 3 && out.size < MAX_SUGGESTIONS) {
                tryAdd(textHeadings[2])
            }
        }

        if (out.size < MAX_SUGGESTIONS && isCrypticStem(currentStem)) {
            for (fallback in buildCrypticFallbacks(currentStem, extension, dateBadge)) {
                if (out.size >= MAX_SUGGESTIONS) break
                tryAdd(fallback)
            }
        }

        return out.take(MAX_SUGGESTIONS)
    }

    internal fun isCrypticStem(stem: String): Boolean {
        val s = stem.trim()
        if (s.isEmpty()) return false
        return CRYPTIC_WA_RE.matches(s) ||
            CRYPTIC_SCREENSHOT_RE.matches(s) ||
            CRYPTIC_CAM_RE.matches(s) ||
            CRYPTIC_WA_VERBOSE_RE.matches(s) ||
            CRYPTIC_EPOCH_OR_HASH_RE.matches(s)
    }

    internal fun extractHeadingsFromText(rawText: String): List<String> {
        if (rawText.isBlank()) return emptyList()
        val results = ArrayList<String>(3)
        val seenNorm = HashSet<String>(4)

        for (rawLine in rawText.lineSequence().take(45)) {
            val cleaned = cleanCandidateLine(rawLine) ?: continue
            val normWords = cleaned.lowercase(Locale.ROOT)
            if (seenNorm.any { it == normWords || it.contains(normWords) || normWords.contains(it) }) {
                continue
            }
            seenNorm.add(normWords)
            results.add(cleaned)
            if (results.size >= 3) break
        }
        return results
    }

    internal fun cleanCandidateLine(rawLine: String): String? {
        var s = rawLine
            .replace('\u00A0', ' ')
            .replace(Regex("^[#*•·▪▸\\-–—>\\s]+"), "")
            .replace(Regex("(?i)^(?:microsoft word|powerpoint presentation)\\s*-\\s*"), "")
            .replace(Regex("(?i)\\.(docx?|pptx?|xlsx?|pdf|odt|rtf|txt|md)$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim(':', ';', ',', '.', '-', '_', '|', '/')

        if (s.length < 4) return null
        if (URL_OR_EMAIL_RE.containsMatchIn(s)) return null
        if (SCANNER_WATERMARK_RE.containsMatchIn(s)) return null
        if (PAGE_INDICATOR_RE.matches(s)) return null

        val letters = s.count { it.isLetter() }
        val digits = s.count { it.isDigit() }
        if (letters < 3) return null
        if (digits > letters * 2) return null

        if (s.lowercase(Locale.ROOT) in GENERIC_DOC_TITLES) return null

        // Trim overly long prose lines at the first natural clause break or word boundary.
        if (s.length > MAX_CANDIDATE_CHARS) {
            val clauseIdx = s.indexOfAny(charArrayOf('—', '–', ':', ';', '.', '|'))
            s = if (clauseIdx in 6..MAX_CANDIDATE_CHARS) {
                s.substring(0, clauseIdx).trim()
            } else {
                trimToWordBoundary(s, MAX_CANDIDATE_CHARS)
            }
        }

        s = normalizeAllCapsHeading(s)
        val sanitized = FileOps.sanitizeName(s)
        return if (sanitized.length >= 4 && sanitized.lowercase(Locale.ROOT) !in GENERIC_DOC_TITLES) {
            sanitized
        } else null
    }

    private fun normalizeAllCapsHeading(text: String): String {
        val letters = text.filter { it.isLetter() }
        if (letters.length < 4) return text
        val upperRatio = letters.count { it.isUpperCase() }.toFloat() / letters.length.toFloat()
        if (upperRatio < 0.85f) return text

        return text.split(' ').joinToString(" ") { token ->
            val bare = token.trim { !it.isLetterOrDigit() }
            if (bare.uppercase(Locale.ROOT) in PRESERVED_ACRONYMS) {
                token.uppercase(Locale.ROOT)
            } else {
                token.lowercase(Locale.ROOT).replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
                }
            }
        }
    }

    private fun trimToWordBoundary(text: String, maxLen: Int): String {
        if (text.length <= maxLen) return text
        val cut = text.substring(0, maxLen)
        val lastSpace = cut.lastIndexOf(' ')
        return (if (lastSpace >= 12) cut.substring(0, lastSpace) else cut)
            .trimEnd(' ', '-', '_', ',', ':', ';', '.')
    }

    private fun containsYearOrMonth(text: String): Boolean {
        if (Regex("\\b20\\d{2}\\b").containsMatchIn(text)) return true
        return Regex(
            "(?i)\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec|" +
                "january|february|march|april|june|july|august|september|october|november|december)\\b"
        ).containsMatchIn(text)
    }

    private fun resolveDateBadge(stem: String, lastModifiedMs: Long): String? {
        val ymd = EMBEDDED_YMD_RE.find(stem)
        if (ymd != null) {
            val year = ymd.groupValues[1].toIntOrNull()
            val month = ymd.groupValues[2].toIntOrNull()
            val day = ymd.groupValues[3].toIntOrNull()
            if (year != null && month != null && month in 1..12 && day != null && day in 1..31) {
                val cal = Calendar.getInstance().apply {
                    clear()
                    set(year, month - 1, day)
                }
                return SimpleDateFormat("MMM d yyyy", Locale.ENGLISH).format(cal.time)
            }
        }
        if (lastModifiedMs > 946_684_800_000L) {
            return SimpleDateFormat("MMM d yyyy", Locale.ENGLISH).format(Date(lastModifiedMs))
        }
        return null
    }

    private fun buildCrypticFallbacks(
        stem: String,
        extension: String,
        dateBadge: String?
    ): List<String> {
        val out = ArrayList<String>(2)
        val shotMatch = CRYPTIC_SCREENSHOT_RE.matchEntire(stem.trim())
        if (shotMatch != null) {
            val rawApp = shotMatch.groupValues.getOrNull(4)?.trim().orEmpty()
                .substringAfterLast('.')
                .replace('_', ' ')
                .trim()
            val cleanApp = rawApp.takeIf { it.length in 2..20 && it.any(Char::isLetter) }
                ?.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            if (cleanApp != null && dateBadge != null) {
                out.add("$cleanApp Screenshot - $dateBadge")
            } else if (dateBadge != null) {
                out.add("Screenshot - $dateBadge")
            }
            return out
        }

        val kindLabel = when (FileUtils.categoryOfExtension(extension)) {
            Category.DOCUMENTS -> when (extension.lowercase(Locale.ROOT)) {
                "pdf" -> "Document"
                "xls", "xlsx", "csv", "ods" -> "Spreadsheet"
                "ppt", "pptx", "odp" -> "Slides"
                else -> "Document"
            }
            Category.IMAGES -> if (stem.startsWith("SCAN", ignoreCase = true)) "Scan" else "Photo"
            Category.VIDEOS -> "Video"
            Category.AUDIO -> if (stem.startsWith("PTT-", ignoreCase = true)) "Voice Note" else "Audio"
            Category.ARCHIVES -> "Archive"
            else -> "File"
        }

        val isWhatsApp = CRYPTIC_WA_RE.matches(stem.trim()) || CRYPTIC_WA_VERBOSE_RE.matches(stem.trim())
        if (dateBadge != null) {
            out.add("$kindLabel - $dateBadge")
            if (isWhatsApp) {
                out.add("WhatsApp $kindLabel - $dateBadge")
            }
        }
        return out
    }

    private fun extractQuickTitleText(file: File, ext: String): String {
        val len = file.length()
        if (len <= 0L) return ""
        return try {
            when {
                ext == "pdf" -> {
                    if (len <= 20L * 1024L * 1024L) {
                        PdfTextExtractor.extractFirstPagesForTitle(file)
                    } else ""
                }
                ext in OfficeDocParser.ZIP_DOC_EXTS -> {
                    if (len > 15L * 1024L * 1024L) return ""
                    val metaTitle = extractZipMetadataTitle(file)
                    val blocks = OfficeDocParser.extractStructuredDocument(file, ext, maxChars = 3_500)
                    val bodyLines = buildString {
                        if (!metaTitle.isNullOrBlank()) append(metaTitle).append('\n')
                        blocks?.take(8)?.forEach { b ->
                            when (b) {
                                is DocSearch.DocBlock.Prose -> append(b.text).append('\n')
                                is DocSearch.DocBlock.Table -> {
                                    b.title?.let { append(it).append('\n') }
                                    b.rows.firstOrNull()?.joinToString(" ")?.let { append(it).append('\n') }
                                }
                                DocSearch.DocBlock.PageBreak -> Unit
                            }
                        }
                    }
                    bodyLines
                }
                ext in OfficeDocParser.LEGACY_OFFICE_EXTS -> {
                    if (len <= OfficeDocParser.MAX_LEGACY_OFFICE_BYTES) {
                        OfficeDocParser.extractLegacyBinaryOffice(file).take(3_000)
                    } else ""
                }
                ext in setOf("txt", "text", "md", "markdown", "csv", "tsv", "rtf") -> {
                    if (ext == "rtf" && len <= OfficeDocParser.MAX_PLAIN_BYTES) {
                        OfficeDocParser.extractIndexableStructuredText(file, ext, maxChars = 3_000) { false }
                    } else {
                        val cap = minOf(len, 8_192L).toInt()
                        val buf = ByteArray(cap)
                        val read = FileInputStream(file).use { it.read(buf) }
                        if (read > 0) String(buf, 0, read, StandardCharsets.UTF_8) else ""
                    }
                }
                else -> ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun extractZipMetadataTitle(file: File): String? = runCatching {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("docProps/core.xml") ?: zip.getEntry("meta.xml") ?: return null
            val bytes = zip.getInputStream(entry).use { BoundedRead.bytes(it, 512 * 1024) } ?: return null
            val xml = String(bytes, StandardCharsets.UTF_8)
            val m = XML_DC_TITLE_RE.find(xml) ?: return null
            val raw = m.groupValues[1]
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .trim()
            if (raw.lowercase(Locale.ROOT) in GENERIC_DOC_TITLES) null else raw
        }
    }.getOrNull()
}

