package com.supafile.app.ui

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import com.supafile.app.engine.Archives
import com.supafile.app.engine.FileOps
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import java.io.File
import java.util.Locale

/**
 * Lightweight text & rich properties metadata helpers (Archive, Photo EXIF,
 * Audio/Video codecs & duration, APK package/version/SDK, and Folder counts).
 */
object QuickView {

    val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "log", "json", "jsonl", "xml", "csv", "tsv",
        "ini", "cfg", "conf", "yaml", "yml", "toml", "env",
        "kt", "kts", "java", "js", "mjs", "ts", "tsx", "jsx",
        "html", "htm", "css", "scss", "py", "sh", "bash", "zsh",
        "gradle", "properties", "sql", "c", "cpp", "h", "hpp",
        "rs", "go", "rb", "php", "swift", "dart", "bat", "ps1",
        "gitignore", "gitattributes", "editorconfig", "pro"
    )

    private val EXACT_TEXT_NAMES = setOf(
        ".gitignore", ".gitattributes", ".editorconfig", ".env", ".npmrc",
        "dockerfile", "makefile", "license", "licence", "readme", "changelog", "notes", "todo", "hosts"
    )

    fun isTextual(ext: String): Boolean = TEXT_EXTENSIONS.contains(ext.lowercase(Locale.ROOT))

    fun isTextItem(item: FileItem): Boolean {
        if (item.isDirectory) return false
        if (isTextual(item.extension)) return true
        return EXACT_TEXT_NAMES.contains(item.name.lowercase(Locale.ROOT))
    }

    /** True when SupaFile has a native viewer or inspector for [item]. */
    fun canOpenBuiltIn(item: FileItem): Boolean {
        if (item.isDirectory) return false
        val file = File(item.path)
        if (!file.exists()) return false
        val ext = FileItem.extensionOf(item.name).ifEmpty { item.extension.lowercase(Locale.ROOT) }
        val category = FileUtils.categoryOf(item)
        return category == Category.IMAGES ||
            ext == "pdf" ||
            category == Category.VIDEOS ||
            category == Category.AUDIO ||
            ext in ApkInstallController.INSTALLABLE_EXTENSIONS ||
            Archives.isBrowsableArchive(file) ||
            ext in TextActivity.RICH_DOC_EXTENSIONS ||
            isTextItem(item) ||
            isTextual(ext)
    }

    /** True when [openBuiltIn] starts a separate full-screen viewer Activity rather than a dialog. */
    fun opensStandaloneActivity(item: FileItem): Boolean {
        if (item.isDirectory) return false
        val file = File(item.path)
        val ext = FileItem.extensionOf(item.name).ifEmpty { item.extension.lowercase(Locale.ROOT) }
        val category = FileUtils.categoryOf(item)
        return when {
            category == Category.IMAGES -> true
            ext == "pdf" -> true
            category == Category.VIDEOS || category == Category.AUDIO -> true
            ext in ApkInstallController.INSTALLABLE_EXTENSIONS -> false
            Archives.isBrowsableArchive(file) -> false
            ext in TextActivity.RICH_DOC_EXTENSIONS -> true
            isTextItem(item) || isTextual(ext) -> true
            else -> false
        }
    }

    /** Launches SupaFile's built-in viewer for [item], or returns `false` if external. */
    fun openBuiltIn(
        context: Context,
        item: FileItem,
        externalSession: Boolean = false,
        writeBackUri: android.net.Uri? = null,
        siblings: List<FileItem>? = null
    ): Boolean {
        if (item.isDirectory) return false
        val file = File(item.path)
        if (!file.exists()) return false
        val ext = FileItem.extensionOf(item.name).ifEmpty { item.extension.lowercase(Locale.ROOT) }
        val category = FileUtils.categoryOf(item)
        return when {
            category == Category.IMAGES -> {
                ImageViewer.open(context, item, externalSession, siblings)
                true
            }
            ext == "pdf" -> {
                PdfActivity.open(context, item, externalSession)
                true
            }
            category == Category.VIDEOS || category == Category.AUDIO -> {
                MediaActivity.open(context, item, externalSession)
                true
            }
            context is com.supafile.app.MainActivity &&
                ext in ApkInstallController.INSTALLABLE_EXTENSIONS -> {
                context.installApkFile(file, externalCloseOnBack = externalSession)
                true
            }
            context is com.supafile.app.MainActivity &&
                Archives.isBrowsableArchive(file) -> {
                ArchiveBrowserSheet.showPrompt(
                    activity = context,
                    archiveFile = file,
                    onCancelExternal = if (externalSession) {
                        { context.closeExternalSession() }
                    } else null
                )
                true
            }
            ext == "supavault" && context is android.app.Activity -> {
                VaultBackupUi.showRestoreDialog(context, file)
                true
            }
            ext in TextActivity.RICH_DOC_EXTENSIONS || isTextItem(item) || isTextual(ext) -> {
                TextActivity.open(context, item, externalSession, writeBackUri)
                true
            }
            else -> false
        }
    }

    /** Tries the built-in viewer first, then falls back to an Android system intent. */
    fun openOrExternal(
        context: Context,
        item: FileItem,
        externalSession: Boolean = false,
        siblings: List<FileItem>? = null
    ): Boolean = openBuiltIn(context, item, externalSession, siblings = siblings) || FileOps.open(context, item)

    /** Canonical Vault decrypted temp-file router (FLAG_SECURE session-scoped viewers + fallback). */
    fun openVaultTempFile(
        context: Context,
        tempFile: File,
        displayName: String,
        extension: String
    ): Boolean {
        val ext = extension.lowercase(Locale.ROOT)
        val cat = FileUtils.categoryOfExtension(ext)
        return when {
            cat == Category.IMAGES -> {
                ImageViewer.openFromVault(context, tempFile, displayName)
                true
            }
            ext == "pdf" -> {
                PdfActivity.openFromVault(context, tempFile, displayName)
                true
            }
            ext in TextActivity.RICH_DOC_EXTENSIONS || isTextual(ext) || ext.isEmpty() -> {
                TextActivity.openFromVault(context, tempFile, displayName)
                true
            }
            else -> FileOps.open(
                context,
                FileItem.fromFile(tempFile).copy(name = displayName, extension = ext)
            )
        }
    }

    /** Decimal properties dialog content: full detail for a file or folder. */
    fun describe(context: Context, item: FileItem, folderSize: Long, extraBlock: String? = null): String = buildString {
        append("Name: ${FileUtils.displayName(item.path, item.name)}\n")
        append("Path: ${item.path}\n")
        if (item.isDirectory) {
            append("Size: ${FileUtils.formatSize(folderSize)} (recursive)\n")
        } else {
            append("Size: ${FileUtils.formatSize(item.size)} (${item.size} bytes)\n")
        }
        append("Modified: ${item.formattedDate()}\n")
        val typeStr = when {
            item.isDirectory -> "Folder"
            item.extension.isNotEmpty() -> ".${item.extension}"
            else -> "File"
        }
        append("Type: $typeStr\n")
        append("Category: ${FileUtils.categoryOf(item).name.lowercase(Locale.ROOT)}\n")
        append("Hidden: ${if (item.name.startsWith(".")) "yes" else "no"}\n")
        append("Readable: ${if (File(item.path).canRead()) "yes" else "no"}")
        if (!extraBlock.isNullOrBlank()) {
            append("\n\n")
            append(extraBlock)
        }
    }

    /** Background-safe archive summary block for Properties. */
    fun describeArchive(file: File): String? {
        if (!Archives.isInspectableArchive(file)) return null
        return when (val res = Archives.inspect(file)) {
            is Archives.LoadResult.Encrypted -> buildString {
                append("Archive: Password-protected\n")
                append("Encryption: Encrypted (key required)")
            }
            is Archives.LoadResult.Ok -> {
                val s = res.summary
                buildString {
                    append("Archive format: ${s.formatLabel}\n")
                    append("Contents: ${s.fileCount} files · ${s.folderCount} folders\n")
                    if (s.uncompressedBytes > 0L) {
                        val savedNote = if (s.savedPercent > 0) " (${s.savedPercent}% saved)" else ""
                        append("Uncompressed: ${FileUtils.formatSize(s.uncompressedBytes)}$savedNote\n")
                    }
                    if (!s.singleRootFolder.isNullOrEmpty()) {
                        append("Root folder: ${s.singleRootFolder}/\n")
                    }
                    append("Encryption: ${if (s.hasEncrypted) "Password-protected" else "None"}")
                }
            }
            else -> null
        }
    }

    /**
     * Background-safe rich inspector for Photos (dimensions + EXIF), Audio/Video
     * (duration, resolution, bitrate, artist), APKs (package, version, SDKs),
     * and Folders (recursive file/subfolder counts).
     */
    fun describeMediaOrPackage(context: Context, file: File): String? {
        if (!file.exists()) return null
        if (file.isDirectory) {
            return runCatching {
                var files = 0
                var dirs = 0
                file.walkTopDown().forEach { f ->
                    if (f == file) return@forEach
                    if (FileOps.isNativeTrashName(f.name)) return@forEach
                    if (f.isDirectory) dirs++ else if (f.isFile) files++
                }
                "Contents: $files files · $dirs subfolders"
            }.getOrNull()
        }

        val item = FileItem.fromFile(file)
        val ext = item.extension.lowercase(Locale.ROOT)
        if (ext == "apk") {
            return inspectApk(context, file)
        }
        return when (FileUtils.categoryOf(item)) {
            Category.IMAGES -> inspectImage(file)
            Category.VIDEOS, Category.AUDIO -> inspectAudioVideo(file)
            else -> null
        }
    }

    private fun inspectApk(context: Context, file: File): String? = runCatching {
        val pm = context.packageManager
        val pkgInfo: PackageInfo = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(file.absolutePath, 0)
        } ?: return null

        val appInfo = pkgInfo.applicationInfo
        val label = if (appInfo != null) {
            appInfo.sourceDir = file.absolutePath
            appInfo.publicSourceDir = file.absolutePath
            runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrNull()
        } else null

        val lines = ArrayList<String>(4)
        if (!label.isNullOrBlank() && label != pkgInfo.packageName) {
            lines.add("App name: $label")
        }
        lines.add("Package: ${pkgInfo.packageName}")
        val vName = pkgInfo.versionName ?: "?"
        val vCode = pkgInfo.longVersionCode
        lines.add("Version: $vName ($vCode)")
        if (appInfo != null) {
            lines.add("SDK: Min API ${appInfo.minSdkVersion} · Target API ${appInfo.targetSdkVersion}")
        }
        lines.joinToString("\n").takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun inspectImage(file: File): String? = runCatching {
        val lines = ArrayList<String>(5)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        var width = opts.outWidth
        var height = opts.outHeight

        runCatching {
            val exif = ExifInterface(file)
            if (width <= 0 || height <= 0) {
                width = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                height = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            }
            val orient = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            if (orient == ExifInterface.ORIENTATION_ROTATE_90 ||
                orient == ExifInterface.ORIENTATION_ROTATE_270
            ) {
                val tmp = width; width = height; height = tmp
            }
            if (width > 0 && height > 0) {
                val mp = (width.toLong() * height.toLong()) / 1_000_000.0
                val mpNote = if (mp >= 0.1) String.format(Locale.US, " (%.1f MP)", mp) else ""
                lines.add("Dimensions: $width × $height$mpNote")
            }

            val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim().orEmpty()
            val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
            val cam = when {
                make.isNotEmpty() && model.isNotEmpty() &&
                    model.startsWith(make, ignoreCase = true) -> model
                make.isNotEmpty() && model.isNotEmpty() -> "$make $model"
                model.isNotEmpty() -> model
                else -> make
            }
            if (cam.isNotEmpty()) lines.add("Camera: $cam")

            val shotParts = ArrayList<String>(3)
            exif.getAttribute(ExifInterface.TAG_F_NUMBER)?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { shotParts.add("f/$it") }
            exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()?.let { exp ->
                val expStr = if (exp in 0.00001..0.49) {
                    "1/${(1.0 / exp).toInt()}s"
                } else {
                    String.format(Locale.US, "%.2fs", exp)
                }
                shotParts.add(expStr)
            }
            @Suppress("DEPRECATION")
            val iso = exif.getAttribute("PhotographicSensitivity")
                ?: exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)
            iso?.trim()?.takeIf { it.isNotEmpty() }?.let { shotParts.add("ISO $it") }
            if (shotParts.isNotEmpty()) {
                lines.add("Exposure: ${shotParts.joinToString(" · ")}")
            }

            exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { lines.add("Date taken: $it") }

            val latLong = FloatArray(2)
            @Suppress("DEPRECATION")
            if (exif.getLatLong(latLong)) {
                lines.add("Location: GPS coordinates embedded")
            }
        }.onFailure {
            if (width > 0 && height > 0 && lines.isEmpty()) {
                lines.add("Dimensions: $width × $height")
            }
        }

        if (lines.isEmpty() && width > 0 && height > 0) {
            lines.add("Dimensions: $width × $height")
        }
        lines.joinToString("\n").takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun inspectAudioVideo(file: File): String? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val lines = ArrayList<String>(5)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (durMs > 0L) {
                val totalSec = durMs / 1000L
                val h = totalSec / 3600L
                val m = (totalSec % 3600L) / 60L
                val s = totalSec % 60L
                val fmt = if (h > 0L) {
                    String.format(Locale.US, "%d:%02d:%02d", h, m, s)
                } else {
                    String.format(Locale.US, "%d:%02d", m, s)
                }
                lines.add("Duration: $fmt")
            }
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            if (w > 0 && h > 0) {
                lines.add("Resolution: $w × $h")
            }
            val bitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toLongOrNull() ?: 0L
            if (bitrate > 0L) {
                val kbps = bitrate / 1000L
                val brStr = if (kbps >= 1000L) {
                    String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
                } else {
                    "$kbps kbps"
                }
                lines.add("Bitrate: $brStr")
            }
            val artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim()?.takeIf { it.isNotEmpty() }
            val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.trim()?.takeIf { it.isNotEmpty() }
            if (artist != null) lines.add("Artist: $artist")
            if (album != null) lines.add("Album: $album")

            lines.joinToString("\n").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }
}

