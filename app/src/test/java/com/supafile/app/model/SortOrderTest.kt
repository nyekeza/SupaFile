package com.supafile.app.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests the shared ordering rules in [SortOrder] and the defaults on [SortState].
 *
 * The point of these is speed: they are in the default `testDebugUnitTest` run,
 * so a regression in the comparator fails in the two-minute `build` job instead
 * of waiting out lint.
 */
class SortOrderTest {

    private fun item(
        name: String,
        isDirectory: Boolean = false,
        size: Long = 0L,
        date: Long = 0L
    ) = FileItem(
        name = name,
        path = "/t/$name",
        isDirectory = isDirectory,
        size = size,
        lastModified = date
    )

    private fun names(items: List<FileItem>) = items.map { it.name }

    @Test
    fun foldersStayAboveFilesInBothDirections() {
        val items = listOf(
            item("a_file", size = 1),
            item("z_folder", isDirectory = true),
            item("b_file", size = 2),
            item("a_folder", isDirectory = true)
        )
        val ascending = SortOrder.sortFileItems(items, emptyMap(), SortState(SortMode.NAME, true))
        val descending = SortOrder.sortFileItems(items, emptyMap(), SortState(SortMode.NAME, false))

        assertEquals(listOf("a_folder", "z_folder", "a_file", "b_file"), names(ascending))
        assertEquals(listOf("z_folder", "a_folder", "b_file", "a_file"), names(descending))
    }

    @Test
    fun nameSortIsNaturalNotLexicographic() {
        val items = listOf(item("IMG_10"), item("IMG_2"), item("IMG_1"))
        val sorted = SortOrder.sortFileItems(items, emptyMap(), SortState(SortMode.NAME, true))
        assertEquals(listOf("IMG_1", "IMG_2", "IMG_10"), names(sorted))
    }

    @Test
    fun folderSizeIsSubstitutedFromTheSizesMap() {
        // The folder's own size is 0 on disk, so ranking it without the map would
        // put both folders below the file.
        val items = listOf(
            item("small_folder", isDirectory = true),
            item("file", size = 50),
            item("big_folder", isDirectory = true)
        )
        val sizes = mapOf("/t/small_folder" to 10L, "/t/big_folder" to 900L)
        val sorted = SortOrder.sortFileItems(items, sizes, SortState(SortMode.SIZE, true))
        assertEquals(listOf("small_folder", "big_folder", "file"), names(sorted))
    }

    @Test
    fun sizeTiesBreakOnNameInBothDirections() {
        val items = listOf(item("c", size = 5), item("a", size = 5), item("b", size = 5))
        val ascending = SortOrder.sortFileItems(items, emptyMap(), SortState(SortMode.SIZE, true))
        val descending = SortOrder.sortFileItems(items, emptyMap(), SortState(SortMode.SIZE, false))

        assertEquals(listOf("a", "b", "c"), names(ascending))
        // The tie-break stays name-ascending even when the size direction is reversed.
        assertEquals(listOf("a", "b", "c"), names(descending))
    }

    @Test
    fun dateSortTiesBreakOnName() {
        val items = listOf(item("old", date = 1), item("new_b", date = 9), item("new_a", date = 9))
        val sorted = SortOrder.sortFileItems(items, emptyMap(), SortState(SortMode.DATE, false))
        assertEquals(listOf("new_a", "new_b", "old"), names(sorted))
    }

    @Test
    fun sortStateParseFallsBackOnUnknownMode() {
        assertEquals(SortState.DEFAULT.mode, SortState.parse("NONSENSE", true).mode)
        assertEquals(SortState.DEFAULT.mode, SortState.parse(null, false).mode)
        // The direction is user intent and survives an unreadable mode.
        assertEquals(false, SortState.parse("NONSENSE", false).ascending)
    }

    @Test
    fun sortStateDefaultsAreTheDocumentedOnes() {
        // Browse's shipped default is name ascending; Trash is pinned to newest
        // first and the Vault to name order. Categories owns its own default in
        // AppPrefs (which needs a Context), so it is covered where it is set.
        assertEquals(SortMode.NAME, SortState.DEFAULT.mode)
        assertEquals(true, SortState.DEFAULT.ascending)
        assertEquals(SortMode.DATE, SortState.NEWEST_FIRST.mode)
        assertEquals(false, SortState.NEWEST_FIRST.ascending)
    }

    @Test
    fun sortingASingleItemOrEmptyListIsANoOp() {
        assertEquals(emptyList<FileItem>(), SortOrder.sortFileItems(emptyList(), emptyMap(), SortState.DEFAULT))
        val one = listOf(item("only"))
        assertEquals(names(one), names(SortOrder.sortFileItems(one, emptyMap(), SortState.DEFAULT)))
    }
}
