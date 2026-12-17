package com.supafile.app.model

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A single file or folder on disk. */
data class FileItem(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val extension: String = ""
) {
    fun formattedSize(): String = FileUtils.formatSize(size)

    fun formattedDate(): String {
        val fmt = DATE_FORMAT.get()!!
        return fmt.format(Date(lastModified))
    }

    fun category(): Category = FileUtils.categoryOf(this)

    companion object {
        private val DATE_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
        }

        fun extensionOf(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0 && dot < name.lastIndex) {
                name.substring(dot + 1).lowercase(Locale.ROOT)
            } else {
                ""
            }
        }

        fun fromFile(f: File): FileItem {
            val isDir = f.isDirectory
            val ext = if (isDir) "" else extensionOf(f.name)
            return FileItem(
                name = f.name,
                path = f.absolutePath,
                isDirectory = isDir,
                size = if (isDir) 0L else f.length(),
                lastModified = f.lastModified(),
                extension = ext
            )
        }
    }
}

enum class Category {
    IMAGES, VIDEOS, AUDIO, DOCUMENTS, APKS, ARCHIVES, DOWNLOADS, OTHERS, FOLDERS, JUST_ARRIVED
}

enum class SortMode { NAME, SIZE, DATE }

/** Layout modes for file lists (`LIST` rows or `GRID` tiles). */
enum class ViewMode { LIST, GRID }

/** Storage root (internal / SD / USB). */
data class StorageRoot(val label: String, val path: String, val isRemovable: Boolean)

/** Aggregated storage numbers for a storage volume. */
data class StorageStats(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long
)

/** One category card (Images, Videos, …) with counts. */
data class CategorySummary(
    val category: Category,
    val title: String,
    val fileCount: Int,
    val totalSize: Long
)

