package com.supafile.app.engine

import android.content.Context
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import java.io.File
import java.util.Locale

/**
 * Excludes system sandboxes, caches, build trees, temp/lock fragments, messenger clutter,
 * and user-locked folders from the SQLite file index while keeping received media and documents.
 */
object Excluder {

    private val SYSTEM_NAMES = setOf(
        "cache", "caches", "code_cache", "no_backup", "gpucache", "shadercache",
        "lost.dir", "lost+found", "recycler", "recycle",
        "\$recycle.bin", "system volume information",
        ".thumbnails", "thumbnails", "chache"
    )

    private val DEV_NAMES = setOf(
        "node_modules", "__pycache__", "venv", ".venv", "build", "dist", "out", "target",
        "pods", "cmake-build-debug", "cmake-build-release",
        ".gradle", "localmvnrepository", ".m2", ".konan", ".cargo", ".pub-cache",
        "intermediates", ".cxx", ".kotlin", ".cg", ".git",
        ".idea", ".androidide", ".vscode"
    )

    private val MESSENGER_ROOT_SEGMENTS = setOf(
        "whatsapp", "whatsapp business", "gbwhatsapp", "yowhatsapp", "fmwhatsapp", "telegram"
    )

    private val MESSENGER_CLUTTER_DIRS = setOf(
        "sent", "private",
        "voice notes", "whatsapp voice notes", "whatsapp business voice notes", "gbwhatsapp voice notes",
        "video notes", "whatsapp video notes", "whatsapp business video notes", "gbwhatsapp video notes",
        "profile photos", "whatsapp profile photos", "whatsapp business profile photos",
        "telegramemoji", ".emoji", "emoji", "avatars",
        "databases", "backups", "logs", "crashlogs",
        ".statuses", "statuses", ".shared", ".links", ".thumbs", ".stickerthumbs", ".trash"
    )

    private val OS_MARKER_FILES = setOf(
        ".nomedia", "thumbs.db", ".ds_store", "desktop.ini"
    )

    /** Matches `/storage/emulated/0/Android/data`, SD card `/storage/XXXX-XXXX/Android/obb`, etc. */
    fun isAndroidPrivatePath(path: String): Boolean {
        return path.endsWith("/Android/data", ignoreCase = true) ||
            path.contains("/Android/data/", ignoreCase = true) ||
            path.endsWith("/Android/obb", ignoreCase = true) ||
            path.contains("/Android/obb/", ignoreCase = true)
    }

    /** Matches `/storage/emulated/0/Android/media` and everything inside it. */
    fun isAndroidMediaPath(path: String): Boolean {
        return path.endsWith("/Android/media", ignoreCase = true) ||
            path.contains("/Android/media/", ignoreCase = true)
    }

    /** Matches `/Android/media` itself (the top container). */
    fun isAndroidMediaRoot(path: String): Boolean =
        path.trimEnd('/').endsWith("/Android/media", ignoreCase = true)

    /** True if [path] is inside `/Android/media/` or a legacy root messenger folder (`/WhatsApp/`, `/Telegram/`, etc.). */
    fun isMessengerOrAndroidMediaPath(path: String): Boolean {
        if (isAndroidMediaPath(path)) return true
        var start = 0
        val len = path.length
        while (start < len) {
            val slash = path.indexOf('/', start)
            val seg = if (slash < 0) path.substring(start) else path.substring(start, slash)
            if (seg.isNotEmpty() && seg.lowercase(Locale.ROOT) in MESSENGER_ROOT_SEGMENTS) {
                return true
            }
            if (slash < 0) break
            start = slash + 1
        }
        return false
    }

    /** Matches sticker folders (`WhatsApp Stickers`, `Telegram Stickers`, `Stickers`, `.stickers`, etc.). */
    fun isStickerDirName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        return lower == "stickers" ||
            lower == ".stickers" ||
            lower == "sticker" ||
            lower == ".sticker" ||
            lower.endsWith(" stickers") ||
            lower.endsWith("_stickers") ||
            lower.endsWith("-stickers") ||
            lower.startsWith("sticker_") ||
            lower.startsWith("stickers_") ||
            lower == "stickerpacks" ||
            lower == "sticker_packs" ||
            lower == "stickercache"
    }

    /** Returns true if any path segment in [path] is a sticker directory. */
    fun isStickerPath(path: String): Boolean {
        if (path.isEmpty()) return false
        var start = 0
        val len = path.length
        while (start < len) {
            val slash = path.indexOf('/', start)
            val seg = if (slash < 0) path.substring(start) else path.substring(start, slash)
            if (seg.isNotEmpty() && isStickerDirName(seg)) return true
            if (slash < 0) break
            start = slash + 1
        }
        return false
    }

    /** True for messenger/media-sandbox subfolder names that should never be indexed. */
    fun isMessengerClutterDirName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        if (lower in MESSENGER_CLUTTER_DIRS) return true
        if (lower.endsWith(" voice notes") || lower.endsWith(" video notes") || lower.endsWith(" profile photos")) {
            return true
        }
        return false
    }

    private fun hasExcludedMessengerSegment(path: String): Boolean {
        val inAndroidMedia = isAndroidMediaPath(path)
        val inMessenger = inAndroidMedia || isMessengerOrAndroidMediaPath(path)
        if (!inMessenger) return false

        // Extract suffix inside Android/media/... if applicable so dot-checks only inspect segments under Android/media
        val mediaIdx = path.lowercase(Locale.ROOT).indexOf("/android/media/")
        var start = 0
        val len = path.length
        while (start < len) {
            val slash = path.indexOf('/', start)
            val seg = if (slash < 0) path.substring(start) else path.substring(start, slash)
            if (seg.isNotEmpty()) {
                if (isMessengerClutterDirName(seg) || isStickerDirName(seg)) return true
                if (inAndroidMedia && mediaIdx >= 0 && start > mediaIdx + 14 && seg.startsWith(".")) {
                    return true
                }
            }
            if (slash < 0) break
            start = slash + 1
        }
        return false
    }

    /** True if [dir] or any ancestor still inside `/Android/media/` contains a `.nomedia` marker. */
    fun hasNoMediaInsideAndroidMedia(dir: File): Boolean {
        var cur: File? = dir
        while (cur != null) {
            val p = cur.absolutePath
            if (!isAndroidMediaPath(p) || isAndroidMediaRoot(p)) break
            if (runCatching { File(cur, ".nomedia").exists() }.getOrDefault(false)) {
                return true
            }
            cur = cur.parentFile
        }
        return false
    }

    /** Returns true if a sticker asset (`STK-*.webp`, `.tgs`, `.wastickers`, or inside a sticker folder). */
    fun isStickerFile(name: String, path: String = ""): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.startsWith("stk-") && lower.endsWith(".webp")) return true
        if (lower.endsWith(".tgs") || lower.endsWith(".wastickers")) return true
        if (path.isNotEmpty() && isStickerPath(path)) return true
        return false
    }

    /**
     * Authoritative file-level index exclusion check:
     *  - Global marker/temp/lock/sidecar/sticker files
     *  - Messenger & `Android/media/` micro-media (`PTT-*.opus`, `PTV-*.mp4`), DBs (`*.crypt*`, `*.db*`),
     *    dot-files, and non-media/non-document internal blobs (`Category.OTHERS` inside `Android/media/`).
     */
    fun isExcludedFile(name: String, path: String = ""): Boolean {
        if (name.isEmpty()) return true
        if (FileOps.isPendingOrTrashedName(name) || FileOps.isTrashDirName(name)) return true
        val lower = name.lowercase(Locale.ROOT)

        // 1. Global OS/gallery markers & stickers
        if (lower in OS_MARKER_FILES) return true
        if (lower.startsWith(".thumbdata") || lower.startsWith("thumbdata")) return true
        if (isStickerFile(name, path)) return true

        // 2. Global Office lock ghosts, incomplete downloads & SQLite/editor sidecar shards
        if (name.startsWith("~\$")) return true
        if (lower.endsWith(".crdownload") || lower.endsWith(".part") || lower.endsWith(".partial") ||
            lower.endsWith("-wal") || lower.endsWith("-shm") || lower.endsWith("-journal") ||
            lower.endsWith(".swp") || lower.endsWith(".swo") || lower.endsWith(".lck")
        ) {
            return true
        }

        if (path.isNotEmpty()) {
            if (hasExcludedMessengerSegment(path)) return true

            val inAndroidMedia = isAndroidMediaPath(path)
            val inMessenger = inAndroidMedia || isMessengerOrAndroidMediaPath(path)
            if (inMessenger) {
                // Voice notes, circular video notes, encrypted DBs, temp/log/backup blobs
                if (lower.startsWith("ptt-") && (lower.endsWith(".opus") || lower.endsWith(".ogg") || lower.endsWith(".m4a"))) {
                    return true
                }
                if (lower.startsWith("ptv-") && lower.endsWith(".mp4")) return true
                if (lower.contains(".crypt") || lower.endsWith(".db") || lower.endsWith(".tmp") ||
                    lower.endsWith(".temp") || lower.endsWith(".bak") || lower.endsWith(".log")
                ) {
                    return true
                }
            }
            if (inAndroidMedia) {
                if (name.startsWith(".")) return true
                val ext = FileItem.extensionOf(name)
                val cat = FileUtils.categoryOfExtension(ext)
                // Inside Android/media/, only index real user media & usable documents/archives/APKs
                if (cat == Category.OTHERS) return true
                val parentDir = File(path).parentFile
                if (parentDir != null && hasNoMediaInsideAndroidMedia(parentDir)) return true
            }
        }
        return false
    }

    /** Used during one-time SQLite upgrade cleanup (`FileIndex.onUpgrade`) to purge stale directory rows. */
    fun shouldPurgeIndexedDir(name: String, path: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (FileOps.isTrashDirName(name) || FileOps.isPendingOrTrashedName(name)) return true
        if (isAndroidPrivatePath(path)) return true
        if (SYSTEM_NAMES.contains(lower) || DEV_NAMES.contains(lower)) return true
        if (path.split('/').any { seg ->
                val s = seg.lowercase(Locale.ROOT)
                SYSTEM_NAMES.contains(s) || DEV_NAMES.contains(s)
            }
        ) {
            return true
        }
        if (isStickerDirName(name) || isStickerPath(path)) return true
        if (hasExcludedMessengerSegment(path)) return true
        if (isAndroidMediaPath(path)) {
            if (isAndroidMediaRoot(path)) return true
            if (name.startsWith(".")) return true
            val dir = File(path)
            if (dir.exists() && hasNoMediaInsideAndroidMedia(dir)) return true
        }
        return false
    }

    class Snapshot(
        private val showHidden: Boolean,
        private val lockedRoots: List<String>
    ) {
        fun isLockedPath(path: String): Boolean {
            if (lockedRoots.isEmpty()) return false
            val clean = path.trimEnd('/')
            return lockedRoots.any { root -> clean == root || clean.startsWith("$root/") }
        }

        fun isExcluded(dir: File): Boolean {
            val path = dir.absolutePath
            if (isLockedPath(path)) return true
            val name = dir.name
            if (name.isEmpty()) return false
            if (FileOps.isTrashDirName(name) || FileOps.isPendingOrTrashedName(name)) return true
            if (isAndroidPrivatePath(path)) return true
            if (isStickerDirName(name) || isStickerPath(path)) return true
            val lower = name.lowercase(Locale.ROOT)
            if (SYSTEM_NAMES.contains(lower) || DEV_NAMES.contains(lower)) return true

            val inAndroidMedia = isAndroidMediaPath(path)
            if (inAndroidMedia && !isAndroidMediaRoot(path)) {
                // Inside Android/media: always skip dot-folders (.Statuses, .Links, .Shared, etc.) and .nomedia dirs
                if (name.startsWith(".")) return true
                if (isMessengerClutterDirName(name) || hasExcludedMessengerSegment(path)) return true
                if (hasNoMediaInsideAndroidMedia(dir)) return true
            } else if (isMessengerOrAndroidMediaPath(path)) {
                if (isMessengerClutterDirName(name) || hasExcludedMessengerSegment(path)) return true
            }

            if (!showHidden && name.startsWith(".")) return true
            return false
        }
    }

    fun snapshot(context: Context): Snapshot {
        val prefs = AppPrefs(context.applicationContext)
        return Snapshot(
            showHidden = prefs.showHidden,
            lockedRoots = prefs.lockedFolders()
        )
    }
}

