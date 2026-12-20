package com.supafile.app.util

import android.content.Context
import android.content.SharedPreferences

/** SharedPreferences wrapper: settings, pinned folders, trash, and analyzer state. */
class AppPrefs(context: Context) {

    private val prefs: SharedPreferences = obtainPrefs(context)

    // Theme: 0=system, 1=light, 2=dark. Defaults to system so first cold-start splash matches.
    var themeMode: Int
        get() = prefs.getInt(KEY_THEME, 0)
        set(v) = prefs.edit().putInt(KEY_THEME, v).apply()

    /** Material You: take the colour palette from the wallpaper (Android 12+). */
    var dynamicColor: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC, false)
        set(v) = prefs.edit().putBoolean(KEY_DYNAMIC, v).apply()

    /** The welcome page has been shown and answered at least once. */
    var welcomeSeen: Boolean
        get() = prefs.getBoolean(KEY_WELCOME, false)
        set(v) = prefs.edit().putBoolean(KEY_WELCOME, v).apply()

    var showHidden: Boolean
        get() = prefs.getBoolean(KEY_HIDDEN, false)
        set(v) = prefs.edit().putBoolean(KEY_HIDDEN, v).apply()

    var showExtensions: Boolean
        get() = prefs.getBoolean(KEY_EXT, true)
        set(v) = prefs.edit().putBoolean(KEY_EXT, v).apply()

    var confirmDelete: Boolean
        get() = prefs.getBoolean(KEY_CONFIRM, true)
        set(v) = prefs.edit().putBoolean(KEY_CONFIRM, v).apply()

    /** When true, committed search terms are remembered for the search empty state. */
    var saveSearchHistory: Boolean
        get() = prefs.getBoolean(KEY_SEARCH_HISTORY, true)
        set(v) = prefs.edit().putBoolean(KEY_SEARCH_HISTORY, v).apply()

    /** LIST · GRID */
    var viewMode: String
        get() = prefs.getString(KEY_VIEW, "LIST") ?: "LIST"
        set(v) = prefs.edit().putString(KEY_VIEW, v).apply()

    /** 0 = small, 1 = medium, 2 = large */
    var textScale: Int
        get() = prefs.getInt(KEY_TEXT_SCALE, 1)
        set(v) = prefs.edit().putInt(KEY_TEXT_SCALE, v).apply()

    /** Grid columns, 2–5. */
    var gridColumns: Int
        get() = prefs.getInt(KEY_COLUMNS, 3).coerceIn(2, 5)
        set(v) = prefs.edit().putInt(KEY_COLUMNS, v.coerceIn(2, 5)).apply()

    /** Group the Images category into albums (one tile per folder). */
    var albumGrouping: Boolean
        get() = prefs.getBoolean(KEY_ALBUMS, true)
        set(v) = prefs.edit().putBoolean(KEY_ALBUMS, v).apply()

    /** Show the size of files *and* the recursive size of folders. */
    var showSizes: Boolean
        get() = prefs.getBoolean(KEY_SIZES, true)
        set(v) = prefs.edit().putBoolean(KEY_SIZES, v).apply()

    /** One-time marker ensuring upgraded installs prune excluded paths and VACUUM SQLite DBs. */
    var lightweightIndexV2: Boolean
        get() = prefs.getBoolean(KEY_LIGHTWEIGHT_INDEX_V2, false)
        set(v) = prefs.edit().putBoolean(KEY_LIGHTWEIGHT_INDEX_V2, v).apply()

    /** Per-folder sort override; falls back to global default when unset or [dir] is null. */
    fun sortFor(dir: java.io.File?): Pair<String, Boolean> {
        if (dir == null) return Pair(sortMode, sortAsc)
        val stored = prefs.getStringSet(KEY_SORT_DIRS, emptySet()) ?: emptySet()
        val path = dir.absolutePath
        stored.firstOrNull { it.startsWith(path + "|") }?.let { entry ->
            val parts = entry.split('|')
            if (parts.size == 3) return Pair(parts[1], parts[2] == "1")
        }
        return Pair(sortMode, sortAsc)
    }

    fun hasExplicitSortFor(dir: java.io.File?): Boolean {
        if (dir == null) return false
        val prefix = dir.absolutePath + "|"
        return (prefs.getStringSet(KEY_SORT_DIRS, emptySet()) ?: emptySet())
            .any { it.startsWith(prefix) }
    }

    fun setSortFor(dir: java.io.File?, mode: String, ascending: Boolean) {
        if (dir == null) {
            sortMode = mode
            sortAsc = ascending
            return
        }
        val path = dir.absolutePath
        val kept = (prefs.getStringSet(KEY_SORT_DIRS, emptySet()) ?: emptySet())
            .filterNot { it.startsWith(path + "|") }
            .toMutableList()
        kept.add("$path|$mode|${if (ascending) 1 else 0}")
        // Bounded: a deep tour of storage must not grow this without limit.
        val trimmed = kept.takeLast(MAX_SORT_MEMORY).toSet()
        prefs.edit().putStringSet(KEY_SORT_DIRS, trimmed).apply()
    }

    /** Sort remembered per Category (Images, Videos, Documents, Downloads, etc.); defaults to Newest first. */
    fun sortForCategory(categoryName: String): Pair<String, Boolean> {
        val key = "cat_v2:$categoryName"
        val stored = prefs.getStringSet(KEY_SORT_DIRS, emptySet()) ?: emptySet()
        stored.firstOrNull { it.startsWith("$key|") }?.let { entry ->
            val parts = entry.split('|')
            if (parts.size == 3) return Pair(parts[1], parts[2] == "1")
        }
        return Pair("DATE", false)
    }

    fun setSortForCategory(categoryName: String, mode: String, ascending: Boolean) {
        val key = "cat_v2:$categoryName"
        val kept = (prefs.getStringSet(KEY_SORT_DIRS, emptySet()) ?: emptySet())
            .filterNot { it.startsWith("$key|") || it.startsWith("cat:$categoryName|") }
            .toMutableList()
        kept.add("$key|$mode|${if (ascending) 1 else 0}")
        val trimmed = kept.takeLast(MAX_SORT_MEMORY).toSet()
        prefs.edit().putStringSet(KEY_SORT_DIRS, trimmed).apply()
    }

    var sortMode: String
        get() = prefs.getString(KEY_SORT, "NAME") ?: "NAME"
        set(v) = prefs.edit().putString(KEY_SORT, v).apply()

    var sortAsc: Boolean
        get() = prefs.getBoolean(KEY_SORT_ASC, true)
        set(v) = prefs.edit().putBoolean(KEY_SORT_ASC, v).apply()

    // ---- Trash ---------------------------------------------------------------
    /** "trashPath\toriginalPath\tdeletedAt\tbytes" lines, written by FileOps. */
    var trashManifest: String
        get() = prefs.getString(KEY_TRASH_MANIFEST, "") ?: ""
        set(v) = prefs.edit().putString(KEY_TRASH_MANIFEST, v).apply()

    // ---- Pinned quick-access folders on Home (preserves pin order) ----------
    fun pinnedFolders(): List<String> {
        cachedPinnedList?.let { return it }
        val raw = prefs.getString(KEY_PINNED_FOLDERS, "") ?: ""
        val parsed = if (raw.isEmpty()) emptyList()
        else raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        cachedPinnedList = parsed
        cachedPinnedSet = parsed.toHashSet()
        return parsed
    }

    fun togglePinnedFolder(path: String): Boolean {
        val list = pinnedFolders().toMutableList()
        val nowPinned = if (list.remove(path)) {
            false
        } else {
            list.add(path)
            true
        }
        setPinnedFolders(list)
        return nowPinned
    }

    fun setPinnedFolders(paths: List<String>) {
        val clean = paths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        cachedPinnedList = clean
        cachedPinnedSet = clean.toHashSet()
        prefs.edit().putString(KEY_PINNED_FOLDERS, clean.joinToString("\n")).apply()
    }

    // ---- Index-locked folders (excluded from SQLite index, search & cleanup) -
    fun lockedFolders(): List<String> {
        cachedLockedList?.let { return it }
        val raw = prefs.getString(KEY_LOCKED_FOLDERS, "") ?: ""
        val parsed = if (raw.isEmpty()) emptyList()
        else raw.split('\n')
            .map { it.trim().trimEnd('/').ifEmpty { "/" } }
            .filter { it.isNotEmpty() && it != "/" }
            .distinct()
        cachedLockedList = parsed
        cachedLockedSet = parsed.toHashSet()
        return parsed
    }

    fun lockedFoldersSet(): Set<String> {
        cachedLockedSet?.let { return it }
        lockedFolders()
        return cachedLockedSet ?: emptySet()
    }

    fun isFolderLocked(path: String): Boolean {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty()) return false
        return lockedFoldersSet().contains(clean)
    }

    /** True when [path] is a locked folder itself or any file/subfolder inside one. */
    fun isPathInsideLockedFolder(path: String): Boolean {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty()) return false
        val roots = lockedFolders()
        if (roots.isEmpty()) return false
        if (lockedFoldersSet().contains(clean)) return true
        return roots.any { root -> clean.startsWith("$root/") }
    }

    /** True when [path] is a locked folder OR an ancestor directory containing a locked folder. */
    fun containsOrIsLockedFolder(path: String): Boolean {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty()) return false
        val roots = lockedFolders()
        if (roots.isEmpty()) return false
        if (lockedFoldersSet().contains(clean)) return true
        return roots.any { root -> root.startsWith("$clean/") }
    }

    /** Preserves folder locks when a locked folder (or its ancestor) is renamed or moved. */
    fun relocateLockedPaths(oldPath: String, newPath: String) {
        val from = oldPath.trim().trimEnd('/')
        val to = newPath.trim().trimEnd('/')
        if (from.isEmpty() || to.isEmpty() || from == to) return
        val roots = lockedFolders()
        if (roots.isEmpty()) return
        var changed = false
        val updated = roots.map { root ->
            when {
                root == from -> {
                    changed = true
                    to
                }
                root.startsWith("$from/") -> {
                    changed = true
                    to + root.substring(from.length)
                }
                else -> root
            }
        }
        if (changed) setLockedFolders(updated)
    }

    /** Preserves folder locks, Home pins, and saved Browse tabs across single or batch renames. */
    fun relocateAllPaths(renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        val locked = lockedFolders()
        if (locked.isNotEmpty()) {
            val nextLocked = locked.map { com.supafile.app.model.FileUtils.relocatePath(it, renames) }
            if (nextLocked != locked) setLockedFolders(nextLocked)
        }
        val pinned = pinnedFolders()
        if (pinned.isNotEmpty()) {
            val nextPinned = pinned.map { com.supafile.app.model.FileUtils.relocatePath(it, renames) }
            if (nextPinned != pinned) setPinnedFolders(nextPinned)
        }
    }

    fun setLockedFolders(paths: List<String>) {
        val clean = paths
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() && it != "/" }
            .distinct()
        cachedLockedList = clean
        cachedLockedSet = clean.toHashSet()
        prefs.edit().putString(KEY_LOCKED_FOLDERS, clean.joinToString("\n")).apply()
    }

    /** Folder & file icon/thumbnail size scale in percent (70–150, default 100). */
    var itemScalePercent: Int
        get() = prefs.getInt(KEY_ITEM_SCALE, 100).coerceIn(70, 150)
        set(v) = prefs.edit().putInt(KEY_ITEM_SCALE, v.coerceIn(70, 150)).apply()

    // ---- Instant Frame-0 Home category snapshot -----------------------------
    fun saveCategorySnapshot(showHidden: Boolean, totalsByName: Map<String, Pair<Int, Long>>) {
        val key = if (showHidden) KEY_CAT_SNAP_HIDDEN else KEY_CAT_SNAP_VISIBLE
        val encoded = totalsByName.entries.joinToString("\n") { (name, pair) ->
            "$name|${pair.first}|${pair.second}"
        }
        if (prefs.getString(key, null) != encoded) {
            prefs.edit().putString(key, encoded).apply()
        }
    }

    fun loadCategorySnapshot(showHidden: Boolean): Map<String, Pair<Int, Long>>? {
        val key = if (showHidden) KEY_CAT_SNAP_HIDDEN else KEY_CAT_SNAP_VISIBLE
        val raw = prefs.getString(key, null) ?: return null
        if (raw.isEmpty()) return null
        val out = HashMap<String, Pair<Int, Long>>(12)
        for (line in raw.split('\n')) {
            val parts = line.split('|')
            if (parts.size != 3) continue
            val count = parts[1].toIntOrNull() ?: continue
            val bytes = parts[2].toLongOrNull() ?: continue
            out[parts[0]] = count to bytes
        }
        return out.takeIf { it.isNotEmpty() }
    }

    companion object {
        @Volatile private var sharedPrefs: SharedPreferences? = null
        @Volatile private var cachedPinnedList: List<String>? = null
        @Volatile private var cachedPinnedSet: Set<String>? = null
        @Volatile private var cachedLockedList: List<String>? = null
        @Volatile private var cachedLockedSet: Set<String>? = null

        fun obtainPrefs(context: Context): SharedPreferences {
            sharedPrefs?.let { return it }
            return synchronized(this) {
                sharedPrefs ?: context.applicationContext
                    .getSharedPreferences("supafile_prefs", Context.MODE_PRIVATE)
                    .also { sharedPrefs = it }
            }
        }
        const val TRASH_RETENTION_DAYS = 30
        private const val KEY_THEME = "theme_mode"
        const val KEY_DYNAMIC = "dynamic_color"
        private const val KEY_WELCOME = "welcome_seen"
        private const val KEY_HIDDEN = "show_hidden"
        private const val KEY_EXT = "show_ext"
        private const val KEY_CONFIRM = "confirm_delete"
        private const val KEY_SEARCH_HISTORY = "save_search_history"
        private const val KEY_VIEW = "view_mode"
        private const val KEY_TEXT_SCALE = "text_scale"
        private const val KEY_COLUMNS = "grid_columns"
        private const val KEY_ITEM_SCALE = "item_scale_pct"
        private const val KEY_SIZES = "show_sizes"
        private const val KEY_ALBUMS = "album_grouping"
        private const val KEY_LIGHTWEIGHT_INDEX_V2 = "lightweight_index_v2"
        private const val KEY_SORT = "sort_mode"
        private const val KEY_SORT_DIRS = "sort_by_folder"
        private const val MAX_SORT_MEMORY = 120
        private const val KEY_SORT_ASC = "sort_asc"
        private const val KEY_TRASH_MANIFEST = "trash_manifest"
        private const val KEY_PINNED_FOLDERS = "pinned_folders_v1"
        private const val KEY_LOCKED_FOLDERS = "locked_folders_v1"
        private const val KEY_CAT_SNAP_VISIBLE = "home_cat_snap_v1_0"
        private const val KEY_CAT_SNAP_HIDDEN = "home_cat_snap_v1_1"
    }
}

