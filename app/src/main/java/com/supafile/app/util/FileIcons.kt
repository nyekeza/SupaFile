package com.supafile.app.util

import android.content.Context
import android.graphics.drawable.Drawable
import com.supafile.app.R
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils

/**
 * VS Code Material Icon Theme look-alike: a coloured icon per file type and per
 * well-known folder name. All icons are vector drawables generated from the
 * theme's own SVGs, so nothing is fetched at runtime.
 */
object FileIcons {

    private val EXT: Map<String, Int> = mapOf(
        // images
        "jpg" to R.drawable.ic_file_image, "jpeg" to R.drawable.ic_file_image,
        "png" to R.drawable.ic_file_image, "gif" to R.drawable.ic_file_image,
        "webp" to R.drawable.ic_file_image, "bmp" to R.drawable.ic_file_image,
        "heic" to R.drawable.ic_file_image, "heif" to R.drawable.ic_file_image,
        "tiff" to R.drawable.ic_file_image, "raw" to R.drawable.ic_file_image,
        "svg" to R.drawable.ic_file_svg,
        // video / audio
        "mp4" to R.drawable.ic_file_video, "mkv" to R.drawable.ic_file_video,
        "avi" to R.drawable.ic_file_video, "mov" to R.drawable.ic_file_video,
        "webm" to R.drawable.ic_file_video, "3gp" to R.drawable.ic_file_video,
        "m4v" to R.drawable.ic_file_video, "flv" to R.drawable.ic_file_video,
        "wmv" to R.drawable.ic_file_video,
        "mp3" to R.drawable.ic_file_audio, "wav" to R.drawable.ic_file_audio,
        "flac" to R.drawable.ic_file_audio, "aac" to R.drawable.ic_file_audio,
        "ogg" to R.drawable.ic_file_audio, "m4a" to R.drawable.ic_file_audio,
        "opus" to R.drawable.ic_file_audio, "wma" to R.drawable.ic_file_audio,
        // documents
        "pdf" to R.drawable.ic_file_pdf,
        "doc" to R.drawable.ic_file_word, "docx" to R.drawable.ic_file_word,
        "odt" to R.drawable.ic_file_word, "rtf" to R.drawable.ic_file_word,
        "xls" to R.drawable.ic_file_table, "xlsx" to R.drawable.ic_file_table,
        "csv" to R.drawable.ic_file_table, "ods" to R.drawable.ic_file_table,
        "ppt" to R.drawable.ic_file_slides, "pptx" to R.drawable.ic_file_slides,
        "odp" to R.drawable.ic_file_slides,
        "md" to R.drawable.ic_file_markdown, "markdown" to R.drawable.ic_file_markdown,
        "txt" to R.drawable.ic_file_text, "log" to R.drawable.ic_file_log,
        "readme" to R.drawable.ic_file_readme, "license" to R.drawable.ic_file_license,
        "eml" to R.drawable.ic_file_email, "msg" to R.drawable.ic_file_email,
        // archives & packages
        "zip" to R.drawable.ic_file_zip, "rar" to R.drawable.ic_file_zip,
        "7z" to R.drawable.ic_file_zip, "tar" to R.drawable.ic_file_zip,
        "tgz" to R.drawable.ic_file_zip, "cbz" to R.drawable.ic_file_zip,
        "cbr" to R.drawable.ic_file_zip, "jar" to R.drawable.ic_file_zip,
        "epub" to R.drawable.ic_file_zip, "gz" to R.drawable.ic_file_zip,
        "bz2" to R.drawable.ic_file_zip, "tbz2" to R.drawable.ic_file_zip,
        "tbz" to R.drawable.ic_file_zip, "xz" to R.drawable.ic_file_zip,
        "txz" to R.drawable.ic_file_zip, "zst" to R.drawable.ic_file_zip,
        "tzst" to R.drawable.ic_file_zip, "lz4" to R.drawable.ic_file_zip,
        "lzma" to R.drawable.ic_file_zip, "tlz" to R.drawable.ic_file_zip,
        "iso" to R.drawable.ic_file_zip, "cab" to R.drawable.ic_file_zip,
        "cpio" to R.drawable.ic_file_zip, "xar" to R.drawable.ic_file_zip,
        "apk" to R.drawable.ic_file_apk, "apks" to R.drawable.ic_file_apk,
        "xapk" to R.drawable.ic_file_apk, "aab" to R.drawable.ic_file_apk,
        "exe" to R.drawable.ic_file_exe, "msi" to R.drawable.ic_file_exe,
        "deb" to R.drawable.ic_file_exe, "dmg" to R.drawable.ic_file_exe,
        // data & code
        "json" to R.drawable.ic_file_json, "xml" to R.drawable.ic_file_xml,
        "yaml" to R.drawable.ic_file_yaml, "yml" to R.drawable.ic_file_yaml,
        "html" to R.drawable.ic_file_html, "htm" to R.drawable.ic_file_html,
        "css" to R.drawable.ic_file_css, "scss" to R.drawable.ic_file_css,
        "js" to R.drawable.ic_file_js, "mjs" to R.drawable.ic_file_js,
        "ts" to R.drawable.ic_file_js, "jsx" to R.drawable.ic_file_js,
        "kt" to R.drawable.ic_file_kotlin, "kts" to R.drawable.ic_file_kotlin,
        "java" to R.drawable.ic_file_console, "gradle" to R.drawable.ic_file_console,
        "py" to R.drawable.ic_file_python, "sh" to R.drawable.ic_file_console,
        "bat" to R.drawable.ic_file_console, "sql" to R.drawable.ic_file_database,
        "db" to R.drawable.ic_file_database, "sqlite" to R.drawable.ic_file_database,
        // fonts, keys, git
        "ttf" to R.drawable.ic_file_font, "otf" to R.drawable.ic_file_font,
        "woff" to R.drawable.ic_file_font, "woff2" to R.drawable.ic_file_font,
        "pem" to R.drawable.ic_file_key, "key" to R.drawable.ic_file_key,
        "pub" to R.drawable.ic_file_key, "lock" to R.drawable.ic_file_lock,
        "supavault" to R.drawable.ic_file_lock, "gitignore" to R.drawable.ic_file_git
    )

    enum class FolderKind(val iconRes: Int) {
        SYSTEM(R.drawable.ic_dir_android),
        DOWNLOADS(R.drawable.ic_dir_download),
        IMAGES(R.drawable.ic_dir_images),
        AUDIO(R.drawable.ic_dir_audio),
        VIDEO(R.drawable.ic_dir_video),
        DOCUMENTS(R.drawable.ic_dir_docs),
        DEVELOPMENT(R.drawable.ic_dir_code),
        ARCHIVES(R.drawable.ic_dir_archive),
        DEFAULT(R.drawable.ic_dir_folder_yellow)
    }

    private val FOLDER_EXACT: Map<String, FolderKind> = mapOf(
        // 1. System & App Data (Android Lime Green)
        "android" to FolderKind.SYSTEM,
        "data" to FolderKind.SYSTEM,
        "obb" to FolderKind.SYSTEM,
        "media" to FolderKind.SYSTEM,
        // 2. Downloads (Emerald / Mint Green)
        "download" to FolderKind.DOWNLOADS,
        "downloads" to FolderKind.DOWNLOADS,
        // 3. Images & Camera (Teal / Cyan)
        "dcim" to FolderKind.IMAGES,
        "pictures" to FolderKind.IMAGES,
        "screenshots" to FolderKind.IMAGES,
        "camera" to FolderKind.IMAGES,
        "wallpapers" to FolderKind.IMAGES,
        "photos" to FolderKind.IMAGES,
        // 4. Audio & Sound (Pink / Magenta)
        "music" to FolderKind.AUDIO,
        "ringtones" to FolderKind.AUDIO,
        "notifications" to FolderKind.AUDIO,
        "alarms" to FolderKind.AUDIO,
        "podcasts" to FolderKind.AUDIO,
        "audiobooks" to FolderKind.AUDIO,
        "recordings" to FolderKind.AUDIO,
        "voice recorder" to FolderKind.AUDIO,
        "sounds" to FolderKind.AUDIO,
        // 5. Video (Orange)
        "movies" to FolderKind.VIDEO,
        "videos" to FolderKind.VIDEO,
        "screenrecordings" to FolderKind.VIDEO,
        "screen records" to FolderKind.VIDEO,
        // 6. Documents & Text (Blue)
        "documents" to FolderKind.DOCUMENTS,
        "books" to FolderKind.DOCUMENTS,
        "pdfs" to FolderKind.DOCUMENTS,
        "notes" to FolderKind.DOCUMENTS,
        "office" to FolderKind.DOCUMENTS,
        // 7. Development & Code (Purple)
        "projects" to FolderKind.DEVELOPMENT,
        "github" to FolderKind.DEVELOPMENT,
        "termux" to FolderKind.DEVELOPMENT,
        "src" to FolderKind.DEVELOPMENT,
        "git" to FolderKind.DEVELOPMENT,
        "code" to FolderKind.DEVELOPMENT,
        // 8. Archives & Backups (Brown / Dark Amber)
        "backups" to FolderKind.ARCHIVES,
        "backup" to FolderKind.ARCHIVES,
        "twrp" to FolderKind.ARCHIVES,
        "extracted" to FolderKind.ARCHIVES,
        "archives" to FolderKind.ARCHIVES
    )

    /**
     * Case-insensitive folder category resolver.
     * Exact directory name matches always take precedence over partial keyword/suffix
     * rules, and all unmatched folders fall back to [FolderKind.DEFAULT] (warm Yellow).
     */
    fun classifyFolder(name: String): FolderKind {
        val key = name.trim().lowercase()
        if (key.isEmpty()) return FolderKind.DEFAULT
        FOLDER_EXACT[key]?.let { return it }
        return when {
            key.endsWith("backup") || key.endsWith("backups") -> FolderKind.ARCHIVES
            key.endsWith("projects") || key.contains("code") -> FolderKind.DEVELOPMENT
            key.contains("screenshot") || key.contains("wallpaper") -> FolderKind.IMAGES
            key.contains("video") || key.contains("movies") -> FolderKind.VIDEO
            key.endsWith("recordings") || key.endsWith("audio") -> FolderKind.AUDIO
            key.contains("document") || key.contains("ebook") -> FolderKind.DOCUMENTS
            else -> FolderKind.DEFAULT
        }
    }

    /** Semantic folder icon resolved purely from a directory's name. */
    fun iconForFolderName(name: String): Int = classifyFolder(name).iconRes

    /** Icon for any file or folder in a list. */
    fun iconFor(item: FileItem): Int {
        if (item.isDirectory) {
            return iconForFolderName(item.name)
        }
        val ext = item.extension.lowercase()
        EXT[ext]?.let { return it }
        if (item.name.lowercase() == "readme" || item.name.lowercase().startsWith("readme.")) {
            return R.drawable.ic_file_readme
        }
        return when (FileUtils.categoryOf(item)) {
            Category.IMAGES -> R.drawable.ic_file_image
            Category.VIDEOS -> R.drawable.ic_file_video
            Category.AUDIO -> R.drawable.ic_file_audio
            Category.DOCUMENTS -> R.drawable.ic_file_default
            Category.APKS -> R.drawable.ic_file_apk
            Category.ARCHIVES -> R.drawable.ic_file_zip
            else -> R.drawable.ic_file_default
        }
    }

    /** Loads and caches an APK's embedded launcher icon, remembering broken archives to avoid retries. */
    /** True when [item] is an installable package, i.e. has a launcher icon. */
    fun isAppPackage(item: FileItem): Boolean {
        if (item.isDirectory) return false
        val ext = item.extension.lowercase()
        return ext == "apk" || ext == "apks"
    }

    /** The icon if it has already been parsed, without touching the disk. */
    fun appIconCached(item: FileItem): Drawable? =
        if (isAppPackage(item)) appIcons[item.path] else null

    fun appIcon(context: Context, item: FileItem): Drawable? {
        if (!isAppPackage(item)) return null
        val path = item.path
        appIcons[path]?.let { return it }
        if (unreadable.contains(path)) return null
        val drawable: Drawable? = try {
            val manager = context.packageManager
            val archive = manager.getPackageArchiveInfo(path, 0)
            val info = archive?.applicationInfo
            if (info == null) {
                null
            } else {
                // Without these two lines loadIcon() has nothing to resolve the
                // resources of an uninstalled package against.
                info.sourceDir = path
                info.publicSourceDir = path
                // PackageItemInfo.loadIcon walks the package's own resources, which
                // is why the two source paths above have to be set first.
                info.loadIcon(manager)
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
        if (drawable == null) unreadable.add(path) else appIcons[path] = drawable
        return drawable
    }

    private val appIcons = HashMap<String, Drawable>()
    private val unreadable = HashSet<String>()

    /** Icon for a Home / Categories card. */
    fun iconForCategory(category: Category): Int = when (category) {
        Category.JUST_ARRIVED -> R.drawable.ic_cat_just_arrived
        Category.IMAGES -> R.drawable.ic_file_image
        Category.VIDEOS -> R.drawable.ic_file_video
        Category.AUDIO -> R.drawable.ic_file_audio
        Category.DOCUMENTS -> R.drawable.ic_file_pdf
        Category.APKS -> R.drawable.ic_file_apk
        Category.ARCHIVES -> R.drawable.ic_file_zip
        Category.DOWNLOADS -> R.drawable.ic_dir_download
        Category.OTHERS -> R.drawable.ic_file_default
        Category.FOLDERS -> R.drawable.ic_dir_folder_yellow
    }

    /** Semantic Material 3 Expressive tonal container colour for a Category card. */
    fun badgeColorResForCategory(category: Category): Int = when (category) {
        Category.JUST_ARRIVED -> R.color.cat_just_arrived_bg
        Category.IMAGES -> R.color.cat_images_bg
        Category.VIDEOS -> R.color.cat_videos_bg
        Category.AUDIO -> R.color.cat_audio_bg
        Category.DOCUMENTS -> R.color.cat_docs_bg
        Category.APKS -> R.color.cat_apks_bg
        Category.ARCHIVES -> R.color.cat_archives_bg
        Category.DOWNLOADS -> R.color.cat_downloads_bg
        Category.OTHERS -> R.color.cat_others_bg
        Category.FOLDERS -> R.color.cat_folders_bg
    }
}

