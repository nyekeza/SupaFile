package com.supafile.app.engine

import android.database.sqlite.SQLiteDatabase
import com.supafile.app.model.FileItem

/**
 * FTS4 content-search persistence extracted from the [FileIndex] god file: the
 * `doc_meta` + `doc_fts` virtual-table schema, batch upserts, stale pruning and
 * snippet search. All entry points take the owning database explicitly so the
 * object stays free of the `SQLiteOpenHelper` lifecycle. [FileIndex] re-exports
 * the API (via typealias + delegation) so existing callers keep working.
 */
object DocFtsIndex {

    /** One extracted document ready for FTS4 persistence. */
    data class DocFtsEntry(
        val path: String,
        val size: Long,
        val mtime: Long,
        val body: String
    )

    /** One sub-millisecond FTS4 content hit with native C snippet. */
    data class DocFtsRow(
        val item: FileItem,
        val snippet: String
    )

    @Volatile private var docFtsReady = false

    /** Drops the FTS tables (used when the whole index is cleared). */
    internal fun resetDocFtsReady() {
        docFtsReady = false
    }

    internal fun ensureDocFtsTables(db: SQLiteDatabase) {
        if (docFtsReady) return
        synchronized(this) {
            if (docFtsReady) return
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS doc_meta(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "path TEXT NOT NULL UNIQUE," +
                    "size INTEGER NOT NULL," +
                    "mtime INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS doc_fts USING fts4(" +
                    "body, tokenize=unicode61)"
            )
            docFtsReady = true
        }
    }

    fun docMetaSnapshot(db: SQLiteDatabase): Map<String, LongArray> {
        val out = HashMap<String, LongArray>(256)
        try {
            ensureDocFtsTables(db)
            db.rawQuery("SELECT path, size, mtime FROM doc_meta", emptyArray()).use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0) ?: continue
                    out[p] = longArrayOf(c.getLong(1), c.getLong(2))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Upserts a small batch of extracted document texts into `doc_meta` + `doc_fts`. */
    fun putDocFtsBatch(db: SQLiteDatabase, entries: List<DocFtsEntry>) {
        if (entries.isEmpty()) return
        try {
            ensureDocFtsTables(db)
            db.beginTransaction()
            try {
                val stUpdateMeta = db.compileStatement("UPDATE doc_meta SET size=?, mtime=? WHERE id=?")
                val stInsertMeta = db.compileStatement("INSERT INTO doc_meta(path,size,mtime) VALUES(?,?,?)")
                val stDeleteFts = db.compileStatement("DELETE FROM doc_fts WHERE docid=?")
                val stInsertFts = db.compileStatement("INSERT INTO doc_fts(docid,body) VALUES(?,?)")

                for (e in entries) {
                    var docId = -1L
                    db.rawQuery("SELECT id FROM doc_meta WHERE path=?", arrayOf(e.path)).use { c ->
                        if (c.moveToFirst()) docId = c.getLong(0)
                    }
                    if (docId >= 0L) {
                        stDeleteFts.clearBindings()
                        stDeleteFts.bindLong(1, docId)
                        stDeleteFts.executeUpdateDelete()

                        stUpdateMeta.clearBindings()
                        stUpdateMeta.bindLong(1, e.size)
                        stUpdateMeta.bindLong(2, e.mtime)
                        stUpdateMeta.bindLong(3, docId)
                        stUpdateMeta.executeUpdateDelete()
                    } else {
                        stInsertMeta.clearBindings()
                        stInsertMeta.bindString(1, e.path)
                        stInsertMeta.bindLong(2, e.size)
                        stInsertMeta.bindLong(3, e.mtime)
                        docId = stInsertMeta.executeInsert()
                    }
                    if (docId >= 0L && e.body.isNotBlank()) {
                        stInsertFts.clearBindings()
                        stInsertFts.bindLong(1, docId)
                        stInsertFts.bindString(2, e.body)
                        stInsertFts.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    /** Removes stale `doc_meta` / `doc_fts` entries whose paths vanished or were locked. */
    fun pruneStaleDocFts(db: SQLiteDatabase, stalePaths: Collection<String>) {
        if (stalePaths.isEmpty()) return
        try {
            ensureDocFtsTables(db)
            db.beginTransaction()
            try {
                val stDelFts = db.compileStatement(
                    "DELETE FROM doc_fts WHERE docid IN (SELECT id FROM doc_meta WHERE path=?)"
                )
                val stDelMeta = db.compileStatement("DELETE FROM doc_meta WHERE path=?")
                for (p in stalePaths) {
                    stDelFts.clearBindings()
                    stDelFts.bindString(1, p)
                    stDelFts.executeUpdateDelete()

                    stDelMeta.clearBindings()
                    stDelMeta.bindString(1, p)
                    stDelMeta.executeUpdateDelete()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Sub-millisecond SQLite FTS4 content query with C-native context snippet extraction.
     */
    fun searchDocFts(
        db: SQLiteDatabase,
        ftsMatchQuery: String,
        showHidden: Boolean,
        limit: Int = 60
    ): List<DocFtsRow> {
        if (ftsMatchQuery.isBlank()) return emptyList()
        val out = ArrayList<DocFtsRow>()
        val hiddenClause = if (showHidden) "" else " AND m.path NOT LIKE '%/.%'"
        try {
            ensureDocFtsTables(db)
            db.rawQuery(
                "SELECT m.path, m.size, m.mtime, snippet(doc_fts, '', '', '…', 0, 14) " +
                    "FROM doc_fts " +
                    "JOIN doc_meta m ON m.id = doc_fts.docid " +
                    "WHERE doc_fts MATCH ?$hiddenClause " +
                    "ORDER BY m.mtime DESC LIMIT ?",
                arrayOf(ftsMatchQuery, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(0) ?: continue
                    val size = c.getLong(1)
                    val mtime = c.getLong(2)
                    val rawSnippet = c.getString(3).orEmpty().replace(Regex("\\s+"), " ").trim()
                    val name = path.substringAfterLast('/')
                    val item = FileItem(
                        name = name,
                        path = path,
                        isDirectory = false,
                        size = size,
                        lastModified = mtime,
                        extension = FileItem.extensionOf(name)
                    )
                    out.add(DocFtsRow(item = item, snippet = rawSnippet))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }
}
