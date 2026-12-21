package com.supafile.app.model

/**
 * The sort setting for folder browsing.
 *
 * Browse — a folder, or an album opened from Categories — reads and writes this one value and is
 * the only screen that lets you change it. Trash is fixed at [NEWEST_FIRST] and the Vault at
 * [DEFAULT]; both still go through the same comparator, so folders-first, natural names and the
 * tie-breakers behave identically everywhere.
 *
 * It used to be five separate stores (a per-folder `StringSet`, a per-category variant of it, and
 * two private `SharedPreferences` files for Vault and Apps), which let screens silently disagree.
 */
data class SortState(val mode: SortMode, val ascending: Boolean) {

    companion object {
        /**
         * Name order, ascending — what Browse, the Vault and the cache use as their baseline.
         *
         * Categories no longer opens here: see `AppPrefs.CATEGORY_SORT_DEFAULT`. Kept as the
         * tolerant parse fallback so an unreadable preference degrades to a stable order rather
         * than throwing.
         */
        val DEFAULT = SortState(SortMode.NAME, ascending = true)

        /**
         * Newest first — what Trash always uses.
         *
         * Trash is a short list you scan for something deleted by mistake, so recency is the only
         * useful order and there is no sort control for it.
         */
        val NEWEST_FIRST = SortState(SortMode.DATE, ascending = false)

        /** Tolerant parse: an unknown or absent mode falls back to [DEFAULT]'s mode. */
        fun parse(mode: String?, ascending: Boolean): SortState {
            val parsed = runCatching { SortMode.valueOf(mode.orEmpty()) }.getOrNull()
            return SortState(parsed ?: DEFAULT.mode, ascending)
        }
    }
}

/**
 * The three fields every sortable row has to expose, so one comparator can order all of them.
 *
 * Each row type names these differently (`FileItem.size` vs `VaultManager.Entry.size` vs
 * `Album.bytes`, `lastModified` vs `addedAt` vs `lastUpdated`); callers map their own type into
 * this shape once and inherit identical ordering rules, including the tie-breaker and the
 * folders-first rule.
 */
data class SortKey(val name: String, val size: Long, val date: Long)

/**
 * The single ordering implementation for the app.
 *
 * Folders always precede files regardless of [SortState.ascending]: the folders-first clause is
 * applied outside the direction flip, so reversing the order never sinks folders below files.
 * Size and Date ties break on natural name order, ascending, in both directions.
 */
object SortOrder {

    fun <T> comparator(
        state: SortState,
        keyOf: (T) -> SortKey,
        isFolder: (T) -> Boolean
    ): Comparator<T> {
        val ordered: Comparator<T> = when (state.mode) {
            SortMode.NAME -> {
                val base = compareBy<T, String>(FileUtils.NATURAL_NAME_ORDER) { keyOf(it).name }
                if (state.ascending) base else base.reversed()
            }
            SortMode.SIZE -> {
                val base = compareBy<T> { keyOf(it).size }
                (if (state.ascending) base else base.reversed())
                    .thenBy(FileUtils.NATURAL_NAME_ORDER) { keyOf(it).name }
            }
            SortMode.DATE -> {
                val base = compareBy<T> { keyOf(it).date }
                (if (state.ascending) base else base.reversed())
                    .thenBy(FileUtils.NATURAL_NAME_ORDER) { keyOf(it).name }
            }
        }
        return compareBy<T> { !isFolder(it) }.then(ordered)
    }

    /**
     * Orders [items], substituting recursive folder sizes from [sizes] (keyed by path) so folders
     * rank by real size rather than the `0` their [FileItem.size] usually carries.
     */
    fun sortFileItems(
        items: List<FileItem>,
        sizes: Map<String, Long>,
        state: SortState
    ): List<FileItem> {
        if (items.size < 2) return items
        return items.sortedWith(
            comparator(
                state = state,
                keyOf = { item ->
                    SortKey(
                        name = item.name,
                        size = if (item.isDirectory) (sizes[item.path] ?: 0L) else item.size,
                        date = item.lastModified
                    )
                },
                isFolder = { it.isDirectory }
            )
        )
    }
}
