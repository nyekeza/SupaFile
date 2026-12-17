package com.supafile.app.engine

import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.ui.SystemPickerController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests file picker MIME and URI behavior. */
class SafPickerConsistencyTest {

    private fun fileItem(name: String, path: String = "/storage/emulated/0/Download/$name") =
        FileItem(
            path = path,
            name = name,
            isDirectory = false,
            size = 1024L,
            lastModified = 1_700_000_000_000L,
            extension = FileItem.extensionOf(name)
        )

    @Test
    fun parseMimeFiltersHandlesCommaListsExtensionsAndLegacyCursorDirs() {
        val webViewFilters = SystemPickerController.parseMimeFilters(
            rawType = "image/jpg, .pdf, application/x-zip-compressed",
            extraMimeTypes = null,
            dataUriString = null
        )
        assertEquals(
            listOf("image/jpeg", "application/pdf", "application/zip"),
            webViewFilters
        )

        val cursorDirFilters = SystemPickerController.parseMimeFilters(
            rawType = "vnd.android.cursor.dir/image",
            extraMimeTypes = null,
            dataUriString = null
        )
        assertEquals(listOf("image/*"), cursorDirFilters)
    }

    @Test
    fun matchesMimeAliasesAcrossRealWorldSafCallers() {
        assertTrue(
            SystemPickerController.matchesMimeFilters(
                fileItem("config.xml"),
                listOf("application/xml")
            )
        )
        assertTrue(
            SystemPickerController.matchesMimeFilters(
                fileItem("statement.csv"),
                SystemPickerController.parseMimeFilters("text/comma-separated-values", null, null)
            )
        )
        assertTrue(
            SystemPickerController.matchesMimeFilters(
                fileItem("bundle.zip"),
                SystemPickerController.parseMimeFilters("application/x-zip-compressed", null, null)
            )
        )
        assertTrue(
            SystemPickerController.matchesMimeFilters(
                fileItem("voice.m4a"),
                SystemPickerController.parseMimeFilters("audio/x-m4a", null, null)
            )
        )
        assertTrue(
            SystemPickerController.matchesMimeFilters(
                fileItem("notes.md"),
                SystemPickerController.parseMimeFilters("text/markdown", null, null)
            )
        )
        assertFalse(
            SystemPickerController.matchesMimeFilters(
                fileItem("inside.pdf", path = "archive:///storage/emulated/0/Download/docs.zip!/inside.pdf"),
                listOf("application/pdf")
            )
        )
    }

    @Test
    fun categoryMatchingReflectsNormalizedMimeFilters() {
        val pdfOnly = listOf("application/pdf")
        assertTrue(SystemPickerController.categoryMayMatchFilters(Category.DOCUMENTS, pdfOnly))
        assertTrue(SystemPickerController.categoryMayMatchFilters(Category.DOWNLOADS, pdfOnly))
        assertTrue(SystemPickerController.categoryMayMatchFilters(Category.JUST_ARRIVED, pdfOnly))
        assertFalse(SystemPickerController.categoryMayMatchFilters(Category.IMAGES, pdfOnly))
        assertFalse(SystemPickerController.categoryMayMatchFilters(Category.AUDIO, pdfOnly))
    }
}

