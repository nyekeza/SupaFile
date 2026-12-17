package com.supafile.app.model

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import java.io.File
import java.util.Locale

/** Pure-Kotlin file helpers. No network, no extra dependencies. */
object FileUtils {

    private val IMAGE_EXT = setOf(
        "jpg", "jpeg", "jpe", "jfif", "png", "gif", "webp", "bmp",
        "heic", "heif", "hif", "avif", "svg", "tiff", "tif",
        "dng", "raw", "cr2", "cr3", "nef", "arw", "orf", "rw2", "ico", "wbmp"
    )
    private val VIDEO_EXT = setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "avi", "3gp", "3gpp", "3g2",
        "wmv", "flv", "f4v", "mpg", "mpeg", "mpe", "mts", "m2ts", "ts",
        "vob", "ogv", "asf", "rm", "rmvb", "divx"
    )
    private val AUDIO_EXT = setOf(
        "mp3", "wav", "ogg", "oga", "m4a", "m4b", "m4r", "flac", "aac",
        "opus", "amr", "awb", "wma", "alac", "aiff", "aif", "mid", "midi", "ape", "wv"
    )
    private val DOC_EXT = setOf(
        "pdf", "doc", "docx", "docm", "dot", "dotx", "txt", "text", "rtf", "odt",
        "xls", "xlsx", "xlsm", "csv", "tsv", "ods", "ppt", "pptx", "pptm", "odp",
        "md", "markdown", "html", "htm", "xhtml", "epub", "mobi", "azw3", "djvu"
    )
    private val APK_EXT = setOf("apk", "aab", "xapk", "apks", "apkm")
    private val ARCHIVE_EXT = setOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "tbz",
        "xz", "txz", "zst", "tzst", "lz4", "lzma", "tlz",
        "cab", "iso", "jar", "cbz", "cbr", "cpio", "ar", "xar", "lha", "lzh"
    )

    fun categoryOf(item: FileItem): Category {
        if (item.isDirectory) return Category.FOLDERS
        val e = FileItem.extensionOf(item.name).ifEmpty { item.extension.lowercase(Locale.ROOT) }
        return categoryOfExtension(e)
    }

    fun categoryOfExtension(ext: String): Category {
        val e = ext.lowercase(Locale.ROOT)
        return when {
            e in IMAGE_EXT -> Category.IMAGES
            e in VIDEO_EXT -> Category.VIDEOS
            e in AUDIO_EXT -> Category.AUDIO
            e in DOC_EXT -> Category.DOCUMENTS
            e in APK_EXT -> Category.APKS
            e in ARCHIVE_EXT -> Category.ARCHIVES
            else -> Category.OTHERS
        }
    }

    /** Rolling 7-day window for the "Just Arrived" category. */
    const val JUST_ARRIVED_WINDOW_MS = 7L * 24 * 60 * 60 * 1000L

    /**
     * Authoritative check for whether [item] belongs in [category].
     * DOWNLOADS and JUST_ARRIVED are location/recency views, whereas IMAGES, VIDEOS,
     * AUDIO, DOCUMENTS, APKS, ARCHIVES, and OTHERS are strict file-type categories.
     */
    fun matchesCategory(item: FileItem, category: Category): Boolean = when (category) {
        Category.FOLDERS -> item.isDirectory
        Category.DOWNLOADS -> !item.isDirectory && isInDownloads(item)
        Category.JUST_ARRIVED -> !item.isDirectory &&
            item.lastModified >= (System.currentTimeMillis() - JUST_ARRIVED_WINDOW_MS)
        else -> !item.isDirectory && categoryOf(item) == category
    }

    fun isHiddenPath(path: String): Boolean =
        path.split('/').any { it.length > 1 && it.startsWith('.') }

    private val STANDARD_DOWNLOAD_ROOT_REGEX = Regex(
        "^/(?:storage/emulated/\\d+|sdcard|storage/[^/]+)/downloads?/.+",
        RegexOption.IGNORE_CASE
    )

    fun isInDownloadsPath(rawPath: String): Boolean {
        val norm = rawPath.replace('\\', '/')
        if (STANDARD_DOWNLOAD_ROOT_REGEX.matches(norm)) return true
        val roots = runCatching { storageRoots() }.getOrDefault(emptyList())
        for (r in roots) {
            val base = r.path.trimEnd('/')
            if (base.isEmpty()) continue
            if (norm.startsWith("$base/Download/", ignoreCase = true) ||
                norm.startsWith("$base/Downloads/", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    fun isInDownloads(item: FileItem): Boolean = !item.isDirectory && isInDownloadsPath(item.path)

    fun mimeTypeOf(ext: String): String {
        val e = ext.lowercase(Locale.ROOT).trimStart('.')
        if (e.isEmpty()) return "*/*"
        val explicit = when (e) {
            "jpg", "jpeg", "jpe", "jfif" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "avif" -> "image/avif"
            "svg" -> "image/svg+xml"
            "bmp" -> "image/bmp"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "3gp", "3gpp" -> "video/3gpp"
            "mp3" -> "audio/mpeg"
            "m4a", "m4b", "aac" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "oga", "opus" -> "audio/ogg"
            "pdf" -> "application/pdf"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "epub" -> "application/epub+zip"
            "csv" -> "text/csv"
            "html", "htm" -> "text/html"
            "json" -> "application/json"
            "xml" -> "text/xml"
            "txt", "md", "markdown", "log", "ini", "cfg", "conf", "yaml", "yml",
            "kt", "java", "js", "ts", "css", "py", "sh", "gradle", "properties" -> "text/plain"
            "zip", "cbz" -> "application/zip"
            "rar", "cbr" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz", "tgz" -> "application/gzip"
            "xz", "txz" -> "application/x-xz"
            "zst", "tzst" -> "application/zstd"
            "bz2", "tbz2", "tbz" -> "application/x-bzip2"
            "lz4" -> "application/x-lz4"
            "lzma", "tlz" -> "application/x-lzma"
            "iso" -> "application/x-iso9660-image"
            "cab" -> "application/vnd.ms-cab-compressed"
            "cpio" -> "application/x-cpio"
            "xar" -> "application/x-xar"
            "apk" -> "application/vnd.android.package-archive"
            else -> null
        }
        if (explicit != null) return explicit
        return runCatching {
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(e)
        }.getOrNull() ?: "*/*"
    }

    private val UNITS = arrayOf("KB", "MB", "GB", "TB")

    /** Fast, allocation-light size formatting (used on every list bind). */
    fun formatSize(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        if (bytes < 1024L) return "$bytes B"
        // First division moves us into KB, which is UNITS[0] — the unit index must
        // therefore start at 0 *after* that division, not before it.
        var value = bytes.toDouble() / 1024.0
        var unit = 0
        while (value >= 1024.0 && unit < UNITS.size - 1) {
            value /= 1024.0
            unit++
        }
        val tenths = (value * 10.0).toLong()
        return "${tenths / 10}.${tenths % 10} ${UNITS[unit]}"
    }

    fun listChildren(dir: File, showHidden: Boolean): List<FileItem> {
        val names = try {
            dir.list() ?: return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }
        if (names.isEmpty()) return emptyList()
        val parentAbs = dir.absolutePath.trimEnd('/')
        val out = ArrayList<FileItem>(names.size)
        for (name in names) {
            if (!showHidden && name.startsWith(".")) continue
            if (name.startsWith(".trashed-", ignoreCase = true) ||
                name.startsWith(".pending-", ignoreCase = true)
            ) continue
            val childPath = "$parentAbs/$name"
            val item = try {
                val st = android.system.Os.stat(childPath)
                val isDir = android.system.OsConstants.S_ISDIR(st.st_mode)
                val mtimeMs = st.st_mtim.tv_sec * 1000L + st.st_mtim.tv_nsec / 1_000_000L
                FileItem(
                    name = name,
                    path = childPath,
                    isDirectory = isDir,
                    size = if (isDir) 0L else st.st_size,
                    lastModified = mtimeMs,
                    extension = if (isDir) "" else FileItem.extensionOf(name)
                )
            } catch (_: Throwable) {
                val f = File(childPath)
                if (!f.exists()) continue
                FileItem.fromFile(f)
            }
            out.add(item)
        }
        return out
    }

    /** Natural case-insensitive alphanumeric comparator (`Page 2` before `Page 10`, overflow-safe). */
    val NATURAL_NAME_ORDER: Comparator<String> = Comparator { a, b -> naturalCompare(a, b) }

    fun naturalCompare(a: String, b: String): Int {
        if (a === b) return 0
        val lenA = a.length
        val lenB = b.length
        var i = 0
        var j = 0
        var zeroRunDiff = 0

        while (i < lenA && j < lenB) {
            val ca = a[i]
            val cb = b[j]
            if (ca in '0'..'9' && cb in '0'..'9') {
                var endA = i + 1
                while (endA < lenA && a[endA] in '0'..'9') endA++
                var endB = j + 1
                while (endB < lenB && b[endB] in '0'..'9') endB++

                var nzA = i
                while (nzA < endA && a[nzA] == '0') nzA++
                var nzB = j
                while (nzB < endB && b[nzB] == '0') nzB++

                val sigA = endA - nzA
                val sigB = endB - nzB
                if (sigA != sigB) return sigA.compareTo(sigB)

                for (k in 0 until sigA) {
                    val d = a[nzA + k].compareTo(b[nzB + k])
                    if (d != 0) return d
                }
                if (zeroRunDiff == 0 && (endA - i) != (endB - j)) {
                    zeroRunDiff = (endA - i).compareTo(endB - j)
                }
                i = endA
                j = endB
            } else {
                if (ca != cb) {
                    val ua = Character.toLowerCase(Character.toUpperCase(ca))
                    val ub = Character.toLowerCase(Character.toUpperCase(cb))
                    if (ua != ub) return ua.compareTo(ub)
                }
                i++
                j++
            }
        }
        if (i < lenA || j < lenB) return (lenA - i).compareTo(lenB - j)
        if (zeroRunDiff != 0) return zeroRunDiff
        return a.compareTo(b)
    }

    fun sortItems(items: List<FileItem>, mode: SortMode, ascending: Boolean): List<FileItem> {
        val ordered: Comparator<FileItem> = when (mode) {
            SortMode.NAME -> {
                val base = compareBy<FileItem, String>(NATURAL_NAME_ORDER) { it.name }
                if (ascending) base else base.reversed()
            }
            SortMode.SIZE -> {
                val base = compareBy<FileItem> { it.size }
                (if (ascending) base else base.reversed()).thenBy(NATURAL_NAME_ORDER) { it.name }
            }
            SortMode.DATE -> {
                val base = compareBy<FileItem> { it.lastModified }
                (if (ascending) base else base.reversed()).thenBy(NATURAL_NAME_ORDER) { it.name }
            }
        }
        return items.sortedWith(compareBy<FileItem> { !it.isDirectory }.then(ordered))
    }

    data class DateSection(val id: String, val label: String)

    data class DateLabels(
        val today: String = "Today",
        val yesterday: String = "Yesterday",
        val thisWeek: String = "Earlier this week",
        val thisMonth: String = "Earlier this month",
        val older: String = "Older"
    )

    /**
     * Groups file timestamps into contiguous human-readable calendar buckets (`Today`, `Yesterday`,
     * `Earlier this week`, `Earlier this month`, `<Month>`, `<Month Year>`, `Older`), precomputing
     * local midnight/month boundaries once per list pass.
     */
    class DateSectioner(
        nowMs: Long = System.currentTimeMillis(),
        private val labels: DateLabels = DateLabels(),
        private val locale: Locale = Locale.getDefault()
    ) {
        private val currentYear: Int
        private val startOfTodayMs: Long
        private val startOfYesterdayMs: Long
        private val startOfWeekWindowMs: Long
        private val startOfCurrentMonthMs: Long

        private val todaySection = DateSection("today", labels.today)
        private val yesterdaySection = DateSection("yesterday", labels.yesterday)
        private val thisWeekSection = DateSection("this_week", labels.thisWeek)
        private val thisMonthSection = DateSection("this_month", labels.thisMonth)
        private val olderSection = DateSection("older", labels.older)

        private val workCal = java.util.Calendar.getInstance(locale)
        private val monthSameYearFmt = java.text.SimpleDateFormat("MMMM", locale)
        private val monthOtherYearFmt = java.text.SimpleDateFormat("MMMM yyyy", locale)
        private val monthCache = HashMap<Int, DateSection>(24)

        init {
            val cal = java.util.Calendar.getInstance(locale)
            cal.timeInMillis = nowMs
            currentYear = cal.get(java.util.Calendar.YEAR)
            val currentMonth = cal.get(java.util.Calendar.MONTH)

            cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
            cal.set(java.util.Calendar.MINUTE, 0)
            cal.set(java.util.Calendar.SECOND, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            startOfTodayMs = cal.timeInMillis

            cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
            startOfYesterdayMs = cal.timeInMillis

            cal.add(java.util.Calendar.DAY_OF_YEAR, -5)
            startOfWeekWindowMs = cal.timeInMillis

            cal.set(currentYear, currentMonth, 1, 0, 0, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            startOfCurrentMonthMs = cal.timeInMillis
        }

        fun sectionFor(timestampMs: Long): DateSection {
            if (timestampMs >= startOfTodayMs) return todaySection
            if (timestampMs >= startOfYesterdayMs) return yesterdaySection
            if (timestampMs >= startOfWeekWindowMs) return thisWeekSection
            if (timestampMs >= startOfCurrentMonthMs) return thisMonthSection
            if (timestampMs < 315_532_800_000L) return olderSection // Before 1980 / missing mtime

            workCal.timeInMillis = timestampMs
            val y = workCal.get(java.util.Calendar.YEAR)
            val m = workCal.get(java.util.Calendar.MONTH)
            val key = y * 12 + m
            monthCache[key]?.let { return it }

            val date = java.util.Date(timestampMs)
            val title = if (y == currentYear) monthSameYearFmt.format(date) else monthOtherYearFmt.format(date)
            return DateSection("ym:$key", title).also { monthCache[key] = it }
        }
    }

    /** Primary internal storage root. */
    fun internalRoot(): File = Environment.getExternalStorageDirectory()

    const val INTERNAL_STORAGE_LABEL = "Internal storage"

    @Volatile
    private var cachedVolumes: List<StorageRoot>? = null

    fun isInternalRoot(path: String): Boolean {
        val clean = path.trimEnd('/')
        val root = internalRoot().absolutePath.trimEnd('/')
        return clean.isNotEmpty() && clean == root
    }

    /** Human-readable name for [file] that never exposes raw mount segment `"0"` or raw UUIDs. */
    fun displayName(file: File): String = displayName(file.absolutePath, file.name)

    /** Human-readable name for [path] that never exposes raw mount segment `"0"` or raw UUIDs. */
    fun displayName(path: String, fallbackName: String = File(path).name): String {
        val clean = path.trimEnd('/')
        if (isInternalRoot(clean)) return INTERNAL_STORAGE_LABEL
        cachedVolumes?.firstOrNull { it.path.trimEnd('/') == clean }?.let { return it.label }
        return fallbackName.ifEmpty { path }
    }

    /**
     * "Documents/Camera" for a file's parent folder. Search results and Recent
     * come from everywhere, so each row has to say where it came from — and a
     * place, never a date.
     */
    fun folderLabel(path: String): String? {
        val parent = File(path).parent ?: return null
        val cleanParent = parent.trimEnd('/')
        for (vol in storageRoots()) {
            val volRoot = vol.path.trimEnd('/')
            if (cleanParent == volRoot) return vol.label
            if (cleanParent.startsWith("$volRoot/")) {
                val rel = cleanParent.removePrefix("$volRoot/")
                return if (vol.isRemovable) "${vol.label}/$rel" else rel
            }
        }
        val root = internalRoot().absolutePath.trimEnd('/')
        if (cleanParent.isEmpty() || cleanParent == root) return INTERNAL_STORAGE_LABEL
        return cleanParent.removePrefix("$root/").ifEmpty { INTERNAL_STORAGE_LABEL }
    }

    /**
     * Discovers mounted internal, microSD, and USB-OTG storage volumes via
     * [StorageManager] (bypassing Android 10+ SELinux `/storage` listing restrictions).
     */
    fun refreshStorageVolumes(context: Context): List<StorageRoot> {
        val out = LinkedHashMap<String, StorageRoot>()
        val internal = internalRoot().absolutePath.trimEnd('/')
        out[internal] = StorageRoot(INTERNAL_STORAGE_LABEL, internal, false)

        runCatching {
            val sm = context.getSystemService(StorageManager::class.java)
            if (sm != null) {
                for (sv in sm.storageVolumes) {
                    val state = sv.state
                    if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) {
                        continue
                    }
                    val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        sv.directory
                    } else {
                        sv.uuid?.takeIf { it.isNotEmpty() }?.let { File("/storage/$it") }
                    } ?: continue
                    val clean = dir.absolutePath.trimEnd('/')
                    if (clean.isEmpty() || !dir.exists()) continue
                    if (sv.isPrimary && !sv.isRemovable) {
                        out[clean] = StorageRoot(INTERNAL_STORAGE_LABEL, clean, false)
                    } else {
                        val desc = runCatching { sv.getDescription(context) }.getOrNull()
                            ?.takeIf { it.isNotBlank() }
                            ?: "SD / USB drive"
                        out[clean] = StorageRoot(desc, clean, true)
                    }
                }
            }
        }

        // Secondary fallback via Context.getExternalFilesDirs(null) for Android 10 (API 29)
        runCatching {
            for (appDir in context.getExternalFilesDirs(null)) {
                val p = appDir?.absolutePath ?: continue
                val marker = p.indexOf("/Android/data/")
                val volRoot = (if (marker > 0) p.substring(0, marker) else p).trimEnd('/')
                if (volRoot.isNotEmpty() && !out.containsKey(volRoot) && File(volRoot).isDirectory) {
                    out[volRoot] = StorageRoot("SD / USB drive", volRoot, true)
                }
            }
        }

        val list = out.values.toList()
        cachedVolumes = list
        return list
    }

    /** All visible storage roots (internal + mounted SD / USB-OTG volumes). */
    fun storageRoots(): List<StorageRoot> {
        cachedVolumes?.let { cached ->
            val live = cached.filter { !it.isRemovable || File(it.path).exists() }
            if (live.isNotEmpty()) return live
        }
        val roots = mutableListOf<StorageRoot>()
        val internal = internalRoot()
        roots.add(StorageRoot(INTERNAL_STORAGE_LABEL, internal.absolutePath, false))
        try {
            val storageDir = File("/storage")
            val entries = storageDir.listFiles() ?: emptyArray()
            for (entry in entries) {
                if (entry.isDirectory && entry.name != "emulated" && entry.name != "self") {
                    roots.add(StorageRoot("SD / USB storage", entry.absolutePath, true))
                }
            }
        } catch (_: Exception) {
        }
        return roots
    }

    /** Cross-checks `File.totalSpace` and `StatFs` and keeps the smaller pair to avoid FUSE block-size inflation. */
    fun storageStats(root: File = internalRoot()): StorageStats {
        val path = root.absolutePath

        var fileTotal = 0L
        var fileFree = 0L
        try {
            fileTotal = root.totalSpace
            fileFree = root.usableSpace
        } catch (e: Exception) {
            fileTotal = 0L
        }

        var statTotal = 0L
        var statFree = 0L
        try {
            val stat = StatFs(path)
            statTotal = stat.totalBytes
            statFree = stat.availableBytes
        } catch (_: Throwable) {
            statTotal = 0L
        }

        val total: Long
        var free: Long
        if (fileTotal > 0L && (statTotal <= 0L || fileTotal <= statTotal)) {
            total = fileTotal; free = fileFree
        } else if (statTotal > 0L) {
            total = statTotal; free = statFree
        } else if (fileTotal > 0L) {
            total = fileTotal; free = fileFree
        } else {
            total = 0L; free = 0L
        }

        if (total > 0L) free = free.coerceIn(0L, total)
        return StorageStats(
            totalBytes = total,
            freeBytes = free,
            usedBytes = (total - free).coerceAtLeast(0L)
        )
    }

    fun uniqueFile(target: File): File {
        if (!target.exists()) return target
        val parent = target.parentFile ?: return target
        val (stem, extWithDot) = if (target.isDirectory) {
            target.name to ""
        } else {
            com.supafile.app.engine.Archives.splitNameAndExtension(target.name)
        }
        var i = 1
        while (true) {
            val candidate = File(parent, "$stem ($i)$extWithDot")
            if (!candidate.exists()) return candidate
            i++
        }
    }

    fun ensureDir(dir: File): Boolean {
        return if (dir.exists()) dir.isDirectory else dir.mkdirs()
    }

    /** Relocates [path] if it matches (or lies inside) any `(oldPath, newPath)` pair in [renames]. */
    fun relocatePath(path: String, renames: List<Pair<String, String>>): String {
        if (renames.isEmpty() || path.isEmpty() || path.startsWith("archive://")) return path
        val hadSlash = path.length > 1 && path.endsWith('/')
        val clean = path.trimEnd('/')
        for ((rawOld, rawNew) in renames) {
            val from = rawOld.trimEnd('/')
            val to = rawNew.trimEnd('/')
            if (from.isEmpty() || to.isEmpty() || from == to) continue
            if (clean == from) return if (hadSlash) "$to/" else to
            if (clean.startsWith("$from/")) {
                val mapped = to + clean.substring(from.length)
                return if (hadSlash) "$mapped/" else mapped
            }
        }
        return path
    }

    /** Updates [item] in O(1) RAM when [item] (or one of its ancestor folders) was renamed. */
    fun relocateItem(item: FileItem, renames: List<Pair<String, String>>): FileItem {
        val nextPath = relocatePath(item.path, renames)
        if (nextPath == item.path) return item
        val nextClean = nextPath.trimEnd('/')
        val nextName = nextClean.substringAfterLast('/')
        return if (nextName == item.name) {
            item.copy(path = nextClean)
        } else {
            item.copy(
                name = nextName,
                path = nextClean,
                extension = if (item.isDirectory) "" else FileItem.extensionOf(nextName)
            )
        }
    }
}

