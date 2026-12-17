package com.supafile.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.Notify
import java.io.File
import java.util.Locale

/**
 * Coordinates `ACTION_GET_CONTENT` and `ACTION_PICK` (and internal SupaFile path
 * picking) sessions, SAF MIME alias normalization, canonical path validation,
 * and `FileProvider` URI result delivery across internal and removable storage.
 */
class SystemPickerController(private val activity: MainActivity) {

    var isPickerMode: Boolean = false
        private set
    var allowMultiple: Boolean = false
        private set
    var isInternalPathPicker: Boolean = false
        private set
    private var requestAction: String? = null
    private var mimeFilters: List<String> = emptyList()

    fun initFromIntent(srcIntent: Intent?) {
        val act = srcIntent?.action
        requestAction = act
        isPickerMode = (activity is FilePickerActivity) ||
            act == Intent.ACTION_GET_CONTENT ||
            act == Intent.ACTION_PICK
        if (!isPickerMode) {
            allowMultiple = false
            isInternalPathPicker = false
            mimeFilters = emptyList()
            return
        }
        allowMultiple = srcIntent?.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) == true
        isInternalPathPicker = srcIntent?.getBooleanExtra(EXTRA_INTERNAL_PATH_PICKER, false) == true
        mimeFilters = parseMimeFilters(
            rawType = srcIntent?.type,
            extraMimeTypes = srcIntent?.getStringArrayExtra(Intent.EXTRA_MIME_TYPES),
            dataUriString = srcIntent?.data?.toString()
        )
    }

    fun hasStrictMimeFilter(): Boolean = isStrictFilterList(mimeFilters)

    fun matchesMime(item: FileItem): Boolean = matchesMimeFilters(item, mimeFilters)

    fun mimeSummaryLabel(): String {
        if (!hasStrictMimeFilter()) return "*/*"
        return mimeFilters.map { raw ->
            when (raw) {
                "image/*" -> activity.getString(R.string.cat_images)
                "video/*" -> activity.getString(R.string.cat_videos)
                "audio/*" -> activity.getString(R.string.cat_audio)
                "text/*" -> "Text"
                "application/pdf" -> "PDF"
                "application/zip" -> "ZIP"
                "application/vnd.android.package-archive" -> "APK"
                else -> raw.substringAfter('/').uppercase(Locale.ROOT)
            }
        }.distinct().joinToString(", ")
    }

    fun topSubtitle(onHome: Boolean): String? {
        if (!isPickerMode) return null
        val filterLabel = if (hasStrictMimeFilter()) mimeSummaryLabel() else null
        return if (onHome) {
            filterLabel
        } else {
            val base = activity.getString(
                if (allowMultiple) R.string.picker_title_multiple
                else R.string.picker_title_single
            )
            if (filterLabel != null) "$base · $filterLabel" else base
        }
    }

    fun categoryMayMatch(category: Category): Boolean =
        categoryMayMatchFilters(category, mimeFilters)

    fun notifyMimeMismatch() {
        Notify.show(
            context = activity,
            message = activity.getString(R.string.picker_wrong_type, mimeSummaryLabel()),
            error = true,
            topCentered = true,
            iconRes = R.drawable.ic_info
        )
    }

    private fun resolveSafeFile(rawPath: String): File? {
        if (isVirtualItemPath(rawPath)) return null
        val canonical = runCatching { File(rawPath).canonicalFile }.getOrNull() ?: return null
        if (!canonical.isFile || !canonical.canRead()) return null
        val abs = canonical.absolutePath
        val privateDataRoot = activity.dataDir.absolutePath.trimEnd('/')
        if (abs == privateDataRoot || abs.startsWith("$privateDataRoot/")) return null
        return canonical
    }

    fun confirmSelection(items: List<FileItem>) {
        val files = items.filter { !it.isDirectory && !isVirtualItemPath(it.path) }
        if (files.isEmpty()) return
        val badMime = files.firstOrNull { !matchesMime(it) }
        if (badMime != null) {
            notifyMimeMismatch()
            return
        }
        val chosen = if (allowMultiple) files else listOf(files.first())
        if (isInternalPathPicker) {
            val pickedPaths = ArrayList<String>(chosen.size)
            for (item in chosen) {
                val safe = resolveSafeFile(item.path) ?: continue
                pickedPaths.add(safe.absolutePath)
            }
            if (pickedPaths.isEmpty()) {
                Notify.show(activity, activity.getString(R.string.msg_file_not_found), error = true)
                return
            }
            activity.setResult(
                Activity.RESULT_OK,
                Intent().putStringArrayListExtra(EXTRA_PICKED_PATHS, pickedPaths)
            )
            activity.finish()
            return
        }

        val uris = ArrayList<Uri>(chosen.size)
        val itemMimes = ArrayList<String>(chosen.size)
        for (item in chosen) {
            val safe = resolveSafeFile(item.path) ?: continue
            val uri = runCatching {
                FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", safe)
            }.getOrNull() ?: continue
            val ext = FileItem.extensionOf(safe.name)
            val mime = FileUtils.mimeTypeOf(ext).takeIf { it != "*/*" } ?: "application/octet-stream"
            uris.add(uri)
            itemMimes.add(mime)
        }
        if (uris.isEmpty()) {
            Notify.show(activity, activity.getString(R.string.msg_file_not_found), error = true)
            return
        }

        val distinctMimes = itemMimes.distinct().toTypedArray()
        val clip = ClipData(ClipDescription("", distinctMimes), ClipData.Item(uris[0]))
        for (i in 1 until uris.size) {
            clip.addItem(ClipData.Item(uris[i]))
        }

        val resultIntent = Intent().apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (uris.size == 1) {
                if (requestAction == Intent.ACTION_PICK) {
                    setDataAndType(uris[0], itemMimes[0])
                } else {
                    data = uris[0]
                }
            }
            clipData = clip
        }
        activity.setResult(Activity.RESULT_OK, resultIntent)
        activity.finish()
    }

    companion object {
        const val EXTRA_INTERNAL_PATH_PICKER = "extra_supafile_internal_path_picker"
        const val EXTRA_PICKED_PATHS = "extra_supafile_picked_paths"

        private val APK_MIMES = setOf(
            "application/vnd.android.package-archive", "application/vnd.apkm",
            "application/x-xapk", "application/x-apks"
        )
        private val ARCHIVE_MIMES = setOf(
            "application/zip", "application/java-archive",
            "application/vnd.comicbook+zip", "application/vnd.rar",
            "application/x-7z-compressed", "application/x-tar", "application/gzip",
            "application/x-gtar", "application/x-tgz", "application/x-compressed-tar",
            "application/x-xz", "application/zstd", "application/x-bzip2"
        )

        internal fun isVirtualItemPath(path: String): Boolean =
            path.startsWith("archive://") ||
                path.startsWith(FileAdapter.VAULT_URI_PREFIX) ||
                path.startsWith(FileAdapter.VAULT_DIR_URI_PREFIX)

        internal fun parseMimeFilters(
            rawType: String?,
            extraMimeTypes: Array<String>?,
            dataUriString: String?
        ): List<String> {
            val fromExtras = extraMimeTypes
                ?.flatMap { it.split(',') }
                ?.mapNotNull { canonicalizeMimePattern(it) }
                .orEmpty()
            if (fromExtras.isNotEmpty()) {
                val nonWildcard = fromExtras.filter { it != "*/*" && it != "application/octet-stream" }
                return (if (nonWildcard.isNotEmpty()) nonWildcard else fromExtras).distinct()
            }
            val fromType = rawType
                ?.split(',')
                ?.mapNotNull { canonicalizeMimePattern(it) }
                .orEmpty()
            if (fromType.isNotEmpty()) return fromType.distinct()
            val inferred = inferMediaStoreDataMime(dataUriString)
            return listOfNotNull(inferred)
        }

        internal fun canonicalizeMimePattern(raw: String?): String? {
            val clean = raw?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() } ?: return null
            if (!clean.contains('/')) {
                val ext = clean.trimStart('.')
                if (ext.isEmpty() || ext == "*") return "*/*"
                val mapped = FileUtils.mimeTypeOf(ext).lowercase(Locale.ROOT)
                return if (mapped == "*/*") null else canonicalizeMimeAlias(mapped)
            }
            return canonicalizeMimeAlias(clean)
        }

        private fun canonicalizeMimeAlias(clean: String): String = when (clean) {
            "vnd.android.cursor.dir/image", "vnd.android.cursor.item/image" -> "image/*"
            "vnd.android.cursor.dir/video", "vnd.android.cursor.item/video" -> "video/*"
            "vnd.android.cursor.dir/audio", "vnd.android.cursor.item/audio" -> "audio/*"
            "image/jpg", "image/pjpeg" -> "image/jpeg"
            "audio/mp3", "audio/x-mp3", "audio/x-mpeg", "audio/mpeg3" -> "audio/mpeg"
            "audio/x-m4a", "audio/m4a", "audio/aac", "audio/x-aac" -> "audio/mp4"
            "audio/x-wav", "audio/vnd.wave" -> "audio/wav"
            "audio/x-flac" -> "audio/flac"
            "application/ogg", "audio/opus" -> "audio/ogg"
            "application/x-zip-compressed", "application/x-zip", "multipart/x-zip" -> "application/zip"
            "application/x-rar-compressed", "application/x-rar" -> "application/vnd.rar"
            "application/x-gzip" -> "application/gzip"
            "application/x-zstd" -> "application/zstd"
            "application/xml" -> "text/xml"
            "application/csv", "application/x-csv", "text/comma-separated-values", "text/x-csv" -> "text/csv"
            "text/json" -> "application/json"
            "text/rtf" -> "application/rtf"
            else -> clean
        }

        private fun inferMediaStoreDataMime(dataUriString: String?): String? {
            val path = dataUriString?.lowercase(Locale.ROOT) ?: return null
            return when {
                path.contains("/images/") -> "image/*"
                path.contains("/video/") -> "video/*"
                path.contains("/audio/") -> "audio/*"
                else -> null
            }
        }

        internal fun isStrictFilterList(filters: List<String>): Boolean =
            filters.isNotEmpty() && filters.none {
                it == "*/*" || it == "application/*" || it == "application/octet-stream"
            }

        private fun candidateMimesForItem(item: FileItem, ext: String): Set<String> {
            val primary = canonicalizeMimeAlias(FileUtils.mimeTypeOf(ext).lowercase(Locale.ROOT))
            val out = LinkedHashSet<String>(4)
            out.add(primary)
            when (ext) {
                "md", "markdown" -> {
                    out.add("text/markdown")
                    out.add("text/x-markdown")
                }
                "js", "mjs" -> {
                    out.add("text/javascript")
                    out.add("application/javascript")
                    out.add("application/x-javascript")
                }
                "yaml", "yml" -> {
                    out.add("text/yaml")
                    out.add("application/yaml")
                    out.add("application/x-yaml")
                }
                "sh" -> {
                    out.add("application/x-sh")
                    out.add("application/x-shellscript")
                }
                "csv" -> {
                    out.add("application/csv")
                    out.add("application/vnd.ms-excel")
                }
                "xml" -> out.add("application/xml")
                "apkm" -> out.add("application/vnd.apkm")
                "xapk" -> out.add("application/x-xapk")
                "apks" -> out.add("application/x-apks")
                "rtf" -> out.add("application/rtf")
            }
            if (QuickView.isTextItem(item)) {
                out.add("text/plain")
            }
            return out
        }

        internal fun matchesMimeFilters(item: FileItem, filters: List<String>): Boolean {
            if (item.isDirectory || isVirtualItemPath(item.path)) return false
            if (!isStrictFilterList(filters)) return true
            val ext = FileItem.extensionOf(item.name).ifEmpty { item.extension.lowercase(Locale.ROOT) }
            val candidates = candidateMimesForItem(item, ext)
            for (pattern in filters) {
                if (pattern == "*/*" || pattern == "application/*" || pattern == "application/octet-stream") {
                    return true
                }
                if (pattern.endsWith("/*")) {
                    val prefix = pattern.substringBefore('/')
                    if (candidates.any { it.startsWith("$prefix/") }) return true
                } else if (pattern in candidates) {
                    return true
                }
            }
            return false
        }

        internal fun categoryMayMatchFilters(category: Category, filters: List<String>): Boolean {
            if (!isStrictFilterList(filters) ||
                category == Category.DOWNLOADS ||
                category == Category.JUST_ARRIVED ||
                category == Category.FOLDERS
            ) {
                return true
            }
            return filters.any { pattern ->
                when (category) {
                    Category.IMAGES -> pattern.startsWith("image/")
                    Category.VIDEOS -> pattern.startsWith("video/")
                    Category.AUDIO -> pattern.startsWith("audio/")
                    Category.APKS -> pattern in APK_MIMES
                    Category.ARCHIVES -> pattern in ARCHIVE_MIMES
                    Category.DOCUMENTS -> pattern.startsWith("text/") ||
                        (pattern.startsWith("application/") && pattern !in APK_MIMES && pattern !in ARCHIVE_MIMES)
                    else -> true
                }
            }
        }
    }
}

