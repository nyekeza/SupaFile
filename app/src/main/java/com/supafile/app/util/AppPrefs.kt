package com.supafile.app.util

import android.content.Context
import android.content.SharedPreferences
import com.supafile.app.model.SortMode
import com.supafile.app.model.SortState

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

    /** First-run goal chosen on the welcome screen; "" when unset or skipped. */
    var firstRunGoal: String
        get() = prefs.getString(KEY_FIRST_RUN_GOAL, "") ?: ""
        set(v) = prefs.edit().putString(KEY_FIRST_RUN_GOAL, v).apply()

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

    /**
     * The sort setting for folder browsing, and the only sort the user can change.
     *
     * Browse and an album opened from Categories read and write this value. Trash is fixed at
     * `SortState.NEWEST_FIRST` (newest first) and the Vault at `SortState.DEFAULT`, so this
     * property no longer affects them. The old per-folder and per-category overrides are ignored:
     * they made the same sheet mean different things depending on where it was opened.
     *
     * Browse keeps the name-ascending default it has always had; only Categories opens on
     * [CATEGORY_SORT_DEFAULT].
     */
    var sort: SortState
        get() = SortState.parse(
            mode = prefs.getString(KEY_SORT, null),
            ascending = prefs.getBoolean(KEY_SORT_ASC, true)
        )
        set(v) = prefs.edit()
            .putString(KEY_SORT, v.mode.name)
            .putBoolean(KEY_SORT_ASC, v.ascending)
            .apply()

    /**
     * The Categories sort, kept separate from [sort].
     *
     * Categories aggregates everything and is banded by date, so it opens newest first and stays
     * there unless the user picks something else in its own sort sheet. An install that never
     * sorted Categories starts on [CATEGORY_SORT_DEFAULT].
     */
    var categorySort: SortState
        get() = if (!prefs.contains(KEY_CATEGORY_SORT)) {
            CATEGORY_SORT_DEFAULT
        } else {
            SortState.parse(
                mode = prefs.getString(KEY_CATEGORY_SORT, null),
                ascending = prefs.getBoolean(KEY_CATEGORY_SORT_ASC, true)
            )
        }
        set(v) = prefs.edit()
            .putString(KEY_CATEGORY_SORT, v.mode.name)
            .putBoolean(KEY_CATEGORY_SORT_ASC, v.ascending)
            .apply()

    /**
     * Whether a list is banded with `Today` / `Yesterday` / `<Month>` headings.
     *
     * Separate from the sort mode on purpose: order and visual grouping are different
     * decisions. The switch is offered only where it applies — the Categories view, which opens
     * newest first — because the bands are derived from consecutive timestamps and would scatter
     * under name or size order.
     */
    var groupByDate: Boolean
        get() = prefs.getBoolean(KEY_GROUP_BY_DATE, true)
        set(v) = prefs.edit().putBoolean(KEY_GROUP_BY_DATE, v).apply()

    /** Drops the pre-1.4 per-folder/per-category sort map so it cannot be resurrected. */
    fun clearLegacySortMemory() {
        if (prefs.contains(KEY_SORT_DIRS)) prefs.edit().remove(KEY_SORT_DIRS).apply()
    }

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

        /**
         * What Categories opens on before the user has ever sorted it: newest first.
         *
         * Distinct from [SortState.DEFAULT] (name order), which Browse, the Vault and the
         * directory cache still use. Keeping them separate means a default change in one cannot
         * silently reorder the other.
         */
        val CATEGORY_SORT_DEFAULT = SortState(SortMode.DATE, ascending = false)

        private const val KEY_THEME = "theme_mode"
        const val KEY_DYNAMIC = "dynamic_color"
        private const val KEY_WELCOME = "welcome_seen"
        private const val KEY_FIRST_RUN_GOAL = "first_run_goal"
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
        private const val KEY_SORT_ASC = "sort_asc"
        private const val KEY_CATEGORY_SORT = "category_sort_mode"
        private const val KEY_CATEGORY_SORT_ASC = "category_sort_asc"
        private const val KEY_GROUP_BY_DATE = "group_by_date"
        private const val KEY_TRASH_MANIFEST = "trash_manifest"
        private const val KEY_PINNED_FOLDERS = "pinned_folders_v1"
        private const val KEY_LOCKED_FOLDERS = "locked_folders_v1"
        private const val KEY_CAT_SNAP_VISIBLE = "home_cat_snap_v1_0"
        private const val KEY_CAT_SNAP_HIDDEN = "home_cat_snap_v1_1"
    }
}

