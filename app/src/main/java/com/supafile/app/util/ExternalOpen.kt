package com.supafile.app.util

import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Resolves, stages, and saves external `content://` and `file://` documents
 * shared (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) or opened (`ACTION_VIEW`)
 * from other apps so SupaFile's built-in viewers work seamlessly — even when
 * storage access has not been granted yet or when the sender omits an extension.
 */
object ExternalOpen {

    const val EXTRA_EXTERNAL_SESSION = "extra_external_session"
    const val EXTRA_EXTERNAL_FILE_PATH = "extra_external_file_path"
    const val EXTRA_EXTERNAL_CLOSE_ON_BACK = "extra_external_close_on_back"
    const val EXTRA_WRITEBACK_URI = "extra_external_writeback_uri"

    private const val CACHE_DIR_NAME = "external_open"
    private const val STALE_MS = 24L * 60L * 60L * 1000L
    private const val MAX_CACHE_BYTES = 512L * 1024L * 1024L

    /**
     * Closes a built-in viewer Activity cleanly. When the viewer was opened for a
     * shared/external file (`EXTRA_EXTERNAL_SESSION`) and sits at the root of a
     * transient task, `finishAndRemoveTask()` closes the app completely back to
     * the sender without leaving a ghost entry in Recents.
     */
    fun closeViewer(activity: Activity) {
        val external = activity.intent?.getBooleanExtra(EXTRA_EXTERNAL_SESSION, false) == true
        if (external && activity.isTaskRoot) {
            activity.finishAndRemoveTask()
        } else {
            activity.finish()
        }
    }

    fun isExternalCacheFile(context: Context, file: File): Boolean {
        val extRoot = File(context.cacheDir, CACHE_DIR_NAME).absolutePath
        val path = file.absolutePath
        return path == extRoot || path.startsWith("$extRoot/")
    }

    /** Extracts every unique [Uri] carried in `data`, `EXTRA_STREAM`, or `clipData`. */
    fun extractUris(intent: Intent): List<Uri> {
        val seen = LinkedHashSet<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                intent.data?.let { seen.add(it) }
            }
            Intent.ACTION_SEND -> {
                val single = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                single?.let { seen.add(it) }
                intent.data?.let { seen.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val multi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                multi?.forEach { seen.add(it) }
            }
        }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { seen.add(it) }
            }
        }
        return seen.toList()
    }

    /**
     * Returns an existing readable local [File] on shared storage when [uri]
     * maps directly to one (avoiding redundant copies), or `null` when [uri]
     * is a remote/app-private `content://` stream.
     */
    fun tryResolveReadableLocalFile(
        context: Context,
        uri: Uri,
        @Suppress("UNUSED_PARAMETER") prefs: AppPrefs
    ): File? {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val raw: File? = when (scheme) {
            "file" -> uri.path?.takeIf { it.isNotEmpty() }?.let { File(it) }
            "content" -> resolveContentFilePath(context, uri)?.let { File(it) }
            else -> null
        }
        val candidate = runCatching { raw?.canonicalFile }.getOrNull() ?: return null
        val allowZeroLength = scheme == "file" ||
            uri.authority.equals("com.android.externalstorage.documents", ignoreCase = true)
        if (!candidate.isFile || !candidate.canRead() ||
            (!allowZeroLength && candidate.length() <= 0L)
        ) {
            return null
        }
        val abs = candidate.absolutePath
        val privateDataRoot = context.dataDir.absolutePath.trimEnd('/')
        if (abs == privateDataRoot || abs.startsWith("$privateDataRoot/")) {
            return null
        }
        return candidate
    }

    private fun resolveContentFilePath(context: Context, uri: Uri): String? {
        runCatching {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                val docId = DocumentsContract.getDocumentId(uri)
                when (uri.authority) {
                    "com.android.externalstorage.documents" -> {
                        val parts = docId.split(':', limit = 2)
                        if (parts.size == 2) {
                            val volId = parts[0]
                            val rel = parts[1].trimStart('/')
                            if (volId.equals("primary", ignoreCase = true)) {
                                val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
                                return if (rel.isEmpty()) root else "$root/$rel"
                            }
                            val matchedVol = FileUtils.refreshStorageVolumes(context).firstOrNull {
                                it.path.trimEnd('/').endsWith("/$volId", ignoreCase = true)
                            }
                            val volRoot = matchedVol?.path?.trimEnd('/') ?: "/storage/$volId"
                            return if (rel.isEmpty()) volRoot else "$volRoot/$rel"
                        }
                    }
                    "com.android.providers.downloads.documents" -> {
                        if (docId.startsWith("raw:/")) {
                            return docId.removePrefix("raw:")
                        }
                        val msdId = if (docId.startsWith("msd:")) {
                            docId.removePrefix("msd:").toLongOrNull()
                        } else {
                            docId.toLongOrNull()
                        }
                        if (msdId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val dlUri = ContentUris.withAppendedId(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                msdId
                            )
                            val resolved = queryMediaDataPath(context, dlUri)
                            if (resolved != null) return resolved
                        }
                        val mediaId = docId.removePrefix("msf:").removePrefix("msd:").toLongOrNull()
                        if (mediaId != null) {
                            val mediaUri = ContentUris.withAppendedId(
                                MediaStore.Files.getContentUri("external"),
                                mediaId
                            )
                            val resolved = queryMediaDataPath(context, mediaUri)
                            if (resolved != null) return resolved
                        }
                    }
                    "com.android.providers.media.documents" -> {
                        val parts = docId.split(':', limit = 2)
                        val mediaId = parts.getOrNull(1)?.toLongOrNull()
                        if (mediaId != null) {
                            val baseUri = when (parts[0]) {
                                "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                                "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                                "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                                else -> MediaStore.Files.getContentUri("external")
                            }
                            val resolved = queryMediaDataPath(
                                context,
                                ContentUris.withAppendedId(baseUri, mediaId)
                            )
                            if (resolved != null) return resolved
                        }
                    }
                }
            }
        }
        return queryMediaDataPath(context, uri)
    }

    private fun queryMediaDataPath(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DATA),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.startsWith("/") } else null
        }
    }.getOrNull()

    /**
     * Returns [uri] when [srcIntent] (`ACTION_VIEW`) grants genuine SAF write-back
     * capability to [uri], or `null` when the source is read-only.
     */
    fun resolveWritableContentUri(context: Context, srcIntent: Intent, uri: Uri): Uri? {
        if (srcIntent.action != Intent.ACTION_VIEW) return null
        if (!uri.scheme.equals("content", ignoreCase = true)) return null
        val flagGranted = (srcIntent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0 ||
            context.checkUriPermission(
                uri,
                android.os.Process.myPid(),
                android.os.Process.myUid(),
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!flagGranted) return null

        if (runCatching { DocumentsContract.isDocumentUri(context, uri) }.getOrDefault(false)) {
            val docFlags = runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                    null,
                    null,
                    null
                )?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else null
                }
            }.getOrNull()
            if (docFlags != null && (docFlags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) == 0) {
                return null
            }
        }
        return uri
    }

    /** Truncation-safe UTF-8 write-back to a writable SAF/content [uri]. */
    fun writeTextToUri(context: Context, uri: Uri, text: String): Boolean {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val resolver = context.contentResolver
        for (mode in arrayOf("wt", "rwt")) {
            val ok = runCatching {
                resolver.openFileDescriptor(uri, mode)?.use { pfd ->
                    if (mode == "rwt") runCatching { android.system.Os.ftruncate(pfd.fileDescriptor, 0L) }
                    FileOutputStream(pfd.fileDescriptor).use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    true
                } ?: false
            }.getOrDefault(false)
            if (ok) return true
        }
        for (mode in arrayOf("wt", "w")) {
            val ok = runCatching {
                resolver.openOutputStream(uri, mode)?.use { out ->
                    out.write(bytes)
                    out.flush()
                    true
                } ?: false
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    /** Creates a fresh per-intent batch directory inside `cacheDir/external_open/`. */
    fun createBatchCacheDir(context: Context): File {
        val root = File(context.cacheDir, CACHE_DIR_NAME)
        val batch = File(root, "${System.currentTimeMillis()}_${(1000..9999).random()}")
        batch.mkdirs()
        return batch
    }

    /**
     * Copies [uri] into [targetDir] (either `Downloads` or a `cacheDir/external_open` batch dir),
     * preserving its display name and ensuring a valid file extension via MIME type and
     * magic-byte header inspection when the sender omits an extension.
     */
    fun stageUriToDir(
        context: Context,
        uri: Uri,
        intentMime: String?,
        targetDir: File,
        uniqueIfExists: Boolean
    ): File? {
        FileUtils.ensureDir(targetDir)
        val rawTitle = queryDisplayName(context, uri)
            ?.takeIf { it.isNotBlank() }
            ?: "Document"
        val cleanBase = FileOps.sanitizeName(rawTitle).ifEmpty { "Document" }
        val tmp = File(targetDir, ".incoming_${System.nanoTime()}.part")

        var headLen = 0
        val head = ByteArray(512)
        var totalBytes = 0L
        var virtualExportMime: String? = null

        val copied = try {
            val opened = openSafStreamWithVirtualFallback(context, uri)
            if (opened == null) {
                false
            } else {
                virtualExportMime = opened.second
                opened.first.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (headLen < head.size) {
                                val take = minOf(n, head.size - headLen)
                                System.arraycopy(buf, 0, head, headLen, take)
                                headLen += take
                            }
                            out.write(buf, 0, n)
                            totalBytes += n
                        }
                    }
                }
                true
            }
        } catch (_: Throwable) {
            false
        }

        if (!copied || !tmp.exists()) {
            runCatching { tmp.delete() }
            return null
        }

        val resolvedMime = virtualExportMime
            ?: context.contentResolver.getType(uri)
                ?.takeIf { it.isNotBlank() && it != "*/*" && it != "application/octet-stream" }
            ?: intentMime?.takeIf { it.isNotBlank() && it != "*/*" && it != "application/octet-stream" }

        val finalName = ensureRecognizableExtension(cleanBase, resolvedMime, head, headLen, totalBytes)
        val desired = File(targetDir, finalName)
        val finalFile = if (uniqueIfExists || desired.exists()) {
            FileUtils.uniqueFile(desired)
        } else {
            desired
        }
        if (!tmp.renameTo(finalFile)) {
            val renamed = runCatching {
                tmp.copyTo(finalFile, overwrite = true)
                tmp.delete()
                true
            }.getOrDefault(false)
            if (!renamed) {
                runCatching { tmp.delete() }
                return null
            }
        }
        return finalFile.takeIf { it.isFile }
    }

    /** Writes shared plain text (`Intent.EXTRA_TEXT`) to a `.txt` file ready for `TextActivity`. */
    fun stageSharedText(
        text: String,
        subject: String?,
        targetDir: File,
        uniqueIfExists: Boolean
    ): File? {
        if (text.isBlank()) return null
        FileUtils.ensureDir(targetDir)
        val baseTitle = subject?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { FileOps.sanitizeName(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: "Shared_note"
        val fileName = if (FileItem.extensionOf(baseTitle).isNotEmpty()) baseTitle else "$baseTitle.txt"
        val desired = File(targetDir, fileName)
        val dest = if (uniqueIfExists || desired.exists()) FileUtils.uniqueFile(desired) else desired
        return try {
            FileOutputStream(dest).use { out ->
                out.write(text.toByteArray(StandardCharsets.UTF_8))
            }
            dest
        } catch (_: Throwable) {
            runCatching { dest.delete() }
            null
        }
    }

    /**
     * Saves an externally cached file into the user's public `Downloads` folder
     * (using direct file I/O when storage access is granted, or `MediaStore.Downloads`
     * on Android 10+ when storage permission has not been granted).
     */
    fun saveToDownloads(activity: Activity, source: File) {
        if (!source.isFile || !source.canRead()) {
            Notify.show(activity, activity.getString(R.string.msg_file_not_found), error = true)
            return
        }
        val appCtx = activity.applicationContext
        AppExecutors.io {
            val savedName = saveCopyToDownloadsBlocking(appCtx, source)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (savedName != null) {
                    Notify.show(
                        context = activity,
                        message = activity.getString(R.string.msg_saved_to_downloads, savedName),
                        iconRes = R.drawable.ic_download
                    )
                } else {
                    Notify.show(
                        context = activity,
                        message = activity.getString(R.string.msg_could_not_import_that_file),
                        error = true
                    )
                }
            }
        }
    }

    fun saveCopyToDownloadsBlocking(context: Context, source: File): String? {
        val cleanName = FileOps.sanitizeName(source.name).ifEmpty { "Downloaded_file" }
        if (PermissionHelper.hasStorageAccess(context)) {
            val downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            FileUtils.ensureDir(downloads)
            val dest = FileUtils.uniqueFile(File(downloads, cleanName))
            val ok = runCatching {
                FileInputStream(source).use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
                true
            }.getOrDefault(false)
            if (ok && dest.isFile) {
                Repo.indexDirectory(context, downloads)
                return dest.name
            }
            runCatching { dest.delete() }
        }

        // Scoped-storage fallback via MediaStore.Downloads (API 29+, zero permission required)
        return runCatching {
            val ext = FileItem.extensionOf(cleanName)
            val mime = FileUtils.mimeTypeOf(ext).takeIf { it != "*/*" } ?: "application/octet-stream"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, cleanName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val itemUri = resolver.insert(collection, values) ?: return null
            val wrote = try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    FileInputStream(source).use { input -> input.copyTo(out) }
                } != null
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw t
            }
            if (!wrote) {
                runCatching { resolver.delete(itemUri, null, null) }
                return null
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(itemUri, done, null, null)
            cleanName
        }.getOrNull()
    }

    /**
     * Deletes externally staged batch folders older than 24 hours, then trims the
     * whole `external_open` tree to [MAX_CACHE_BYTES] (newest batches survive).
     * Runs at cold start only, so an in-flight opener never loses its staged file.
     */
    fun pruneStaleCache(cacheRoot: File) {
        val dir = File(cacheRoot, CACHE_DIR_NAME)
        if (!dir.isDirectory) return
        val cutoff = System.currentTimeMillis() - STALE_MS
        dir.listFiles()?.forEach { child ->
            if (child.lastModified() < cutoff) {
                runCatching { child.deleteRecursively() }
            }
        }
        trimToBudget(dir)
    }

    private fun trimToBudget(dir: File) {
        val children = dir.listFiles()?.filter { it.isDirectory } ?: return
        var total = children.sumOf { treeBytes(it) }
        if (total <= MAX_CACHE_BYTES) return
        for (child in children.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE_BYTES) break
            val bytes = treeBytes(child)
            if (runCatching { child.deleteRecursively() }.isSuccess) {
                total = (total - bytes).coerceAtLeast(0L)
            }
        }
    }

    private fun treeBytes(f: File): Long = when {
        !f.exists() -> 0L
        f.isFile -> f.length()
        else -> f.listFiles()?.sumOf { treeBytes(it) } ?: 0L
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)?.trim()
                    if (!name.isNullOrEmpty()) return name
                }
            }
        }
        return uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() }
    }

    private fun ensureRecognizableExtension(
        name: String,
        mime: String?,
        head: ByteArray,
        headLen: Int,
        totalBytes: Long
    ): String {
        val currentExt = FileItem.extensionOf(name)
        if (currentExt.isNotEmpty() && currentExt.length <= 10 && !currentExt.all { it.isDigit() }) {
            return name
        }
        val inferred = extensionFromMime(mime) ?: sniffExtensionFromHeader(head, headLen, totalBytes)
        return if (!inferred.isNullOrEmpty()) {
            "${name.trimEnd('.')}.$inferred"
        } else {
            name
        }
    }

    private fun extensionFromMime(rawMime: String?): String? {
        val m = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (m.isEmpty() || m == "*/*" || m == "application/octet-stream") return null
        val direct = when (m) {
            "application/pdf" -> "pdf"
            "text/plain" -> "txt"
            "text/markdown", "text/x-markdown" -> "md"
            "text/html", "application/xhtml+xml" -> "html"
            "text/csv", "application/csv", "application/x-csv", "text/comma-separated-values" -> "csv"
            "text/tab-separated-values" -> "tsv"
            "application/json", "application/ld+json" -> "json"
            "application/x-ndjson" -> "jsonl"
            "application/xml", "text/xml", "application/rss+xml", "application/atom+xml" -> "xml"
            "application/javascript", "application/x-javascript", "text/javascript" -> "js"
            "application/sql", "application/x-sql" -> "sql"
            "application/yaml", "application/x-yaml", "text/yaml" -> "yaml"
            "application/toml" -> "toml"
            "application/x-sh", "application/x-shellscript" -> "sh"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "application/vnd.ms-word.document.macroenabled.12" -> "docm"
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
            "application/vnd.oasis.opendocument.text" -> "odt"
            "application/vnd.oasis.opendocument.spreadsheet" -> "ods"
            "application/vnd.oasis.opendocument.presentation" -> "odp"
            "application/msword" -> "doc"
            "application/vnd.ms-excel" -> "xls"
            "application/vnd.ms-powerpoint" -> "ppt"
            "application/epub+zip" -> "epub"
            "application/rtf", "text/rtf" -> "rtf"
            "application/zip", "application/x-zip-compressed" -> "zip"
            "application/java-archive" -> "jar"
            "application/vnd.comicbook+zip" -> "cbz"
            "application/x-tar" -> "tar"
            "application/gzip", "application/x-gzip" -> "gz"
            "application/x-gtar", "application/x-tgz", "application/x-compressed-tar" -> "tgz"
            "application/vnd.android.package-archive" -> "apk"
            "application/vnd.apkm", "application/apkm" -> "apkm"
            "application/x-xapk", "application/vnd.xapk" -> "xapk"
            "application/x-apks", "application/vnd.apks" -> "apks"
            "application/ogg", "audio/ogg" -> "ogg"
            "audio/mpeg" -> "mp3"
            "audio/mp4", "audio/x-m4a" -> "m4a"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/wav", "audio/x-wav" -> "wav"
            "video/mp4" -> "mp4"
            "video/x-matroska" -> "mkv"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            "image/avif" -> "avif"
            "image/svg+xml" -> "svg"
            "image/bmp" -> "bmp"
            else -> null
        }
        if (direct != null) return direct
        val mapped = runCatching {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(m)
        }.getOrNull()
        if (!mapped.isNullOrEmpty()) return mapped.lowercase(Locale.ROOT)
        return when {
            m.startsWith("text/") -> "txt"
            else -> null
        }
    }

    private fun sniffExtensionFromHeader(b: ByteArray, len: Int, totalBytes: Long): String? {
        if (len <= 0) return if (totalBytes == 0L) "txt" else null
        if (len >= 5 && b[0] == 0x25.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x44.toByte() && b[3] == 0x46.toByte() && b[4] == 0x2D.toByte()
        ) return "pdf" // %PDF-
        if (len >= 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() &&
            b[2] == 0x03.toByte() && b[3] == 0x04.toByte()
        ) return "zip" // PK..
        if (len >= 2 && b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()) return "gz"
        if (len >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        ) return "png"
        if (len >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) {
            return "jpg"
        }
        if (len >= 6 && b[0] == 0x47.toByte() && b[1] == 0x49.toByte() &&
            b[2] == 0x46.toByte() && b[3] == 0x38.toByte()
        ) return "gif"
        if (len >= 12 && b[0] == 0x52.toByte() && b[1] == 0x49.toByte() &&
            b[2] == 0x46.toByte() && b[3] == 0x46.toByte()
        ) {
            if (b[8] == 0x57.toByte() && b[9] == 0x45.toByte() &&
                b[10] == 0x42.toByte() && b[11] == 0x50.toByte()
            ) return "webp"
            if (b[8] == 0x57.toByte() && b[9] == 0x41.toByte() &&
                b[10] == 0x56.toByte() && b[11] == 0x45.toByte()
            ) return "wav"
        }
        if (len >= 4 && b[0] == 0x4F.toByte() && b[1] == 0x67.toByte() &&
            b[2] == 0x67.toByte() && b[3] == 0x53.toByte()
        ) return "ogg"
        if (len >= 4 && b[0] == 0x66.toByte() && b[1] == 0x4C.toByte() &&
            b[2] == 0x61.toByte() && b[3] == 0x43.toByte()
        ) return "flac"
        if (len >= 3 && b[0] == 0x49.toByte() && b[1] == 0x44.toByte() && b[2] == 0x33.toByte()) {
            return "mp3"
        }
        if (len >= 8 && b[4] == 0x66.toByte() && b[5] == 0x74.toByte() &&
            b[6] == 0x79.toByte() && b[7] == 0x70.toByte()
        ) return "mp4"
        if (len >= 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() &&
            b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()
        ) return "mkv"

        // UTF-16LE / UTF-16BE / UTF-8 BOM or clean printable text without NUL bytes
        if (len >= 2 && ((b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) ||
                (b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()))
        ) return "txt"
        if (len >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) {
            return "txt"
        }
        var nonPrintable = 0
        for (i in 0 until len) {
            val v = b[i].toInt() and 0xFF
            if (v == 0) return null
            if (v < 0x09 || (v in 0x0E..0x1F && v != 0x1B)) nonPrintable++
        }
        if (nonPrintable * 20 <= len) return "txt"
        return null
    }

    private val VIRTUAL_EXPORT_PRIORITY = listOf(
        "application/pdf",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "text/csv",
        "text/markdown",
        "text/plain",
        "image/png",
        "image/jpeg"
    )

    /**
     * Opens a SAF/content [uri] directly when possible, falling back to typed stream
     * negotiation (`openTypedAssetFileDescriptor`) for virtual SAF documents (e.g.
     * Google Docs, Sheets, and Slides inside Google Drive's SAF provider).
     */
    private fun openSafStreamWithVirtualFallback(
        context: Context,
        uri: Uri
    ): Pair<java.io.InputStream, String?>? {
        val resolver = context.contentResolver
        val isVirtual = runCatching {
            if (!DocumentsContract.isDocumentUri(context, uri)) return@runCatching false
            resolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    (c.getInt(0) and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
                } else false
            } ?: false
        }.getOrDefault(false)

        if (!isVirtual) {
            val direct = runCatching { resolver.openInputStream(uri) }.getOrNull()
            if (direct != null) return direct to null
        }

        val streamTypes = runCatching { resolver.getStreamTypes(uri, "*/*") }
            .getOrNull()
            ?.filter { it.isNotBlank() && it != "*/*" }
            .orEmpty()
        if (streamTypes.isEmpty()) return null

        val chosenMime = VIRTUAL_EXPORT_PRIORITY.firstOrNull { pref ->
            streamTypes.any { it.equals(pref, ignoreCase = true) }
        } ?: streamTypes.first()

        val typedStream = runCatching {
            resolver.openTypedAssetFileDescriptor(uri, chosenMime, null)?.createInputStream()
        }.getOrNull() ?: return null
        return typedStream to chosenMime
    }
}


