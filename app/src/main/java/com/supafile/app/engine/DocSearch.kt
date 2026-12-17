package com.supafile.app.engine

import android.content.Context
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline SQLite FTS4 content search engine for PDF, Office, and plain-text documents.
 * Parses each file once per `(size, mtime)` and answers OmniSearch queries with snippets.
 */
object DocSearch {

    data class ContentHit(
        val item: FileItem,
        val snippet: String,
        val marks: List<String>
    )

    sealed class DocBlock {
        data class Prose(val text: String) : DocBlock()
        data class Table(
            val title: String? = null,
            val rows: List<List<String>>,
            val hasHeader: Boolean = true
        ) : DocBlock()
        object PageBreak : DocBlock()
    }

    private const val MAX_TEXT_CHARS = 100_000
    private const val MAX_INDEX_FILE_BYTES = 15L * 1024 * 1024
    private const val MAX_PDF_BYTES = 15L * 1024 * 1024
    private const val MAX_CONTENT_HITS = 60
    private const val BATCH_COMMIT_SIZE = 10

    private val PRIMARY_DOC_EXTS = setOf(
        "pdf", "docx", "doc", "docm", "odt", "rtf",
        "txt", "text", "md", "markdown",
        "xlsx", "xlsm", "xls", "csv", "tsv", "ods",
        "pptx", "pptm", "ppt", "odp", "epub"
    )

    private val PLAIN_DOC_NAMES = setOf(
        "readme", "license", "licence", "changelog", "notes", "todo"
    )

    private val indexingFlag = AtomicBoolean(false)

    val isIndexing: Boolean
        get() = indexingFlag.get()

    fun clearSessionCache() {
        // Persistent FTS4 index requires zero in-RAM session cache!
    }

    fun isSupportedDocument(item: FileItem): Boolean {
        if (item.isDirectory || item.size <= 0L) return false
        val ext = item.extension.lowercase(Locale.ROOT).ifEmpty { FileItem.extensionOf(item.name) }
        if (ext == "pdf") return true
        if (ext in OfficeDocParser.ZIP_DOC_EXTS) return true
        if (ext in OfficeDocParser.LEGACY_OFFICE_EXTS) return true
        if (ext == "rtf") return true
        if (ext in PRIMARY_DOC_EXTS) return true
        if (ext.isEmpty() && item.name.lowercase(Locale.ROOT) in PLAIN_DOC_NAMES) {
            return true
        }
        return false
    }

    fun extractStructuredDocument(
        file: File,
        extRaw: String,
        maxChars: Int = 260_000,
        onPreviewReady: ((List<DocBlock>) -> Unit)? = null
    ): List<DocBlock>? =
        OfficeDocParser.extractStructuredDocument(file, extRaw, maxChars, onPreviewReady)

    fun extractPdfPagesForViewer(file: File, expectedPages: Int): List<String> =
        PdfTextExtractor.extractPdfPagesForViewer(file, expectedPages)

    /**
     * Immediately extracts and commits [file] into `doc_fts` on the current background thread so
     * newly saved PDFs (in any folder, including `DCIM/` or `Pictures/`) are searchable right away.
     */
    fun indexSingleFileNow(context: Context, file: File) {
        if (!file.isFile || !file.canRead()) return
        val app = context.applicationContext
        runCatching {
            val ex = Excluder.snapshot(app)
            if (ex.isLockedPath(file.absolutePath)) return
            val item = FileItem.fromFile(file)
            if (!isSupportedDocument(item)) return
            val body = extractDocumentBody(file, item) { false }
            Repo.index(app).putDocFtsBatch(
                listOf(FileIndex.DocFtsEntry(item.path, item.size, item.lastModified, body))
            )
        }
    }

    private fun tokenizeQuery(rawQuery: String): List<String> {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        if (q.length < 2) return emptyList()
        return q.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 || (it.length == 1 && it[0].isDigit()) }
            .take(8)
    }

    /**
     * Sub-3ms SQLite FTS4 query returning instant document content hits + C-native snippets.
     */
    fun searchFast(
        context: Context,
        rawQuery: String,
        showHidden: Boolean,
        typeFilter: Category?,
        excludePaths: Set<String>
    ): List<ContentHit> {
        if (typeFilter != null && typeFilter != Category.DOCUMENTS && typeFilter != Category.OTHERS) {
            return emptyList()
        }
        val words = tokenizeQuery(rawQuery)
        if (words.isEmpty()) return emptyList()

        val ftsQuery = words.joinToString(" ") { "$it*" }
        val app = context.applicationContext
        val ex = Excluder.snapshot(app)
        val rawRows = Repo.index(app).searchDocFts(
            ftsMatchQuery = ftsQuery,
            showHidden = showHidden,
            limit = MAX_CONTENT_HITS + excludePaths.size.coerceAtMost(40)
        )
        if (rawRows.isEmpty()) return emptyList()

        val hits = ArrayList<ContentHit>(minOf(rawRows.size, MAX_CONTENT_HITS))
        for (row in rawRows) {
            val item = row.item
            if (item.path in excludePaths) continue
            if (ex.isLockedPath(item.path)) continue
            if (typeFilter != null && !FileUtils.matchesCategory(item, typeFilter)) continue
            hits.add(
                ContentHit(
                    item = item,
                    snippet = row.snippet,
                    marks = words
                )
            )
            if (hits.size >= MAX_CONTENT_HITS) break
        }
        return hits
    }

    /**
     * Strictly time-budgeted (`<= 85 ms`) micro catch-up for any brand-new files just dropped
     * into `Documents/` or `Download/` since the last background pass. Returns `true` if new
     * rows were committed to `doc_fts`.
     */
    fun catchUpQuick(
        context: Context,
        showHidden: Boolean,
        isCancelled: () -> Boolean
    ): Boolean {
        val app = context.applicationContext
        val idx = Repo.index(app)
        val known = idx.docMetaSnapshot()
        val ex = Excluder.snapshot(app)
        val root = FileUtils.internalRoot()

        val quickDirs = listOf(
            File(root, "Documents"),
            File(root, "Download"),
            File(root, "Downloads"),
            File(root, "Pictures"),
            File(root, "DCIM"),
            root
        )
        val freshToExtract = ArrayList<FileItem>(8)
        var hasMoreUnindexed = false

        for ((di, dir) in quickDirs.withIndex()) {
            if (isCancelled()) return false
            if (!dir.isDirectory || ex.isExcluded(dir)) continue
            for (child in FileUtils.listChildren(dir, showHidden)) {
                if (child.isDirectory) {
                    if (di < 3) {
                        val sub = File(child.path)
                        if (!ex.isExcluded(sub)) {
                            for (subChild in FileUtils.listChildren(sub, showHidden)) {
                                if (!subChild.isDirectory && isSupportedDocument(subChild) && !ex.isLockedPath(subChild.path)) {
                                    val meta = known[subChild.path]
                                    if (meta == null || meta[0] != subChild.size || meta[1] != subChild.lastModified) {
                                        if (subChild.size <= 3L * 1024 * 1024 && freshToExtract.size < 6) {
                                            freshToExtract.add(subChild)
                                        } else {
                                            hasMoreUnindexed = true
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (isSupportedDocument(child) && !ex.isLockedPath(child.path)) {
                    val meta = known[child.path]
                    if (meta == null || meta[0] != child.size || meta[1] != child.lastModified) {
                        if (child.size <= 3L * 1024 * 1024 && freshToExtract.size < 6) {
                            freshToExtract.add(child)
                        } else {
                            hasMoreUnindexed = true
                        }
                    }
                }
            }
        }

        if (hasMoreUnindexed || known.isEmpty()) {
            ensureIndexedAsync(app)
        }
        if (freshToExtract.isEmpty()) return false

        val deadline = System.currentTimeMillis() + 85L
        val batch = ArrayList<FileIndex.DocFtsEntry>(freshToExtract.size)
        for (item in freshToExtract) {
            if (isCancelled() || System.currentTimeMillis() > deadline) {
                ensureIndexedAsync(app)
                break
            }
            val file = File(item.path)
            if (!file.isFile || !file.canRead()) continue
            val body = extractDocumentBody(file, item, isCancelled)
            if (!isCancelled()) {
                batch.add(FileIndex.DocFtsEntry(item.path, item.size, item.lastModified, body))
            }
        }
        if (batch.isNotEmpty()) {
            idx.putDocFtsBatch(batch)
            return true
        }
        return false
    }

    /**
     * Incremental, low-priority background FTS4 indexer.
     *
     * Only touches documents whose `(size, mtime)` is missing or changed in `doc_meta`,
     * commits in small batches so WAL queries stay 0-wait, and prunes vanished/locked files.
     */
    fun ensureIndexedAsync(context: Context) {
        if (!indexingFlag.compareAndSet(false, true)) return
        val app = context.applicationContext
        AppExecutors.index {
            try {
                val idx = Repo.index(app)
                val ex = Excluder.snapshot(app)
                val known = idx.docMetaSnapshot()

                val candidates = collectAllPrimaryDocuments(idx, ex)
                val livePaths = HashSet<String>(candidates.size * 2)
                val todo = ArrayList<FileItem>()

                for (item in candidates) {
                    if (ex.isLockedPath(item.path)) continue
                    if (!isSupportedDocument(item)) continue
                    livePaths.add(item.path)
                    val old = known[item.path]
                    if (old == null || old[0] != item.size || old[1] != item.lastModified) {
                        todo.add(item)
                    }
                }

                if (candidates.isNotEmpty() && known.isNotEmpty()) {
                    val stale = known.keys.filter { it !in livePaths || ex.isLockedPath(it) }
                    if (stale.isNotEmpty()) {
                        idx.pruneStaleDocFts(stale)
                    }
                }

                if (todo.isEmpty()) return@index

                todo.sortWith(
                    compareBy<FileItem> { if (it.size <= 2L * 1024 * 1024) 0 else 1 }
                        .thenByDescending { it.lastModified }
                )

                val batch = ArrayList<FileIndex.DocFtsEntry>(BATCH_COMMIT_SIZE)
                for (item in todo) {
                    val freshEx = Excluder.snapshot(app)
                    if (freshEx.isLockedPath(item.path)) continue
                    val f = File(item.path)
                    if (!f.isFile || !f.canRead()) continue
                    val len = f.length()
                    val body = if (len > MAX_INDEX_FILE_BYTES) {
                        ""
                    } else {
                        extractDocumentBody(f, item) { false }
                    }
                    batch.add(FileIndex.DocFtsEntry(item.path, len, f.lastModified(), body))
                    if (batch.size >= BATCH_COMMIT_SIZE) {
                        idx.putDocFtsBatch(batch)
                        batch.clear()
                    }
                }
                if (batch.isNotEmpty()) {
                    idx.putDocFtsBatch(batch)
                }
            } catch (_: Throwable) {
            } finally {
                indexingFlag.set(false)
            }
        }
    }

    private fun collectAllPrimaryDocuments(
        idx: FileIndex,
        ex: Excluder.Snapshot
    ): List<FileItem> {
        val out = ArrayList<FileItem>(512)
        val seen = HashSet<String>(512)

        fun addIfDoc(item: FileItem) {
            if (!item.isDirectory && isSupportedDocument(item) && !ex.isLockedPath(item.path) && seen.add(item.path)) {
                out.add(item)
            }
        }

        val root = FileUtils.internalRoot()
        val priorityDirs = listOf(
            File(root, "Documents"),
            File(root, "Download"),
            File(root, "Downloads"),
            File(root, "Pictures"),
            File(root, "DCIM"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"),
            File(root, "WhatsApp/Media/WhatsApp Documents"),
            File(root, "Telegram/Telegram Documents")
        )
        if (root.isDirectory && !ex.isExcluded(root)) {
            for (c in FileUtils.listChildren(root, showHidden = true)) addIfDoc(c)
        }
        val queue = ArrayDeque<Pair<File, Int>>()
        val seenDirs = HashSet<String>()
        for (d in priorityDirs) {
            if (d.isDirectory && !ex.isExcluded(d) && seenDirs.add(d.absolutePath)) {
                queue.add(d to 0)
            }
        }
        while (queue.isNotEmpty() && out.size < 500) {
            val (dir, depth) = queue.removeFirst()
            for (c in FileUtils.listChildren(dir, showHidden = true)) {
                if (FileOps.isTrashDirName(c.name) || FileOps.isPendingOrTrashedName(c.name)) continue
                if (c.isDirectory) {
                    if (depth < 4) {
                        val sub = File(c.path)
                        if (!ex.isExcluded(sub) && seenDirs.add(c.path)) queue.add(sub to (depth + 1))
                    }
                } else {
                    addIfDoc(c)
                }
            }
        }

        for (item in idx.primaryDocumentsForFts(MAX_PDF_BYTES, limit = 800)) {
            addIfDoc(item)
        }
        return out
    }

    private fun extractDocumentBody(file: File, item: FileItem, isCancelled: () -> Boolean): String {
        val len = file.length()
        if (len <= 0L || len > MAX_INDEX_FILE_BYTES) return ""
        val ext = item.extension.lowercase(Locale.ROOT).ifEmpty { FileItem.extensionOf(item.name) }
        return try {
            val raw = when {
                ext == "pdf" -> PdfTextExtractor.extractPdfText(file, isCancelled)
                ext in OfficeDocParser.ZIP_DOC_EXTS -> OfficeDocParser.extractIndexableStructuredText(
                    file = file,
                    ext = ext,
                    maxChars = MAX_TEXT_CHARS,
                    isCancelled = isCancelled
                )
                ext in OfficeDocParser.LEGACY_OFFICE_EXTS -> {
                    if (len <= OfficeDocParser.MAX_LEGACY_OFFICE_BYTES) {
                        OfficeDocParser.extractLegacyBinaryOffice(file)
                    } else ""
                }
                ext == "rtf" -> {
                    if (len <= OfficeDocParser.MAX_PLAIN_BYTES) {
                        OfficeDocParser.extractIndexableStructuredText(
                            file = file,
                            ext = ext,
                            maxChars = MAX_TEXT_CHARS,
                            isCancelled = isCancelled
                        )
                    } else ""
                }
                else -> {
                    if (len <= OfficeDocParser.MAX_PLAIN_BYTES) {
                        OfficeDocParser.extractPlainText(file)
                    } else ""
                }
            }
            if (raw.length > MAX_TEXT_CHARS) raw.substring(0, MAX_TEXT_CHARS) else raw
        } catch (_: Throwable) {
            ""
        }
    }
}

