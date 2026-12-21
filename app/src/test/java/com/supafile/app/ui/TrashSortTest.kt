package com.supafile.app.ui

import com.supafile.app.model.FileItem
import com.supafile.app.model.SortMode
import com.supafile.app.model.SortState
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tests Trash sort ordering. */
class TrashSortTest {
    @Test fun globalSortKeepsFoldersFirstAndUsesFolderSize() {
        val items = listOf(
            FileItem("zeta", "/z", false, 20, 200),
            FileItem("alpha", "/a", false, 5, 100),
            FileItem("folder", "/d", true, 0, 150),
            FileItem("folder2", "/d2", true, 0, 50)
        )
        val sizes = mapOf("/d" to 200L, "/d2" to 2L)
        fun names(mode: SortMode, ascending: Boolean) =
            DirSnapshotCache.sortItems(items, sizes, SortState(mode, ascending)).map { it.name }
        assertEquals(listOf("folder", "folder2", "alpha", "zeta"), names(SortMode.NAME, true))
        assertEquals(listOf("folder2", "folder", "zeta", "alpha"), names(SortMode.NAME, false))
        assertEquals(listOf("folder2", "folder", "alpha", "zeta"), names(SortMode.DATE, true))
        assertEquals(listOf("folder", "folder2", "zeta", "alpha"), names(SortMode.DATE, false))
        assertEquals(listOf("folder2", "folder", "alpha", "zeta"), names(SortMode.SIZE, true))
        assertEquals(listOf("folder", "folder2", "zeta", "alpha"), names(SortMode.SIZE, false))
    }
}
