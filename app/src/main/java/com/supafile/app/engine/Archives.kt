package com.supafile.app.engine

import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * Archive browser, verifier, and extractor for ZIP (including ZipCrypto & WinZip AES),
 * TAR/GZ, and `libarchive` formats (`.7z`, `.rar`, `.xz`, `.zst`, `.iso`, etc.) with
 * Zip-Slip/Zip-Bomb guards, conflict prompts, and rollback on cancel.
 */
object Archives {

    enum class Kind(val label: String) {
        ZIP("ZIP"),
        TAR_GZ("TAR.GZ"),
        TAR("TAR"),
        GZIP("GZIP"),
        LIBARCHIVE("ARCHIVE"),
        LIBARCHIVE_RAW("COMPRESSED")
    }

    enum class ConflictPolicy {
        OVERWRITE,
        KEEP_BOTH,
        SKIP
    }

    data class ConflictQuery(
        val relativeName: String,
        val existingFile: File,
        val archiveSize: Long,
        val archiveModified: Long,
        val sourceLabel: String? = null,
        val isFolderCollision: Boolean = false,
        val incomingChildCount: Int = 0
    )

    data class ConflictDecision(
        val policy: ConflictPolicy,
        val applyToAll: Boolean,
        val abortExtraction: Boolean = false
    )

    data class Entry(
        val path: String,
        val size: Long,
        val compressedSize: Long,
        val isDir: Boolean,
        val lastModified: Long,
        val encrypted: Boolean = false
    ) {
        val normalizedPath: String = path.replace('\\', '/').trimStart('/')
    }

    data class Summary(
        val kind: Kind,
        val formatLabel: String,
        val entries: List<Entry>,
        val fileCount: Int,
        val folderCount: Int,
        val compressedBytes: Long,
        val uncompressedBytes: Long,
        val hasEncrypted: Boolean,
        val singleRootFolder: String?
    ) {
        val savedPercent: Int
            get() = if (uncompressedBytes > 0L && compressedBytes in 1 until uncompressedBytes) {
                (((uncompressedBytes - compressedBytes) * 100L) / uncompressedBytes)
                    .toInt()
                    .coerceIn(0, 99)
            } else 0
    }

    sealed class LoadResult {
        data class Ok(val summary: Summary) : LoadResult()
        data class Encrypted(val wrongPassword: Boolean = false) : LoadResult()
        data class Error(val message: String) : LoadResult()
    }

    /** One visible row at a virtual folder level inside Browse's archive mode. */
    data class Node(
        val name: String,
        val fullPath: String,
        val isDirectory: Boolean,
        val size: Long,
        val compressedSize: Long,
        val childCount: Int,
        val lastModified: Long,
        val encrypted: Boolean = false
    )

    data class ExtractProgress(
        val filesDone: Int,
        val filesTotal: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
        val currentName: String
    ) {
        val percent: Int
            get() = when {
                bytesTotal > 0L -> ((bytesDone * 100L) / bytesTotal).toInt().coerceIn(0, 100)
                filesTotal > 0 -> ((filesDone * 100) / filesTotal).coerceIn(0, 100)
                else -> 0
            }
    }

    data class ExtractOutcome(
        val filesExtracted: Int,
        val skippedCount: Int,
        val cancelled: Boolean,
        val encryptedError: Boolean,
        val outputRoot: File,
        val passwordRequired: Boolean = false,
        val wrongPassword: Boolean = false,
        val outOfSpace: Boolean = false,
        val zipBombBlocked: Boolean = false,
        val errorMessage: String? = null,
        val createdPaths: List<String> = emptyList()
    )

    private val COMPOUND_TAR_SUFFIXES = listOf(
        ".tar.gz", ".tar.xz", ".tar.zst", ".tar.bz2", ".tar.lz4", ".tar.lzma"
    )

    private val LIBARCHIVE_MULTI_EXTS = setOf(
        "7z", "rar", "cbr", "txz", "tzst", "tbz2", "tbz", "tlz",
        "iso", "cab", "cpio", "ar", "xar", "lha", "lzh"
    )

    private val LIBARCHIVE_RAW_EXTS = setOf(
        "xz", "zst", "bz2", "lz4", "lzma"
    )

    private val BROWSE_EXTS = setOf(
        "zip", "cbz", "jar", "tar", "tgz", "gz"
    ) + LIBARCHIVE_MULTI_EXTS + LIBARCHIVE_RAW_EXTS

    private val INSPECT_EXTS = BROWSE_EXTS + setOf("apk", "aab", "epub", "deb", "rpm")

    /** In-memory unlocked archive passwords for the current app session (never written to disk). */
    private val sessionPasswords = ConcurrentHashMap<String, CharArray>()

    private data class CachedCd(
        val list: List<ZipDecrypt.CdEntry>,
        val byNormPath: Map<String, ZipDecrypt.CdEntry>
    )

    private val cdCache = object : LinkedHashMap<String, CachedCd>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedCd>?): Boolean = size > 4
    }

    fun rememberPassword(file: File, password: CharArray) {
        sessionPasswords[file.absolutePath] = password.copyOf()
    }

    fun passwordFor(file: File): CharArray? =
        sessionPasswords[file.absolutePath]?.copyOf()

    fun clearPassword(file: File) {
        sessionPasswords.remove(file.absolutePath)?.fill('\u0000')
    }

    private fun getZipDirectory(file: File): CachedCd {
        val key = "${file.absolutePath}|${file.lastModified()}|${file.length()}"
        synchronized(cdCache) {
            cdCache[key]?.let { return it }
        }
        val list = try {
            ZipDecrypt.readCentralDirectory(file)
        } catch (e: Exception) {
            // Fallback to java.util.zip.ZipFile with charset fallback if unusual trailer
            readViaJavaZipFallback(file)
        }
        val map = HashMap<String, ZipDecrypt.CdEntry>(list.size * 2)
        for (cd in list) {
            val norm = cd.name.replace('\\', '/').trimStart('/')
            if (norm.isNotEmpty()) map[norm] = cd
        }
        val built = CachedCd(list, map)
        // A single huge archive should not remain resident alongside several others.
        if (list.size <= 10_000) {
            synchronized(cdCache) {
                cdCache[key] = built
            }
        }
        return built
    }

    private fun readViaJavaZipFallback(file: File): List<ZipDecrypt.CdEntry> {
        val charsets = listOf(Charsets.UTF_8, Charsets.ISO_8859_1)
        var lastErr: Exception? = null
        for (cs in charsets) {
            try {
                val encFlag = hasZipEncryptionFlag(file)
                ZipFile(file, cs).use { zf ->
                    val out = ArrayList<ZipDecrypt.CdEntry>()
                    val raw = zf.entries()
                    while (raw.hasMoreElements()) {
                        val ze = raw.nextElement()
                        out.add(
                            ZipDecrypt.CdEntry(
                                name = ze.name,
                                gpFlags = if (encFlag) 1 else 0,
                                method = ze.method.coerceAtLeast(0),
                                dosTime = 0,
                                dosDate = 0,
                                lastModified = if (ze.time > 0L) ze.time else file.lastModified(),
                                crc32 = ze.crc.coerceAtLeast(0L),
                                compressedSize = ze.compressedSize.coerceAtLeast(0L),
                                uncompressedSize = ze.size.coerceAtLeast(0L),
                                localHeaderOffset = -1L,
                                isDir = ze.isDirectory,
                                encrypted = encFlag,
                                aesVendorVersion = 2,
                                aesStrength = 3,
                                aesActualMethod = ze.method.coerceAtLeast(0)
                            )
                        )
                    }
                    return out
                }
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw (lastErr ?: ZipException("Unreadable ZIP archive"))
    }

    /** Splits [name] into `(stem, extensionWithDot)` preserving compound `.tar.*` suffixes. */
    fun splitNameAndExtension(name: String): Pair<String, String> {
        val lower = name.lowercase(Locale.ROOT)
        for (suffix in COMPOUND_TAR_SUFFIXES) {
            if (lower.endsWith(suffix) && name.length > suffix.length) {
                return name.dropLast(suffix.length) to name.takeLast(suffix.length)
            }
        }
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) {
            name.substring(0, dot) to name.substring(dot)
        } else {
            name to ""
        }
    }

    fun isBrowsableArchive(file: File): Boolean {
        val lower = file.name.lowercase(Locale.ROOT)
        if (COMPOUND_TAR_SUFFIXES.any { lower.endsWith(it) && lower.length > it.length }) return true
        val ext = FileItem.extensionOf(file.name)
        return ext in BROWSE_EXTS
    }

    fun isInspectableArchive(file: File): Boolean {
        val lower = file.name.lowercase(Locale.ROOT)
        if (COMPOUND_TAR_SUFFIXES.any { lower.endsWith(it) && lower.length > it.length }) return true
        val ext = FileItem.extensionOf(file.name)
        return ext in INSPECT_EXTS
    }

    fun archiveStem(file: File): String {
        val name = file.name
        val lower = name.lowercase(Locale.ROOT)
        for (suffix in COMPOUND_TAR_SUFFIXES) {
            if (lower.endsWith(suffix) && name.length > suffix.length) {
                return name.dropLast(suffix.length).ifBlank { "extracted" }
            }
        }
        return when {
            lower.endsWith(".tgz") || lower.endsWith(".txz") || lower.endsWith(".tbz") || lower.endsWith(".tlz") ->
                name.dropLast(4)
            lower.endsWith(".tzst") || lower.endsWith(".tbz2") ->
                name.dropLast(5)
            else -> name.substringBeforeLast('.', name)
        }.ifBlank { "extracted" }
    }

    fun detectKind(file: File): Kind? {
        val lower = file.name.lowercase(Locale.ROOT)
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) return Kind.TAR_GZ
        if (COMPOUND_TAR_SUFFIXES.any { it != ".tar.gz" && lower.endsWith(it) }) return Kind.LIBARCHIVE
        if (lower.endsWith(".tar")) return Kind.TAR
        if (lower.endsWith(".gz")) return Kind.GZIP
        val ext = FileItem.extensionOf(file.name)
        return when {
            ext in setOf("zip", "cbz", "jar", "apk", "xapk", "apks", "apkm", "epub", "aab") -> Kind.ZIP
            ext in LIBARCHIVE_MULTI_EXTS || ext == "deb" || ext == "rpm" -> Kind.LIBARCHIVE
            ext in LIBARCHIVE_RAW_EXTS -> Kind.LIBARCHIVE_RAW
            else -> null
        }
    }

    private fun isStandardZipMethod(method: Int): Boolean =
        method == 0 || method == 8 || method == 99

    // ------------------------------------------------------------------ inspect

    fun inspect(file: File): LoadResult {
        if (!file.exists() || !file.canRead()) {
            return LoadResult.Error("Cannot read archive")
        }
        val kind = detectKind(file) ?: return LoadResult.Error("Unsupported archive format")
        val pw = passwordFor(file)
        return try {
            val entries = when (kind) {
                Kind.ZIP -> readZipEntries(file)
                Kind.TAR -> FileInputStream(file).use { readTarEntries(BufferedInputStream(it, 64 * 1024)) }
                Kind.TAR_GZ -> FileInputStream(file).use { fis ->
                    GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                        readTarEntries(gz)
                    }
                }
                Kind.GZIP -> listSingleGzip(file)
                Kind.LIBARCHIVE -> LibArchiveBridge.listEntries(
                    file = file,
                    rawSingleStream = false,
                    fallbackStem = archiveStem(file),
                    password = pw
                )
                Kind.LIBARCHIVE_RAW -> LibArchiveBridge.listEntries(
                    file = file,
                    rawSingleStream = true,
                    fallbackStem = archiveStem(file),
                    password = pw
                )
            }
            val hasEnc = entries.any { it.encrypted } || (kind == Kind.ZIP && hasZipEncryptionFlag(file))
            if (entries.isEmpty() && hasEnc) {
                return LoadResult.Encrypted(wrongPassword = false)
            }
            val summary = buildSummary(file, kind, entries, hasEnc)
            LoadResult.Ok(summary)
        } catch (_: ZipDecrypt.PasswordRequiredException) {
            LoadResult.Encrypted(wrongPassword = false)
        } catch (_: ZipDecrypt.WrongPasswordException) {
            clearPassword(file)
            LoadResult.Encrypted(wrongPassword = true)
        } catch (ze: ZipException) {
            val msg = ze.message.orEmpty().lowercase(Locale.ROOT)
            if (msg.contains("encrypt") || hasZipEncryptionFlag(file)) {
                LoadResult.Encrypted(wrongPassword = false)
            } else {
                LoadResult.Error(ze.message ?: "Corrupt or unreadable archive")
            }
        } catch (e: Exception) {
            if (kind == Kind.ZIP && hasZipEncryptionFlag(file)) {
                LoadResult.Encrypted(wrongPassword = false)
            } else {
                LoadResult.Error(e.message ?: "Corrupt or unreadable archive")
            }
        }
    }

    private fun buildSummary(
        file: File,
        kind: Kind,
        entries: List<Entry>,
        hasEncrypted: Boolean
    ): Summary {
        val folderPaths = HashSet<String>()
        var fileCount = 0
        var totalUncompressed = 0L
        val topRoots = HashSet<String>()

        for (e in entries) {
            val clean = e.normalizedPath.trimEnd('/')
            if (clean.isEmpty()) continue
            val firstSlash = clean.indexOf('/')
            val rootSeg = if (firstSlash > 0) clean.substring(0, firstSlash) else if (e.isDir) clean else ""
            if (rootSeg.isNotEmpty()) {
                topRoots.add(rootSeg)
            } else {
                topRoots.add("")
            }

            if (e.isDir) {
                folderPaths.add(clean)
            } else {
                fileCount++
                if (e.size > 0L) totalUncompressed += e.size
            }
            var idx = clean.indexOf('/')
            while (idx > 0) {
                folderPaths.add(clean.substring(0, idx))
                idx = clean.indexOf('/', idx + 1)
            }
        }

        val singleRoot = if (topRoots.size == 1 && !topRoots.contains("")) {
            topRoots.first()
        } else {
            null
        }

        val lowerName = file.name.lowercase(Locale.ROOT)
        val compound = COMPOUND_TAR_SUFFIXES.firstOrNull { lowerName.endsWith(it) }
        val extUpper = FileItem.extensionOf(file.name).uppercase(Locale.ROOT)
        val formatLabel = when {
            compound != null -> compound.trimStart('.').uppercase(Locale.ROOT)
            extUpper.isNotEmpty() -> extUpper
            else -> kind.label
        }

        return Summary(
            kind = kind,
            formatLabel = formatLabel,
            entries = entries,
            fileCount = fileCount,
            folderCount = folderPaths.size,
            compressedBytes = file.length(),
            uncompressedBytes = totalUncompressed,
            hasEncrypted = hasEncrypted,
            singleRootFolder = singleRoot
        )
    }

    /**
     * Builds the immediate children under [currentPrefix] ("" for archive root,
     * or "app/src/" with trailing slash), synthesizing intermediate folders even
     * when the archive only stores file entries.
     */
    fun listLevel(summary: Summary, currentPrefix: String): List<Node> {
        val prefix = if (currentPrefix.isEmpty() || currentPrefix.endsWith("/")) {
            currentPrefix
        } else {
            "$currentPrefix/"
        }

        class FolderAcc(
            var size: Long = 0L,
            var compressed: Long = 0L,
            var files: Int = 0,
            var directSubfolders: MutableSet<String> = HashSet(),
            var mtime: Long = 0L
        )

        val folders = HashMap<String, FolderAcc>()
        val directFiles = ArrayList<Node>()

        for (entry in summary.entries) {
            val clean = entry.normalizedPath
            if (clean.isEmpty() || !clean.startsWith(prefix)) continue
            val rest = clean.substring(prefix.length)
            if (rest.isEmpty()) continue

            val trimmedRest = rest.trimEnd('/')
            if (trimmedRest.isEmpty()) continue

            val slash = trimmedRest.indexOf('/')
            if (slash < 0) {
                if (entry.isDir) {
                    val acc = folders.getOrPut(trimmedRest) { FolderAcc() }
                    if (entry.lastModified > acc.mtime) acc.mtime = entry.lastModified
                } else {
                    directFiles.add(
                        Node(
                            name = trimmedRest,
                            fullPath = "$prefix$trimmedRest",
                            isDirectory = false,
                            size = entry.size.coerceAtLeast(0L),
                            compressedSize = entry.compressedSize.coerceAtLeast(0L),
                            childCount = 0,
                            lastModified = entry.lastModified,
                            encrypted = entry.encrypted
                        )
                    )
                }
            } else {
                val childDir = trimmedRest.substring(0, slash)
                val acc = folders.getOrPut(childDir) { FolderAcc() }
                if (entry.lastModified > acc.mtime) acc.mtime = entry.lastModified
                val afterChild = trimmedRest.substring(slash + 1)
                val nextSlash = afterChild.indexOf('/')
                if (nextSlash > 0) {
                    acc.directSubfolders.add(afterChild.substring(0, nextSlash))
                } else if (entry.isDir && afterChild.isNotEmpty()) {
                    acc.directSubfolders.add(afterChild)
                }
                if (!entry.isDir) {
                    acc.files++
                    if (entry.size > 0L) acc.size += entry.size
                    if (entry.compressedSize > 0L) acc.compressed += entry.compressedSize
                }
            }
        }

        val folderNodes = folders.map { (name, acc) ->
            val count = if (acc.files > 0) acc.files else acc.directSubfolders.size
            Node(
                name = name,
                fullPath = "$prefix$name/",
                isDirectory = true,
                size = acc.size,
                compressedSize = acc.compressed,
                childCount = count,
                lastModified = acc.mtime
            )
        }.sortedBy { it.name.lowercase() }

        val sortedFiles = directFiles.sortedBy { it.name.lowercase() }
        return folderNodes + sortedFiles
    }

    // --------------------------------------------------- thumbnails & previews

    /**
     * Parses `archive://<zipPath>!/<entryPath>` into `(File(zipPath), entryPath)`.
     */
    fun parseVirtualUri(virtualPath: String): Pair<File, String>? {
        if (!virtualPath.startsWith("archive://")) return null
        val rest = virtualPath.removePrefix("archive://")
        val sep = rest.indexOf("!/")
        if (sep <= 0) return null
        val zipPath = rest.substring(0, sep)
        val relPath = rest.substring(sep + 2)
        if (zipPath.isEmpty() || relPath.isEmpty()) return null
        return File(zipPath) to relPath
    }

    /**
     * Fast random-access image byte reader for [com.supafile.app.ui.ThumbLoader]
     * so photos and `.cbz` pages inside viewed ZIP archives render live thumbnails
     * without extracting the archive to storage.
     */
    fun readEntryBytesForThumb(
        virtualPath: String,
        maxBytes: Int = (Runtime.getRuntime().maxMemory() / 32L)
            .coerceIn(2L * 1024 * 1024, 14L * 1024 * 1024).toInt()
    ): ByteArray? {
        val (archiveFile, entryPath) = parseVirtualUri(virtualPath) ?: return null
        if (!archiveFile.exists()) return null
        val kind = detectKind(archiveFile) ?: return null
        val targetNorm = entryPath.replace('\\', '/').trimStart('/')
        if (kind == Kind.LIBARCHIVE || kind == Kind.LIBARCHIVE_RAW) {
            return LibArchiveBridge.readEntryBytes(
                file = archiveFile,
                targetNormPath = targetNorm,
                rawSingleStream = kind == Kind.LIBARCHIVE_RAW,
                fallbackStem = archiveStem(archiveFile),
                maxBytes = maxBytes,
                password = passwordFor(archiveFile)
            )
        }
        if (kind != Kind.ZIP) return null
        return try {
            val cd = getZipDirectory(archiveFile)
            val entry = cd.byNormPath[targetNorm] ?: return null
            if (entry.isDir || entry.uncompressedSize <= 0L || entry.uncompressedSize > maxBytes.toLong()) {
                return null
            }
            val pw = passwordFor(archiveFile)
            if (entry.encrypted && pw == null) return null
            if (!isStandardZipMethod(entry.aesActualMethod)) {
                return LibArchiveBridge.readEntryBytes(
                    file = archiveFile,
                    targetNormPath = targetNorm,
                    rawSingleStream = false,
                    fallbackStem = archiveStem(archiveFile),
                    maxBytes = maxBytes,
                    password = pw
                )
            }

            if (entry.localHeaderOffset >= 0L) {
                RandomAccessFile(archiveFile, "r").use { raf ->
                    val safeMax = maxBytes.coerceAtLeast(1)
                    val bos = ByteArrayOutputStream(
                        entry.uncompressedSize.toInt().coerceIn(256.coerceAtMost(safeMax), safeMax)
                    )
                    ZipDecrypt.extractEntry(
                        raf = raf,
                        entry = entry,
                        out = bos,
                        password = pw,
                        maxRemainingBytes = maxBytes.toLong(),
                        archiveTotalBytes = archiveFile.length()
                    )
                    bos.toByteArray()
                }
            } else {
                ZipFile(archiveFile).use { zip ->
                    val ze = findZipEntry(zip, targetNorm) ?: return null
                    zip.getInputStream(ze).use { BoundedRead.bytes(it, maxBytes) }
                }
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun previewFolderFor(archiveFile: File, entryNormPath: String, cacheRoot: File): File {
        val parentRel = entryNormPath.substringBeforeLast('/', "")
        val scopeHash = Integer.toUnsignedString(
            "${archiveFile.absolutePath}|${archiveFile.lastModified()}|$parentRel".hashCode(),
            16
        )
        return File(File(cacheRoot, "archive_preview"), scopeHash)
    }

    /**
     * Extracts a single archive entry into a scoped folder under [cacheRoot].
     * When [throwOnAuthError] is true, [ZipDecrypt.PasswordRequiredException] and
     * [ZipDecrypt.WrongPasswordException] propagate so the UI can prompt for a password.
     */
    fun extractPreviewToCache(
        archiveFile: File,
        entryPath: String,
        cacheRoot: File,
        password: CharArray? = passwordFor(archiveFile),
        throwOnAuthError: Boolean = false
    ): File? {
        val kind = detectKind(archiveFile) ?: return null
        val previewRoot = File(cacheRoot, "archive_preview")
        prunePreviewCache(previewRoot)

        val targetNorm = entryPath.replace('\\', '/').trimStart('/')
        val scopedDir = previewFolderFor(archiveFile, targetNorm, cacheRoot)
        FileUtils.ensureDir(scopedDir)

        val leaf = targetNorm.substringAfterLast('/').ifEmpty { "preview" }
        val safeLeaf = FileOps.sanitizeName(leaf).ifEmpty { "preview" }
        val outFile = File(scopedDir, safeLeaf)
        if (outFile.exists() && outFile.length() > 0L) {
            outFile.setLastModified(System.currentTimeMillis())
            return outFile
        }

        return try {
            when (kind) {
                Kind.ZIP -> {
                    val cd = getZipDirectory(archiveFile)
                    val cdEntry = cd.byNormPath[targetNorm]
                    if (cdEntry != null && !isStandardZipMethod(cdEntry.aesActualMethod)) {
                        val ok = LibArchiveBridge.extractSingleEntry(
                            file = archiveFile,
                            targetNormPath = targetNorm,
                            outFile = outFile,
                            rawSingleStream = false,
                            fallbackStem = archiveStem(archiveFile),
                            password = password
                        )
                        if (ok) outFile else null
                    } else if (cdEntry != null && cdEntry.localHeaderOffset >= 0L) {
                        if (cdEntry.isDir) return null
                        RandomAccessFile(archiveFile, "r").use { raf ->
                            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                                ZipDecrypt.extractEntry(
                                    raf = raf,
                                    entry = cdEntry,
                                    out = out,
                                    password = password,
                                    archiveTotalBytes = archiveFile.length()
                                )
                            }
                        }
                        if (cdEntry.lastModified > 0L) outFile.setLastModified(cdEntry.lastModified)
                    } else {
                        ZipFile(archiveFile).use { zip ->
                            val ze = findZipEntry(zip, targetNorm) ?: return null
                            if (ze.isDirectory) return null
                            zip.getInputStream(ze).use { input ->
                                BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                                    copyStream(input, out, null, null)
                                }
                            }
                            if (ze.time > 0L) outFile.setLastModified(ze.time)
                        }
                    }
                    outFile
                }
                Kind.TAR -> {
                    val ok = FileInputStream(archiveFile).use { fis ->
                        extractSingleTarEntry(BufferedInputStream(fis, 64 * 1024), targetNorm, outFile)
                    }
                    if (ok) outFile else null
                }
                Kind.TAR_GZ -> {
                    val ok = FileInputStream(archiveFile).use { fis ->
                        GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                            extractSingleTarEntry(gz, targetNorm, outFile)
                        }
                    }
                    if (ok) outFile else null
                }
                Kind.GZIP -> {
                    FileInputStream(archiveFile).use { fis ->
                        GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                                copyStream(gz, out, null, null)
                            }
                        }
                    }
                    outFile
                }
                Kind.LIBARCHIVE, Kind.LIBARCHIVE_RAW -> {
                    val ok = LibArchiveBridge.extractSingleEntry(
                        file = archiveFile,
                        targetNormPath = targetNorm,
                        outFile = outFile,
                        rawSingleStream = kind == Kind.LIBARCHIVE_RAW,
                        fallbackStem = archiveStem(archiveFile),
                        password = password
                    )
                    if (ok) outFile else null
                }
            }
        } catch (auth: ZipDecrypt.PasswordRequiredException) {
            runCatching { outFile.delete() }
            if (throwOnAuthError) throw auth else null
        } catch (wrong: ZipDecrypt.WrongPasswordException) {
            runCatching { outFile.delete() }
            if (throwOnAuthError) throw wrong else null
        } catch (e: Exception) {
            runCatching { outFile.delete() }
            null
        }
    }

    /**
     * Warms neighboring image entries in the same archive directory into the same
     * scoped preview cache folder so [com.supafile.app.ui.ImageViewer] can swipe
     * seamlessly across photos / `.cbz` pages inside an archive.
     */
    fun warmSiblingImagesToCache(
        archiveFile: File,
        entryPath: String,
        cacheRoot: File,
        password: CharArray? = passwordFor(archiveFile),
        maxSiblings: Int = 36,
        maxTotalBytes: Long = 48L * 1024L * 1024L
    ) {
        if (detectKind(archiveFile) != Kind.ZIP) return
        val targetNorm = entryPath.replace('\\', '/').trimStart('/')
        val parentPrefix = targetNorm.substringBeforeLast('/', "").let {
            if (it.isEmpty()) "" else "$it/"
        }
        runCatching {
            val cd = getZipDirectory(archiveFile)
            val siblings = cd.list.filter { cand ->
                if (cand.isDir || cand.uncompressedSize <= 0L || cand.uncompressedSize > 12L * 1024L * 1024L) {
                    return@filter false
                }
                val norm = cand.name.replace('\\', '/').trimStart('/')
                if (!norm.startsWith(parentPrefix)) return@filter false
                val rest = norm.substring(parentPrefix.length)
                if ('/' in rest) return@filter false
                val ext = FileItem.extensionOf(rest)
                FileUtils.categoryOfExtension(ext) == Category.IMAGES
            }.sortedBy { it.name.lowercase() }

            if (siblings.size <= 1) return
            val centerIdx = siblings.indexOfFirst {
                it.name.replace('\\', '/').trimStart('/') == targetNorm
            }.coerceAtLeast(0)
            val half = maxSiblings / 2
            val start = (centerIdx - half).coerceAtLeast(0)
            val end = (start + maxSiblings).coerceAtMost(siblings.size)

            val scopedDir = previewFolderFor(archiveFile, targetNorm, cacheRoot)
            FileUtils.ensureDir(scopedDir)
            var budget = 0L

            RandomAccessFile(archiveFile, "r").use { raf ->
                for (i in start until end) {
                    val sib = siblings[i]
                    val norm = sib.name.replace('\\', '/').trimStart('/')
                    if (norm == targetNorm) continue
                    if (budget + sib.uncompressedSize > maxTotalBytes) break
                    val leaf = FileOps.sanitizeName(norm.substringAfterLast('/')).ifEmpty { continue }
                    val out = File(scopedDir, leaf)
                    if (out.exists() && out.length() > 0L) continue
                    try {
                        BufferedOutputStream(FileOutputStream(out), 64 * 1024).use { os ->
                            ZipDecrypt.extractEntry(
                                raf = raf,
                                entry = sib,
                                out = os,
                                password = password,
                                maxRemainingBytes = maxTotalBytes - budget,
                                archiveTotalBytes = archiveFile.length()
                            )
                        }
                        budget += sib.uncompressedSize
                    } catch (_: Exception) {
                        runCatching { out.delete() }
                    }
                }
            }
        }
    }

    private const val MAX_PREVIEW_CACHE_BYTES = 24L * 1024L * 1024L

    /** Wipes temporary extracted preview files so app Cache starts clean on launch. */
    fun clearPreviewCache(cacheRoot: File) {
        val dir = File(cacheRoot, "archive_preview")
        if (!dir.exists()) return
        runCatching { dir.deleteRecursively() }
    }

    private fun treeBytes(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        return f.listFiles()?.sumOf { treeBytes(it) } ?: 0L
    }

    private fun prunePreviewCache(dir: File) {
        val children = dir.listFiles() ?: return
        if (children.isEmpty()) return
        val sized = children.map { child -> Triple(child, child.lastModified(), treeBytes(child)) }
            .sortedBy { it.second }
        var remainingCount = sized.size
        var totalBytes = sized.sumOf { it.third }
        for ((child, _, bytes) in sized) {
            if (remainingCount <= 8 && totalBytes <= MAX_PREVIEW_CACHE_BYTES) break
            runCatching {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
            remainingCount--
            totalBytes = (totalBytes - bytes).coerceAtLeast(0L)
        }
    }

    // ------------------------------------------------------------- full extract

    /**
     * Extracts either the entire [archiveFile] (when [selectedPrefixes] is null/empty)
     * or only entries matching [selectedPrefixes] into [destDir].
     *
     * Supports interactive per-file collision prompts via [onConflict], password-protected
     * ZIPs via [password], directory-creation caching, live Zip-Bomb/free-space enforcement,
     * and clean rollback on Cancel / Wrong Password / Out-of-Space.
     */
    fun extract(
        archiveFile: File,
        destDir: File,
        conflictPolicy: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
        selectedPrefixes: Set<String>? = null,
        stripPrefix: String = "",
        password: CharArray? = passwordFor(archiveFile),
        cancelled: AtomicBoolean? = null,
        onConflict: ((ConflictQuery) -> ConflictDecision)? = null,
        onProgress: ((ExtractProgress) -> Unit)? = null
    ): ExtractOutcome {
        val kind = detectKind(archiveFile)
            ?: return ExtractOutcome(0, 0, cancelled = false, encryptedError = false, outputRoot = destDir)

        val createdDestDir = !destDir.exists()
        FileUtils.ensureDir(destDir)
        val destCanonical = runCatching { destDir.canonicalPath }.getOrElse { destDir.absolutePath }
        val destPrefix = if (destCanonical.endsWith(File.separator)) destCanonical else destCanonical + File.separator

        val ensuredDirs = HashSet<String>().apply { add(destDir.absolutePath) }
        val rejectedDirs = HashSet<String>()
        val deferredDirMtimes = LinkedHashMap<File, Long>()

        fun ensureDirSafe(dir: File): Boolean {
            val abs = dir.absolutePath
            if (abs in ensuredDirs) return true
            if (abs in rejectedDirs) return false
            val dirCanon = runCatching { dir.canonicalPath }.getOrNull()
            if (dirCanon == null || (dirCanon != destCanonical && !dirCanon.startsWith(destPrefix))) {
                rejectedDirs.add(abs)
                return false
            }
            FileUtils.ensureDir(dir)
            ensuredDirs.add(abs)
            return true
        }

        fun sanitizeRelative(raw: String): String? {
            if (raw.isEmpty() || raw.indexOf('\u0000') >= 0) return null
            val parts = raw.split('/')
            val clean = ArrayList<String>(parts.size)
            for (seg in parts) {
                if (seg.isEmpty() || seg == ".") continue
                if (seg == "..") return null // Zip-Slip blocked in 0 syscalls
                clean.add(seg)
            }
            return if (clean.isEmpty()) null else clean.joinToString("/")
        }

        // Reserve 16 MB safety margin so an inflated archive never wedges Android storage at 0 bytes
        val rawFree = FileUtils.storageStats(destDir).freeBytes
        val maxAllowedBytes = if (rawFree > 32L * 1024L * 1024L) {
            rawFree - 16L * 1024L * 1024L
        } else if (rawFree > 0L) {
            rawFree
        } else {
            Long.MAX_VALUE
        }
        val archiveBytes = archiveFile.length().coerceAtLeast(1L)

        val cleanFilter = selectedPrefixes
            ?.map { it.replace('\\', '/').trimStart('/') }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }

        val cleanStrip = stripPrefix.replace('\\', '/').trimStart('/').let {
            if (it.isEmpty() || it.endsWith("/")) it else "$it/"
        }

        val createdTopPaths = LinkedHashSet<String>()
        var stickyConflictPolicy: ConflictPolicy? = if (onConflict == null) conflictPolicy else null

        fun trackTopCreated(target: File) {
            val rel = target.absolutePath.removePrefix(destPrefix)
            val topSeg = rel.substringBefore(File.separatorChar)
            if (topSeg.isNotEmpty()) {
                val topFile = File(destDir, topSeg)
                createdTopPaths.add(topFile.absolutePath)
            }
        }

        fun rollbackIfFreshDest() {
            if (createdDestDir) {
                runCatching { destDir.deleteRecursively() }
            }
        }

        fun matchesSelection(normPath: String): Boolean {
            val filters = cleanFilter ?: return true
            for (f in filters) {
                if (f.endsWith("/")) {
                    if (normPath.startsWith(f) || "$normPath/" == f) return true
                } else {
                    if (normPath == f || normPath.startsWith("$f/")) return true
                }
            }
            return false
        }

        var abortedByConflict = false

        fun resolveTarget(
            normPath: String,
            isDir: Boolean,
            entrySize: Long,
            entryMtime: Long
        ): Pair<File?, Boolean> {
            var rel = if (cleanStrip.isNotEmpty() && normPath.startsWith(cleanStrip)) {
                normPath.substring(cleanStrip.length)
            } else {
                normPath
            }
            rel = sanitizeRelative(rel) ?: return null to false

            val candidate = File(destDir, rel)
            val checkDir = if (isDir) candidate else (candidate.parentFile ?: destDir)
            if (!ensureDirSafe(checkDir)) {
                return null to false // Symlink escape blocked
            }
            if (isDir) {
                if (!candidate.exists()) trackTopCreated(candidate)
                return candidate to false
            }

            if (candidate.exists()) {
                val chosenPolicy = stickyConflictPolicy ?: run {
                    val decision = onConflict!!.invoke(
                        ConflictQuery(
                            relativeName = rel,
                            existingFile = candidate,
                            archiveSize = entrySize,
                            archiveModified = entryMtime
                        )
                    )
                    if (decision.abortExtraction) {
                        abortedByConflict = true
                        cancelled?.set(true)
                        return null to false
                    }
                    if (decision.applyToAll) {
                        stickyConflictPolicy = decision.policy
                    }
                    decision.policy
                }

                return when (chosenPolicy) {
                    ConflictPolicy.SKIP -> null to true
                    ConflictPolicy.OVERWRITE -> {
                        if (candidate.isDirectory) candidate.deleteRecursively()
                        candidate to false
                    }
                    ConflictPolicy.KEEP_BOTH -> {
                        val unique = FileUtils.uniqueFile(candidate)
                        trackTopCreated(unique)
                        unique to false
                    }
                }
            }
            trackTopCreated(candidate)
            return candidate to false
        }

        var extracted = 0
        var skipped = 0
        var bytesDone = 0L
        var lastNotifyMs = 0L

        fun notifyThrottled(filesTotal: Int, bytesTotal: Long, leafName: String, force: Boolean = false) {
            val cb = onProgress ?: return
            val now = System.nanoTime() / 1_000_000L
            if (force || now - lastNotifyMs >= 75L) {
                lastNotifyMs = now
                cb(ExtractProgress(extracted, filesTotal, bytesDone, bytesTotal, leafName))
            }
        }

        fun runLibArchiveExtract(rawSingleStream: Boolean, filesTotalHint: Int, bytesTotalHint: Long): ExtractOutcome {
            LibArchiveBridge.extractMatching(
                file = archiveFile,
                rawSingleStream = rawSingleStream,
                fallbackStem = archiveStem(archiveFile),
                password = password,
                cancelled = cancelled,
                maxAllowedBytes = maxAllowedBytes,
                matchesSelection = ::matchesSelection,
                resolveTarget = ::resolveTarget,
                ensureDirSafe = ::ensureDirSafe,
                deferredDirMtimes = deferredDirMtimes,
                isAborted = { abortedByConflict },
                onChunkWritten = { chunk, leaf ->
                    bytesDone += chunk
                    notifyThrottled(filesTotalHint, bytesTotalHint, leaf)
                },
                onFileCompleted = { leaf ->
                    extracted++
                    notifyThrottled(filesTotalHint, bytesTotalHint, leaf)
                },
                onFileSkipped = {
                    skipped++
                }
            )
            for ((dirTarget, mt) in deferredDirMtimes) {
                runCatching { dirTarget.setLastModified(mt) }
            }
            val wasCancelled = cancelled?.get() == true || abortedByConflict
            if (wasCancelled) rollbackIfFreshDest()
            notifyThrottled(filesTotalHint, bytesTotalHint, "", force = true)
            return ExtractOutcome(
                filesExtracted = extracted,
                skippedCount = skipped,
                cancelled = wasCancelled,
                encryptedError = false,
                outputRoot = destDir,
                createdPaths = if (createdDestDir) listOf(destDir.absolutePath) else createdTopPaths.toList()
            )
        }

        return try {
            when (kind) {
                Kind.ZIP -> {
                    val cdInfo = getZipDirectory(archiveFile)
                    val matching = cdInfo.list.filter { raw ->
                        val norm = raw.name.replace('\\', '/').trimStart('/')
                        norm.isNotEmpty() && matchesSelection(norm)
                    }
                    if (matching.any { it.encrypted } && (password == null || password.isEmpty())) {
                        rollbackIfFreshDest()
                        return ExtractOutcome(
                            filesExtracted = 0,
                            skippedCount = 0,
                            cancelled = false,
                            encryptedError = true,
                            outputRoot = destDir,
                            passwordRequired = true
                        )
                    }

                    val filesTotal = matching.count { !it.isDir }
                    val bytesTotal = matching.sumOf { if (it.isDir || it.uncompressedSize <= 0L) 0L else it.uncompressedSize }

                    if (matching.any { !it.isDir && !isStandardZipMethod(it.aesActualMethod) }) {
                        return runLibArchiveExtract(rawSingleStream = false, filesTotalHint = filesTotal, bytesTotalHint = bytesTotal)
                    }

                    val useRaf = matching.all { it.localHeaderOffset >= 0L }
                    if (useRaf) {
                        RandomAccessFile(archiveFile, "r").use { raf ->
                            for (entry in matching) {
                                if (cancelled?.get() == true || abortedByConflict) {
                                    rollbackIfFreshDest()
                                    return ExtractOutcome(
                                        filesExtracted = extracted,
                                        skippedCount = skipped,
                                        cancelled = true,
                                        encryptedError = false,
                                        outputRoot = destDir,
                                        createdPaths = createdTopPaths.toList()
                                    )
                                }
                                val norm = entry.name.replace('\\', '/').trimStart('/')
                                val (target, wasSkipped) = resolveTarget(
                                    norm,
                                    entry.isDir,
                                    entry.uncompressedSize,
                                    entry.lastModified
                                )
                                if (abortedByConflict) {
                                    rollbackIfFreshDest()
                                    return ExtractOutcome(extracted, skipped, cancelled = true, encryptedError = false, outputRoot = destDir)
                                }
                                if (wasSkipped) {
                                    skipped++
                                    continue
                                }
                                if (target == null) continue

                                if (entry.isDir) {
                                    ensureDirSafe(target)
                                    if (entry.lastModified > 0L) deferredDirMtimes[target] = entry.lastModified
                                } else {
                                    val leafName = target.name
                                    notifyThrottled(filesTotal, bytesTotal, leafName)

                                    var completed = false
                                    try {
                                        FileOutputStream(target).use { out ->
                                            completed = ZipDecrypt.extractEntry(
                                                raf = raf,
                                                entry = entry,
                                                out = out,
                                                password = password,
                                                cancelled = cancelled,
                                                maxRemainingBytes = (maxAllowedBytes - bytesDone).coerceAtLeast(0L),
                                                archiveTotalBytes = archiveBytes
                                            ) { chunk ->
                                                bytesDone += chunk
                                                notifyThrottled(filesTotal, bytesTotal, leafName)
                                            }
                                        }
                                    } catch (e: Exception) {
                                        runCatching { target.delete() }
                                        throw e
                                    }

                                    if (!completed) {
                                        runCatching { target.delete() }
                                        rollbackIfFreshDest()
                                        return ExtractOutcome(
                                            filesExtracted = extracted,
                                            skippedCount = skipped,
                                            cancelled = true,
                                            encryptedError = false,
                                            outputRoot = destDir,
                                            createdPaths = createdTopPaths.toList()
                                        )
                                    }
                                    if (entry.lastModified > 0L) target.setLastModified(entry.lastModified)
                                    extracted++
                                    notifyThrottled(filesTotal, bytesTotal, leafName)
                                }
                            }
                        }
                    } else {
                        ZipFile(archiveFile, Charsets.ISO_8859_1).use { zip ->
                            val rawList = zip.entries().toList().filter {
                                val norm = it.name.replace('\\', '/').trimStart('/')
                                norm.isNotEmpty() && matchesSelection(norm)
                            }
                            for (ze in rawList) {
                                if (cancelled?.get() == true) {
                                    rollbackIfFreshDest()
                                    return ExtractOutcome(extracted, skipped, cancelled = true, encryptedError = false, outputRoot = destDir)
                                }
                                val norm = ze.name.replace('\\', '/').trimStart('/')
                                val (target, wasSkipped) = resolveTarget(norm, ze.isDirectory, ze.size.coerceAtLeast(0L), ze.time)
                                if (wasSkipped) { skipped++; continue }
                                if (target == null) continue
                                if (ze.isDirectory) {
                                    ensureDirSafe(target)
                                    if (ze.time > 0L) deferredDirMtimes[target] = ze.time
                                } else {
                                    val leaf = target.name
                                    zip.getInputStream(ze).use { input ->
                                        FileOutputStream(target).use { out ->
                                            val ok = copyStream(input, out, cancelled) { chunk ->
                                                bytesDone += chunk
                                                if (bytesDone > maxAllowedBytes) throw ZipDecrypt.OutOfSpaceException()
                                                notifyThrottled(filesTotal, bytesTotal, leaf)
                                            }
                                            if (!ok) {
                                                runCatching { target.delete() }
                                                rollbackIfFreshDest()
                                                return ExtractOutcome(extracted, skipped, cancelled = true, encryptedError = false, outputRoot = destDir)
                                            }
                                        }
                                    }
                                    if (ze.time > 0L) target.setLastModified(ze.time)
                                    extracted++
                                }
                            }
                        }
                    }

                    for ((dirTarget, mt) in deferredDirMtimes) {
                        runCatching { dirTarget.setLastModified(mt) }
                    }
                    notifyThrottled(filesTotal, bytesTotal, "", force = true)
                    ExtractOutcome(
                        filesExtracted = extracted,
                        skippedCount = skipped,
                        cancelled = false,
                        encryptedError = false,
                        outputRoot = destDir,
                        createdPaths = if (createdDestDir) listOf(destDir.absolutePath) else createdTopPaths.toList()
                    )
                }

                Kind.TAR, Kind.TAR_GZ -> {
                    val preSummary = (inspect(archiveFile) as? LoadResult.Ok)?.summary
                    val matchingMeta = preSummary?.entries?.filter { matchesSelection(it.normalizedPath) }.orEmpty()
                    val filesTotal = matchingMeta.count { !it.isDir }
                    val bytesTotal = matchingMeta.sumOf { if (it.isDir || it.size <= 0L) 0L else it.size }

                    fun runTar(rawIn: InputStream): ExtractOutcome {
                        iterateTar(rawIn) { header, entryStream ->
                            if (cancelled?.get() == true || abortedByConflict) return@iterateTar false
                            val norm = header.name.replace('\\', '/').trimStart('/')
                            if (norm.isEmpty() || !matchesSelection(norm)) {
                                skipFully(entryStream, header.size)
                                return@iterateTar true
                            }
                            val (target, wasSkipped) = resolveTarget(norm, header.isDir, header.size, header.mtimeMs)
                            if (abortedByConflict) return@iterateTar false
                            if (wasSkipped) {
                                skipped++
                                skipFully(entryStream, header.size)
                                return@iterateTar true
                            }
                            if (target == null) {
                                skipFully(entryStream, header.size)
                                return@iterateTar true
                            }
                            if (header.isDir) {
                                ensureDirSafe(target)
                                if (header.mtimeMs > 0L) deferredDirMtimes[target] = header.mtimeMs
                            } else {
                                val leaf = target.name
                                notifyThrottled(filesTotal, bytesTotal, leaf)
                                var ok = true
                                FileOutputStream(target).use { out ->
                                    ok = copyBounded(entryStream, out, header.size, cancelled) { chunk ->
                                        bytesDone += chunk
                                        if (bytesDone > maxAllowedBytes) throw ZipDecrypt.OutOfSpaceException()
                                        notifyThrottled(filesTotal, bytesTotal, leaf)
                                    }
                                }
                                if (!ok) {
                                    runCatching { target.delete() }
                                    return@iterateTar false
                                }
                                if (header.mtimeMs > 0L) target.setLastModified(header.mtimeMs)
                                extracted++
                                notifyThrottled(filesTotal, bytesTotal, leaf)
                            }
                            true
                        }
                        for ((dirTarget, mt) in deferredDirMtimes) {
                            runCatching { dirTarget.setLastModified(mt) }
                        }
                        val wasCancelled = cancelled?.get() == true || abortedByConflict
                        if (wasCancelled) rollbackIfFreshDest()
                        notifyThrottled(filesTotal, bytesTotal, "", force = true)
                        return ExtractOutcome(
                            filesExtracted = extracted,
                            skippedCount = skipped,
                            cancelled = wasCancelled,
                            encryptedError = false,
                            outputRoot = destDir,
                            createdPaths = if (createdDestDir) listOf(destDir.absolutePath) else createdTopPaths.toList()
                        )
                    }

                    if (kind == Kind.TAR_GZ) {
                        FileInputStream(archiveFile).use { fis ->
                            GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                                runTar(gz)
                            }
                        }
                    } else {
                        FileInputStream(archiveFile).use { fis ->
                            runTar(BufferedInputStream(fis, 64 * 1024))
                        }
                    }
                }

                Kind.GZIP -> {
                    val outName = archiveStem(archiveFile)
                    val (target, wasSkipped) = resolveTarget(outName, false, archiveFile.length(), archiveFile.lastModified())
                    if (abortedByConflict) {
                        rollbackIfFreshDest()
                        return ExtractOutcome(0, 0, cancelled = true, encryptedError = false, outputRoot = destDir)
                    }
                    if (wasSkipped) {
                        return ExtractOutcome(0, 1, cancelled = false, encryptedError = false, outputRoot = destDir)
                    }
                    if (target == null) {
                        return ExtractOutcome(0, 0, cancelled = false, encryptedError = false, outputRoot = destDir)
                    }
                    val estTotal = listSingleGzip(archiveFile).firstOrNull()?.size ?: archiveFile.length()
                    var ok = true
                    FileInputStream(archiveFile).use { fis ->
                        GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                            FileOutputStream(target).use { out ->
                                ok = copyStream(gz, out, cancelled) { chunk ->
                                    bytesDone += chunk
                                    if (bytesDone > maxAllowedBytes) throw ZipDecrypt.OutOfSpaceException()
                                    notifyThrottled(1, estTotal, target.name)
                                }
                            }
                        }
                    }
                    if (!ok) {
                        runCatching { target.delete() }
                        rollbackIfFreshDest()
                        return ExtractOutcome(0, 0, cancelled = true, encryptedError = false, outputRoot = destDir)
                    }
                    ExtractOutcome(
                        filesExtracted = 1,
                        skippedCount = 0,
                        cancelled = false,
                        encryptedError = false,
                        outputRoot = destDir,
                        createdPaths = if (createdDestDir) listOf(destDir.absolutePath) else listOf(target.absolutePath)
                    )
                }

                Kind.LIBARCHIVE, Kind.LIBARCHIVE_RAW -> {
                    val rawStream = kind == Kind.LIBARCHIVE_RAW
                    val preSummary = if (!rawStream) {
                        val entries = LibArchiveBridge.listEntries(
                            file = archiveFile,
                            rawSingleStream = false,
                            fallbackStem = archiveStem(archiveFile),
                            password = password
                        )
                        if (entries.any { it.encrypted } && (password == null || password.isEmpty())) {
                            rollbackIfFreshDest()
                            return ExtractOutcome(
                                filesExtracted = 0,
                                skippedCount = 0,
                                cancelled = false,
                                encryptedError = true,
                                outputRoot = destDir,
                                passwordRequired = true
                            )
                        }
                        entries.filter { matchesSelection(it.normalizedPath) }
                    } else emptyList()
                    val filesTotal = if (rawStream) 1 else preSummary.count { !it.isDir }
                    val bytesTotal = if (rawStream) {
                        archiveFile.length()
                    } else {
                        preSummary.sumOf { if (it.isDir || it.size <= 0L) 0L else it.size }
                    }
                    runLibArchiveExtract(rawSingleStream = rawStream, filesTotalHint = filesTotal, bytesTotalHint = bytesTotal)
                }
            }
        } catch (_: ZipDecrypt.PasswordRequiredException) {
            rollbackIfFreshDest()
            ExtractOutcome(extracted, skipped, cancelled = false, encryptedError = true, outputRoot = destDir, passwordRequired = true)
        } catch (_: ZipDecrypt.WrongPasswordException) {
            rollbackIfFreshDest()
            ExtractOutcome(extracted, skipped, cancelled = false, encryptedError = true, outputRoot = destDir, wrongPassword = true)
        } catch (_: ZipDecrypt.OutOfSpaceException) {
            rollbackIfFreshDest()
            ExtractOutcome(extracted, skipped, cancelled = false, encryptedError = false, outputRoot = destDir, outOfSpace = true)
        } catch (_: ZipDecrypt.ZipBombException) {
            rollbackIfFreshDest()
            ExtractOutcome(
                extracted,
                skipped,
                cancelled = false,
                encryptedError = false,
                outputRoot = destDir,
                zipBombBlocked = true,
                errorMessage = "Extraction stopped: suspicious compression ratio (Zip-Bomb protection)."
            )
        } catch (ze: ZipException) {
            rollbackIfFreshDest()
            val enc = ze.message.orEmpty().lowercase().contains("encrypt") || hasZipEncryptionFlag(archiveFile)
            ExtractOutcome(
                extracted,
                skipped,
                cancelled = false,
                encryptedError = enc,
                outputRoot = destDir,
                errorMessage = ze.message
            )
        } catch (e: Exception) {
            rollbackIfFreshDest()
            ExtractOutcome(
                extracted,
                skipped,
                cancelled = false,
                encryptedError = false,
                outputRoot = destDir,
                errorMessage = e.message
            )
        }
    }

    // -------------------------------------------------------------- ZIP helpers

    private fun readZipEntries(file: File): List<Entry> {
        val cdList = getZipDirectory(file).list
        val out = ArrayList<Entry>(cdList.size)
        for (cd in cdList) {
            out.add(
                Entry(
                    path = cd.name,
                    size = cd.uncompressedSize,
                    compressedSize = cd.compressedSize,
                    isDir = cd.isDir,
                    lastModified = cd.lastModified,
                    encrypted = cd.encrypted
                )
            )
        }
        return out
    }

    private fun findZipEntry(zip: ZipFile, normalizedTarget: String): ZipEntry? {
        zip.getEntry(normalizedTarget)?.let { return it }
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val ze = entries.nextElement()
            if (ze.name.replace('\\', '/').trimStart('/') == normalizedTarget) return ze
        }
        return null
    }

    fun hasZipEncryptionFlag(file: File): Boolean {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 30L) return false
                val sig = ByteArray(30)
                raf.readFully(sig)
                if (sig[0] != 0x50.toByte() || sig[1] != 0x4B.toByte() ||
                    sig[2] != 0x03.toByte() || sig[3] != 0x04.toByte()
                ) {
                    return false
                }
                val gpFlags = (sig[6].toInt() and 0xFF) or ((sig[7].toInt() and 0xFF) shl 8)
                val method = (sig[8].toInt() and 0xFF) or ((sig[9].toInt() and 0xFF) shl 8)
                (gpFlags and 0x01) != 0 || method == 99
            }
        } catch (e: Exception) {
            false
        }
    }

    // --------------------------------------------------------- TAR / GZ helpers

    private data class TarHeader(
        val name: String,
        val size: Long,
        val mtimeMs: Long,
        val isDir: Boolean
    )

    private fun listSingleGzip(file: File): List<Entry> {
        var uncompressed = file.length()
        runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() >= 18L) {
                    raf.seek(raf.length() - 4L)
                    val b = ByteArray(4)
                    raf.readFully(b)
                    val isize = (b[0].toLong() and 0xFF) or
                        ((b[1].toLong() and 0xFF) shl 8) or
                        ((b[2].toLong() and 0xFF) shl 16) or
                        ((b[3].toLong() and 0xFF) shl 24)
                    if (isize > 0L) uncompressed = isize
                }
            }
        }
        return listOf(
            Entry(
                path = archiveStem(file),
                size = uncompressed,
                compressedSize = file.length(),
                isDir = false,
                lastModified = file.lastModified()
            )
        )
    }

    private fun readTarEntries(input: InputStream): List<Entry> {
        val out = ArrayList<Entry>()
        iterateTar(input) { header, stream ->
            out.add(
                Entry(
                    path = header.name,
                    size = header.size,
                    compressedSize = header.size,
                    isDir = header.isDir,
                    lastModified = header.mtimeMs
                )
            )
            skipFully(stream, header.size)
            true
        }
        return out
    }

    private fun extractSingleTarEntry(input: InputStream, targetNorm: String, outFile: File): Boolean {
        var extracted = false
        iterateTar(input) { header, stream ->
            val norm = header.name.replace('\\', '/').trimStart('/')
            if (!header.isDir && norm == targetNorm) {
                BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                    copyBounded(stream, out, header.size, null, null)
                }
                if (header.mtimeMs > 0L) outFile.setLastModified(header.mtimeMs)
                extracted = true
                false
            } else {
                skipFully(stream, header.size)
                true
            }
        }
        return extracted
    }

    private fun iterateTar(
        input: InputStream,
        visitor: (TarHeader, InputStream) -> Boolean
    ) {
        val block = ByteArray(512)
        var pendingLongName: String? = null

        while (true) {
            val read = readBlock(input, block)
            if (read < 512 || block.all { it == 0.toByte() }) break

            val rawName = parseCString(block, 0, 100)
            val size = parseOctal(block, 124, 12)
            val mtimeSec = parseOctal(block, 136, 12)
            val typeFlag = block[156].toInt().toChar()
            val magic = parseCString(block, 257, 6)
            val prefix = if (magic.startsWith("ustar")) parseCString(block, 345, 155) else ""

            if (typeFlag == 'L') {
                val nameBytes = ByteArray(size.toInt().coerceIn(0, 65536))
                readExact(input, nameBytes)
                val pad = ((512 - (size % 512)) % 512)
                if (pad > 0) skipExact(input, pad)
                pendingLongName = parseCString(nameBytes, 0, nameBytes.size)
                continue
            }

            if (typeFlag == 'x' || typeFlag == 'g') {
                skipFully(input, size)
                continue
            }

            val fullName = pendingLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
            pendingLongName = null

            val isDir = typeFlag == '5' || fullName.endsWith("/")
            val header = TarHeader(
                name = fullName,
                size = if (isDir) 0L else size.coerceAtLeast(0L),
                mtimeMs = mtimeSec * 1000L,
                isDir = isDir
            )
            val keepGoing = visitor(header, input)
            val pad = ((512 - (header.size % 512)) % 512)
            if (keepGoing && !header.isDir && pad > 0) {
                skipExact(input, pad)
            }
            if (!keepGoing) break
        }
    }

    private fun readBlock(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun readExact(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun skipFully(input: InputStream, size: Long) {
        val pad = ((512 - (size % 512)) % 512)
        skipExact(input, size + pad)
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        var rem = bytes
        val scratch = ByteArray(8192)
        while (rem > 0L) {
            val skipped = input.skip(rem)
            if (skipped > 0L) {
                rem -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(rem, scratch.size.toLong()).toInt())
                if (n < 0) break
                rem -= n
            }
        }
    }

    private fun parseCString(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val max = (offset + length).coerceAtMost(buf.size)
        while (end < max && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
        val max = (offset + length).coerceAtMost(buf.size)
        if (offset < max && (buf[offset].toInt() and 0x80) != 0) {
            var v = 0L
            for (i in offset + 1 until max) {
                v = (v shl 8) or (buf[i].toLong() and 0xFF)
            }
            return v
        }
        var res = 0L
        var i = offset
        while (i < max && (buf[i] == ' '.code.toByte() || buf[i] == 0.toByte())) i++
        while (i < max) {
            val b = buf[i].toInt().toChar()
            if (b !in '0'..'7') break
            res = (res shl 3) + (b - '0')
            i++
        }
        return res
    }

    private val SHARED_COPY_BUF = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(64 * 1024)
    }

    private fun copyStream(
        input: InputStream,
        out: java.io.OutputStream,
        cancelled: AtomicBoolean?,
        onChunk: ((Int) -> Unit)?
    ): Boolean {
        val buf = SHARED_COPY_BUF.get()!!
        var sinceNotify = 0
        while (true) {
            if (cancelled?.get() == true) return false
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
            sinceNotify += n
            if (sinceNotify >= 128 * 1024) {
                onChunk?.invoke(sinceNotify)
                sinceNotify = 0
            }
        }
        if (sinceNotify > 0) onChunk?.invoke(sinceNotify)
        return true
    }

    private fun copyBounded(
        input: InputStream,
        out: java.io.OutputStream,
        totalBytes: Long,
        cancelled: AtomicBoolean?,
        onChunk: ((Int) -> Unit)?
    ): Boolean {
        val buf = SHARED_COPY_BUF.get()!!
        var rem = totalBytes
        var sinceNotify = 0
        while (rem > 0L) {
            if (cancelled?.get() == true) return false
            val toRead = minOf(rem, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            rem -= n
            sinceNotify += n
            if (sinceNotify >= 128 * 1024) {
                onChunk?.invoke(sinceNotify)
                sinceNotify = 0
            }
        }
        if (sinceNotify > 0) onChunk?.invoke(sinceNotify)
        return true
    }
}

