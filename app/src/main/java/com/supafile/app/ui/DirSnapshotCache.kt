package com.supafile.app.ui

import android.content.Context
import android.util.LruCache
import com.supafile.app.engine.Excluder
import com.supafile.app.engine.Repo
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.SortMode
import com.supafile.app.model.SortOrder
import com.supafile.app.model.SortState
import com.supafile.app.util.AppPrefs
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Single-source-of-truth in-RAM directory snapshot cache (`LruCache` + warm Internal Storage root)
 * and folder snapshot builder shared by cold-start prewarming and [BrowseFragment].
 */
internal object DirSnapshotCache {

    data class Snapshot(
        val items: List<FileItem>,
        val sizes: Map<String, Long>,
        val counts: Map<String, Int>,
        val hiddenCount: Int
    )

    private data class WarmRootEntry(
        val showHidden: Boolean,
        val state: SortState,
        val snapshot: Snapshot
    )

    private val lru = LruCache<String, Snapshot>(48)

    @Volatile
    private var warmRoot: WarmRootEntry? = null

    private fun key(path: String, showHidden: Boolean, state: SortState): String =
        "$path|$showHidden|${state.mode.name}|${state.ascending}"

    fun get(path: String, showHidden: Boolean, state: SortState): Snapshot? =
        lru.get(key(path, showHidden, state))

    fun getWarmRoot(showHidden: Boolean, state: SortState): Snapshot? =
        warmRoot?.takeIf {
            it.showHidden == showHidden &&
                it.state == state &&
                it.snapshot.items.isNotEmpty()
        }?.snapshot

    fun put(path: String, showHidden: Boolean, state: SortState, snapshot: Snapshot) {
        lru.put(key(path, showHidden, state), snapshot)
        if (path == FileUtils.internalRoot().absolutePath) {
            warmRoot = WarmRootEntry(showHidden, state, snapshot)
        }
    }

    fun invalidate() {
        lru.evictAll()
        warmRoot = null
    }

    /**
     * Lightweight DirectoryStream child counter capped at [cap] entries so giant
     * unindexed project folders never allocate massive `File.list()` String arrays.
     */
    fun countImmediateEntriesFast(dirPath: String, showHidden: Boolean, cap: Int = 2000): Int? {
        return try {
            Files.newDirectoryStream(Paths.get(dirPath)).use { stream ->
                var count = 0
                for (entry in stream) {
                    val name = entry.fileName?.toString() ?: continue
                    if (!showHidden && name.startsWith(".")) continue
                    count++
                    if (count >= cap) break
                }
                count
            }
        } catch (_: Throwable) {
            val names = runCatching { File(dirPath).list() }.getOrNull() ?: return null
            if (showHidden) names.size else names.count { !it.startsWith(".") }
        }
    }

    fun sortItems(
        items: List<FileItem>,
        sizes: Map<String, Long>,
        state: SortState
    ): List<FileItem> = SortOrder.sortFileItems(items, sizes, state)

    /**
     * Canonical folder snapshot builder (subfolder counts, sizes, covers, sort, and hidden count)
     * shared across `prewarmStorageRoot`, `prewarmPinnedFolders`, and Stage 2 of `BrowseFragment.refresh`.
     */
    fun buildAndCacheSnapshot(
        context: Context,
        dir: File,
        rawChildren: List<FileItem>,
        showHidden: Boolean,
        state: SortState,
        lockedRoots: Set<String>,
        preSortedNonSize: List<FileItem>? = null,
        precomputedHiddenCount: Int? = null,
        isCancelled: () -> Boolean = { false }
    ): Snapshot? {
        if (isCancelled()) return null
        val prefix = if (dir.absolutePath.endsWith("/")) dir.absolutePath else "${dir.absolutePath}/"
        val nameStats = Repo.folderStats(context, dir, showHidden)
        val sizes = nameStats.entries.associate { (name, st) -> prefix + name to st.second }
        val countMap = HashMap<String, Int>(rawChildren.size)
        for ((name, st) in nameStats) {
            countMap[prefix + name] = st.first
        }
        for (child in rawChildren) {
            if (isCancelled()) return null
            if (child.isDirectory &&
                !countMap.containsKey(child.path) &&
                !child.name.equals("Android", ignoreCase = true) &&
                !Excluder.isAndroidPrivatePath(child.path)
            ) {
                countImmediateEntriesFast(child.path, showHidden)?.let { countMap[child.path] = it }
            }
        }
        val sorted = if (preSortedNonSize != null && state.mode != SortMode.SIZE) {
            preSortedNonSize
        } else {
            sortItems(rawChildren, sizes, state)
        }
        val hiddenCount = precomputedHiddenCount ?: if (sorted.isEmpty() && !showHidden) {
            countImmediateEntriesFast(dir.absolutePath, showHidden = true)?.coerceAtLeast(0) ?: 0
        } else {
            0
        }
        val snap = Snapshot(sorted, sizes, countMap, hiddenCount)
        put(dir.absolutePath, showHidden, state, snap)
        return snap
    }

    fun prewarmStorageRoot(context: Context) {
        val app = context.applicationContext
        val prefs = AppPrefs(app)
        val showHidden = prefs.showHidden
        val root = FileUtils.internalRoot()
        val state = prefs.sort
        if (getWarmRoot(showHidden, state) != null) return
        val rawChildren = Repo.children(app, root, showHidden)
        buildAndCacheSnapshot(
            context = app,
            dir = root,
            rawChildren = rawChildren,
            showHidden = showHidden,
            state = state,
            lockedRoots = prefs.lockedFoldersSet()
        )
    }

    fun prewarmPinnedFolders(context: Context) {
        val app = context.applicationContext
        val prefs = AppPrefs(app)
        val pinned = prefs.pinnedFolders()
        if (pinned.isEmpty()) return
        val showHidden = prefs.showHidden
        val lockedRoots = prefs.lockedFoldersSet()
        val state = prefs.sort
        for (path in pinned) {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) continue
            if (get(dir.absolutePath, showHidden, state) != null) continue
            val rawChildren = Repo.children(app, dir, showHidden)
            buildAndCacheSnapshot(
                context = app,
                dir = dir,
                rawChildren = rawChildren,
                showHidden = showHidden,
                state = state,
                lockedRoots = lockedRoots
            )
        }
    }
}

