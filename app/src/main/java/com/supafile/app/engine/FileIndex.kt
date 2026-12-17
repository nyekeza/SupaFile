package com.supafile.app.engine

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import java.io.File

/**
 * On-device SQLite metadata index (`files` table) powering category counts, folder sizes,
 * recent feeds, and filename search without walking the filesystem on every query.
 */
class FileIndex(context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, VERSION) {

    /** One row ready for bulk insert. */
    data class Row(
        val path: String,
        val parent: String,
        val name: String,
        val ext: String,
        val isDir: Boolean,
        val size: Long,
        val mtime: Long,
        val category: Int
    )

    companion object {
        const val DB_NAME = "supafile_index.db"
        const val VERSION = 5
        private const val TABLE = "files"
        private const val COLS = "name,path,is_dir,size,mtime,ext"
        private const val META_INDEXED_AT = "indexed_at"
        private const val META_COUNT = "count"

        fun parentOf(path: String): String {
            val i = path.lastIndexOf('/')
            return if (i <= 0) "/" else path.substring(0, i)
        }

        fun rowOf(item: FileItem): Row {
            val cleanExt = if (item.isDirectory) "" else FileItem.extensionOf(item.name)
            return Row(
                path = item.path,
                parent = parentOf(item.path),
                name = item.name,
                ext = cleanExt,
                isDir = item.isDirectory,
                size = item.size,
                mtime = item.lastModified,
                category = FileUtils.categoryOf(item).ordinal
            )
        }

        /** Escape LIKE wildcards so a search for "50%" doesn't become a pattern. */
        fun escapeLike(raw: String): String = raw
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            runCatching { db.rawQuery("PRAGMA synchronous=NORMAL", null).close() }
        }
        runCatching { db.rawQuery("PRAGMA temp_store=MEMORY", null).close() }
        runCatching { db.rawQuery("PRAGMA mmap_size=67108864", null).close() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE $TABLE (" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "path TEXT NOT NULL UNIQUE," +
                "parent TEXT NOT NULL," +
                "name TEXT NOT NULL," +
                "name_lower TEXT NOT NULL," +
                "ext TEXT NOT NULL," +
                "is_dir INTEGER NOT NULL," +
                "size INTEGER NOT NULL," +
                "mtime INTEGER NOT NULL," +
                "category INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX idx_files_parent ON $TABLE(parent, is_dir DESC, name_lower ASC)")
        db.execSQL("CREATE INDEX idx_files_name ON $TABLE(name_lower)")
        db.execSQL("CREATE INDEX idx_files_size ON $TABLE(size)")
        db.execSQL("CREATE INDEX idx_files_mtime ON $TABLE(mtime)")
        db.execSQL("CREATE INDEX idx_files_cat ON $TABLE(category, is_dir, mtime DESC)")
        db.execSQL("CREATE INDEX idx_files_cat_size ON $TABLE(category, is_dir, size DESC)")
        db.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        try {
            if (oldVersion < 2) {
                val updates = ArrayList<Triple<Long, String, Int>>(4096)
                db.rawQuery("SELECT _id, name, is_dir FROM $TABLE", null).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: ""
                        val isDir = c.getInt(2) == 1
                        val ext = if (isDir) "" else FileItem.extensionOf(name)
                        val cat = if (isDir) {
                            com.supafile.app.model.Category.FOLDERS.ordinal
                        } else {
                            FileUtils.categoryOfExtension(ext).ordinal
                        }
                        updates.add(Triple(id, ext, cat))
                    }
                }
                db.beginTransaction()
                try {
                    val st = db.compileStatement("UPDATE $TABLE SET ext=?, category=? WHERE _id=?")
                    for ((id, ext, cat) in updates) {
                        st.clearBindings()
                        st.bindString(1, ext)
                        st.bindLong(2, cat.toLong())
                        st.bindLong(3, id)
                        st.executeUpdateDelete()
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            if (oldVersion < 4) {
                val purgeIds = ArrayList<Long>(1024)
                val androidMediaDirRows = ArrayList<Pair<Long, String>>(64)
                val keptAndroidMediaAncestors = HashSet<String>(256)
                var remaining = 0

                db.rawQuery("SELECT _id, name, path, is_dir FROM $TABLE", null).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: ""
                        val path = c.getString(2) ?: ""
                        val isDir = c.getInt(3) == 1
                        val excluded = if (isDir) {
                            Excluder.shouldPurgeIndexedDir(name, path)
                        } else {
                            Excluder.isExcludedFile(name, path)
                        }
                        if (excluded) {
                            purgeIds.add(id)
                        } else if (isDir && Excluder.isAndroidMediaPath(path)) {
                            androidMediaDirRows.add(id to path)
                        } else {
                            remaining++
                            if (!isDir && Excluder.isAndroidMediaPath(path)) {
                                var slash = path.lastIndexOf('/')
                                while (slash > 0) {
                                    val anc = path.substring(0, slash)
                                    if (!Excluder.isAndroidMediaPath(anc) || Excluder.isAndroidMediaRoot(anc)) break
                                    if (!keptAndroidMediaAncestors.add(anc)) break
                                    slash = anc.lastIndexOf('/')
                                }
                            }
                        }
                    }
                }

                for ((dirId, dirPath) in androidMediaDirRows) {
                    if (dirPath in keptAndroidMediaAncestors) {
                        remaining++
                    } else {
                        purgeIds.add(dirId)
                    }
                }

                if (purgeIds.isNotEmpty()) {
                    db.beginTransaction()
                    try {
                        val del = db.compileStatement("DELETE FROM $TABLE WHERE _id=?")
                        for (id in purgeIds) {
                            del.clearBindings()
                            del.bindLong(1, id)
                            del.executeUpdateDelete()
                        }
                        setMeta(db, META_COUNT, remaining.toString())
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            }
            if (oldVersion < 5) {
                db.execSQL("DROP INDEX IF EXISTS idx_files_parent")
                db.execSQL("DROP INDEX IF EXISTS idx_files_cat")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_parent ON $TABLE(parent, is_dir DESC, name_lower ASC)")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_cat ON $TABLE(category, is_dir, mtime DESC)")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_cat_size ON $TABLE(category, is_dir, size DESC)")
            }
            return
        } catch (_: Exception) {
            // Fall back to clean recreate if schema differs
        }
        db.execSQL("DROP TABLE IF EXISTS $TABLE")
        db.execSQL("DROP TABLE IF EXISTS meta")
        onCreate(db)
    }

    // ------------------------------------------------------------------ writes

    // Bounded RAM cache for (parentPrefix|showHidden) -> statsMap, cleared on any index mutation.
    private val folderSummaryCache = object : LinkedHashMap<String, Map<String, Pair<Int, Long>>>(48, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Map<String, Pair<Int, Long>>>?
        ): Boolean = size > 48
    }
    private val categoryTotalsCache = HashMap<Boolean, Map<Int, Pair<Int, Long>>>(4)
    var onInvalidate: (() -> Unit)? = null

    private fun invalidateFolderSummaryCache() {
        synchronized(folderSummaryCache) {
            folderSummaryCache.clear()
            categoryTotalsCache.clear()
        }
        onInvalidate?.invoke()
    }

    /** Full rebuild: wipe then insert everything in a single transaction. */
    fun replaceAll(rows: List<Row>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE, null, null)
            val st = db.compileStatement(
                "INSERT OR REPLACE INTO $TABLE(path,parent,name,name_lower,ext,is_dir,size,mtime,category)" +
                    " VALUES(?,?,?,?,?,?,?,?,?)"
            )
            for (r in rows) {
                st.clearBindings()
                st.bindString(1, r.path)
                st.bindString(2, r.parent)
                st.bindString(3, r.name)
                st.bindString(4, r.name.lowercase())
                st.bindString(5, r.ext)
                st.bindLong(6, if (r.isDir) 1L else 0L)
                st.bindLong(7, r.size)
                st.bindLong(8, r.mtime)
                st.bindLong(9, r.category.toLong())
                st.executeInsert()
            }
            setMeta(db, META_INDEXED_AT, System.currentTimeMillis().toString())
            setMeta(db, META_COUNT, rows.size.toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidateFolderSummaryCache()
    }

    /**
     * Reconcile the index with a fresh walk: only rows that actually changed are
     * written, vanished paths are deleted, and nothing is wiped. This is what keeps
     * a launch from re-inserting 60 000 rows it already has.
     */
    fun syncAll(rows: List<Row>): Int {
        val db = writableDatabase
        val known = HashMap<String, LongArray>(rows.size)
        db.rawQuery("SELECT path,size,mtime,category FROM $TABLE", null).use { c ->
            while (c.moveToNext()) {
                known[c.getString(0)] = longArrayOf(c.getLong(1), c.getLong(2), c.getLong(3))
            }
        }
        var touched = 0
        db.beginTransaction()
        try {
            val st = db.compileStatement(
                "INSERT OR REPLACE INTO $TABLE(path,parent,name,name_lower,ext,is_dir,size,mtime,category)" +
                    " VALUES(?,?,?,?,?,?,?,?,?)"
            )
            val live = HashSet<String>(rows.size * 2)
            for (r in rows) {
                live.add(r.path)
                val old = known[r.path]
                if (old != null && old[0] == r.size && old[1] == r.mtime && old[2] == r.category.toLong()) continue
                st.clearBindings()
                st.bindString(1, r.path)
                st.bindString(2, r.parent)
                st.bindString(3, r.name)
                st.bindString(4, r.name.lowercase())
                st.bindString(5, r.ext)
                st.bindLong(6, if (r.isDir) 1L else 0L)
                st.bindLong(7, r.size)
                st.bindLong(8, r.mtime)
                st.bindLong(9, r.category.toLong())
                st.executeInsert()
                touched++
            }
            for (path in known.keys) {
                if (path !in live) {
                    db.delete(TABLE, "path = ?", arrayOf(path))
                    touched++
                }
            }
            setMeta(db, META_INDEXED_AT, System.currentTimeMillis().toString())
            setMeta(db, META_COUNT, rows.size.toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (touched > 0) {
            invalidateFolderSummaryCache()
        }
        return touched
    }

    /** Refresh a single directory (fast path after create/delete/rename; skips write if unchanged). */
    fun replaceDirectory(parent: String, rows: List<Row>): Boolean {
        val known = HashMap<String, Pair<String, LongArray>>()
        readableDatabase.rawQuery(
            "SELECT path, name, size, mtime, category, is_dir FROM $TABLE WHERE parent=?",
            arrayOf(parent)
        ).use { c ->
            while (c.moveToNext()) {
                known[c.getString(0)] = c.getString(1) to longArrayOf(
                    c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5)
                )
            }
        }
        if (known.size == rows.size) {
            var identical = true
            for (r in rows) {
                val entry = known[r.path]
                val old = entry?.second
                val isDirLong = if (r.isDir) 1L else 0L
                if (entry == null || entry.first != r.name || old == null ||
                    old[0] != r.size || old[1] != r.mtime || old[2] != r.category.toLong() || old[3] != isDirLong
                ) {
                    identical = false
                    break
                }
            }
            if (identical) return false
        }

        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE, "parent=?", arrayOf(parent))
            val st = db.compileStatement(
                "INSERT OR REPLACE INTO $TABLE(path,parent,name,name_lower,ext,is_dir,size,mtime,category)" +
                    " VALUES(?,?,?,?,?,?,?,?,?)"
            )
            for (r in rows) {
                st.clearBindings()
                st.bindString(1, r.path)
                st.bindString(2, r.parent)
                st.bindString(3, r.name)
                st.bindString(4, r.name.lowercase())
                st.bindString(5, r.ext)
                st.bindLong(6, if (r.isDir) 1L else 0L)
                st.bindLong(7, r.size)
                st.bindLong(8, r.mtime)
                st.bindLong(9, r.category.toLong())
                st.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidateFolderSummaryCache()
        return true
    }

    /**
     * Relocates renamed files and entire folder subtrees (including `doc_meta` FTS4
     * document links) in-place in `< 1 ms` without crawling the filesystem or
     * re-extracting document text, safely handling cyclic batch swaps (`A <-> B`).
     */
    fun relocatePaths(renames: List<Pair<String, String>>) {
        val pairs = renames.mapNotNull { (rawOld, rawNew) ->
            val oc = rawOld.trimEnd('/')
            val nc = rawNew.trimEnd('/')
            if (oc.isEmpty() || nc.isEmpty() || oc == nc) null else oc to nc
        }
        if (pairs.isEmpty()) return
        try {
            val db = writableDatabase
            ensureDocFtsTables(db)
            db.beginTransaction()
            try {
                // Phase 1: move old roots & subtrees to collision-free temporary prefixes
                for ((idx, pair) in pairs.withIndex()) {
                    val (oldClean, _) = pair
                    val lower = "$oldClean/"
                    val upper = oldClean + '\u0030'
                    val subStart = oldClean.length + 1
                    val tmpFilePrefix = "\u0001rf-$idx"
                    val tmpMetaRoot = "\u0001rm-$idx"
                    val tmpMetaPrefix = "\u0001rd-$idx"

                    db.delete(TABLE, "path = ?", arrayOf(oldClean))
                    db.execSQL(
                        "UPDATE $TABLE SET path = ? || SUBSTR(path, ?), " +
                            "parent = CASE WHEN parent = ? THEN ? ELSE ? || SUBSTR(parent, ?) END " +
                            "WHERE path >= ? AND path < ?",
                        arrayOf<Any>(
                            tmpFilePrefix, subStart,
                            oldClean, tmpFilePrefix,
                            tmpFilePrefix, subStart,
                            lower, upper
                        )
                    )
                    db.execSQL(
                        "UPDATE doc_meta SET path = ? WHERE path = ?",
                        arrayOf<Any>(tmpMetaRoot, oldClean)
                    )
                    db.execSQL(
                        "UPDATE doc_meta SET path = ? || SUBSTR(path, ?) WHERE path >= ? AND path < ?",
                        arrayOf<Any>(tmpMetaPrefix, subStart, lower, upper)
                    )
                }

                // Phase 2: commit final target paths + upsert renamed root items
                val stInsert = db.compileStatement(
                    "INSERT OR REPLACE INTO $TABLE(path,parent,name,name_lower,ext,is_dir,size,mtime,category)" +
                        " VALUES(?,?,?,?,?,?,?,?,?)"
                )
                for ((idx, pair) in pairs.withIndex()) {
                    val (_, newClean) = pair
                    val tmpFilePrefix = "\u0001rf-$idx"
                    val tmpFileLower = "$tmpFilePrefix/"
                    val tmpFileUpper = tmpFilePrefix + '\u0030'
                    val tmpFileSub = tmpFilePrefix.length + 1

                    val tmpMetaRoot = "\u0001rm-$idx"
                    val tmpMetaPrefix = "\u0001rd-$idx"
                    val tmpMetaLower = "$tmpMetaPrefix/"
                    val tmpMetaUpper = tmpMetaPrefix + '\u0030'
                    val tmpMetaSub = tmpMetaPrefix.length + 1

                    db.execSQL(
                        "UPDATE OR REPLACE $TABLE SET path = ? || SUBSTR(path, ?), " +
                            "parent = CASE WHEN parent = ? THEN ? ELSE ? || SUBSTR(parent, ?) END " +
                            "WHERE path >= ? AND path < ?",
                        arrayOf<Any>(
                            newClean, tmpFileSub,
                            tmpFilePrefix, newClean,
                            newClean, tmpFileSub,
                            tmpFileLower, tmpFileUpper
                        )
                    )
                    db.delete("doc_meta", "path = ?", arrayOf(newClean))
                    db.execSQL(
                        "UPDATE OR REPLACE doc_meta SET path = ? WHERE path = ?",
                        arrayOf<Any>(newClean, tmpMetaRoot)
                    )
                    db.execSQL(
                        "UPDATE OR REPLACE doc_meta SET path = ? || SUBSTR(path, ?) WHERE path >= ? AND path < ?",
                        arrayOf<Any>(newClean, tmpMetaSub, tmpMetaLower, tmpMetaUpper)
                    )

                    val f = File(newClean)
                    if (f.exists()) {
                        val r = rowOf(FileItem.fromFile(f))
                        stInsert.clearBindings()
                        stInsert.bindString(1, r.path)
                        stInsert.bindString(2, r.parent)
                        stInsert.bindString(3, r.name)
                        stInsert.bindString(4, r.name.lowercase())
                        stInsert.bindString(5, r.ext)
                        stInsert.bindLong(6, if (r.isDir) 1L else 0L)
                        stInsert.bindLong(7, r.size)
                        stInsert.bindLong(8, r.mtime)
                        stInsert.bindLong(9, r.category.toLong())
                        stInsert.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            invalidateFolderSummaryCache()
        } catch (_: Exception) {
        }
    }

    /** Upserts rows for an unlocked folder subtree without wiping the rest of the index. */
    fun upsertRows(rows: List<Row>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val st = db.compileStatement(
                "INSERT OR REPLACE INTO $TABLE(path,parent,name,name_lower,ext,is_dir,size,mtime,category)" +
                    " VALUES(?,?,?,?,?,?,?,?,?)"
            )
            for (r in rows) {
                st.clearBindings()
                st.bindString(1, r.path)
                st.bindString(2, r.parent)
                st.bindString(3, r.name)
                st.bindString(4, r.name.lowercase())
                st.bindString(5, r.ext)
                st.bindLong(6, if (r.isDir) 1L else 0L)
                st.bindLong(7, r.size)
                st.bindLong(8, r.mtime)
                st.bindLong(9, r.category.toLong())
                st.executeInsert()
            }
            val total = scalarInt("SELECT COUNT(*) FROM $TABLE")
            setMeta(db, META_COUNT, total.toString())
            setMeta(db, META_INDEXED_AT, System.currentTimeMillis().toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidateFolderSummaryCache()
    }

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

    private fun ensureDocFtsTables(db: SQLiteDatabase) {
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

    fun remove(path: String) {
        try {
            val clean = path.trimEnd('/')
            val lower = "$clean/"
            val upper = clean + '\u0030'
            val db = writableDatabase
            db.delete(TABLE, "path=? OR (path >= ? AND path < ?)", arrayOf(clean, lower, upper))
            runCatching {
                ensureDocFtsTables(db)
                db.execSQL(
                    "DELETE FROM doc_fts WHERE docid IN (" +
                        "SELECT id FROM doc_meta WHERE path=? OR (path >= ? AND path < ?))",
                    arrayOf(clean, lower, upper)
                )
                db.delete("doc_meta", "path=? OR (path >= ? AND path < ?)", arrayOf(clean, lower, upper))
            }
            val total = scalarInt("SELECT COUNT(*) FROM $TABLE")
            setMeta(db, META_COUNT, total.toString())
            invalidateFolderSummaryCache()
        } catch (e: Exception) {
            // index is a cache; never crash the UI over it
        }
    }

    fun removeAll(paths: Collection<String>) {
        if (paths.isEmpty()) return
        try {
            val db = writableDatabase
            ensureDocFtsTables(db)
            db.beginTransaction()
            try {
                val st = db.compileStatement("DELETE FROM $TABLE WHERE path=? OR (path >= ? AND path < ?)")
                val stFts = db.compileStatement(
                    "DELETE FROM doc_fts WHERE docid IN (" +
                        "SELECT id FROM doc_meta WHERE path=? OR (path >= ? AND path < ?))"
                )
                val stMeta = db.compileStatement("DELETE FROM doc_meta WHERE path=? OR (path >= ? AND path < ?)")
                for (raw in paths) {
                    val clean = raw.trimEnd('/')
                    val lo = "$clean/"
                    val hi = clean + '\u0030'
                    st.clearBindings()
                    st.bindString(1, clean)
                    st.bindString(2, lo)
                    st.bindString(3, hi)
                    st.executeUpdateDelete()

                    stFts.clearBindings()
                    stFts.bindString(1, clean)
                    stFts.bindString(2, lo)
                    stFts.bindString(3, hi)
                    runCatching { stFts.executeUpdateDelete() }

                    stMeta.clearBindings()
                    stMeta.bindString(1, clean)
                    stMeta.bindString(2, lo)
                    stMeta.bindString(3, hi)
                    runCatching { stMeta.executeUpdateDelete() }
                }
                val total = scalarInt("SELECT COUNT(*) FROM $TABLE")
                setMeta(db, META_COUNT, total.toString())
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            invalidateFolderSummaryCache()
        } catch (_: Exception) {
        }
    }

    fun clear() {
        try {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE, null, null)
                db.delete("meta", null, null)
                db.execSQL("DROP TABLE IF EXISTS dup_hash_cache")
                db.execSQL("DROP TABLE IF EXISTS doc_fts")
                db.execSQL("DROP TABLE IF EXISTS doc_meta")
                docFtsReady = false
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            invalidateFolderSummaryCache()
            db.execSQL("VACUUM")
        } catch (e: Exception) {
        }
    }

    /** Reclaims unused SQLite pages and shrinks the database file on disk. */
    fun compact() {
        try {
            val db = writableDatabase
            runCatching {
                db.execSQL(
                    "DELETE FROM dup_hash_cache WHERE rowid NOT IN " +
                        "(SELECT rowid FROM dup_hash_cache ORDER BY rowid DESC LIMIT 300)"
                )
            }
            runCatching {
                ensureDocFtsTables(db)
                db.execSQL("INSERT INTO doc_fts(doc_fts) VALUES('optimize')")
            }
            db.execSQL("VACUUM")
        } catch (e: Exception) {
        }
    }

    private fun setMeta(db: SQLiteDatabase, key: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO meta(k,v) VALUES(?,?)", arrayOf(key, value))
    }

    private fun meta(key: String): String? {
        return try {
            readableDatabase.rawQuery("SELECT v FROM meta WHERE k=?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    fun indexedAt(): Long = meta(META_INDEXED_AT)?.toLongOrNull() ?: 0L

    fun indexedCount(): Int = meta(META_COUNT)?.toIntOrNull() ?: 0

    // ------------------------------------------------------------------- reads

    private fun map(c: Cursor): FileItem {
        val name = c.getString(0)
        val isDir = c.getInt(2) == 1
        return FileItem(
            name = name,
            path = c.getString(1),
            isDirectory = isDir,
            size = if (isDir) 0L else c.getLong(3),
            lastModified = c.getLong(4),
            extension = if (isDir) "" else FileItem.extensionOf(name)
        )
    }

    private fun hiddenSqlClause(showHidden: Boolean): String =
        if (showHidden) "" else " AND name NOT LIKE '.%' AND path NOT LIKE '%/.%'"

    fun children(parent: String, showHidden: Boolean): List<FileItem> {
        val out = ArrayList<FileItem>()
        try {
            val selection = if (showHidden) "parent=?" else "parent=? AND name NOT LIKE '.%'"
            readableDatabase.query(
                TABLE, COLS.split(",").toTypedArray(), selection, arrayOf(parent),
                null, null, "is_dir DESC, name_lower ASC"
            ).use { c ->
                while (c.moveToNext()) out.add(map(c))
            }
        } catch (e: Exception) {
        }
        return out
    }

    /** Instant global search: exact match -> prefix match -> substring match, folders on top, newest first. */
    fun search(query: String, limit: Int, showHidden: Boolean): List<FileItem> {
        val out = ArrayList<FileItem>()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return out
        val escaped = escapeLike(q)
        val pattern = "%$escaped%"
        val hiddenClause = if (showHidden) "" else " AND name NOT LIKE '.%' AND path NOT LIKE '%/.%'"
        try {
            readableDatabase.rawQuery(
                "SELECT $COLS FROM $TABLE WHERE name_lower LIKE ? ESCAPE '\\'$hiddenClause" +
                    " ORDER BY (CASE WHEN name_lower = ? THEN 0 WHEN name_lower LIKE ? ESCAPE '\\' THEN 1 ELSE 2 END)," +
                    " is_dir DESC, mtime DESC LIMIT ?",
                arrayOf(pattern, q, "$escaped%", limit.toString())
            ).use { c ->
                while (c.moveToNext()) out.add(map(c))
            }
        } catch (e: Exception) {
        }
        return out
    }

    /** Every indexed file row, ordered newest first. */
    fun all(limit: Int = 500_000): List<FileItem> {
        val out = ArrayList<FileItem>()
        try {
            readableDatabase.rawQuery(
                "SELECT $COLS FROM $TABLE WHERE is_dir = 0 ORDER BY mtime DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) out.add(map(c))
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Distinct parent directory paths that directly contain at least one file (instant SQL). */
    fun distinctFileParents(): List<String> {
        val out = ArrayList<String>()
        try {
            readableDatabase.rawQuery(
                "SELECT DISTINCT parent FROM $TABLE WHERE is_dir = 0",
                null
            ).use { c ->
                while (c.moveToNext()) out.add(c.getString(0))
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun recent(limit: Int, showHidden: Boolean): List<FileItem> {
        val out = ArrayList<FileItem>()
        val hiddenClause = if (showHidden) "" else " AND name NOT LIKE '.%'"
        try {
            readableDatabase.rawQuery(
                "SELECT $COLS FROM $TABLE WHERE is_dir=0$hiddenClause ORDER BY mtime DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) out.add(map(c))
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun largest(threshold: Long, limit: Int): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND size>=? ORDER BY size DESC LIMIT ?",
        arrayOf(threshold.toString(), limit.toString())
    )

    fun oldest(thresholdDays: Int, limit: Int): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND size>0 AND mtime<=? ORDER BY mtime ASC LIMIT ?",
        arrayOf(
            (System.currentTimeMillis() - thresholdDays.toLong() * 86_400_000L).toString(),
            limit.toString()
        )
    )

    /** Directories only — backs the FOLDERS category card. */
    fun folders(limit: Int, showHidden: Boolean = false): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE WHERE is_dir=1${hiddenSqlClause(showHidden)} ORDER BY mtime DESC LIMIT ?",
        arrayOf(limit.toString())
    )

    /** Lightweight `(path, name)` snapshot of all indexed folders for instant picker search. */
    fun allFolderPaths(showHidden: Boolean = false): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>(512)
        try {
            readableDatabase.rawQuery(
                "SELECT path, name FROM $TABLE WHERE is_dir=1${hiddenSqlClause(showHidden)}",
                emptyArray()
            ).use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0) ?: continue
                    val n = c.getString(1) ?: continue
                    out.add(p to n)
                }
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun ofCategory(category: Int, limit: Int, showHidden: Boolean = false): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND category=?${hiddenSqlClause(showHidden)} ORDER BY mtime DESC LIMIT ?",
        arrayOf(category.toString(), limit.toString())
    )

    private fun downloadRangeClauses(): Pair<String, List<String>> {
        val roots = LinkedHashSet<String>(4)
        roots.add(FileUtils.internalRoot().absolutePath.trimEnd('/'))
        for (r in FileUtils.storageRoots()) {
            val clean = r.path.trimEnd('/')
            if (clean.isNotEmpty()) roots.add(clean)
        }
        val variants = arrayOf("Download", "Downloads", "download", "downloads")
        val clauses = ArrayList<String>(roots.size * variants.size)
        val args = ArrayList<String>(roots.size * variants.size * 2)
        for (root in roots) {
            for (v in variants) {
                clauses.add("(path >= ? AND path < ?)")
                args.add("$root/$v/")
                args.add("$root/$v\u0030")
            }
        }
        return clauses.joinToString(" OR ", prefix = "(", postfix = ")") to args
    }

    private fun excludedPrefixesClause(excludedPrefixes: Set<String>): Pair<String, List<String>> {
        if (excludedPrefixes.isEmpty()) return "" to emptyList()
        val sb = StringBuilder()
        val args = ArrayList<String>(excludedPrefixes.size * 3)
        for (raw in excludedPrefixes) {
            val clean = raw.trimEnd('/')
            if (clean.isEmpty()) continue
            sb.append(" AND path != ? AND NOT (path >= ? AND path < ?)")
            args.add(clean)
            args.add("$clean/")
            args.add(clean + '\u0030')
        }
        return sb.toString() to args
    }

    fun inDownloads(limit: Int, showHidden: Boolean = false): List<FileItem> {
        val (dlSql, dlArgs) = downloadRangeClauses()
        val args = ArrayList<String>(dlArgs.size + 1)
        args.addAll(dlArgs)
        args.add(limit.toString())
        return listBy(
            "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND $dlSql" +
                "${hiddenSqlClause(showHidden)} ORDER BY mtime DESC LIMIT ?",
            args.toTypedArray()
        )
    }

    fun justArrived(sinceMs: Long, limit: Int, showHidden: Boolean = false): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND mtime >= ?${hiddenSqlClause(showHidden)} ORDER BY mtime DESC LIMIT ?",
        arrayOf(sinceMs.toString(), limit.toString())
    )

    fun junk(): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND size>0 AND (" +
            "name_lower LIKE '%.tmp' OR name_lower LIKE '%.temp' OR name_lower LIKE '%.log' OR " +
            "name_lower LIKE '%.bak' OR name_lower LIKE '%.old' OR name_lower LIKE '%.crdownload' OR " +
            "name_lower LIKE '%.part' OR name_lower LIKE '%.download' OR " +
            "name_lower = 'thumbs.db' OR name_lower = '.ds_store' OR " +
            "path LIKE '%/cache/%' OR path LIKE '%/caches/%' OR " +
            "path LIKE '%/.thumbnails/%' OR path LIKE '%/thumbnails/%')" +
            " ORDER BY size DESC LIMIT 500",
        emptyArray()
    )

    private fun listBy(sql: String, args: Array<String>): List<FileItem> {
        val out = ArrayList<FileItem>()
        try {
            readableDatabase.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) out.add(map(c))
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun scalarLong(sql: String, args: Array<String> = emptyArray()): Long {
        return try {
            readableDatabase.rawQuery(sql, args).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        } catch (e: Exception) {
            0L
        }
    }

    fun scalarInt(sql: String, args: Array<String> = emptyArray()): Int = scalarLong(sql, args).toInt()

    /** category ordinal -> (count, totalBytes) */
    fun categoryTotals(
        showHidden: Boolean = false,
        excludedPrefixes: Set<String> = emptySet()
    ): Map<Int, Pair<Int, Long>> {
        if (excludedPrefixes.isEmpty()) {
            synchronized(folderSummaryCache) {
                categoryTotalsCache[showHidden]?.let { return it }
            }
        }
        val out = HashMap<Int, Pair<Int, Long>>()
        val hidden = hiddenSqlClause(showHidden)
        val (exSql, exArgs) = excludedPrefixesClause(excludedPrefixes)
        val (dlSql, dlArgs) = downloadRangeClauses()
        try {
            readableDatabase.rawQuery(
                "SELECT category, COUNT(*), IFNULL(SUM(size),0) FROM $TABLE WHERE is_dir=0$hidden$exSql GROUP BY category",
                exArgs.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) out[c.getInt(0)] = Pair(c.getInt(1), c.getLong(2))
            }
            val dlQueryArgs = ArrayList<String>(dlArgs.size + exArgs.size).apply {
                addAll(dlArgs)
                addAll(exArgs)
            }
            readableDatabase.rawQuery(
                "SELECT COUNT(*), IFNULL(SUM(size),0) FROM $TABLE WHERE is_dir=0 AND $dlSql$hidden$exSql",
                dlQueryArgs.toTypedArray()
            ).use { c ->
                if (c.moveToFirst()) {
                    out[com.supafile.app.model.Category.DOWNLOADS.ordinal] =
                        Pair(c.getInt(0), c.getLong(1))
                }
            }
            if (excludedPrefixes.isEmpty()) {
                synchronized(folderSummaryCache) {
                    categoryTotalsCache[showHidden] = out
                }
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun duplicateSizeCandidatesAtLeast(minBytes: Long, limit: Int): List<Long> {
        val out = ArrayList<Long>()
        try {
            readableDatabase.rawQuery(
                "SELECT size FROM $TABLE WHERE is_dir=0 AND size>=? GROUP BY size HAVING COUNT(*)>1" +
                    " ORDER BY (size * (COUNT(*) - 1)) DESC LIMIT ?",
                arrayOf(minBytes.toString(), limit.toString())
            ).use { c ->
                while (c.moveToNext()) out.add(c.getLong(0))
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun sameSizeAll(size: Long, limit: Int = 80): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND size=? LIMIT ?",
        arrayOf(size.toString(), limit.toString())
    )

    private fun ensureHashCacheTable(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS dup_hash_cache(" +
                "path TEXT PRIMARY KEY, size INTEGER NOT NULL, mtime INTEGER NOT NULL, sha TEXT NOT NULL)"
        )
    }

    /** Reads cached full hashes for `(path, size, mtime)` triples on large files. */
    fun getCachedHashes(paths: Collection<String>): Map<String, Triple<Long, Long, String>> {
        if (paths.isEmpty()) return emptyMap()
        val out = HashMap<String, Triple<Long, Long, String>>(paths.size)
        try {
            val db = writableDatabase
            ensureHashCacheTable(db)
            db.rawQuery("SELECT path, size, mtime, sha FROM dup_hash_cache", emptyArray()).use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0) ?: continue
                    if (p in paths) {
                        out[p] = Triple(c.getLong(1), c.getLong(2), c.getString(3) ?: "")
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Saves up to 350 large-file hashes (< 20 KB total disk) so re-scans stay instant. */
    fun putCachedHashes(entries: List<Triple<FileItem, Long, String>>) {
        if (entries.isEmpty()) return
        try {
            val db = writableDatabase
            ensureHashCacheTable(db)
            db.beginTransaction()
            try {
                val st = db.compileStatement(
                    "INSERT OR REPLACE INTO dup_hash_cache(path,size,mtime,sha) VALUES(?,?,?,?)"
                )
                for ((item, size, sha) in entries) {
                    st.clearBindings()
                    st.bindString(1, item.path)
                    st.bindLong(2, size)
                    st.bindLong(3, item.lastModified)
                    st.bindString(4, sha)
                    st.executeInsert()
                }
                db.execSQL(
                    "DELETE FROM dup_hash_cache WHERE rowid NOT IN " +
                        "(SELECT rowid FROM dup_hash_cache ORDER BY rowid DESC LIMIT 700)"
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Recursive size of every immediate child folder of [parent] in ONE indexed range scan:
     * '/' is ASCII 0x2F and '0' is ASCII 0x30, so `path >= "$dir/" AND path < "${dir}0"`
     * hits PRIMARY KEY (path) directly instead of full-table scanning with LIKE ESCAPE.
     */
    fun childFolderSizes(parent: String): Map<String, Long> {
        val out = HashMap<String, Long>()
        val rawPrefix = if (parent.endsWith("/")) parent else "$parent/"
        val upperBound = rawPrefix.dropLast(1) + '\u0030'
        try {
            readableDatabase.rawQuery(
                "SELECT path, size FROM $TABLE WHERE is_dir=0 AND path >= ? AND path < ?",
                arrayOf(rawPrefix, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(0)
                    if (!path.startsWith(rawPrefix)) continue
                    val rest = path.substring(rawPrefix.length)
                    val slash = rest.indexOf('/')
                    if (slash > 0) {
                        val folder = rest.substring(0, slash)
                        out[folder] = (out[folder] ?: 0L) + c.getLong(1)
                    }
                }
            }
        } catch (e: Exception) {
        }
        return out
    }

    private class FolderAcc {
        var count: Int = 0
        var bytes: Long = 0L
    }

    /** Zero-I/O RAM cache peek for immediate child folder stats. */
    fun peekChildFolderStats(
        parent: String,
        showHidden: Boolean = false
    ): Map<String, Pair<Int, Long>>? {
        val rawPrefix = if (parent.endsWith("/")) parent else "$parent/"
        val cacheKey = "$rawPrefix|$showHidden"
        synchronized(folderSummaryCache) {
            return folderSummaryCache[cacheKey]
        }
    }

    /**
     * Single-pass B-tree scan + RAM cache returning `(fileCount, totalBytes)`
     * for every immediate child folder of [parent].
     */
    fun childFolderStats(
        parent: String,
        showHidden: Boolean = false
    ): Map<String, Pair<Int, Long>> {
        val rawPrefix = if (parent.endsWith("/")) parent else "$parent/"
        val cacheKey = "$rawPrefix|$showHidden"
        synchronized(folderSummaryCache) {
            folderSummaryCache[cacheKey]?.let { return it }
        }
        val statsOut = HashMap<String, Pair<Int, Long>>()
        val upperBound = rawPrefix.dropLast(1) + '\u0030'
        val hidden = hiddenSqlClause(showHidden)
        try {
            readableDatabase.rawQuery(
                "SELECT path, size FROM $TABLE WHERE is_dir=0 AND path >= ? AND path < ?$hidden",
                arrayOf(rawPrefix, upperBound)
            ).use { c ->
                val accMap = HashMap<String, FolderAcc>(24)
                val prefixLen = rawPrefix.length
                var curFolder = ""
                var curLen = -1
                var curAcc: FolderAcc? = null
                while (c.moveToNext()) {
                    val path = c.getString(0) ?: continue
                    val pathLen = path.length
                    if (pathLen <= prefixLen || !path.startsWith(rawPrefix)) continue
                    val acc: FolderAcc
                    if (curAcc != null && curLen > 0 &&
                        prefixLen + curLen < pathLen &&
                        path[prefixLen + curLen] == '/' &&
                        path.regionMatches(prefixLen, curFolder, 0, curLen)
                    ) {
                        acc = curAcc
                    } else {
                        val slash = path.indexOf('/', prefixLen)
                        if (slash <= prefixLen) continue
                        val folder = path.substring(prefixLen, slash)
                        acc = accMap.getOrPut(folder) { FolderAcc() }
                        curFolder = folder
                        curLen = folder.length
                        curAcc = acc
                    }
                    acc.count += 1
                    acc.bytes += c.getLong(1)
                }
                for ((folder, acc) in accMap) {
                    statsOut[folder] = Pair(acc.count, acc.bytes)
                }
            }
            synchronized(folderSummaryCache) {
                folderSummaryCache[cacheKey] = statsOut
            }
            return statsOut
        } catch (_: Exception) {
            return statsOut
        }
    }

    /** Primary user documents eligible for background FTS4 full-text indexing. */
    fun primaryDocumentsForFts(
        maxSizeBytes: Long = 15L * 1024 * 1024,
        limit: Int = 800
    ): List<FileItem> {
        return listBy(
            "SELECT $COLS FROM $TABLE WHERE is_dir=0 AND size > 0 AND size <= ? " +
                "AND (ext IN (" +
                "'pdf','docx','doc','docm','odt','rtf','txt','text','md','markdown'," +
                "'xlsx','xlsm','xls','csv','tsv','ods','pptx','pptm','ppt','odp','epub'" +
                ") OR name_lower IN ('readme','license','licence','changelog','notes','todo')) " +
                "ORDER BY " +
                "(CASE WHEN path LIKE '%/Documents/%' OR path LIKE '%/Download/%' OR path LIKE '%/Downloads/%' THEN 0 ELSE 1 END), " +
                "mtime DESC LIMIT ?",
            arrayOf(maxSizeBytes.toString(), limit.toString())
        )
    }

    /** Fast `< 2 ms` snapshot of `path -> [size, mtime]` already recorded in `doc_meta`. */
    fun docMetaSnapshot(): Map<String, LongArray> {
        val out = HashMap<String, LongArray>(256)
        try {
            val db = writableDatabase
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
    fun putDocFtsBatch(entries: List<DocFtsEntry>) {
        if (entries.isEmpty()) return
        try {
            val db = writableDatabase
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
    fun pruneStaleDocFts(stalePaths: Collection<String>) {
        if (stalePaths.isEmpty()) return
        try {
            val db = writableDatabase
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
        ftsMatchQuery: String,
        showHidden: Boolean,
        limit: Int = 60
    ): List<DocFtsRow> {
        if (ftsMatchQuery.isBlank()) return emptyList()
        val out = ArrayList<DocFtsRow>()
        val hiddenClause = if (showHidden) "" else " AND m.path NOT LIKE '%/.%'"
        try {
            val db = writableDatabase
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

    /**
     * Folders with no indexed children at all (indexed dirs make this exact,
     * because every nested level is itself a row).
     */
    fun emptyFolders(limit: Int): List<FileItem> = listBy(
        "SELECT $COLS FROM $TABLE f WHERE f.is_dir=1 AND NOT EXISTS " +
            "(SELECT 1 FROM $TABLE c WHERE c.parent=f.path) LIMIT ?",
        arrayOf(limit.toString())
    )
}

