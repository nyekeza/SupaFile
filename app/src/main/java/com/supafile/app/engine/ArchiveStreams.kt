package com.supafile.app.engine

import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TAR parsing + shared bounded-stream copy primitives extracted from the [Archives]
 * god file. Contains the POSIX tar iteration (ustar magic, long-name 'L', pax 'x'/'g',
 * octal/binary sizes), single-entry extraction, and the reused copyStream/copyBounded
 * helpers that both tar and zip extraction depend on. [Archives] keeps the public API.
 */
object ArchiveStreams {

    internal data class TarHeader(
        val name: String,
        val size: Long,
        val mtimeMs: Long,
        val isDir: Boolean
    )

    internal fun readTarEntries(input: InputStream): List<Archives.Entry> {
        val out = ArrayList<Archives.Entry>()
        iterateTar(input) { header, stream ->
            out.add(
                Archives.Entry(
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

    internal fun extractSingleTarEntry(input: InputStream, targetNorm: String, outFile: File): Boolean {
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

    internal fun iterateTar(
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

    internal fun skipFully(input: InputStream, size: Long) {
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

    internal fun copyStream(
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

    internal fun copyBounded(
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
