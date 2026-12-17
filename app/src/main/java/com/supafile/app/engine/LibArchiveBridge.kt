package com.supafile.app.engine

import android.util.LruCache
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JNI bridge over `libarchive` for browsing and extracting `.7z`, `.rar`, `.tar.*`, `.iso`,
 * exotic ZIP methods, and standalone compressed streams (`.xz`, `.zst`, `.bz2`, `.lz4`, `.lzma`).
 */
internal object LibArchiveBridge {

    private const val BLOCK_SIZE = 64L * 1024L
    private const val IO_BUF_BYTES = 64 * 1024
    private const val ZIP_BOMB_RATIO_CAP = 1200L
    private const val ZIP_BOMB_MIN_BYTES = 256L * 1024L * 1024L

    private val entryCache = object : LruCache<String, List<Archives.Entry>>(6) {}

    private fun openHandle(
        file: File,
        rawSingleStream: Boolean,
        password: CharArray?
    ): Long {
        val handle = Archive.readNew()
        try {
            Archive.readSupportFilterAll(handle)
            if (rawSingleStream) {
                Archive.readSupportFormatRaw(handle)
            } else {
                Archive.readSupportFormatAll(handle)
                runCatching { Archive.setCharset(handle, "UTF-8".toByteArray(StandardCharsets.UTF_8)) }
            }
            if (password != null && password.isNotEmpty()) {
                val pwBytes = String(password).toByteArray(StandardCharsets.UTF_8)
                try {
                    Archive.readAddPassphrase(handle, pwBytes)
                } finally {
                    pwBytes.fill(0)
                }
            }
            Archive.readOpenFileName(
                handle,
                file.absolutePath.toByteArray(StandardCharsets.UTF_8),
                BLOCK_SIZE
            )
            return handle
        } catch (t: Throwable) {
            runCatching { Archive.readFree(handle) }
            throw translateArchiveError(t, password)
        }
    }

    private fun closeHandleQuietly(handle: Long) {
        if (handle != 0L) {
            runCatching { Archive.readClose(handle) }
            runCatching { Archive.readFree(handle) }
        }
    }

    private fun translateArchiveError(t: Throwable, password: CharArray?): Exception {
        if (t is ZipDecrypt.PasswordRequiredException ||
            t is ZipDecrypt.WrongPasswordException ||
            t is ZipDecrypt.OutOfSpaceException ||
            t is ZipDecrypt.ZipBombException
        ) {
            return t
        }
        val msg = t.message.orEmpty()
        val lower = msg.lowercase(Locale.ROOT)
        val hasPw = password != null && password.isNotEmpty()
        val looksLikeAuth = lower.contains("passphrase") ||
            lower.contains("password") ||
            lower.contains("encrypted") ||
            lower.contains("decrypt") ||
            (hasPw && (lower.contains("checksum") || lower.contains("crc") || lower.contains("corrupt") || lower.contains("bad data")))
        if (looksLikeAuth) {
            return if (hasPw) {
                ZipDecrypt.WrongPasswordException()
            } else {
                ZipDecrypt.PasswordRequiredException()
            }
        }
        return if (t is Exception) t else ArchiveException(Archive.ERRNO_FATAL, msg.ifEmpty { "Archive error" }, t)
    }

    private fun entryPathOf(entry: Long, rawSingleStream: Boolean, fallbackStem: String): String {
        if (rawSingleStream) return fallbackStem
        val utf8 = ArchiveEntry.pathnameUtf8(entry)?.takeIf { it.isNotEmpty() }
        if (utf8 != null) return utf8
        val raw = ArchiveEntry.pathname(entry)
        if (raw != null && raw.isNotEmpty()) {
            return String(raw, StandardCharsets.UTF_8)
        }
        return ""
    }

    fun listEntries(
        file: File,
        rawSingleStream: Boolean,
        fallbackStem: String,
        password: CharArray?
    ): List<Archives.Entry> {
        val hasPw = password != null && password.isNotEmpty()
        val cacheKey = "${file.absolutePath}|${file.lastModified()}|${file.length()}|$rawSingleStream"
        if (!hasPw) {
            synchronized(entryCache) {
                entryCache.get(cacheKey)?.let { return it }
            }
        }

        val handle = openHandle(file, rawSingleStream, password)
        val out = ArrayList<Archives.Entry>()
        try {
            while (true) {
                val entry = try {
                    Archive.readNextHeader(handle)
                } catch (ae: ArchiveException) {
                    if (ae.code == Archive.ERRNO_WARN && out.isNotEmpty()) break
                    throw translateArchiveError(ae, password)
                }
                if (entry == 0L) break

                val ft = ArchiveEntry.filetype(entry)
                val rawPath = entryPathOf(entry, rawSingleStream, fallbackStem)
                if (rawPath.isEmpty()) {
                    runCatching { Archive.readDataSkip(handle) }
                    continue
                }
                val isDir = !rawSingleStream && (ft == ArchiveEntry.AE_IFDIR || rawPath.endsWith("/") || rawPath.endsWith("\\"))
                // Ignore symlinks & special device/FIFO/socket entries
                if (!rawSingleStream && !isDir && ft != 0 && ft != ArchiveEntry.AE_IFREG) {
                    runCatching { Archive.readDataSkip(handle) }
                    continue
                }

                val size = when {
                    isDir -> 0L
                    ArchiveEntry.sizeIsSet(entry) -> ArchiveEntry.size(entry).coerceAtLeast(0L)
                    rawSingleStream -> file.length()
                    else -> 0L
                }
                val mtimeMs = if (ArchiveEntry.mtimeIsSet(entry)) {
                    ArchiveEntry.mtime(entry) * 1000L + (ArchiveEntry.mtimeNsec(entry) / 1_000_000L)
                } else {
                    file.lastModified()
                }
                val enc = ArchiveEntry.isEncrypted(entry) ||
                    ArchiveEntry.isDataEncrypted(entry) ||
                    ArchiveEntry.isMetadataEncrypted(entry)

                out.add(
                    Archives.Entry(
                        path = if (isDir && !rawPath.endsWith("/")) "$rawPath/" else rawPath,
                        size = size,
                        compressedSize = 0L,
                        isDir = isDir,
                        lastModified = mtimeMs,
                        encrypted = enc
                    )
                )
                runCatching { Archive.readDataSkip(handle) }
            }

            if (out.isEmpty() && Archive.readHasEncryptedEntries(handle) > 0) {
                throw if (hasPw) ZipDecrypt.WrongPasswordException() else ZipDecrypt.PasswordRequiredException()
            }
        } finally {
            closeHandleQuietly(handle)
        }

        if (!hasPw && out.size <= 10_000 && out.none { it.encrypted }) {
            synchronized(entryCache) {
                entryCache.put(cacheKey, out)
            }
        }
        return out
    }

    fun readEntryBytes(
        file: File,
        targetNormPath: String,
        rawSingleStream: Boolean,
        fallbackStem: String,
        maxBytes: Int,
        password: CharArray?
    ): ByteArray? {
        val handle = try {
            openHandle(file, rawSingleStream, password)
        } catch (_: Throwable) {
            return null
        }
        try {
            val buf = ByteArray(IO_BUF_BYTES)
            val bb = ByteBuffer.wrap(buf)
            while (true) {
                val entry = Archive.readNextHeader(handle)
                if (entry == 0L) break
                val norm = entryPathOf(entry, rawSingleStream, fallbackStem).replace('\\', '/').trimStart('/')
                val ft = ArchiveEntry.filetype(entry)
                val isDir = !rawSingleStream && (ft == ArchiveEntry.AE_IFDIR || norm.endsWith("/"))
                if (!isDir && norm == targetNormPath) {
                    if (ArchiveEntry.sizeIsSet(entry) && ArchiveEntry.size(entry) > maxBytes.toLong()) {
                        return null
                    }
                    val bos = ByteArrayOutputStream(64 * 1024)
                    var total = 0
                    while (true) {
                        bb.clear()
                        Archive.readData(handle, bb)
                        val n = bb.position()
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) return null
                        bos.write(buf, 0, n)
                    }
                    return bos.toByteArray()
                }
                runCatching { Archive.readDataSkip(handle) }
            }
            return null
        } catch (_: Throwable) {
            return null
        } finally {
            closeHandleQuietly(handle)
        }
    }

    fun extractSingleEntry(
        file: File,
        targetNormPath: String,
        outFile: File,
        rawSingleStream: Boolean,
        fallbackStem: String,
        password: CharArray?
    ): Boolean {
        val handle = openHandle(file, rawSingleStream, password)
        try {
            val buf = ByteArray(IO_BUF_BYTES)
            val bb = ByteBuffer.wrap(buf)
            val archiveBytes = file.length().coerceAtLeast(1L)
            while (true) {
                val entry = try {
                    Archive.readNextHeader(handle)
                } catch (t: Throwable) {
                    throw translateArchiveError(t, password)
                }
                if (entry == 0L) break

                val norm = entryPathOf(entry, rawSingleStream, fallbackStem).replace('\\', '/').trimStart('/')
                val ft = ArchiveEntry.filetype(entry)
                val isDir = !rawSingleStream && (ft == ArchiveEntry.AE_IFDIR || norm.endsWith("/"))
                if (!isDir && norm == targetNormPath) {
                    var written = 0L
                    FileOutputStream(outFile).use { out ->
                        while (true) {
                            bb.clear()
                            try {
                                Archive.readData(handle, bb)
                            } catch (t: Throwable) {
                                throw translateArchiveError(t, password)
                            }
                            val n = bb.position()
                            if (n <= 0) break
                            written += n
                            if (written > ZIP_BOMB_MIN_BYTES && written / archiveBytes > ZIP_BOMB_RATIO_CAP) {
                                throw ZipDecrypt.ZipBombException()
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    if (ArchiveEntry.mtimeIsSet(entry)) {
                        val mtimeMs = ArchiveEntry.mtime(entry) * 1000L + (ArchiveEntry.mtimeNsec(entry) / 1_000_000L)
                        if (mtimeMs > 0L) outFile.setLastModified(mtimeMs)
                    }
                    return true
                }
                runCatching { Archive.readDataSkip(handle) }
            }
            return false
        } finally {
            closeHandleQuietly(handle)
        }
    }

    fun extractMatching(
        file: File,
        rawSingleStream: Boolean,
        fallbackStem: String,
        password: CharArray?,
        cancelled: AtomicBoolean?,
        maxAllowedBytes: Long,
        matchesSelection: (String) -> Boolean,
        resolveTarget: (normPath: String, isDir: Boolean, size: Long, mtimeMs: Long) -> Pair<File?, Boolean>,
        ensureDirSafe: (File) -> Boolean,
        deferredDirMtimes: MutableMap<File, Long>,
        isAborted: () -> Boolean,
        onChunkWritten: (bytes: Int, leafName: String) -> Unit,
        onFileCompleted: (leafName: String) -> Unit,
        onFileSkipped: () -> Unit
    ) {
        val handle = openHandle(file, rawSingleStream, password)
        try {
            val buf = ByteArray(IO_BUF_BYTES)
            val bb = ByteBuffer.wrap(buf)
            val archiveBytes = file.length().coerceAtLeast(1L)
            var totalWritten = 0L

            while (true) {
                if (cancelled?.get() == true || isAborted()) break
                val entry = try {
                    Archive.readNextHeader(handle)
                } catch (ae: ArchiveException) {
                    if (ae.code == Archive.ERRNO_WARN && totalWritten > 0L) break
                    throw translateArchiveError(ae, password)
                }
                if (entry == 0L) break

                val rawPath = entryPathOf(entry, rawSingleStream, fallbackStem)
                val norm = rawPath.replace('\\', '/').trimStart('/')
                if (norm.isEmpty()) {
                    runCatching { Archive.readDataSkip(handle) }
                    continue
                }

                val ft = ArchiveEntry.filetype(entry)
                val isDir = !rawSingleStream && (ft == ArchiveEntry.AE_IFDIR || rawPath.endsWith("/") || rawPath.endsWith("\\"))
                if (!rawSingleStream && !isDir && ft != 0 && ft != ArchiveEntry.AE_IFREG) {
                    runCatching { Archive.readDataSkip(handle) }
                    continue
                }

                val cleanNorm = if (isDir) norm.trimEnd('/') else norm
                if (cleanNorm.isEmpty() || !matchesSelection(if (isDir) "$cleanNorm/" else cleanNorm)) {
                    runCatching { Archive.readDataSkip(handle) }
                    continue
                }

                val entrySize = if (!isDir && ArchiveEntry.sizeIsSet(entry)) {
                    ArchiveEntry.size(entry).coerceAtLeast(0L)
                } else 0L
                val mtimeMs = if (ArchiveEntry.mtimeIsSet(entry)) {
                    ArchiveEntry.mtime(entry) * 1000L + (ArchiveEntry.mtimeNsec(entry) / 1_000_000L)
                } else {
                    file.lastModified()
                }

                val (target, wasSkipped) = resolveTarget(cleanNorm, isDir, entrySize, mtimeMs)
                if (isAborted()) break
                if (wasSkipped) {
                    onFileSkipped()
                    runCatching { Archive.readDataSkip(handle) }
                    continue
                }
                if (target == null) {
                    runCatching { Archive.readDataSkip(handle) }
                    continue
                }

                if (isDir) {
                    ensureDirSafe(target)
                    if (mtimeMs > 0L) deferredDirMtimes[target] = mtimeMs
                } else {
                    val leaf = target.name
                    var abortedMidFile = false
                    try {
                        streamToOutput(
                            handle = handle,
                            buf = buf,
                            bb = bb,
                            target = target,
                            password = password,
                            cancelled = cancelled,
                            archiveBytes = archiveBytes,
                            maxAllowedBytes = maxAllowedBytes,
                            currentTotal = totalWritten
                        ) { chunk ->
                            totalWritten += chunk
                            onChunkWritten(chunk, leaf)
                        }
                    } catch (e: Exception) {
                        runCatching { target.delete() }
                        throw e
                    }
                    if (cancelled?.get() == true || isAborted()) {
                        abortedMidFile = true
                        runCatching { target.delete() }
                    }
                    if (abortedMidFile) break
                    if (mtimeMs > 0L) target.setLastModified(mtimeMs)
                    onFileCompleted(leaf)
                }
            }
        } finally {
            closeHandleQuietly(handle)
        }
    }

    private fun streamToOutput(
        handle: Long,
        buf: ByteArray,
        bb: ByteBuffer,
        target: File,
        password: CharArray?,
        cancelled: AtomicBoolean?,
        archiveBytes: Long,
        maxAllowedBytes: Long,
        currentTotal: Long,
        onChunk: (Int) -> Unit
    ) {
        var runningTotal = currentTotal
        var sinceNotify = 0
        FileOutputStream(target).use { out: OutputStream ->
            while (true) {
                if (cancelled?.get() == true) return
                bb.clear()
                try {
                    Archive.readData(handle, bb)
                } catch (t: Throwable) {
                    throw translateArchiveError(t, password)
                }
                val n = bb.position()
                if (n <= 0) break
                runningTotal += n
                if (runningTotal > maxAllowedBytes) {
                    throw ZipDecrypt.OutOfSpaceException()
                }
                if (runningTotal > ZIP_BOMB_MIN_BYTES && runningTotal / archiveBytes > ZIP_BOMB_RATIO_CAP) {
                    throw ZipDecrypt.ZipBombException()
                }
                out.write(buf, 0, n)
                sinceNotify += n
                if (sinceNotify >= 128 * 1024) {
                    onChunk(sinceNotify)
                    sinceNotify = 0
                }
            }
            if (sinceNotify > 0) onChunk(sinceNotify)
        }
    }
}

