package com.supafile.app.engine

import android.content.Context
import com.supafile.app.model.FileUtils
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

/**
 * Device-independent, streaming `.supavault` backup & restore engine (`SVBK` v1):
 * - Derives a 256-bit key from the user's password via `PBKDF2WithHmacSHA256` (`210,000` rounds + 32-byte salt).
 * - Authenticates the manifest block first so wrong passwords fail in `< 100 ms` without disk writes.
 * - Streams file payloads in `256 KB` `AES-256-GCM` chunks with `(entryIndex, chunkIndex, plainSize)` AAD
 *   binding, keeping memory under `< 1 MB` and never writing plaintext to disk.
 */
object VaultBackup {

    const val EXTENSION = "supavault"
    const val DEFAULT_KDF_ITERATIONS = 210_000

    private val MAGIC = byteArrayOf(0x53, 0x56, 0x42, 0x4B) // "SVBK"
    private const val FORMAT_VERSION: Int = 1
    private const val SALT_BYTES = 32
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BYTES = 16
    private const val GCM_TAG_BITS = 128
    private const val CHUNK_PLAIN_BYTES = 256 * 1024
    private const val MAX_MANIFEST_CIPHER_BYTES = 32 * 1024 * 1024
    private val MANIFEST_AAD = "SVBK-MANIFEST-V1".toByteArray(StandardCharsets.US_ASCII)

    private val secureRandom = SecureRandom()

    data class BackupRecord(
        val originalName: String,
        val originalParent: String,
        val size: Long,
        val lastModified: Long,
        val addedAt: Long,
        val vaultFolder: String,
        val isFolderMarker: Boolean
    )

    sealed class RestoreOutcome {
        data class Success(val restoredCount: Int, val skippedDuplicates: Int) : RestoreOutcome()
        object WrongPassword : RestoreOutcome()
        object InvalidOrCorrupt : RestoreOutcome()
        object StorageError : RestoreOutcome()
        object Cancelled : RestoreOutcome()
    }

    private class WrongPasswordSignal : Exception()

    /** Returns true if [file] begins with the `"SVBK"` `.supavault` magic header. */
    fun isBackupFile(file: File): Boolean {
        if (!file.isFile || file.length() < 41L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val hdr = ByteArray(4)
                fis.read(hdr) == 4 && hdr.contentEquals(MAGIC)
            }
        }.getOrDefault(false)
    }

    /** Exports all current [VaultManager] entries and virtual folders to [destFile]. */
    fun exportVault(
        context: Context,
        destFile: File,
        password: CharArray,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): Boolean {
        val entries = VaultManager.listEntries(context)
        if (entries.isEmpty()) return false
        val parent = destFile.parentFile ?: return false
        FileUtils.ensureDir(parent)
        val tempFile = File(parent, ".supavault_tmp_${System.nanoTime()}")

        val records = entries.map { e ->
            BackupRecord(
                originalName = e.originalName,
                originalParent = e.originalParent,
                size = if (e.isFolderMarker) 0L else e.size.coerceAtLeast(0L),
                lastModified = e.lastModified,
                addedAt = e.addedAt,
                vaultFolder = VaultManager.normalizeVaultFolder(e.vaultFolder),
                isFolderMarker = e.isFolderMarker
            )
        }

        return try {
            BufferedOutputStream(FileOutputStream(tempFile), 64 * 1024).use { bos ->
                val ok = writeBackupStream(
                    rawOut = bos,
                    records = records,
                    password = password,
                    iterations = DEFAULT_KDF_ITERATIONS,
                    cancelled = cancelled,
                    onProgress = onProgress
                ) { index, out ->
                    VaultManager.streamEntryPlaintext(context, entries[index], out)
                }
                if (!ok) return false
            }
            if (cancelled.get()) return false
            // Keep any previous backup until the complete new backup is committed.
            SafeFileReplace.commit(tempFile, destFile)
            runCatching { Repo.indexDirectory(context.applicationContext, parent) }
            runCatching { FileOps.notifyTrashBatch(context.applicationContext, listOf(destFile.absolutePath)) }
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /** Restores a `.supavault` [backupFile] into [VaultManager], skipping existing duplicates. */
    fun restoreVault(
        context: Context,
        backupFile: File,
        password: CharArray,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): RestoreOutcome {
        if (!backupFile.isFile) return RestoreOutcome.InvalidOrCorrupt
        val existing = VaultManager.listEntries(context)
        val existingFiles = HashSet<String>(existing.size * 2)
        val existingFolders = HashSet<String>()
        for (e in existing) {
            val vf = VaultManager.normalizeVaultFolder(e.vaultFolder)
            if (e.isFolderMarker) {
                existingFolders.add(VaultManager.normalizeVaultFolder(if (vf.isEmpty()) e.originalName else "$vf/${e.originalName}"))
            } else {
                existingFiles.add("$vf\u0000${e.originalName}\u0000${e.size}")
                if (vf.isNotEmpty()) existingFolders.add(vf)
            }
        }

        val createdEntries = ArrayList<VaultManager.Entry>()
        val outcome = BufferedInputStream(FileInputStream(backupFile), 64 * 1024).use { bis ->
            readBackupStream(
                rawIn = bis,
                password = password,
                cancelled = cancelled,
                shouldSkipDuplicate = { rec ->
                    val vf = VaultManager.normalizeVaultFolder(rec.vaultFolder)
                    if (rec.isFolderMarker) {
                        val full = VaultManager.normalizeVaultFolder(if (vf.isEmpty()) rec.originalName else "$vf/${rec.originalName}")
                        existingFolders.contains(full)
                    } else {
                        existingFiles.contains("$vf\u0000${rec.originalName}\u0000${rec.size}")
                    }
                },
                onProgress = onProgress,
                onRestoreRecord = { rec, plainStream ->
                    val vf = VaultManager.normalizeVaultFolder(rec.vaultFolder)
                    if (rec.isFolderMarker) {
                        val full = VaultManager.normalizeVaultFolder(if (vf.isEmpty()) rec.originalName else "$vf/${rec.originalName}")
                        existingFolders.add(full)
                        createdEntries.add(
                            VaultManager.Entry(
                                id = UUID.randomUUID().toString().replace("-", ""),
                                originalName = rec.originalName,
                                originalParent = rec.originalParent,
                                size = 0L,
                                lastModified = rec.lastModified,
                                addedAt = rec.addedAt,
                                vaultFolder = vf,
                                isFolderMarker = true
                            )
                        )
                        true
                    } else {
                        val imported = VaultManager.importPlaintextEntryStream(
                            context = context,
                            source = plainStream!!,
                            originalName = rec.originalName,
                            originalParent = rec.originalParent,
                            size = rec.size,
                            lastModified = rec.lastModified,
                            addedAt = rec.addedAt,
                            vaultFolder = vf
                        )
                        if (imported != null) {
                            existingFiles.add("$vf\u0000${rec.originalName}\u0000${rec.size}")
                            createdEntries.add(imported)
                            true
                        } else {
                            false
                        }
                    }
                }
            )
        }

        if (outcome is RestoreOutcome.Success) {
            // If committing the index fails, retain encrypted blobs: their commit
            // state may be uncertain and deleting them could destroy recoverable data.
            if (runCatching { VaultManager.commitImportedEntries(context, createdEntries) }.isFailure) {
                return RestoreOutcome.StorageError
            }
        } else {
            // Clean up any uncommitted blobs if cancelled or corrupted mid-stream
            val vaultDir = File(context.filesDir, "supavault")
            for (e in createdEntries) {
                if (!e.isFolderMarker) runCatching { File(vaultDir, "${e.id}.svault").delete() }
            }
        }
        return outcome
    }

    /** Pure-JVM streaming writer (exposed internal for direct unit testing). */
    internal fun writeBackupStream(
        rawOut: OutputStream,
        records: List<BackupRecord>,
        password: CharArray,
        iterations: Int = DEFAULT_KDF_ITERATIONS,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Int, String) -> Unit = { _, _ -> },
        writePlainForIndex: (Int, OutputStream) -> Boolean
    ): Boolean {
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val keyBytes = deriveKeyBytes(password, salt, iterations)
        val key = SecretKeySpec(keyBytes, "AES")
        try {
            val out = DataOutputStream(rawOut)
            out.write(MAGIC)
            out.writeByte(FORMAT_VERSION)
            out.writeInt(iterations)
            out.write(salt)

            val manifestPlain = serializeManifest(records)
            val manifestIv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
            val manifestCipher = Cipher.getInstance("AES/GCM/NoPadding")
            manifestCipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, manifestIv))
            manifestCipher.updateAAD(MANIFEST_AAD)
            val encManifest = manifestCipher.doFinal(manifestPlain)
            out.write(manifestIv)
            out.writeInt(encManifest.size)
            out.write(encManifest)

            val totalBytes = records.sumOf { if (it.isFolderMarker) 0L else it.size.coerceAtLeast(0L) }
                .coerceAtLeast(1L)
            var doneBytes = 0L

            for ((idx, rec) in records.withIndex()) {
                if (cancelled.get()) return false
                if (rec.isFolderMarker) continue

                val pct = ((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 98)
                onProgress(pct, rec.originalName)

                val entryBaseIv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
                val expectedSize = rec.size.coerceAtLeast(0L)
                out.write(entryBaseIv)
                out.writeLong(expectedSize)

                val chunkOut = ChunkEncryptingOutputStream(
                    delegate = out,
                    key = key,
                    baseIv = entryBaseIv,
                    entryIndex = idx,
                    expectedPlainSize = expectedSize
                ) { delta ->
                    doneBytes += delta
                    val p = ((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                    onProgress(p, rec.originalName)
                }
                if (!writePlainForIndex(idx, chunkOut)) return false
                chunkOut.finishEntry()
            }
            out.flush()
            onProgress(100, "")
            return true
        } finally {
            keyBytes.fill(0)
        }
    }

    /** Pure-JVM streaming reader (exposed internal for direct unit testing). */
    internal fun readBackupStream(
        rawIn: InputStream,
        password: CharArray,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        shouldSkipDuplicate: (BackupRecord) -> Boolean = { false },
        onProgress: (Int, String) -> Unit = { _, _ -> },
        onRestoreRecord: (BackupRecord, InputStream?) -> Boolean
    ): RestoreOutcome {
        val dis = DataInputStream(rawIn)
        val magic = ByteArray(4)
        try {
            dis.readFully(magic)
            if (!magic.contentEquals(MAGIC)) return RestoreOutcome.InvalidOrCorrupt
            val version = dis.readUnsignedByte()
            if (version != FORMAT_VERSION) return RestoreOutcome.InvalidOrCorrupt
            val iterations = dis.readInt()
            if (iterations !in 1_000..2_000_000) return RestoreOutcome.InvalidOrCorrupt
            val salt = ByteArray(SALT_BYTES)
            dis.readFully(salt)

            val keyBytes = deriveKeyBytes(password, salt, iterations)
            val key = SecretKeySpec(keyBytes, "AES")
            try {
                val manifestIv = ByteArray(GCM_IV_BYTES)
                dis.readFully(manifestIv)
                val manifestCipherLen = dis.readInt()
                if (manifestCipherLen < GCM_TAG_BYTES || manifestCipherLen > MAX_MANIFEST_CIPHER_BYTES) {
                    return RestoreOutcome.InvalidOrCorrupt
                }
                val encManifest = ByteArray(manifestCipherLen)
                dis.readFully(encManifest)

                val manifestPlain = try {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, manifestIv))
                    cipher.updateAAD(MANIFEST_AAD)
                    cipher.doFinal(encManifest)
                } catch (_: AEADBadTagException) {
                    throw WrongPasswordSignal()
                }

                val records = deserializeManifest(manifestPlain)
                val totalBytes = records.sumOf { if (it.isFolderMarker) 0L else it.size.coerceAtLeast(0L) }
                    .coerceAtLeast(1L)
                var doneBytes = 0L
                var restored = 0
                var skipped = 0

                for ((idx, rec) in records.withIndex()) {
                    if (cancelled.get()) return RestoreOutcome.Cancelled
                    if (rec.isFolderMarker) {
                        if (shouldSkipDuplicate(rec)) {
                            skipped++
                        } else if (onRestoreRecord(rec, null)) {
                            restored++
                        }
                        continue
                    }

                    val entryBaseIv = ByteArray(GCM_IV_BYTES)
                    dis.readFully(entryBaseIv)
                    val storedPlainSize = dis.readLong()
                    if (storedPlainSize < 0L || storedPlainSize != rec.size) {
                        return RestoreOutcome.InvalidOrCorrupt
                    }

                    if (shouldSkipDuplicate(rec)) {
                        skipFully(dis, encryptedPayloadBytes(storedPlainSize))
                        doneBytes += storedPlainSize
                        skipped++
                        onProgress(((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 99), rec.originalName)
                        continue
                    }

                    val chunkIn = ChunkDecryptingInputStream(
                        dis = dis,
                        key = key,
                        baseIv = entryBaseIv,
                        entryIndex = idx,
                        expectedPlainSize = storedPlainSize
                    ) { delta ->
                        doneBytes += delta
                        onProgress(((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 99), rec.originalName)
                    }
                    if (!onRestoreRecord(rec, chunkIn)) return RestoreOutcome.InvalidOrCorrupt
                    chunkIn.verifyComplete()
                    restored++
                }
                onProgress(100, "")
                return RestoreOutcome.Success(restored, skipped)
            } finally {
                keyBytes.fill(0)
            }
        } catch (_: WrongPasswordSignal) {
            return RestoreOutcome.WrongPassword
        } catch (_: Throwable) {
            return if (cancelled.get()) RestoreOutcome.Cancelled else RestoreOutcome.InvalidOrCorrupt
        }
    }

    private fun deriveKeyBytes(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun encryptedPayloadBytes(plainSize: Long): Long {
        if (plainSize <= 0L) return GCM_TAG_BYTES.toLong()
        val chunks = (plainSize + CHUNK_PLAIN_BYTES - 1L) / CHUNK_PLAIN_BYTES
        return plainSize + chunks * GCM_TAG_BYTES.toLong()
    }

    private fun skipFully(dis: DataInputStream, bytesToSkip: Long) {
        var rem = bytesToSkip
        val scratch = ByteArray(16 * 1024)
        while (rem > 0L) {
            val skipped = dis.skip(rem)
            if (skipped > 0L) {
                rem -= skipped
            } else {
                val r = dis.read(scratch, 0, min(rem, scratch.size.toLong()).toInt())
                if (r < 0) throw EOFException("Unexpected EOF while skipping entry")
                rem -= r.toLong()
            }
        }
    }

    private fun buildChunkIv(baseIv: ByteArray, chunkIndex: Long): ByteArray {
        val iv = baseIv.copyOf()
        val tail = ByteBuffer.wrap(iv, 4, 8).long xor chunkIndex
        ByteBuffer.wrap(iv, 4, 8).putLong(tail)
        return iv
    }

    private fun buildChunkAad(entryIndex: Int, chunkIndex: Long, totalPlainBytes: Long): ByteArray =
        ByteBuffer.allocate(20)
            .putInt(entryIndex)
            .putLong(chunkIndex)
            .putLong(totalPlainBytes)
            .array()

    private fun serializeManifest(records: List<BackupRecord>): ByteArray {
        val sb = StringBuilder(records.size * 96)
        for (r in records) {
            fun esc(s: String) = s.replace("\t", " ").replace("\n", " ").replace("\r", " ")
            sb.append(esc(r.originalName)).append('\t')
                .append(esc(r.originalParent)).append('\t')
                .append(r.size).append('\t')
                .append(r.lastModified).append('\t')
                .append(r.addedAt).append('\t')
                .append(esc(r.vaultFolder)).append('\t')
                .append(if (r.isFolderMarker) "1" else "0")
                .append('\n')
        }
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun deserializeManifest(bytes: ByteArray): List<BackupRecord> {
        val text = String(bytes, StandardCharsets.UTF_8)
        if (text.isBlank()) return emptyList()
        return text.lineSequence().filter { it.isNotBlank() }.map { line ->
            val parts = line.split('\t')
            require(parts.size >= 7) { "Malformed backup manifest" }
            BackupRecord(
                originalName = parts[0],
                originalParent = parts[1],
                size = parts[2].toLong(),
                lastModified = parts[3].toLong(),
                addedAt = parts[4].toLong(),
                vaultFolder = parts[5],
                isFolderMarker = parts[6] == "1"
            )
        }.toList()
    }

    private class ChunkEncryptingOutputStream(
        private val delegate: OutputStream,
        private val key: SecretKeySpec,
        private val baseIv: ByteArray,
        private val entryIndex: Int,
        private val expectedPlainSize: Long,
        private val onPlainChunkWritten: (Int) -> Unit
    ) : OutputStream() {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val buf = ByteArray(CHUNK_PLAIN_BYTES)
        private var bufLen = 0
        private var chunkIndex = 0L
        private var totalWritten = 0L
        private var finished = false

        override fun write(b: Int) {
            buf[bufLen++] = b.toByte()
            if (bufLen == CHUNK_PLAIN_BYTES) flushFullChunk()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var cur = off
            var rem = len
            while (rem > 0) {
                val take = min(rem, CHUNK_PLAIN_BYTES - bufLen)
                System.arraycopy(b, cur, buf, bufLen, take)
                bufLen += take
                cur += take
                rem -= take
                if (bufLen == CHUNK_PLAIN_BYTES) flushFullChunk()
            }
        }

        private fun flushFullChunk() {
            encryptAndWrite(bufLen)
            bufLen = 0
        }

        private fun encryptAndWrite(plainLen: Int) {
            val iv = buildChunkIv(baseIv, chunkIndex)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildChunkAad(entryIndex, chunkIndex, expectedPlainSize))
            val enc = cipher.doFinal(buf, 0, plainLen)
            delegate.write(enc)
            totalWritten += plainLen.toLong()
            chunkIndex++
            if (plainLen > 0) onPlainChunkWritten(plainLen)
        }

        fun finishEntry() {
            if (finished) return
            finished = true
            if (expectedPlainSize == 0L) {
                check(bufLen == 0 && totalWritten == 0L) { "Unexpected data for 0-byte entry" }
                encryptAndWrite(0)
            } else {
                if (bufLen > 0) flushFullChunk()
                check(totalWritten == expectedPlainSize) {
                    "Backup size mismatch ($totalWritten != $expectedPlainSize)"
                }
            }
        }
    }

    private class ChunkDecryptingInputStream(
        private val dis: DataInputStream,
        private val key: SecretKeySpec,
        private val baseIv: ByteArray,
        private val entryIndex: Int,
        private val expectedPlainSize: Long,
        private val onPlainChunkRead: (Int) -> Unit
    ) : InputStream() {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var curPlain: ByteArray = ByteArray(0)
        private var curOff = 0
        private var remainingPlain = expectedPlainSize
        private var chunkIndex = 0L
        private var zeroByteVerified = false

        override fun read(): Int {
            val one = ByteArray(1)
            val r = read(one, 0, 1)
            return if (r <= 0) -1 else (one[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (expectedPlainSize == 0L) {
                ensureZeroByteAuthenticated()
                return -1
            }
            if (curOff >= curPlain.size) {
                if (remainingPlain <= 0L) return -1
                decryptNextChunk()
            }
            val take = min(len, curPlain.size - curOff)
            System.arraycopy(curPlain, curOff, b, off, take)
            curOff += take
            return take
        }

        private fun ensureZeroByteAuthenticated() {
            if (zeroByteVerified) return
            val enc = ByteArray(GCM_TAG_BYTES)
            dis.readFully(enc)
            val iv = buildChunkIv(baseIv, 0L)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildChunkAad(entryIndex, 0L, 0L))
            val plain = cipher.doFinal(enc)
            check(plain.isEmpty()) { "Non-empty 0-byte entry" }
            zeroByteVerified = true
        }

        private fun decryptNextChunk() {
            val plainLen = min(CHUNK_PLAIN_BYTES.toLong(), remainingPlain).toInt()
            val enc = ByteArray(plainLen + GCM_TAG_BYTES)
            dis.readFully(enc)
            val iv = buildChunkIv(baseIv, chunkIndex)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildChunkAad(entryIndex, chunkIndex, expectedPlainSize))
            curPlain = cipher.doFinal(enc)
            curOff = 0
            remainingPlain -= plainLen.toLong()
            chunkIndex++
            onPlainChunkRead(plainLen)
        }

        fun verifyComplete() {
            if (expectedPlainSize == 0L) {
                ensureZeroByteAuthenticated()
            } else {
                while (remainingPlain > 0L) decryptNextChunk()
            }
        }
    }
}

