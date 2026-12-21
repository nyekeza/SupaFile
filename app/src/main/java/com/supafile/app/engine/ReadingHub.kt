package com.supafile.app.engine

import android.content.Context
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * Tracks document/media reading progress ("Continue reading"), starred quick-access files,
 * and incoming files across Downloads, WhatsApp, Telegram, and SupaBeam ("Just arrived").
 */
object ReadingHub {

    private const val PREFS_NAME = "supafile_reading_hub"
    private const val KEY_PROGRESS = "progress_v1"
    private const val KEY_STARRED = "starred_v1"
    private const val KEY_RECENT = "recent_v1"
    private const val MAX_PROGRESS_ITEMS = 60
    private const val MAX_RECENT_ITEMS = 20

    enum class Kind { PDF, DOC, MEDIA }

    data class ProgressEntry(
        val path: String,
        val position: Int,
        val total: Int,
        val kind: Kind,
        val updatedAt: Long
    ) {
        fun formatSummary(): String = when (kind) {
            Kind.PDF -> {
                val safeTotal = total.coerceAtLeast(1)
                val page = (position + 1).coerceIn(1, safeTotal)
                val pct = ((page * 100f) / safeTotal).roundToInt().coerceIn(1, 100)
                "Page $page of $safeTotal · $pct%"
            }
            Kind.DOC -> {
                val pct = if (total <= 0) 0 else ((position * 100f) / total).roundToInt().coerceIn(1, 99)
                "$pct% read"
            }
            Kind.MEDIA -> "${formatDurationSec(position)} / ${formatDurationSec(total)}"
        }
    }

    data class ResumeCard(
        val item: FileItem,
        val entry: ProgressEntry
    )

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        for (l in listeners) runCatching { l() }
    }

    private fun store(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getProgress(context: Context, path: String): ProgressEntry? {
        if (path.isBlank()) return null
        return readAllProgress(context).firstOrNull { it.path == path }
    }

    @Synchronized
    fun saveProgress(
        context: Context,
        path: String,
        position: Int,
        total: Int,
        kind: Kind
    ) {
        if (path.isBlank() || total <= 0) return
        val app = context.applicationContext
        if (path.startsWith(app.cacheDir.absolutePath)) return
        if (FileOps.isPendingOrTrashedName(File(path).name)) return

        // Drop completed items from "Continue reading" once the user reaches the end.
        val finished = when (kind) {
            Kind.PDF -> total <= 1 || position >= total - 1 && position == 0
            Kind.DOC -> position <= 20
            Kind.MEDIA -> position < 5 || (total > 10 && position >= total - 4)
        }
        val current = readAllProgress(app).filterNot { it.path == path }.toMutableList()
        if (!finished && position > 0) {
            current.add(
                0,
                ProgressEntry(
                    path = path,
                    position = position.coerceAtLeast(0),
                    total = total.coerceAtLeast(1),
                    kind = kind,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } else if (kind == Kind.PDF && total >= 2 && position >= 1) {
            current.add(
                0,
                ProgressEntry(
                    path = path,
                    position = position,
                    total = total,
                    kind = kind,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        writeAllProgress(app, current.take(MAX_PROGRESS_ITEMS))
        notifyChanged()
    }

    @Synchronized
    fun clearProgress(context: Context, path: String) {
        val current = readAllProgress(context)
        val filtered = current.filterNot { it.path == path }
        if (filtered.size != current.size) {
            writeAllProgress(context, filtered)
            notifyChanged()
        }
    }

    fun continueReading(context: Context, prefs: AppPrefs, limit: Int = 8): List<ResumeCard> {
        val entries = synchronized(this) { readAllProgress(context) }
        if (entries.isEmpty()) return emptyList()
        val out = ArrayList<ResumeCard>(limit)
        val stalePaths = ArrayList<String>()
        for (e in entries) {
            if (prefs.isPathInsideLockedFolder(e.path)) continue
            val f = File(e.path)
            if (!f.isFile || FileOps.isPendingOrTrashedName(f.name)) {
                if (!f.exists()) stalePaths.add(e.path)
                continue
            }
            if (!prefs.showHidden && f.name.startsWith(".")) continue
            // Hide PDFs finished on the very last page unless they're still mid-document.
            if (e.kind == Kind.PDF && e.total > 2 && e.position >= e.total - 1) continue
            out.add(ResumeCard(FileItem.fromFile(f), e))
            if (out.size >= limit) break
        }
        if (stalePaths.isNotEmpty()) forgetPaths(context, stalePaths)
        return out
    }

    // ---- Quick access (Starred files) ----

    @Synchronized
    fun isStarred(context: Context, path: String): Boolean =
        readStarredPaths(context).contains(path)

    @Synchronized
    fun toggleStar(context: Context, path: String): Boolean {
        val list = readStarredPaths(context).toMutableList()
        val nowStarred = if (list.contains(path)) {
            list.remove(path)
            false
        } else {
            list.add(0, path)
            true
        }
        writeStarredPaths(context, list)
        notifyChanged()
        return nowStarred
    }

    fun starredFiles(context: Context, prefs: AppPrefs): List<FileItem> {
        val paths = synchronized(this) { readStarredPaths(context) }
        if (paths.isEmpty()) return emptyList()
        val out = ArrayList<FileItem>(paths.size)
        val missing = ArrayList<String>()
        for (p in paths) {
            if (prefs.isPathInsideLockedFolder(p)) continue
            val f = File(p)
            if (!f.exists()) {
                missing.add(p)
                continue
            }
            if (FileOps.isPendingOrTrashedName(f.name)) continue
            if (!prefs.showHidden && f.name.startsWith(".")) continue
            out.add(FileItem.fromFile(f))
        }
        if (missing.isNotEmpty()) forgetPaths(context, missing)
        return out
    }

    // ---- "Just Arrived" category feed ----

    /**
     * Merges the 7-day SQLite recency query with a fast shallow scan of incoming directories
     * (`Download`, `WhatsApp`, `Telegram`, `SupaBeam`, `Screenshots`, `Bluetooth`) so newly
     * received files appear immediately even before a background index pass completes.
     */
    fun recentIncoming(
        context: Context,
        prefs: AppPrefs,
        limit: Int = 5000,
        showHidden: Boolean = prefs.showHidden
    ): List<FileItem> {
        val cutoff = System.currentTimeMillis() - FileUtils.JUST_ARRIVED_WINDOW_MS
        val merged = LinkedHashMap<String, FileItem>(minOf(limit, 256))
        val staleIndexed = ArrayList<String>(8)

        for (item in Repo.index(context).justArrived(cutoff, limit, showHidden)) {
            if (!isEligibleIncoming(item.path, item.name, prefs, showHidden)) continue
            if (File(item.path).isFile) {
                merged[item.path] = item
            } else {
                staleIndexed.add(item.path)
            }
        }
        if (staleIndexed.isNotEmpty()) {
            val app = context.applicationContext
            com.supafile.app.util.AppExecutors.io {
                Repo.forgetPaths(app, staleIndexed)
            }
        }

        for (dir in incomingHotDirectories()) {
            for (child in FileUtils.listChildren(dir, showHidden)) {
                if (child.isDirectory || child.lastModified < cutoff) continue
                if (!isEligibleIncoming(child.path, child.name, prefs, showHidden)) continue
                val existing = merged[child.path]
                if (existing == null || child.lastModified > existing.lastModified) {
                    merged[child.path] = child
                }
            }
        }

        return FileUtils.sortItems(merged.values.toList(), com.supafile.app.model.SortMode.DATE, ascending = false)
            .take(limit)
    }

    private fun isEligibleIncoming(
        path: String,
        name: String,
        prefs: AppPrefs,
        showHidden: Boolean = prefs.showHidden
    ): Boolean {
        if (name.isEmpty() || FileOps.isPendingOrTrashedName(name)) return false
        if (!showHidden && (name.startsWith(".") || FileUtils.isHiddenPath(path))) return false
        if (Excluder.isExcludedFile(name, path)) return false
        if (prefs.isPathInsideLockedFolder(path)) return false
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith(".crdownload") || lower.endsWith(".part") || lower.endsWith(".tmp")) return false
        return true
    }

    private fun incomingHotDirectories(): List<File> {
        val root = FileUtils.internalRoot()
        val candidates = listOf(
            File(root, "Download"),
            File(root, "Download/SupaBeam"),
            File(root, "Documents"),
            File(root, "Pictures/Screenshots"),
            File(root, "DCIM/Screenshots"),
            File(root, "Bluetooth"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video"),
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Audio"),
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Documents"),
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images"),
            File(root, "WhatsApp/Media/WhatsApp Documents"),
            File(root, "WhatsApp/Media/WhatsApp Images"),
            File(root, "Telegram/Telegram Documents"),
            File(root, "Telegram/Telegram Images"),
            File(root, "Telegram/Telegram Video"),
            File(root, "Android/media/org.telegram.messenger/Telegram/Telegram Documents"),
            File(root, "Android/media/org.telegram.messenger/Telegram/Telegram Images")
        )
        return candidates.filter { it.isDirectory && it.canRead() }
    }

    /** Human-readable origin label for incoming files (`WhatsApp`, `Downloads`, `SupaBeam`, etc.). */
    fun sourceBadge(path: String): String {
        val lower = path.replace('\\', '/').lowercase(Locale.ROOT)
        return when {
            lower.contains("com.whatsapp.w4b") || lower.contains("whatsapp business") -> "WhatsApp Business"
            lower.contains("whatsapp") -> "WhatsApp"
            lower.contains("telegram") -> "Telegram"
            lower.contains("/supabeam/") || lower.endsWith("/supabeam") -> "SupaBeam"
            lower.contains("/screenshots/") -> "Screenshot"
            lower.contains("/download/") || lower.endsWith("/download") -> "Downloads"
            lower.contains("/dcim/camera/") -> "Camera"
            lower.contains("/bluetooth/") -> "Bluetooth"
            lower.contains("/documents/") -> "Documents"
            else -> File(path).parentFile?.let { FileUtils.displayName(it) }.orEmpty().ifBlank { "Phone" }
        }
    }

    /** Friendly relative timestamp (`Just now`, `14m ago`, `3h ago`, `Yesterday`, `Dec 6`). */
    fun relativeTime(mtimeMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (mtimeMs <= 0L) return ""
        val diff = (nowMs - mtimeMs).coerceAtLeast(0L)
        val mins = diff / 60_000L
        val hours = diff / 3_600_000L
        return when {
            mins < 1L -> "Just now"
            mins < 60L -> "${mins}m ago"
            hours < 24L -> "${hours}h ago"
            else -> dayAgoLabel(mtimeMs, nowMs)
        }
    }

    /** Localised variant of [relativeTime] for UI code that has string resources to hand. */
    fun relativeTime(
        context: Context,
        mtimeMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        if (mtimeMs <= 0L) return ""
        val diff = (nowMs - mtimeMs).coerceAtLeast(0L)
        val mins = diff / 60_000L
        val hours = diff / 3_600_000L
        return when {
            mins < 1L -> context.getString(com.supafile.app.R.string.time_just_now)
            mins < 60L -> context.getString(com.supafile.app.R.string.time_minutes_ago, mins.toInt())
            hours < 24L -> context.getString(com.supafile.app.R.string.time_hours_ago, hours.toInt())
            else -> dayAgoLabel(mtimeMs, nowMs)
        }
    }

    /**
     * Whole days after the first 24 hours, floored rather than rounded so a file can never claim
     * to be older than it is. One day reads `Yesterday`; beyond a week an absolute date is more
     * useful than "23d ago".
     */
    private fun dayAgoLabel(mtimeMs: Long, nowMs: Long): String {
        val days = ((nowMs - mtimeMs).coerceAtLeast(0L)) / 86_400_000L
        return when {
            days == 1L -> "Yesterday"
            days < 7L -> "${days}d ago"
            else -> SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(mtimeMs))
        }
    }

    fun formatDurationSec(sec: Int): String {
        val total = sec.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    // ---- Path lifecycle sync (Trash / Vault / Delete / Rename) ----

    @Synchronized
    fun forgetPaths(context: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val prefixes = paths.map { it.trimEnd('/') }
        fun matchesAny(candidate: String): Boolean =
            prefixes.any { p -> candidate == p || candidate.startsWith("$p/") }

        val prog = readAllProgress(context)
        val nextProg = prog.filterNot { matchesAny(it.path) }
        val starred = readStarredPaths(context)
        val nextStarred = starred.filterNot { matchesAny(it) }
        var changed = false
        if (nextProg.size != prog.size) {
            writeAllProgress(context, nextProg)
            changed = true
        }
        if (nextStarred.size != starred.size) {
            writeStarredPaths(context, nextStarred)
            changed = true
        }
        if (changed) notifyChanged()
    }

    @Synchronized
    fun relocatePaths(context: Context, renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        val prog = readAllProgress(context)
        var changed = false
        val nextProg = prog.map { entry ->
            val mapped = FileUtils.relocatePath(entry.path, renames)
            if (mapped != entry.path) {
                changed = true
                entry.copy(path = mapped)
            } else entry
        }
        val starred = readStarredPaths(context)
        val nextStarred = starred.map { path ->
            val mapped = FileUtils.relocatePath(path, renames)
            if (mapped != path) changed = true
            mapped
        }.distinct()
        if (changed) {
            writeAllProgress(context, nextProg)
            writeStarredPaths(context, nextStarred)
            notifyChanged()
        }
    }

    // ---- Serialization helpers ----

    private fun readAllProgress(context: Context): List<ProgressEntry> {
        val raw = store(context).getString(KEY_PROGRESS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<ProgressEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val path = obj.optString("p")
                if (path.isBlank()) continue
                val kind = runCatching { Kind.valueOf(obj.optString("k", "PDF")) }.getOrDefault(Kind.PDF)
                out.add(
                    ProgressEntry(
                        path = path,
                        position = obj.optInt("pos", 0),
                        total = obj.optInt("tot", 1),
                        kind = kind,
                        updatedAt = obj.optLong("t", 0L)
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeAllProgress(context: Context, entries: List<ProgressEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("p", e.path)
                    .put("pos", e.position)
                    .put("tot", e.total)
                    .put("k", e.kind.name)
                    .put("t", e.updatedAt)
            )
        }
        store(context).edit().putString(KEY_PROGRESS, arr.toString()).apply()
    }

    private fun readStarredPaths(context: Context): List<String> {
        val raw = store(context).getString(KEY_STARRED, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val p = arr.optString(i)
                if (p.isNotBlank()) out.add(p)
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeStarredPaths(context: Context, paths: List<String>) {
        val arr = JSONArray()
        paths.forEach { arr.put(it) }
        store(context).edit().putString(KEY_STARRED, arr.toString()).apply()
    }

    // ---- Recent files ----

    @Synchronized
    fun recordRecent(context: Context, path: String) {
        if (path.isBlank()) return
        val app = context.applicationContext
        if (path.startsWith(app.cacheDir.absolutePath)) return
        if (FileOps.isPendingOrTrashedName(File(path).name)) return
        val list = readRecentPaths(app).toMutableList()
        list.remove(path)
        list.add(0, path)
        writeRecentPaths(app, list.take(MAX_RECENT_ITEMS))
        notifyChanged()
    }

    /** Empties the "Recently opened" feed without touching stars or reading progress. */
    @Synchronized
    fun clearRecent(context: Context) {
        val app = context.applicationContext
        if (readRecentPaths(app).isEmpty()) return
        writeRecentPaths(app, emptyList())
        notifyChanged()
    }

    fun recentFiles(context: Context, prefs: AppPrefs, limit: Int = 12): List<FileItem> {
        val paths = synchronized(this) { readRecentPaths(context) }
        if (paths.isEmpty()) return emptyList()
        val out = ArrayList<FileItem>(limit)
        val stale = ArrayList<String>()
        for (p in paths) {
            if (prefs.isPathInsideLockedFolder(p)) continue
            val f = File(p)
            if (!f.exists() || FileOps.isPendingOrTrashedName(f.name)) {
                if (!f.exists()) stale.add(p)
                continue
            }
            if (!prefs.showHidden && f.name.startsWith(".")) continue
            out.add(FileItem.fromFile(f))
            if (out.size >= limit) break
        }
        if (stale.isNotEmpty()) forgetPaths(context, stale)
        return out
    }

    private fun readRecentPaths(context: Context): List<String> {
        val raw = store(context).getString(KEY_RECENT, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val p = arr.optString(i)
                if (p.isNotBlank()) out.add(p)
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeRecentPaths(context: Context, paths: List<String>) {
        val arr = JSONArray()
        paths.forEach { arr.put(it) }
        store(context).edit().putString(KEY_RECENT, arr.toString()).apply()
    }
}

