package com.supafile.app.engine

import com.supafile.app.model.FileItem
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Streaming WinZip `AE-2` AES-256 `.zip` writer (`method = 99`, `0x9901`, PBKDF2-HMAC-SHA1,
 * AES-256-CTR, 80-bit HMAC-SHA1 tag, UTF-8 names, and ZIP64 support).
 */
object ZipEncrypt {

    private const val LFH_SIG = 0x04034b50
    private const val CEN_SIG = 0x02014b50
    private const val END_SIG = 0x06054b50
    private const val ZIP64_END_SIG = 0x06064b50
    private const val ZIP64_LOC_SIG = 0x07064b50

    private const val GP_UTF8 = 0x0800
    private const val GP_ENCRYPTED = 0x0001
    private const val METHOD_STORE = 0
    private const val METHOD_DEFLATE = 8
    private const val METHOD_WINZIP_AES = 99
    private const val ZIP64_MAGIC32 = 0xFFFFFFFFL

    private val secureRandom = SecureRandom()

    private class WrittenEntry(
        val nameBytes: ByteArray,
        val gpFlags: Int,
        val method: Int,
        val actualMethod: Int,
        val dosTime: Int,
        val dosDate: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val isDir: Boolean,
        val encrypted: Boolean
    )

    private class CancelledAbort : RuntimeException()

    fun writeEncryptedZip(
        items: List<FileItem>,
        outZipFile: File,
        password: CharArray,
        level: Int = Deflater.DEFAULT_COMPRESSION,
        totalInputBytes: Long,
        cancelled: AtomicBoolean? = null,
        onProgress: ((Int) -> Unit)? = null
    ): Boolean {
        if (items.isEmpty() || password.isEmpty()) return false
        val entries = ArrayList<WrittenEntry>()
        val safeTotal = totalInputBytes.coerceAtLeast(1L)
        var rawBytesProcessed = 0L
        var lastPct = -1

        fun reportBytes(delta: Long) {
            if (delta > 0L) rawBytesProcessed += delta
            val pct = ((rawBytesProcessed * 100L) / safeTotal).toInt().coerceIn(0, 100)
            if (pct != lastPct) {
                lastPct = pct
                onProgress?.invoke(pct)
            }
        }

        return try {
            RandomAccessFile(outZipFile, "rw").use { raf ->
                raf.setLength(0L)

                fun addDirectory(dir: File, entryPrefix: String) {
                    if (cancelled?.get() == true) throw CancelledAbort()
                    val children = dir.listFiles().orEmpty()
                    if (children.isEmpty()) {
                        writeDirEntry(raf, "$entryPrefix/", dir.lastModified(), entries)
                        return
                    }
                    for (child in children) {
                        if (cancelled?.get() == true) throw CancelledAbort()
                        val rel = "$entryPrefix/${child.name}"
                        if (child.isDirectory) {
                            addDirectory(child, rel)
                        } else if (child.isFile) {
                            writeEncryptedFileEntry(
                                raf = raf,
                                srcFile = child,
                                entryName = rel,
                                password = password,
                                level = level,
                                cancelled = cancelled,
                                entries = entries,
                                onRawBytes = ::reportBytes
                            )
                        }
                    }
                }

                for (item in items) {
                    if (cancelled?.get() == true) throw CancelledAbort()
                    val f = File(item.path)
                    if (!f.exists()) continue
                    if (f.isDirectory) {
                        addDirectory(f, f.name)
                    } else if (f.isFile) {
                        writeEncryptedFileEntry(
                            raf = raf,
                            srcFile = f,
                            entryName = f.name,
                            password = password,
                            level = level,
                            cancelled = cancelled,
                            entries = entries,
                            onRawBytes = ::reportBytes
                        )
                    }
                }

                writeCentralDirectoryAndTrailer(raf, entries)
            }
            onProgress?.invoke(100)
            true
        } catch (_: CancelledAbort) {
            runCatching { outZipFile.delete() }
            false
        } catch (_: Exception) {
            runCatching { outZipFile.delete() }
            false
        }
    }

    private fun writeDirEntry(
        raf: RandomAccessFile,
        rawDirName: String,
        lastModifiedMs: Long,
        entries: MutableList<WrittenEntry>
    ) {
        val clean = rawDirName.replace('\\', '/').trimStart('/').let {
            if (it.endsWith("/")) it else "$it/"
        }
        val nameBytes = clean.toByteArray(Charsets.UTF_8)
        val (dosDate, dosTime) = epochMsToDos(lastModifiedMs)
        val localOffset = raf.filePointer

        val lfh = ByteArray(30 + nameBytes.size)
        putU32(lfh, 0, LFH_SIG.toLong())
        putU16(lfh, 4, 20)
        putU16(lfh, 6, GP_UTF8)
        putU16(lfh, 8, METHOD_STORE)
        putU16(lfh, 10, dosTime)
        putU16(lfh, 12, dosDate)
        putU32(lfh, 14, 0L)
        putU32(lfh, 18, 0L)
        putU32(lfh, 22, 0L)
        putU16(lfh, 26, nameBytes.size)
        putU16(lfh, 28, 0)
        System.arraycopy(nameBytes, 0, lfh, 30, nameBytes.size)
        raf.write(lfh)

        entries.add(
            WrittenEntry(
                nameBytes = nameBytes,
                gpFlags = GP_UTF8,
                method = METHOD_STORE,
                actualMethod = METHOD_STORE,
                dosTime = dosTime,
                dosDate = dosDate,
                compressedSize = 0L,
                uncompressedSize = 0L,
                localHeaderOffset = localOffset,
                isDir = true,
                encrypted = false
            )
        )
    }

    private fun writeEncryptedFileEntry(
        raf: RandomAccessFile,
        srcFile: File,
        entryName: String,
        password: CharArray,
        level: Int,
        cancelled: AtomicBoolean?,
        entries: MutableList<WrittenEntry>,
        onRawBytes: (Long) -> Unit
    ) {
        val cleanName = entryName.replace('\\', '/').trimStart('/')
        val nameBytes = cleanName.toByteArray(Charsets.UTF_8)
        val (dosDate, dosTime) = epochMsToDos(srcFile.lastModified())
        val actualMethod = if (level == Deflater.NO_COMPRESSION) METHOD_STORE else METHOD_DEFLATE
        val gpFlags = GP_UTF8 or GP_ENCRYPTED
        val useZip64Local = srcFile.length() >= 0xFF000000L

        val aesExtra = buildAesExtra(actualMethod)
        val localExtraLen = aesExtra.size + if (useZip64Local) 20 else 0
        val localOffset = raf.filePointer

        // Write Local File Header with placeholder sizes (patched once entry finishes streaming)
        val lfh = ByteArray(30 + nameBytes.size + localExtraLen)
        putU32(lfh, 0, LFH_SIG.toLong())
        putU16(lfh, 4, 51) // 5.1 for WinZip AES
        putU16(lfh, 6, gpFlags)
        putU16(lfh, 8, METHOD_WINZIP_AES)
        putU16(lfh, 10, dosTime)
        putU16(lfh, 12, dosDate)
        putU32(lfh, 14, 0L) // AE-2 stores CRC-32 = 0
        putU32(lfh, 18, if (useZip64Local) ZIP64_MAGIC32 else 0L)
        putU32(lfh, 22, if (useZip64Local) ZIP64_MAGIC32 else 0L)
        putU16(lfh, 26, nameBytes.size)
        putU16(lfh, 28, localExtraLen)
        System.arraycopy(nameBytes, 0, lfh, 30, nameBytes.size)

        var extraPos = 30 + nameBytes.size
        val zip64SizesPatchOffset: Long = if (useZip64Local) {
            putU16(lfh, extraPos, 0x0001)
            putU16(lfh, extraPos + 2, 16)
            val patchAt = localOffset + extraPos + 4L
            extraPos += 20
            patchAt
        } else -1L

        System.arraycopy(aesExtra, 0, lfh, extraPos, aesExtra.size)
        raf.write(lfh)

        // Derive fresh per-entry AES-256 + HMAC-SHA1 keys + 2-byte password verification value
        val salt = ByteArray(16)
        secureRandom.nextBytes(salt)
        val spec = PBEKeySpec(password, salt, 1000, (32 * 2 + 2) * 8)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        spec.clearPassword()

        val aesKey = SecretKeySpec(derived, 0, 32, "AES")
        val hmacKey = SecretKeySpec(derived, 32, 32, "HmacSHA1")
        val pwVerify0 = derived[64]
        val pwVerify1 = derived[65]
        derived.fill(0)

        raf.write(salt)
        raf.write(byteArrayOf(pwVerify0, pwVerify1))

        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, aesKey)
        }
        val mac = Mac.getInstance("HmacSHA1").apply {
            init(hmacKey)
        }

        // WinZip AES uses a 16-byte LITTLE-ENDIAN block counter starting at 1
        val counterBlock = ByteArray(16).apply { this[0] = 1 }
        val keystream = ByteArray(16)
        var ksPos = 16

        fun nextKeystreamBlock() {
            ecb.doFinal(counterBlock, 0, 16, keystream, 0)
            for (i in 0 until 16) {
                val inc = (counterBlock[i].toInt() and 0xFF) + 1
                counterBlock[i] = inc.toByte()
                if ((inc and 0xFF) != 0) break
            }
            ksPos = 0
        }

        var cipherPayloadBytes = 0L
        val cipherScratch = ByteArray(64 * 1024)

        val encryptAndMacSink = object : OutputStream() {
            private val single = ByteArray(1)

            override fun write(b: Int) {
                single[0] = b.toByte()
                write(single, 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                var remaining = len
                var curOff = off
                while (remaining > 0) {
                    val chunk = minOf(remaining, cipherScratch.size)
                    for (i in 0 until chunk) {
                        if (ksPos >= 16) nextKeystreamBlock()
                        val plain = b[curOff + i].toInt() and 0xFF
                        cipherScratch[i] = (plain xor (keystream[ksPos++].toInt() and 0xFF)).toByte()
                    }
                    mac.update(cipherScratch, 0, chunk)
                    raf.write(cipherScratch, 0, chunk)
                    cipherPayloadBytes += chunk
                    curOff += chunk
                    remaining -= chunk
                }
            }
        }

        var rawUncompressedBytes = 0L
        val ioBuf = ByteArray(64 * 1024)

        if (actualMethod == METHOD_DEFLATE) {
            val deflater = Deflater(level, true)
            try {
                val defOut = DeflaterOutputStream(encryptAndMacSink, deflater, 32 * 1024)
                FileInputStream(srcFile).use { fis ->
                    while (true) {
                        if (cancelled?.get() == true) throw CancelledAbort()
                        val n = fis.read(ioBuf)
                        if (n <= 0) break
                        defOut.write(ioBuf, 0, n)
                        rawUncompressedBytes += n
                        onRawBytes(n.toLong())
                    }
                }
                defOut.finish()
                defOut.flush()
            } finally {
                deflater.end()
            }
        } else {
            FileInputStream(srcFile).use { fis ->
                while (true) {
                    if (cancelled?.get() == true) throw CancelledAbort()
                    val n = fis.read(ioBuf)
                    if (n <= 0) break
                    encryptAndMacSink.write(ioBuf, 0, n)
                    rawUncompressedBytes += n
                    onRawBytes(n.toLong())
                }
            }
        }

        // 10-byte (80-bit) truncated HMAC-SHA1 trailer
        val fullHmac = mac.doFinal()
        raf.write(fullHmac, 0, 10)

        val totalCompressedSize = 16L + 2L + cipherPayloadBytes + 10L
        val endOfEntryOffset = raf.filePointer

        // Patch exact sizes in Local File Header
        if (useZip64Local) {
            val patch = ByteArray(16)
            putU64(patch, 0, rawUncompressedBytes)
            putU64(patch, 8, totalCompressedSize)
            raf.seek(zip64SizesPatchOffset)
            raf.write(patch)
        } else {
            val patch = ByteArray(8)
            putU32(patch, 0, totalCompressedSize)
            putU32(patch, 4, rawUncompressedBytes)
            raf.seek(localOffset + 18L)
            raf.write(patch)
        }
        raf.seek(endOfEntryOffset)

        entries.add(
            WrittenEntry(
                nameBytes = nameBytes,
                gpFlags = gpFlags,
                method = METHOD_WINZIP_AES,
                actualMethod = actualMethod,
                dosTime = dosTime,
                dosDate = dosDate,
                compressedSize = totalCompressedSize,
                uncompressedSize = rawUncompressedBytes,
                localHeaderOffset = localOffset,
                isDir = false,
                encrypted = true
            )
        )
    }

    private fun writeCentralDirectoryAndTrailer(
        raf: RandomAccessFile,
        entries: List<WrittenEntry>
    ) {
        val cdStartOffset = raf.filePointer

        for (e in entries) {
            val needUncomp64 = e.uncompressedSize >= ZIP64_MAGIC32
            val needComp64 = e.compressedSize >= ZIP64_MAGIC32
            val needOff64 = e.localHeaderOffset >= ZIP64_MAGIC32
            val z64DataLen = (if (needUncomp64) 8 else 0) +
                (if (needComp64) 8 else 0) +
                (if (needOff64) 8 else 0)
            val z64BlockLen = if (z64DataLen > 0) 4 + z64DataLen else 0
            val aesBlock = if (e.encrypted) buildAesExtra(e.actualMethod) else ByteArray(0)
            val extraLen = z64BlockLen + aesBlock.size

            val cen = ByteArray(46 + e.nameBytes.size + extraLen)
            val ver = if (e.encrypted || z64DataLen > 0) 51 else 20
            putU32(cen, 0, CEN_SIG.toLong())
            putU16(cen, 4, ver)
            putU16(cen, 6, ver)
            putU16(cen, 8, e.gpFlags)
            putU16(cen, 10, e.method)
            putU16(cen, 12, e.dosTime)
            putU16(cen, 14, e.dosDate)
            putU32(cen, 16, 0L)
            putU32(cen, 20, if (needComp64) ZIP64_MAGIC32 else e.compressedSize)
            putU32(cen, 24, if (needUncomp64) ZIP64_MAGIC32 else e.uncompressedSize)
            putU16(cen, 28, e.nameBytes.size)
            putU16(cen, 30, extraLen)
            putU16(cen, 32, 0)
            putU16(cen, 34, 0)
            putU16(cen, 36, 0)
            putU32(cen, 38, if (e.isDir) 0x10L else 0L)
            putU32(cen, 42, if (needOff64) ZIP64_MAGIC32 else e.localHeaderOffset)
            System.arraycopy(e.nameBytes, 0, cen, 46, e.nameBytes.size)

            var p = 46 + e.nameBytes.size
            if (z64DataLen > 0) {
                putU16(cen, p, 0x0001)
                putU16(cen, p + 2, z64DataLen)
                p += 4
                if (needUncomp64) { putU64(cen, p, e.uncompressedSize); p += 8 }
                if (needComp64) { putU64(cen, p, e.compressedSize); p += 8 }
                if (needOff64) { putU64(cen, p, e.localHeaderOffset); p += 8 }
            }
            if (aesBlock.isNotEmpty()) {
                System.arraycopy(aesBlock, 0, cen, p, aesBlock.size)
            }
            raf.write(cen)
        }

        val cdEndOffset = raf.filePointer
        val cdSize = cdEndOffset - cdStartOffset
        val count = entries.size.toLong()
        val needsZip64End = count >= 0xFFFFL || cdSize >= ZIP64_MAGIC32 || cdStartOffset >= ZIP64_MAGIC32

        if (needsZip64End) {
            val z64EndOffset = raf.filePointer
            val z64End = ByteArray(56)
            putU32(z64End, 0, ZIP64_END_SIG.toLong())
            putU64(z64End, 4, 44L)
            putU16(z64End, 12, 51)
            putU16(z64End, 14, 51)
            putU32(z64End, 16, 0L)
            putU32(z64End, 20, 0L)
            putU64(z64End, 24, count)
            putU64(z64End, 32, count)
            putU64(z64End, 40, cdSize)
            putU64(z64End, 48, cdStartOffset)
            raf.write(z64End)

            val z64Loc = ByteArray(20)
            putU32(z64Loc, 0, ZIP64_LOC_SIG.toLong())
            putU32(z64Loc, 4, 0L)
            putU64(z64Loc, 8, z64EndOffset)
            putU32(z64Loc, 16, 1L)
            raf.write(z64Loc)
        }

        val eocd = ByteArray(22)
        putU32(eocd, 0, END_SIG.toLong())
        putU16(eocd, 4, 0)
        putU16(eocd, 6, 0)
        val count16 = if (count >= 0xFFFFL) 0xFFFF else count.toInt()
        putU16(eocd, 8, count16)
        putU16(eocd, 10, count16)
        putU32(eocd, 12, if (cdSize >= ZIP64_MAGIC32) ZIP64_MAGIC32 else cdSize)
        putU32(eocd, 16, if (cdStartOffset >= ZIP64_MAGIC32) ZIP64_MAGIC32 else cdStartOffset)
        putU16(eocd, 20, 0)
        raf.write(eocd)
    }

    private fun buildAesExtra(actualMethod: Int): ByteArray {
        val b = ByteArray(11)
        putU16(b, 0, 0x9901) // WinZip AES extra tag
        putU16(b, 2, 7)      // Payload size = 7 bytes
        putU16(b, 4, 2)      // Vendor version AE-2 (CRC stored as 0)
        b[6] = 'A'.code.toByte()
        b[7] = 'E'.code.toByte()
        b[8] = 3             // Strength 3 = AES-256
        putU16(b, 9, actualMethod)
        return b
    }

    private fun epochMsToDos(ms: Long): Pair<Int, Int> {
        val cal = Calendar.getInstance()
        if (ms > 0L) cal.timeInMillis = ms
        val year = (cal.get(Calendar.YEAR) - 1980).coerceIn(0, 127)
        val month = (cal.get(Calendar.MONTH) + 1).coerceIn(1, 12)
        val day = cal.get(Calendar.DAY_OF_MONTH).coerceIn(1, 31)
        val hour = cal.get(Calendar.HOUR_OF_DAY).coerceIn(0, 23)
        val min = cal.get(Calendar.MINUTE).coerceIn(0, 59)
        val sec = (cal.get(Calendar.SECOND) / 2).coerceIn(0, 29)
        val dosDate = (year shl 9) or (month shl 5) or day
        val dosTime = (hour shl 11) or (min shl 5) or sec
        return dosDate to dosTime
    }

    private fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putU32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v and 0xFFL).toByte()
        b[off + 1] = ((v ushr 8) and 0xFFL).toByte()
        b[off + 2] = ((v ushr 16) and 0xFFL).toByte()
        b[off + 3] = ((v ushr 24) and 0xFFL).toByte()
    }

    private fun putU64(b: ByteArray, off: Int, v: Long) {
        putU32(b, off, v)
        putU32(b, off + 4, v ushr 32)
    }
}

