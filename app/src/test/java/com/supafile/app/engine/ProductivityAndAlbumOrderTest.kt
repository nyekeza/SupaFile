package com.supafile.app.engine

import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.SortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ReadingHub] incoming source badges, relative timestamps, reading progress
 * formatting, and album-to-viewer sibling order consistency.
 */
/** Tests productivity helpers and album ordering. */
class ProductivityAndAlbumOrderTest {

    @Test
    fun sourceBadge_identifiesCommonIncomingSources() {
        assertEquals(
            "WhatsApp",
            ReadingHub.sourceBadge("/storage/emulated/0/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents/DOC-20261206-WA001.pdf")
        )
        assertEquals(
            "WhatsApp Business",
            ReadingHub.sourceBadge("/storage/emulated/0/Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images/IMG-01.jpg")
        )
        assertEquals(
            "Telegram",
            ReadingHub.sourceBadge("/storage/emulated/0/Telegram/Telegram Documents/invoice.pdf")
        )
        assertEquals(
            "SupaBeam",
            ReadingHub.sourceBadge("/storage/emulated/0/Download/SupaBeam/presentation.pptx")
        )
        assertEquals(
            "Downloads",
            ReadingHub.sourceBadge("/storage/emulated/0/Download/statement.pdf")
        )
        assertEquals(
            "Screenshot",
            ReadingHub.sourceBadge("/storage/emulated/0/Pictures/Screenshots/Screenshot_2026.png")
        )
    }

    @Test
    fun relativeTime_andProgressSummary_formatCleanly() {
        val base = 1_765_000_000_000L
        assertEquals("Just now", ReadingHub.relativeTime(base - 15_000L, base))
        assertEquals("12m ago", ReadingHub.relativeTime(base - 12 * 60_000L, base))
        assertEquals("3h ago", ReadingHub.relativeTime(base - 3 * 3_600_000L, base))
        assertEquals("Yesterday", ReadingHub.relativeTime(base - 30 * 3_600_000L, base))
        assertEquals("4d ago", ReadingHub.relativeTime(base - 4 * 86_400_000L, base))

        val pdfEntry = ReadingHub.ProgressEntry("/tmp/book.pdf", position = 46, total = 180, kind = ReadingHub.Kind.PDF, updatedAt = base)
        assertEquals("Page 47 of 180 · 26%", pdfEntry.formatSummary())

        val docEntry = ReadingHub.ProgressEntry("/tmp/notes.docx", position = 620, total = 1000, kind = ReadingHub.Kind.DOC, updatedAt = base)
        assertEquals("62% read", docEntry.formatSummary())

        val mediaEntry = ReadingHub.ProgressEntry("/tmp/lecture.mp4", position = 860, total = 3725, kind = ReadingHub.Kind.MEDIA, updatedAt = base)
        assertEquals("14:20 / 1:02:05", mediaEntry.formatSummary())
    }

    @Test
    fun albumNewestFirstOrder_placesFirstAlbumImageAtIndexZeroForRightToLeftSwipe() {
        val items = listOf(
            FileItem(name = "IMG_0001.jpg", path = "/dcim/IMG_0001.jpg", isDirectory = false, size = 100L, lastModified = 1_000L, extension = "jpg"),
            FileItem(name = "IMG_0002.jpg", path = "/dcim/IMG_0002.jpg", isDirectory = false, size = 100L, lastModified = 2_000L, extension = "jpg"),
            FileItem(name = "IMG_0003.jpg", path = "/dcim/IMG_0003.jpg", isDirectory = false, size = 100L, lastModified = 3_000L, extension = "jpg")
        )
        // Album default is DATE descending (newest photo shown first in the album grid).
        val albumSorted = FileUtils.sortItems(items, SortMode.DATE, ascending = false)
        assertEquals("IMG_0003.jpg", albumSorted[0].name)
        assertEquals("IMG_0002.jpg", albumSorted[1].name)
        assertEquals("IMG_0001.jpg", albumSorted[2].name)

        // Opening the first image in the album must start at index 0 so right-to-left swipes advance 0 -> 1 -> 2.
        val startIndex = albumSorted.indexOfFirst { it.path == albumSorted.first().path }
        assertEquals(0, startIndex)
    }

    @Test
    fun naturalNameSort_andTimestampTieBreakers_matchNativeAndroidBehavior() {
        val chapters = listOf(
            FileItem(name = "Chapter 10.pdf", path = "/docs/Chapter 10.pdf", isDirectory = false, size = 10L, lastModified = 1_000L, extension = "pdf"),
            FileItem(name = "Chapter 2.pdf", path = "/docs/Chapter 2.pdf", isDirectory = false, size = 10L, lastModified = 1_000L, extension = "pdf"),
            FileItem(name = "Chapter 1.pdf", path = "/docs/Chapter 1.pdf", isDirectory = false, size = 10L, lastModified = 1_000L, extension = "pdf"),
            FileItem(name = "invoice (10).pdf", path = "/docs/invoice (10).pdf", isDirectory = false, size = 10L, lastModified = 2_000L, extension = "pdf"),
            FileItem(name = "invoice (2).pdf", path = "/docs/invoice (2).pdf", isDirectory = false, size = 10L, lastModified = 2_000L, extension = "pdf")
        )

        // Name A->Z places 1, 2 before 10
        val byName = FileUtils.sortItems(chapters, SortMode.NAME, ascending = true)
        assertEquals(
            listOf("Chapter 1.pdf", "Chapter 2.pdf", "Chapter 10.pdf", "invoice (2).pdf", "invoice (10).pdf"),
            byName.map { it.name }
        )

        // Date Newest-first puts newer timestamp group first, breaking same-second ties naturally (2 before 10)
        val byNewest = FileUtils.sortItems(chapters, SortMode.DATE, ascending = false)
        assertEquals(
            listOf("invoice (2).pdf", "invoice (10).pdf", "Chapter 1.pdf", "Chapter 2.pdf", "Chapter 10.pdf"),
            byNewest.map { it.name }
        )

        // Overflow-safe comparison on >20-digit numeric segments
        assertTrue(FileUtils.naturalCompare("IMG_99999999999999999999998.jpg", "IMG_99999999999999999999999.jpg") < 0)
    }

    @Test
    fun justArrivedCategory_preservesExistingOrdinals_andMatchesRecentWindow() {
        // Existing SQLite ordinals 0..8 must remain unchanged; JUST_ARRIVED is appended at 9.
        assertEquals(0, Category.IMAGES.ordinal)
        assertEquals(6, Category.DOWNLOADS.ordinal)
        assertEquals(8, Category.FOLDERS.ordinal)
        assertEquals(9, Category.JUST_ARRIVED.ordinal)

        val now = System.currentTimeMillis()
        val recentFile = FileItem("WA001.pdf", "/dl/WA001.pdf", false, 512L, now - 3_600_000L, "pdf")
        val oldFile = FileItem("old.pdf", "/dl/old.pdf", false, 512L, now - 10L * 86_400_000L, "pdf")
        val recentDir = FileItem("Sub", "/dl/Sub", true, 0L, now, "")

        assertTrue(FileUtils.matchesCategory(recentFile, Category.JUST_ARRIVED))
        assertFalse(FileUtils.matchesCategory(oldFile, Category.JUST_ARRIVED))
        assertFalse(FileUtils.matchesCategory(recentDir, Category.JUST_ARRIVED))
    }

    @Test
    fun dateSectioner_groupsTodayYesterdayWeekMonthAndOlderCleanly() {
        val cal = java.util.Calendar.getInstance(java.util.Locale.US)
        cal.set(2026, java.util.Calendar.DECEMBER, 20, 15, 30, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        val now = cal.timeInMillis
        val sectioner = FileUtils.DateSectioner(now, FileUtils.DateLabels(), java.util.Locale.US)

        assertEquals("Today", sectioner.sectionFor(now - 2 * 3_600_000L).label)
        assertEquals("Yesterday", sectioner.sectionFor(now - 24 * 3_600_000L).label)
        assertEquals("Earlier this week", sectioner.sectionFor(now - 4 * 86_400_000L).label)
        assertEquals("Earlier this month", sectioner.sectionFor(now - 12 * 86_400_000L).label)

        cal.set(2026, java.util.Calendar.NOVEMBER, 10, 12, 0, 0)
        assertEquals("November", sectioner.sectionFor(cal.timeInMillis).label)

        cal.set(2025, java.util.Calendar.AUGUST, 10, 12, 0, 0)
        assertEquals("August 2025", sectioner.sectionFor(cal.timeInMillis).label)

        assertEquals("Older", sectioner.sectionFor(0L).label)
    }

    @Test
    fun downloadsCategory_matchesRootDownloadFoldersAcrossVolumes_andRejectsNestedAppCaches() {
        val now = System.currentTimeMillis()
        val internalDl = FileItem("ticket.pdf", "/storage/emulated/0/Download/ticket.pdf", false, 1024L, now, "pdf")
        val internalSubDl = FileItem(" beam.jpg", "/storage/emulated/0/download/SupaBeam/beam.jpg", false, 2048L, now, "jpg")
        val sdCardDl = FileItem("backup.zip", "/storage/1A2B-3C4D/Downloads/backup.zip", false, 4096L, now, "zip")
        val dlFolderItself = FileItem("Download", "/storage/emulated/0/Download", true, 0L, now, "")
        val nestedGameCache = FileItem("chunk.bin", "/storage/emulated/0/SomeGame/download/chunk.bin", false, 512L, now, "bin")

        assertTrue(FileUtils.matchesCategory(internalDl, Category.DOWNLOADS))
        assertTrue(FileUtils.matchesCategory(internalSubDl, Category.DOWNLOADS))
        assertTrue(FileUtils.matchesCategory(sdCardDl, Category.DOWNLOADS))
        assertFalse(FileUtils.matchesCategory(dlFolderItself, Category.DOWNLOADS))
        assertFalse(FileUtils.matchesCategory(nestedGameCache, Category.DOWNLOADS))
    }
}

