package com.supafile.app.engine

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * ZIP Central Directory reader and decryptor supporting UTF-8/Unicode/IBM437 names,
 * ZIP64, PKWARE ZipCrypto, and WinZip AE-1/AE-2 AES-128/192/256 with CRC/HMAC verification.
 */
object ZipDecrypt {

    class PasswordRequiredException : ZipException("Password required")
    class WrongPasswordException : ZipException("Incorrect password")
    class OutOfSpaceException : IOException("Not enough storage space")
    class ZipBombException : ZipException("Suspicious compression ratio blocked")

    data class CdEntry(
        val name: String,
        val gpFlags: Int,
        val method: Int,
        val dosTime: Int,
        val dosDate: Int,
        val lastModified: Long,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val isDir: Boolean,
        val encrypted: Boolean,
        val aesVendorVersion: Int,
        val aesStrength: Int,
        val aesActualMethod: Int
    )

    private val CRC_TABLE = IntArray(256).also { table ->
        for (n in 0 until 256) {
            var c = n
            for (k in 0 until 8) {
                c = if ((c and 1) != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1)
            }
            table[n] = c
        }
    }

    // Exact IBM437 high-half (0x80..0xFF) table so legacy Windows/DOS ZIP filenames
    // decode cleanly on every Android ROM without relying on optional ICU charsets.
    private val CP437_HIGH = charArrayOf(
        '\u00C7', '\u00FC', '\u00E9', '\u00E2', '\u00E4', '\u00E0', '\u00E5', '\u00E7',
        '\u00EA', '\u00EB', '\u00E8', '\u00EF', '\u00EE', '\u00EC', '\u00C4', '\u00C5',
        '\u00C9', '\u00E6', '\u00C6', '\u00F4', '\u00F6', '\u00F2', '\u00FB', '\u00F9',
        '\u00FF', '\u00D6', '\u00DC', '\u00A2', '\u00A3', '\u00A5', '\u20A7', '\u0192',
        '\u00E1', '\u00ED', '\u00F3', '\u00FA', '\u00F1', '\u00D1', '\u00AA', '\u00BA',
        '\u00BF', '\u2310', '\u00AC', '\u00BD', '\u00BC', '\u00A1', '\u00AB', '\u00BB',
        '\u2591', '\u2592', '\u2593', '\u2502', '\u2524', '\u2561', '\u2562', '\u2556',
        '\u2555', '\u2563', '\u2551', '\u2557', '\u255D', '\u255C', '\u255B', '\u2510',
        '\u2514', '\u2534', '\u252C', '\u251C', '\u2500', '\u253C', '\u255E', '\u255F',
        '\u255A', '\u2554', '\u2569', '\u2566', '\u2560', '\u2550', '\u256C', '\u2567',
        '\u2568', '\u2564', '\u2565', '\u2559', '\u2558', '\u2552', '\u2553', '\u256B',
        '\u256A', '\u2518', '\u250C', '\u2588', '\u2584', '\u258C', '\u2590', '\u2580',
        '\u03B1', '\u00DF', '\u0393', '\u03C0', '\u03A3', '\u03C3', '\u00B5', '\u03C4',
        '\u03A6', '\u0398', '\u03A9', '\u03B4', '\u221E', '\u03C6', '\u03B5', '\u2229',
        '\u2261', '\u00B1', '\u2265', '\u2264', '\u2320', '\u2321', '\u00F7', '\u2248',
        '\u00B0', '\u2219', '\u00B7', '\u221A', '\u207F', '\u00B2', '\u25A0', '\u00A0'
    )

    fun readCentralDirectory(file: File): List<CdEntry> {
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 22L) throw ZipException("Archive is too small or truncated")

            val tailLen = minOf(fileLen, 65557L).toInt()
            val tail = ByteArray(tailLen)
            raf.seek(fileLen - tailLen)
            raf.readFully(tail)

            var eocdPos = -1
            for (i in tailLen - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() &&
                    tail[i + 1] == 0x4B.toByte() &&
                    tail[i + 2] == 0x05.toByte() &&
                    tail[i + 3] == 0x06.toByte()
                ) {
                    val commentLen = u16(tail, i + 20)
                    if (i + 22 + commentLen <= tailLen) {
                        eocdPos = i
                        break
                    }
                }
            }
            if (eocdPos < 0) throw ZipException("Corrupt ZIP central directory")

            var cdSize = u32(tail, eocdPos + 12)
            var cdOffset = u32(tail, eocdPos + 16)
            val totalEntriesHint = u16(tail, eocdPos + 10)

            // Check ZIP64 EOCD Locator immediately preceding EOCD when 32-bit fields overflow
            val absEocdOffset = (fileLen - tailLen) + eocdPos
            if ((cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || totalEntriesHint == 0xFFFF) &&
                absEocdOffset >= 20L
            ) {
                val loc = ByteArray(20)
                raf.seek(absEocdOffset - 20L)
                raf.readFully(loc)
                if (loc[0] == 0x50.toByte() && loc[1] == 0x4B.toByte() &&
                    loc[2] == 0x06.toByte() && loc[3] == 0x07.toByte()
                ) {
                    val zip64Offset = u64(loc, 8)
                    if (zip64Offset in 0 until fileLen - 56) {
                        val z64 = ByteArray(56)
                        raf.seek(zip64Offset)
                        raf.readFully(z64)
                        if (z64[0] == 0x50.toByte() && z64[1] == 0x4B.toByte() &&
                            z64[2] == 0x06.toByte() && z64[3] == 0x06.toByte()
                        ) {
                            cdSize = u64(z64, 40)
                            cdOffset = u64(z64, 48)
                        }
                    }
                }
            }

            if (cdOffset < 0L || cdOffset > fileLen) {
                throw ZipException("Invalid central directory offset")
            }

            val entries = ArrayList<CdEntry>(totalEntriesHint.coerceIn(16, 65536))
            raf.seek(cdOffset)
            val cdEnd = (cdOffset + cdSize).coerceAtMost(fileLen)
            val hdr = ByteArray(46)

            while (raf.filePointer + 46L <= cdEnd) {
                raf.readFully(hdr)
                if (hdr[0] != 0x50.toByte() || hdr[1] != 0x4B.toByte() ||
                    hdr[2] != 0x01.toByte() || hdr[3] != 0x02.toByte()
                ) {
                    break
                }

                val gpFlags = u16(hdr, 8)
                val method = u16(hdr, 10)
                val dosTime = u16(hdr, 12)
                val dosDate = u16(hdr, 14)
                val crc32 = u32(hdr, 16)
                var compSize = u32(hdr, 20)
                var uncompSize = u32(hdr, 24)
                val nameLen = u16(hdr, 28)
                val extraLen = u16(hdr, 30)
                val commentLen = u16(hdr, 32)
                val externalAttr = u32(hdr, 38)
                var localOffset = u32(hdr, 42)

                val nameBytes = ByteArray(nameLen)
                if (nameLen > 0) raf.readFully(nameBytes)

                val extra = if (extraLen > 0) ByteArray(extraLen).also { raf.readFully(it) } else null
                if (commentLen > 0) raf.skipBytes(commentLen)

                var aesVendor = 2
                var aesStrength = 3
                var aesActualMethod = method
                var unicodePathOverride: String? = null

                if (extra != null) {
                    var pos = 0
                    while (pos + 4 <= extra.size) {
                        val tag = u16(extra, pos)
                        val sz = u16(extra, pos + 2)
                        val dataStart = pos + 4
                        if (dataStart + sz > extra.size) break
                        when (tag) {
                            0x0001 -> { // ZIP64 extended information
                                var cur = dataStart
                                if (uncompSize == 0xFFFFFFFFL && cur + 8 <= dataStart + sz) {
                                    uncompSize = u64(extra, cur); cur += 8
                                }
                                if (compSize == 0xFFFFFFFFL && cur + 8 <= dataStart + sz) {
                                    compSize = u64(extra, cur); cur += 8
                                }
                                if (localOffset == 0xFFFFFFFFL && cur + 8 <= dataStart + sz) {
                                    localOffset = u64(extra, cur)
                                }
                            }
                            0x7075 -> { // Info-ZIP Unicode Path extra field
                                if (sz > 5 && extra[dataStart].toInt() == 1) {
                                    val expectedNameCrc = u32(extra, dataStart + 1)
                                    val nameCrc = CRC32().apply { update(nameBytes) }.value
                                    if (nameCrc == expectedNameCrc) {
                                        unicodePathOverride = String(
                                            extra,
                                            dataStart + 5,
                                            sz - 5,
                                            Charsets.UTF_8
                                        )
                                    }
                                }
                            }
                            0x9901 -> { // WinZip AES extra field
                                if (sz >= 7) {
                                    aesVendor = u16(extra, dataStart)
                                    aesStrength = extra[dataStart + 4].toInt() and 0xFF
                                    aesActualMethod = u16(extra, dataStart + 5)
                                }
                            }
                        }
                        pos = dataStart + sz
                    }
                }

                val name = unicodePathOverride ?: decodeFileName(nameBytes, (gpFlags and 0x800) != 0)
                val isDir = name.endsWith("/") || name.endsWith("\\") || ((externalAttr and 0x10L) != 0L && uncompSize == 0L)
                val encrypted = (gpFlags and 0x01) != 0 || method == 99
                val mtime = dosToEpochMs(dosDate, dosTime, file.lastModified())

                entries.add(
                    CdEntry(
                        name = if (isDir && !name.endsWith("/")) "$name/" else name,
                        gpFlags = gpFlags,
                        method = method,
                        dosTime = dosTime,
                        dosDate = dosDate,
                        lastModified = mtime,
                        crc32 = crc32,
                        compressedSize = compSize.coerceAtLeast(0L),
                        uncompressedSize = uncompSize.coerceAtLeast(0L),
                        localHeaderOffset = localOffset,
                        isDir = isDir,
                        encrypted = encrypted,
                        aesVendorVersion = aesVendor,
                        aesStrength = aesStrength,
                        aesActualMethod = aesActualMethod
                    )
                )
            }
            return entries
        }
    }

    /**
     * Streams a single [entry] from [raf] into [out], handling unencrypted,
     * PKWARE ZipCrypto, and WinZip AES-128/192/256 entries, plus live cancellation,
     * free-space / Zip-Bomb enforcement, and CRC32 / HMAC-SHA1 verification.
     *
     * @return false if cancelled mid-stream, true on verified completion.
     */
    fun extractEntry(
        raf: RandomAccessFile,
        entry: CdEntry,
        out: OutputStream,
        password: CharArray? = null,
        cancelled: AtomicBoolean? = null,
        maxRemainingBytes: Long = Long.MAX_VALUE,
        archiveTotalBytes: Long = 0L,
        onChunk: ((Int) -> Unit)? = null
    ): Boolean {
        if (entry.isDir) return true
        if (entry.encrypted && (password == null || password.isEmpty())) {
            throw PasswordRequiredException()
        }

        raf.seek(entry.localHeaderOffset)
        val lfh = ByteArray(30)
        raf.readFully(lfh)
        if (lfh[0] != 0x50.toByte() || lfh[1] != 0x4B.toByte() ||
            lfh[2] != 0x03.toByte() || lfh[3] != 0x04.toByte()
        ) {
            throw ZipException("Invalid local header for ${entry.name}")
        }

        val lfhNameLen = u16(lfh, 26)
        val lfhExtraLen = u16(lfh, 28)
        if (lfhNameLen > 0) raf.skipBytes(lfhNameLen)

        var aesVendor = entry.aesVendorVersion
        var aesStrength = entry.aesStrength
        var actualMethod = if (entry.method == 99) entry.aesActualMethod else entry.method

        if (lfhExtraLen > 0) {
            val lfhExtra = ByteArray(lfhExtraLen)
            raf.readFully(lfhExtra)
            if (entry.method == 99) {
                var pos = 0
                while (pos + 4 <= lfhExtra.size) {
                    val tag = u16(lfhExtra, pos)
                    val sz = u16(lfhExtra, pos + 2)
                    if (tag == 0x9901 && pos + 4 + sz <= lfhExtra.size && sz >= 7) {
                        aesVendor = u16(lfhExtra, pos + 4)
                        aesStrength = lfhExtra[pos + 8].toInt() and 0xFF
                        actualMethod = u16(lfhExtra, pos + 9)
                        break
                    }
                    pos += 4 + sz
                }
            }
        }

        return when {
            entry.method == 99 -> extractWinZipAes(
                raf = raf,
                entry = entry,
                password = password ?: throw PasswordRequiredException(),
                aesVendor = aesVendor,
                aesStrength = aesStrength,
                actualMethod = actualMethod,
                out = out,
                cancelled = cancelled,
                maxRemainingBytes = maxRemainingBytes,
                archiveTotalBytes = archiveTotalBytes,
                onChunk = onChunk
            )
            entry.encrypted -> extractZipCrypto(
                raf = raf,
                entry = entry,
                password = password ?: throw PasswordRequiredException(),
                actualMethod = actualMethod,
                out = out,
                cancelled = cancelled,
                maxRemainingBytes = maxRemainingBytes,
                archiveTotalBytes = archiveTotalBytes,
                onChunk = onChunk
            )
            else -> {
                val rawBounded = RafBoundedInputStream(raf, entry.compressedSize)
                pumpDecompressed(
                    compressedStream = rawBounded,
                    actualMethod = actualMethod,
                    expectedUncompressed = entry.uncompressedSize,
                    expectedCrc = entry.crc32,
                    verifyCrc = true,
                    encrypted = false,
                    out = out,
                    cancelled = cancelled,
                    maxRemainingBytes = maxRemainingBytes,
                    archiveTotalBytes = archiveTotalBytes,
                    onChunk = onChunk
                )
            }
        }
    }

    private fun extractZipCrypto(
        raf: RandomAccessFile,
        entry: CdEntry,
        password: CharArray,
        actualMethod: Int,
        out: OutputStream,
        cancelled: AtomicBoolean?,
        maxRemainingBytes: Long,
        archiveTotalBytes: Long,
        onChunk: ((Int) -> Unit)?
    ): Boolean {
        if (entry.compressedSize < 12L) throw WrongPasswordException()
        val payloadStart = raf.filePointer
        val encHeader = ByteArray(12)
        raf.readFully(encHeader)

        val expectedCrcCheck = ((entry.crc32 ushr 24) and 0xFFL).toInt()
        val expectedTimeCheck = (entry.dosTime ushr 8) and 0xFF
        val hasDataDesc = (entry.gpFlags and 0x08) != 0

        val candidates = ArrayList<ByteArray>(2)
        val utf8Bytes = String(password).toByteArray(Charsets.UTF_8)
        candidates.add(utf8Bytes)
        val latinBytes = String(password).toByteArray(Charsets.ISO_8859_1)
        if (!latinBytes.contentEquals(utf8Bytes)) candidates.add(latinBytes)

        var chosenCipher: ZipCryptoState? = null
        val primaryExpected = if (hasDataDesc) expectedTimeCheck else expectedCrcCheck
        val secondaryExpected = if (hasDataDesc) expectedCrcCheck else expectedTimeCheck
        for (targetCheck in intArrayOf(primaryExpected, secondaryExpected)) {
            if (chosenCipher != null) break
            for (pwBytes in candidates) {
                val state = ZipCryptoState(pwBytes)
                var checkByte = 0
                for (i in 0 until 12) {
                    val plain = (encHeader[i].toInt() and 0xFF) xor state.decryptByte()
                    state.updateKeys(plain)
                    if (i == 11) checkByte = plain
                }
                if (checkByte == targetCheck) {
                    chosenCipher = state
                    break
                }
            }
        }
        val cipherState = chosenCipher ?: throw WrongPasswordException()

        raf.seek(payloadStart + 12L)
        val bounded = RafBoundedInputStream(raf, entry.compressedSize - 12L)
        val decryptedStream = object : InputStream() {
            override fun read(): Int {
                val b = bounded.read()
                if (b < 0) return -1
                val plain = (b and 0xFF) xor cipherState.decryptByte()
                cipherState.updateKeys(plain)
                return plain
            }

            override fun read(buf: ByteArray, off: Int, len: Int): Int {
                val n = bounded.read(buf, off, len)
                if (n <= 0) return n
                for (i in off until off + n) {
                    val plain = (buf[i].toInt() and 0xFF) xor cipherState.decryptByte()
                    cipherState.updateKeys(plain)
                    buf[i] = plain.toByte()
                }
                return n
            }
        }

        return try {
            pumpDecompressed(
                compressedStream = decryptedStream,
                actualMethod = actualMethod,
                expectedUncompressed = entry.uncompressedSize,
                expectedCrc = entry.crc32,
                verifyCrc = true,
                encrypted = true,
                out = out,
                cancelled = cancelled,
                maxRemainingBytes = maxRemainingBytes,
                archiveTotalBytes = archiveTotalBytes,
                onChunk = onChunk
            )
        } catch (w: WrongPasswordException) {
            throw w
        } catch (z: ZipException) {
            // Invalid deflate stream after header byte collision -> wrong password
            throw WrongPasswordException()
        }
    }

    private fun extractWinZipAes(
        raf: RandomAccessFile,
        entry: CdEntry,
        password: CharArray,
        aesVendor: Int,
        aesStrength: Int,
        actualMethod: Int,
        out: OutputStream,
        cancelled: AtomicBoolean?,
        maxRemainingBytes: Long,
        archiveTotalBytes: Long,
        onChunk: ((Int) -> Unit)?
    ): Boolean {
        val keyLen = when (aesStrength) {
            1 -> 16
            2 -> 24
            else -> 32
        }
        val saltLen = keyLen / 2
        val overhead = saltLen + 2 + 10
        if (entry.compressedSize < overhead) throw ZipException("Truncated AES entry: ${entry.name}")

        val salt = ByteArray(saltLen)
        raf.readFully(salt)
        val verify = ByteArray(2)
        raf.readFully(verify)

        val derivedBits = (2 * keyLen + 2) * 8
        val spec = PBEKeySpec(password, salt, 1000, derivedBits)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        spec.clearPassword()

        val v0 = derived[2 * keyLen]
        val v1 = derived[2 * keyLen + 1]
        if (verify[0] != v0 || verify[1] != v1) {
            throw WrongPasswordException()
        }

        val aesKey = SecretKeySpec(derived, 0, keyLen, "AES")
        val hmacKey = SecretKeySpec(derived, keyLen, keyLen, "HmacSHA1")
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, aesKey)
        }
        val mac = Mac.getInstance("HmacSHA1").apply {
            init(hmacKey)
        }

        val cipherPayloadLen = entry.compressedSize - overhead
        val rawCipher = RafBoundedInputStream(raf, cipherPayloadLen)

        // WinZip AES uses a 16-byte LITTLE-ENDIAN block counter starting at 1
        val counterBlock = ByteArray(16).apply { this[0] = 1 }
        val keystream = ByteArray(16)
        var ksPos = 16 // force generate on first byte

        fun nextKeystreamBlock() {
            ecb.doFinal(counterBlock, 0, 16, keystream, 0)
            for (i in 0 until 16) {
                val inc = (counterBlock[i].toInt() and 0xFF) + 1
                counterBlock[i] = inc.toByte()
                if ((inc and 0xFF) != 0) break
            }
            ksPos = 0
        }

        val aesPlainStream = object : InputStream() {
            private val one = ByteArray(1)
            override fun read(): Int {
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
            }

            override fun read(buf: ByteArray, off: Int, len: Int): Int {
                val n = rawCipher.read(buf, off, len)
                if (n <= 0) return n
                mac.update(buf, off, n)
                for (i in off until off + n) {
                    if (ksPos >= 16) nextKeystreamBlock()
                    buf[i] = ((buf[i].toInt() and 0xFF) xor (keystream[ksPos++].toInt() and 0xFF)).toByte()
                }
                return n
            }
        }

        val verifyCrc = (aesVendor == 1 && entry.crc32 != 0L)
        val ok = pumpDecompressed(
            compressedStream = aesPlainStream,
            actualMethod = actualMethod,
            expectedUncompressed = entry.uncompressedSize,
            expectedCrc = entry.crc32,
            verifyCrc = verifyCrc,
            encrypted = true,
            out = out,
            cancelled = cancelled,
            maxRemainingBytes = maxRemainingBytes,
            archiveTotalBytes = archiveTotalBytes,
            onChunk = onChunk
        )
        if (!ok) return false

        // Drain any trailing pad bytes in rawCipher (e.g. Deflate EOF before block end) so MAC covers exact payload
        val drain = ByteArray(256)
        while (true) {
            val r = rawCipher.read(drain)
            if (r <= 0) break
            mac.update(drain, 0, r)
        }

        val trailer = ByteArray(10)
        raf.readFully(trailer)
        val computed = mac.doFinal()
        for (i in 0 until 10) {
            if (computed[i] != trailer[i]) {
                throw ZipException("Corrupt encrypted data (HMAC mismatch) in ${entry.name}")
            }
        }
        return true
    }

    private val SHARED_INFLATER = object : ThreadLocal<Inflater>() {
        override fun initialValue(): Inflater = Inflater(true)
    }

    private val SHARED_IO_BUF = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(64 * 1024)
    }

    private fun pumpDecompressed(
        compressedStream: InputStream,
        actualMethod: Int,
        expectedUncompressed: Long,
        expectedCrc: Long,
        verifyCrc: Boolean,
        encrypted: Boolean,
        out: OutputStream,
        cancelled: AtomicBoolean?,
        maxRemainingBytes: Long,
        archiveTotalBytes: Long,
        onChunk: ((Int) -> Unit)?
    ): Boolean {
        val inflater = if (actualMethod == 8) {
            SHARED_INFLATER.get()!!.apply { reset() }
        } else null
        val source: InputStream = when (actualMethod) {
            0 -> compressedStream
            8 -> InflaterInputStream(compressedStream, inflater!!, 16 * 1024)
            else -> throw ZipException("Unsupported compression method ($actualMethod)")
        }

        val crc = if (verifyCrc) CRC32() else null
        val buf = SHARED_IO_BUF.get()!!
        var written = 0L

        try {
            while (true) {
                if (cancelled?.get() == true) return false
                val n = try {
                    source.read(buf)
                } catch (eof: EOFException) {
                    if (expectedUncompressed == 0L && written == 0L) -1 else throw eof
                }
                if (n < 0) break
                if (n == 0) continue

                written += n
                if (written > maxRemainingBytes) {
                    throw OutOfSpaceException()
                }
                // Guard against deceptive Zip-Bombs where header declared tiny size
                // while payload inflates > 256 MB at > 300:1 ratio
                if (archiveTotalBytes > 0L &&
                    written > 256L * 1024L * 1024L &&
                    expectedUncompressed in 0L until (written / 4L) &&
                    written / archiveTotalBytes.coerceAtLeast(1L) > 300L
                ) {
                    throw ZipBombException()
                }

                crc?.update(buf, 0, n)
                out.write(buf, 0, n)
                onChunk?.invoke(n)
            }
        } finally {
            inflater?.reset()
        }

        if (verifyCrc && crc != null) {
            val actual = crc.value and 0xFFFFFFFFL
            val expected = expectedCrc and 0xFFFFFFFFL
            if (actual != expected) {
                if (encrypted) throw WrongPasswordException()
                throw ZipException("CRC mismatch (corrupt archive entry)")
            }
        }
        return true
    }

    private class ZipCryptoState(password: ByteArray) {
        private var k0 = 0x12345678
        private var k1 = 0x23456789
        private var k2 = 0x34567890

        init {
            for (b in password) {
                updateKeys(b.toInt() and 0xFF)
            }
        }

        fun updateKeys(byteVal: Int) {
            k0 = crcStep(k0, byteVal)
            k1 = (k1 + (k0 and 0xFF)) * 134775813 + 1
            k2 = crcStep(k2, (k1 ushr 24) and 0xFF)
        }

        fun decryptByte(): Int {
            val temp = (k2 and 0xFFFF) or 2
            return ((temp * (temp xor 1)) ushr 8) and 0xFF
        }

        private fun crcStep(crc: Int, b: Int): Int =
            (crc ushr 8) xor CRC_TABLE[(crc xor (b and 0xFF)) and 0xFF]
    }

    private class RafBoundedInputStream(
        private val raf: RandomAccessFile,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = raf.read()
            if (b < 0) return -1
            remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = raf.read(b, off, toRead)
            if (n <= 0) return -1
            remaining -= n
            return n
        }
    }

    private fun decodeFileName(bytes: ByteArray, utf8Flag: Boolean): String {
        if (bytes.isEmpty()) return ""
        if (utf8Flag || isValidUtf8(bytes)) {
            return String(bytes, Charsets.UTF_8)
        }
        val chars = CharArray(bytes.size)
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            chars[i] = if (b < 0x80) b.toChar() else CP437_HIGH[b - 0x80]
        }
        return String(chars)
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        var i = 0
        val n = bytes.size
        while (i < n) {
            val b0 = bytes[i].toInt() and 0xFF
            when {
                b0 < 0x80 -> i++
                b0 in 0xC2..0xDF -> {
                    if (i + 1 >= n) return false
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80) return false
                    i += 2
                }
                b0 in 0xE0..0xEF -> {
                    if (i + 2 >= n) return false
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80) return false
                    if (b0 == 0xE0 && b1 < 0xA0) return false
                    if (b0 == 0xED && b1 >= 0xA0) return false
                    i += 3
                }
                b0 in 0xF0..0xF4 -> {
                    if (i + 3 >= n) return false
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    val b3 = bytes[i + 3].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                    if (b0 == 0xF0 && b1 < 0x90) return false
                    if (b0 == 0xF4 && b1 >= 0x90) return false
                    i += 4
                }
                else -> return false
            }
        }
        return true
    }

    private fun dosToEpochMs(dosDate: Int, dosTime: Int, fallback: Long): Long {
        if (dosDate == 0 && dosTime == 0) return fallback
        return try {
            val year = ((dosDate ushr 9) and 0x7F) + 1980
            val month = ((dosDate ushr 5) and 0x0F) - 1
            val day = dosDate and 0x1F
            val hour = (dosTime ushr 11) and 0x1F
            val min = (dosTime ushr 5) and 0x3F
            val sec = (dosTime and 0x1F) * 2
            Calendar.getInstance().apply {
                set(year, month.coerceIn(0, 11), day.coerceIn(1, 31), hour, min, sec)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        } catch (e: Exception) {
            fallback
        }
    }

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    private fun u64(b: ByteArray, off: Int): Long =
        u32(b, off) or (u32(b, off + 4) shl 32)
}

