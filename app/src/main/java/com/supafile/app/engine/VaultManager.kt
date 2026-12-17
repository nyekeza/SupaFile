package com.supafile.app.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.LruCache
import android.util.Size
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

/**
 * Android Keystore AES-256-GCM private vault (`SV2` chunked envelope) with virtual folders,
 * encrypted thumbnails, zero-disk media streaming, and MediaStore cleanup.
 */
object VaultManager {

    private const val KEY_ALIAS = "supafile_vault_master_v1"
    private const val VAULT_DIR = "vault"
    private const val LEGACY_INDEX_FILE = "vault_manifest.bin"
    private const val INDEX_FILE_V2 = "vault_manifest_v2.bin"
    private const val TEMP_OPEN_DIR = "vault_open"

    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = 16
    private const val CHUNK_PLAIN_BYTES = 256 * 1024 // 256 KB

    @Volatile
    var launchingInternalVaultViewer: Boolean = false

    data class Entry(
        val id: String,
        val originalName: String,
        val originalParent: String,
        val size: Long,
        val lastModified: Long,
        val addedAt: Long,
        val vaultFolder: String = "",
        val isFolderMarker: Boolean = false
    ) {
        val extension: String get() = if (isFolderMarker) "" else FileItem.extensionOf(originalName)

        fun category(): Category {
            if (isFolderMarker) return Category.OTHERS
            val fake = FileItem(
                name = originalName,
                path = originalName,
                isDirectory = false,
                size = size,
                lastModified = lastModified,
                extension = extension
            )
            return FileUtils.categoryOf(fake)
        }
    }

    /** Virtual folder summary synthesized for Vault folder navigation. */
    data class VirtualFolder(
        val name: String,
        val fullVaultPath: String,
        val itemCount: Int,
        val totalBytes: Long,
        val latestAddedAt: Long
    )

    @Volatile
    private var cachedEntries: List<Entry>? = null

    /** Zero-I/O instant read of the warm Vault manifest for Frame-0 rendering. */
    fun peekEntries(): List<Entry>? = cachedEntries

    private val thumbRamCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    fun clearThumbMemoryCache() {
        synchronized(thumbRamCache) {
            thumbRamCache.evictAll()
        }
    }

    fun peekThumbFromRam(id: String): Bitmap? = synchronized(thumbRamCache) {
        thumbRamCache.get(id)?.takeIf { !it.isRecycled }
    }

    private fun putThumbInRam(id: String, bmp: Bitmap) {
        synchronized(thumbRamCache) {
            thumbRamCache.put(id, bmp)
        }
    }

    fun normalizeVaultFolder(raw: String): String =
        raw.replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")

    private fun vaultRoot(context: Context): File =
        File(context.filesDir, VAULT_DIR).also { if (!it.exists()) it.mkdirs() }

    private fun blobFile(context: Context, id: String): File =
        File(vaultRoot(context), "$id.svault")

    private fun thumbFile(context: Context, id: String): File =
        File(vaultRoot(context), "$id.sthumb")

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    // =========================================================================
    // Manifest persistence (v2 with automatic transparent migration from v1)
    // =========================================================================

    fun listEntries(context: Context): List<Entry> {
        cachedEntries?.let { return it }
        return synchronized(this) {
            cachedEntries?.let { return@synchronized it }
            val loaded = runCatching {
                val root = vaultRoot(context)
                val v2File = File(root, INDEX_FILE_V2)
                if (v2File.isFile && v2File.length() > GCM_IV_BYTES) {
                    return@runCatching parseManifestLines(String(decryptBytesFromFile(v2File), Charsets.UTF_8))
                }
                val v1File = File(root, LEGACY_INDEX_FILE)
                if (v1File.isFile && v1File.length() > GCM_IV_BYTES) {
                    val migrated = parseManifestLines(String(decryptBytesFromFile(v1File), Charsets.UTF_8))
                    saveEntries(context, migrated)
                    runCatching { v1File.delete() }
                    return@runCatching migrated
                }
                emptyList()
            }.getOrDefault(emptyList())
            cachedEntries = loaded
            loaded
        }
    }

    private fun parseManifestLines(text: String): List<Entry> =
        text.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val p = line.split('\t')
                if (p.size < 6) null
                else Entry(
                    id = p[0],
                    originalName = p[1],
                    originalParent = p[2],
                    size = p[3].toLongOrNull() ?: 0L,
                    lastModified = p[4].toLongOrNull() ?: 0L,
                    addedAt = p[5].toLongOrNull() ?: 0L,
                    vaultFolder = normalizeVaultFolder(p.getOrNull(6).orEmpty()),
                    isFolderMarker = p.getOrNull(7) == "1"
                )
            }
            .sortedByDescending { it.addedAt }
            .toList()

    @Synchronized
    private fun saveEntries(context: Context, entries: List<Entry>) {
        val sorted = entries.sortedByDescending { it.addedAt }
        val idxFile = File(vaultRoot(context), INDEX_FILE_V2)
        val serialized = sorted.joinToString("\n") { e ->
            val safeName = e.originalName.replace('\t', ' ').replace('\n', ' ')
            val safeParent = e.originalParent.replace('\t', ' ').replace('\n', ' ')
            val safeFolder = normalizeVaultFolder(e.vaultFolder).replace('\t', ' ')
            val marker = if (e.isFolderMarker) "1" else "0"
            "${e.id}\t$safeName\t$safeParent\t${e.size}\t${e.lastModified}\t${e.addedAt}\t$safeFolder\t$marker"
        }.toByteArray(Charsets.UTF_8)
        encryptBytesToFile(serialized, idxFile)
        // Publish only after the encrypted index has been safely written.
        cachedEntries = sorted
    }

    fun findEntry(context: Context, id: String): Entry? =
        (cachedEntries ?: listEntries(context)).firstOrNull { it.id == id }

    /**
     * Computes immediate child folders and files inside [currentVaultFolder]
     * (`""` = Vault root).
     */
    fun listFolderContents(
        allEntries: List<Entry>,
        currentVaultFolder: String
    ): Pair<List<VirtualFolder>, List<Entry>> {
        val cleanCur = normalizeVaultFolder(currentVaultFolder)
        val prefix = if (cleanCur.isEmpty()) "" else "$cleanCur/"

        data class Acc(
            var count: Int = 0,
            var bytes: Long = 0L,
            var latest: Long = 0L
        )
        val folderMap = LinkedHashMap<String, Acc>()
        val directFiles = ArrayList<Entry>()

        for (e in allEntries) {
            if (e.isFolderMarker) {
                val folderPath = normalizeVaultFolder(
                    if (e.vaultFolder.isEmpty()) e.originalName else "${e.vaultFolder}/${e.originalName}"
                )
                if (cleanCur.isEmpty()) {
                    val childName = folderPath.substringBefore('/')
                    if (childName.isNotEmpty()) {
                        val acc = folderMap.getOrPut(childName) { Acc() }
                        if (e.addedAt > acc.latest) acc.latest = e.addedAt
                    }
                } else if (folderPath.startsWith(prefix)) {
                    val rem = folderPath.removePrefix(prefix)
                    val childName = rem.substringBefore('/')
                    if (childName.isNotEmpty()) {
                        val acc = folderMap.getOrPut(childName) { Acc() }
                        if (e.addedAt > acc.latest) acc.latest = e.addedAt
                    }
                }
                continue
            }

            val ef = normalizeVaultFolder(e.vaultFolder)
            if (ef == cleanCur) {
                directFiles.add(e)
            } else if (cleanCur.isEmpty() && ef.isNotEmpty()) {
                val childName = ef.substringBefore('/')
                val acc = folderMap.getOrPut(childName) { Acc() }
                acc.count++
                acc.bytes += e.size
                if (e.addedAt > acc.latest) acc.latest = e.addedAt
            } else if (cleanCur.isNotEmpty() && ef.startsWith(prefix)) {
                val rem = ef.removePrefix(prefix)
                val childName = rem.substringBefore('/')
                if (childName.isNotEmpty()) {
                    val acc = folderMap.getOrPut(childName) { Acc() }
                    acc.count++
                    acc.bytes += e.size
                    if (e.addedAt > acc.latest) acc.latest = e.addedAt
                }
            }
        }

        val folders = folderMap.map { (name, acc) ->
            val fullPath = if (cleanCur.isEmpty()) name else "$cleanCur/$name"
            VirtualFolder(
                name = name,
                fullVaultPath = fullPath,
                itemCount = acc.count,
                totalBytes = acc.bytes,
                latestAddedAt = acc.latest
            )
        }.sortedBy { it.name.lowercase(Locale.ROOT) }

        return folders to directFiles
    }

    // =========================================================================
    // Batch Move into SupaVault + In-Vault Text Save
    // =========================================================================

    data class StagedMoveItem(
        val stagedFile: File,
        val originalFile: File,
        val originalName: String,
        val originalParent: String,
        val wasRenamed: Boolean
    )

    /**
     * Stages items in-place via `.pending-svault-*` rename and removes them from [Repo]
     * so all file lists hide them immediately before background AES-GCM encryption runs.
     */
    fun stageInstantMoveToVault(context: Context, items: List<FileItem>): List<StagedMoveItem> {
        if (items.isEmpty()) return emptyList()
        val app = context.applicationContext
        val cachePrefix = app.cacheDir.absolutePath
        val filesPrefix = app.filesDir.absolutePath
        val downloadsFallback = android.os.Environment
            .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            .absolutePath
        val staged = ArrayList<StagedMoveItem>(items.size)
        val forgotten = ArrayList<String>(items.size)
        val token = UUID.randomUUID().toString().take(8)
        for ((idx, item) in items.withIndex()) {
            val orig = File(item.path)
            if (!orig.exists()) continue
            val parent = orig.parentFile
            val rawParentPath = parent?.absolutePath ?: FileUtils.internalRoot().absolutePath
            val restoreParentPath = if (
                rawParentPath.startsWith(cachePrefix) || rawParentPath.startsWith(filesPrefix)
            ) {
                downloadsFallback
            } else {
                rawParentPath
            }
            val origName = item.name.ifBlank { orig.name }
            val pendingTarget = if (parent != null) {
                File(parent, ".pending-svault-$token-$idx-${orig.name}")
            } else null
            val renamed = pendingTarget != null && runCatching { orig.renameTo(pendingTarget) }.getOrDefault(false)
            staged.add(
                StagedMoveItem(
                    stagedFile = if (renamed && pendingTarget != null) pendingTarget else orig,
                    originalFile = orig,
                    originalName = origName,
                    originalParent = restoreParentPath,
                    wasRenamed = renamed
                )
            )
            forgotten.add(orig.absolutePath)
        }
        if (forgotten.isNotEmpty()) {
            Repo.invalidateMemoryCaches()
            com.supafile.app.util.AppExecutors.io {
                Repo.forgetPaths(app, forgotten)
            }
        }
        return staged
    }

    private fun encryptSingleFileUncommitted(
        context: Context,
        source: File,
        originalName: String,
        originalParent: String,
        targetVaultFolder: String,
        addedAtBase: Long
    ): Entry? {
        if (!source.isFile || !source.canRead()) return null
        val id = UUID.randomUUID().toString().replace("-", "")
        val destBlob = blobFile(context, id)
        val totalSize = source.length().coerceAtLeast(0L)

        // Pre-generate encrypted thumbnail & populate RAM cache before deleting plaintext
        runCatching { generateAndSaveEncryptedThumb(context, id, source) }

        val ok = runCatching {
            FileInputStream(source).use { fis ->
                encryptStreamEnvelopeSv2(fis, totalSize, destBlob, getOrCreateKey())
            }
            true
        }.getOrDefault(false)

        if (!ok || !destBlob.isFile) {
            runCatching { destBlob.delete() }
            runCatching { thumbFile(context, id).delete() }
            synchronized(thumbRamCache) { thumbRamCache.remove(id) }
            return null
        }

        return Entry(
            id = id,
            originalName = originalName,
            originalParent = originalParent,
            size = totalSize,
            lastModified = source.lastModified(),
            addedAt = addedAtBase,
            vaultFolder = normalizeVaultFolder(targetVaultFolder),
            isFolderMarker = false
        )
    }

    /**
     * Commits a staged [stageInstantMoveToVault] batch in a single manifest write,
     * restoring any item back to its original path if encryption fails.
     */
    fun commitStagedMoveToVault(
        context: Context,
        stagedItems: List<StagedMoveItem>,
        targetVaultFolder: String = ""
    ): Int {
        if (stagedItems.isEmpty()) return 0
        val cleanBaseTarget = normalizeVaultFolder(targetVaultFolder)
        val createdEntries = ArrayList<Entry>(stagedItems.size)
        val mediaPurgePaths = ArrayList<String>(stagedItems.size)
        val touchedParents = LinkedHashSet<File>()
        val emptyDirsPostOrder = ArrayList<File>()
        var stamp = System.currentTimeMillis()

        for (st in stagedItems) {
            val src = st.stagedFile
            File(st.originalParent).takeIf { it.isDirectory }?.let { touchedParents.add(it) }
            if (src.isDirectory && src.canRead()) {
                val baseVaultFolder = normalizeVaultFolder(
                    if (cleanBaseTarget.isEmpty()) st.originalName else "$cleanBaseTarget/${st.originalName}"
                )
                val origDirAbs = st.originalFile.absolutePath.trimEnd('/')
                val stagedDirAbs = src.absolutePath.trimEnd('/')
                val folderFiles = ArrayList<Triple<File, String, String>>()
                fun walk(dir: File, vf: String) {
                    val children = dir.listFiles() ?: return
                    for (child in children) {
                        if (child.name.startsWith(".supafile")) continue
                        if (child.isDirectory) {
                            walk(child, normalizeVaultFolder("$vf/${child.name}"))
                            emptyDirsPostOrder.add(child)
                        } else if (child.isFile) {
                            val childParentStaged = child.parentFile?.absolutePath?.trimEnd('/').orEmpty()
                            val relSub = childParentStaged.removePrefix(stagedDirAbs).trimStart('/')
                            val trueParent = if (relSub.isEmpty()) origDirAbs else "$origDirAbs/$relSub"
                            folderFiles.add(Triple(child, vf, trueParent))
                        }
                    }
                }
                walk(src, baseVaultFolder)
                emptyDirsPostOrder.add(src)

                if (folderFiles.isEmpty()) {
                    createdEntries.add(
                        Entry(
                            id = UUID.randomUUID().toString().replace("-", ""),
                            originalName = st.originalName,
                            originalParent = st.originalParent,
                            size = 0L,
                            lastModified = src.lastModified(),
                            addedAt = stamp++,
                            vaultFolder = cleanBaseTarget,
                            isFolderMarker = true
                        )
                    )
                    runCatching { src.delete() }
                } else {
                    for ((f, vf, trueParent) in folderFiles) {
                        val origChildAbs = "$trueParent/${f.name}"
                        val entry = encryptSingleFileUncommitted(context, f, f.name, trueParent, vf, stamp++)
                        if (entry != null) {
                            createdEntries.add(entry)
                            runCatching { f.delete() }
                            mediaPurgePaths.add(origChildAbs)
                        }
                    }
                    // If any file inside a renamed directory failed to encrypt, restore remaining subtree
                    val remFiles = src.walkTopDown().any { it.isFile }
                    if (remFiles && st.wasRenamed && !st.originalFile.exists()) {
                        runCatching { src.renameTo(st.originalFile) }
                    }
                }
            } else if (src.isFile) {
                val entry = encryptSingleFileUncommitted(
                    context = context,
                    source = src,
                    originalName = st.originalName,
                    originalParent = st.originalParent,
                    targetVaultFolder = cleanBaseTarget,
                    addedAtBase = stamp++
                )
                if (entry != null) {
                    createdEntries.add(entry)
                    runCatching { src.delete() }
                    mediaPurgePaths.add(st.originalFile.absolutePath)
                } else if (st.wasRenamed && !st.originalFile.exists()) {
                    runCatching { src.renameTo(st.originalFile) }
                }
            }
        }

        if (createdEntries.isNotEmpty()) {
            synchronized(this) {
                val existing = listEntries(context)
                saveEntries(context, createdEntries.asReversed() + existing)
            }
        }

        for (d in emptyDirsPostOrder) {
            val rem = d.listFiles()
            if (rem != null && rem.isEmpty()) {
                runCatching { d.delete() }
            }
        }

        if (mediaPurgePaths.isNotEmpty()) {
            purgeFromMediaStore(context, mediaPurgePaths)
        }
        for (parent in touchedParents) {
            if (parent.isDirectory) {
                Repo.indexDirectory(context, parent)
            }
        }
        return createdEntries.size
    }

    // =========================================================================
    // Restore, Delete, Session Temp Open & Zero-Disk MediaDataSource Streaming
    // =========================================================================

    /**
     * Immediately detaches matching file IDs and virtual folders from [cachedEntries] in RAM
     * so SupaVault's UI updates on Frame 0 (0 ms) with zero wait.
     */
    @Synchronized
    fun detachEntriesOptimistic(
        fileIds: Set<String>,
        folderPaths: Set<String>
    ): Pair<List<Entry>, List<Entry>> {
        val normFolders = folderPaths.map { normalizeVaultFolder(it) }.filter { it.isNotEmpty() }
        val current = cachedEntries ?: return emptyList<Entry>() to emptyList()
        val removed = ArrayList<Entry>()
        val kept = ArrayList<Entry>(current.size)
        for (e in current) {
            if (matchesSelection(e, fileIds, normFolders)) {
                removed.add(e)
            } else {
                kept.add(e)
            }
        }
        cachedEntries = kept
        return removed to kept
    }

    private fun matchesSelection(
        e: Entry,
        fileIds: Set<String>,
        normFolders: List<String>
    ): Boolean {
        if (!e.isFolderMarker && fileIds.contains(e.id)) return true
        if (normFolders.isEmpty()) return false
        val pathToCheck = if (e.isFolderMarker) {
            normalizeVaultFolder(
                if (e.vaultFolder.isEmpty()) e.originalName else "${e.vaultFolder}/${e.originalName}"
            )
        } else {
            normalizeVaultFolder(e.vaultFolder)
        }
        return normFolders.any { nf -> pathToCheck == nf || pathToCheck.startsWith("$nf/") }
    }

    /**
     * High-speed batch restore:
     *  - Persists the updated manifest ONCE (instead of N times)
     *  - Decrypts blobs outside `@Synchronized` using buffered streams so UI reads never stall
     *  - Indexes each unique destination folder ONCE at the end
     */
    fun restoreBatch(
        context: Context,
        preDetached: List<Entry>,
        fileIds: Set<String>,
        folderPaths: Set<String>
    ): Int {
        val normFolders = folderPaths.map { normalizeVaultFolder(it) }.filter { it.isNotEmpty() }
        val toProcess: List<Entry>
        synchronized(this) {
            val diskAll = listEntries(context)
            val fromDisk = diskAll.filter { matchesSelection(it, fileIds, normFolders) }
            val combinedMap = LinkedHashMap<String, Entry>()
            for (e in preDetached) combinedMap[e.id] = e
            for (e in fromDisk) combinedMap[e.id] = e
            toProcess = combinedMap.values.toList()
            val removeIds = combinedMap.keys
            if (removeIds.isNotEmpty()) {
                val remaining = diskAll.filterNot { removeIds.contains(it.id) }
                saveEntries(context, remaining)
            }
        }
        if (toProcess.isEmpty()) return 0

        val touchedDirs = LinkedHashSet<File>()
        val restoredPaths = ArrayList<String>(toProcess.size)
        val failedEntries = ArrayList<Entry>()
        var restoredCount = 0

        for (entry in toProcess) {
            if (entry.isFolderMarker) continue
            val blob = blobFile(context, entry.id)
            if (!blob.isFile) continue
            val baseDir = File(entry.originalParent).let {
                if (it.exists() || it.mkdirs()) it else File(FileUtils.internalRoot(), "Download").apply { mkdirs() }
            }
            val target = FileUtils.uniqueFile(
                File(baseDir, FileOps.sanitizeName(entry.originalName).ifEmpty { "Restored_file" })
            )
            val ok = decryptBlobToFile(blob, target)
            if (!ok) {
                runCatching { target.delete() }
                failedEntries.add(entry)
                continue
            }
            if (entry.lastModified > 0L) runCatching { target.setLastModified(entry.lastModified) }
            runCatching { blob.delete() }
            runCatching { thumbFile(context, entry.id).delete() }
            synchronized(thumbRamCache) { thumbRamCache.remove(entry.id) }
            touchedDirs.add(baseDir)
            restoredPaths.add(target.absolutePath)
            restoredCount++
        }

        if (failedEntries.isNotEmpty()) {
            synchronized(this) {
                saveEntries(context, failedEntries + listEntries(context))
            }
        }
        for (dir in touchedDirs) {
            Repo.indexDirectory(context, dir)
        }
        if (restoredPaths.isNotEmpty()) {
            runCatching {
                MediaScannerConnection.scanFile(context, restoredPaths.toTypedArray(), null, null)
            }
        }
        return restoredCount
    }

    /** Single-pass batch permanent delete with 1 manifest write. */
    fun deleteBatch(
        context: Context,
        preDetached: List<Entry>,
        fileIds: Set<String>,
        folderPaths: Set<String>
    ) {
        val normFolders = folderPaths.map { normalizeVaultFolder(it) }.filter { it.isNotEmpty() }
        val toDelete: List<Entry>
        synchronized(this) {
            val diskAll = listEntries(context)
            val fromDisk = diskAll.filter { matchesSelection(it, fileIds, normFolders) }
            val combinedMap = LinkedHashMap<String, Entry>()
            for (e in preDetached) combinedMap[e.id] = e
            for (e in fromDisk) combinedMap[e.id] = e
            toDelete = combinedMap.values.toList()
            val removeIds = combinedMap.keys
            if (removeIds.isNotEmpty()) {
                saveEntries(context, diskAll.filterNot { removeIds.contains(it.id) })
            }
        }
        for (e in toDelete) {
            runCatching { blobFile(context, e.id).delete() }
            runCatching { thumbFile(context, e.id).delete() }
            synchronized(thumbRamCache) { thumbRamCache.remove(e.id) }
        }
    }

    /**
     * Decrypts [entry] into an opaque random-UUID ephemeral file inside `cacheDir/vault_open/`
     * so `originalName` is never exposed on the filesystem.
     */
    fun decryptForSessionOpen(context: Context, entry: Entry): File? {
        val blob = blobFile(context, entry.id)
        if (!blob.isFile) return null
        val openDir = File(context.cacheDir, TEMP_OPEN_DIR).apply { mkdirs() }
        val ext = entry.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        val opaqueName = "v_${UUID.randomUUID().toString().replace("-", "")}$ext"
        val tempFile = File(openDir, opaqueName)
        return if (decryptBlobToFile(blob, tempFile)) tempFile else {
            runCatching { tempFile.delete() }
            null
        }
    }

    fun wipeSingleTempFile(path: String?) {
        if (path.isNullOrBlank()) return
        val f = File(path)
        if (f.isFile && f.parentFile?.name == TEMP_OPEN_DIR) {
            runCatching { f.delete() }
        }
    }

    fun wipeSessionTempFiles(context: Context) {
        clearThumbMemoryCache()
        cachedEntries = null
        val dir = File(context.cacheDir, TEMP_OPEN_DIR)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    /**
     * Opens a zero-disk random-access [MediaDataSource] for instant `0 ms` encrypted
     * video & audio streaming.
     */
    fun openMediaDataSource(context: Context, entryId: String): MediaDataSource? {
        val blob = blobFile(context, entryId)
        if (!blob.isFile || !isEnvelopeSv2Blob(blob)) return null
        return runCatching { Sv2MediaDataSource(blob, getOrCreateKey()) }.getOrNull()
    }

    // =========================================================================
    // Encrypted WebP Thumbnails (Photos & Videos)
    // =========================================================================

    fun loadEncryptedThumbnailById(context: Context, id: String): Bitmap? {
        peekThumbFromRam(id)?.let { return it }
        val entry = findEntry(context, id) ?: return null
        return loadEncryptedThumbnail(context, entry)
    }

    fun loadEncryptedThumbnail(context: Context, entry: Entry): Bitmap? {
        if (entry.isFolderMarker) return null
        peekThumbFromRam(entry.id)?.let { return it }

        val cat = entry.category()
        if (cat != Category.IMAGES && cat != Category.VIDEOS) return null

        val tf = thumbFile(context, entry.id)
        if (tf.isFile && tf.length() > GCM_IV_BYTES) {
            val bmp = runCatching {
                val bytes = decryptBytesFromFile(tf)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                putThumbInRam(entry.id, bmp)
                return bmp
            }
        }

        // Backfill missing thumbnail for pre-existing Vault items
        val blob = blobFile(context, entry.id)
        if (!blob.isFile) return null
        return runCatching {
            val generated: Bitmap? = if (cat == Category.VIDEOS && isEnvelopeSv2Blob(blob)) {
                val retriever = MediaMetadataRetriever()
                try {
                    Sv2MediaDataSource(blob, getOrCreateKey()).use { ds ->
                        retriever.setDataSource(ds)
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.frameAtTime
                    }
                } finally {
                    runCatching { retriever.release() }
                }
            } else if (entry.size <= 32L * 1024L * 1024L) {
                val temp = decryptForSessionOpen(context, entry)
                try {
                    if (temp != null) decodeCenterSquareThumb(temp, cat == Category.VIDEOS) else null
                } finally {
                    wipeSingleTempFile(temp?.absolutePath)
                }
            } else null

            val cropped = generated?.let { centerCropThumb(it, 220) }
            if (cropped != null) {
                saveBitmapAsEncryptedWebp(cropped, tf)
                putThumbInRam(entry.id, cropped)
            }
            cropped
        }.getOrNull()
    }

    private fun generateAndSaveEncryptedThumb(context: Context, id: String, sourceFile: File) {
        val fake = FileItem.fromFile(sourceFile)
        val cat = FileUtils.categoryOf(fake)
        if (cat != Category.IMAGES && cat != Category.VIDEOS) return
        val bmp = decodeCenterSquareThumb(sourceFile, cat == Category.VIDEOS) ?: return
        saveBitmapAsEncryptedWebp(bmp, thumbFile(context, id))
        putThumbInRam(id, bmp)
    }

    private fun decodeCenterSquareThumb(file: File, isVideo: Boolean): Bitmap? = runCatching {
        val sz = Size(220, 220)
        if (isVideo) ThumbnailUtils.createVideoThumbnail(file, sz, null)
        else ThumbnailUtils.createImageThumbnail(file, sz, null)
    }.getOrNull()

    private fun centerCropThumb(src: Bitmap, targetPx: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val side = min(w, h)
        val x = (w - side) / 2
        val y = (h - side) / 2
        val square = if (x == 0 && y == 0 && w == h) src else Bitmap.createBitmap(src, x, y, side, side)
        return if (square.width == targetPx) square else Bitmap.createScaledBitmap(square, targetPx, targetPx, true)
    }

    private fun saveBitmapAsEncryptedWebp(bmp: Bitmap, destThumbFile: File) {
        val baos = ByteArrayOutputStream(8192)
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bmp.compress(fmt, 78, baos)
        encryptBytesToFile(baos.toByteArray(), destThumbFile)
    }

    private fun purgeFromMediaStore(context: Context, deletedPaths: List<String>) {
        if (deletedPaths.isEmpty()) return
        runCatching {
            val cr = context.contentResolver
            val uri = MediaStore.Files.getContentUri("external")
            for (chunk in deletedPaths.chunked(40)) {
                val placeholders = chunk.joinToString(",") { "?" }
                cr.delete(
                    uri,
                    "${MediaStore.MediaColumns.DATA} IN ($placeholders)",
                    chunk.toTypedArray()
                )
            }
        }
        runCatching {
            MediaScannerConnection.scanFile(context, deletedPaths.toTypedArray(), null, null)
        }
    }

    // =========================================================================
    // Low-Level SV2 Chunked AES-256-GCM Primitives & MediaDataSource
    // =========================================================================

    private fun buildChunkIv(baseIv: ByteArray, chunkIndex: Long): ByteArray {
        val iv = baseIv.copyOf(GCM_IV_BYTES)
        var v = chunkIndex
        for (i in 11 downTo 4) {
            iv[i] = (iv[i].toInt() xor (v and 0xFFL).toInt()).toByte()
            v = v ushr 8
        }
        return iv
    }

    private fun buildChunkAad(chunkIndex: Long, totalPlainSize: Long): ByteArray =
        ByteBuffer.allocate(16).putLong(chunkIndex).putLong(totalPlainSize).array()

    private const val SV2_ENV_HEADER_BYTES = 88
    private val SV2_ENV_MAGIC = byteArrayOf(0x53, 0x56, 0x32, 0x02) // "SV2\x02"

    private fun encryptStreamEnvelopeSv2(
        source: InputStream,
        expectedPlainSize: Long,
        destBlob: File,
        masterKeyStoreKey: SecretKey
    ) {
        val rng = SecureRandom()
        val rawDek = ByteArray(32).also { rng.nextBytes(it) }
        val baseIv = ByteArray(GCM_IV_BYTES).also { rng.nextBytes(it) }

        val wrapCipher = Cipher.getInstance("AES/GCM/NoPadding")
        wrapCipher.init(Cipher.ENCRYPT_MODE, masterKeyStoreKey)
        val wrapIv = wrapCipher.iv // 12 bytes generated by AndroidKeyStore
        val wrappedDek = wrapCipher.doFinal(rawDek) // 32 + 16 = 48 bytes

        val dekSpec = SecretKeySpec(rawDek, "AES")
        try {
            BufferedOutputStream(FileOutputStream(destBlob), 64 * 1024).use { out ->
                val hdr = ByteBuffer.allocate(SV2_ENV_HEADER_BYTES)
                hdr.put(SV2_ENV_MAGIC)
                hdr.putInt(CHUNK_PLAIN_BYTES)
                hdr.putLong(expectedPlainSize)
                hdr.put(wrapIv)
                hdr.put(wrappedDek)
                hdr.put(baseIv)
                out.write(hdr.array())

                val plainBuf = ByteArray(CHUNK_PLAIN_BYTES)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                var chunkIndex = 0L
                var remaining = expectedPlainSize
                while (remaining > 0L) {
                    val want = min(CHUNK_PLAIN_BYTES.toLong(), remaining).toInt()
                    var filled = 0
                    while (filled < want) {
                        val n = source.read(plainBuf, filled, want - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled <= 0) break
                    val iv = buildChunkIv(baseIv, chunkIndex)
                    cipher.init(Cipher.ENCRYPT_MODE, dekSpec, GCMParameterSpec(GCM_TAG_BITS, iv))
                    cipher.updateAAD(buildChunkAad(chunkIndex, expectedPlainSize))
                    val enc = cipher.doFinal(plainBuf, 0, filled)
                    out.write(enc)
                    remaining -= filled.toLong()
                    chunkIndex++
                }
            }
        } finally {
            rawDek.fill(0)
        }
    }

    private fun isEnvelopeSv2Blob(blob: File): Boolean {
        if (!blob.isFile || blob.length() < SV2_ENV_HEADER_BYTES) return false
        return runCatching {
            FileInputStream(blob).use { fis ->
                val m = ByteArray(4)
                fis.read(m) == 4 && m.contentEquals(SV2_ENV_MAGIC)
            }
        }.getOrDefault(false)
    }

    private data class UnwrappedSv2Meta(
        val chunkPlainBytes: Int,
        val totalPlainBytes: Long,
        val baseIv: ByteArray,
        val dek: SecretKeySpec
    )

    private fun readAndUnwrapSv2Header(raf: RandomAccessFile, masterKey: SecretKey): UnwrappedSv2Meta {
        raf.seek(0L)
        val hdr = ByteArray(SV2_ENV_HEADER_BYTES)
        raf.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr)
        val magic = ByteArray(4)
        bb.get(magic)
        require(magic.contentEquals(SV2_ENV_MAGIC)) { "Invalid SV2 header" }
        val chunkPlain = bb.int
        val totalPlain = bb.long
        val wrapIv = ByteArray(GCM_IV_BYTES).also { bb.get(it) }
        val wrappedDek = ByteArray(48).also { bb.get(it) }
        val baseIv = ByteArray(GCM_IV_BYTES).also { bb.get(it) }

        val unwrap = Cipher.getInstance("AES/GCM/NoPadding")
        unwrap.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, wrapIv))
        val rawDek = unwrap.doFinal(wrappedDek)
        return UnwrappedSv2Meta(chunkPlain, totalPlain, baseIv, SecretKeySpec(rawDek, "AES"))
    }

    private fun decryptBlobToFile(blob: File, dest: File): Boolean = runCatching {
        if (!isEnvelopeSv2Blob(blob)) return@runCatching false
        BufferedOutputStream(FileOutputStream(dest), 64 * 1024).use { fos ->
            streamDecryptSv2ToOutput(blob, fos)
        }
        true
    }.getOrDefault(false)

    private fun streamDecryptSv2ToOutput(blob: File, out: OutputStream) {
        RandomAccessFile(blob, "r").use { raf ->
            val meta = readAndUnwrapSv2Header(raf, getOrCreateKey())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            var remaining = meta.totalPlainBytes
            var chunkIndex = 0L
            while (remaining > 0L) {
                val plainLen = min(meta.chunkPlainBytes.toLong(), remaining).toInt()
                val encBuf = ByteArray(plainLen + GCM_TAG_BYTES)
                raf.readFully(encBuf)
                val iv = buildChunkIv(meta.baseIv, chunkIndex)
                cipher.init(Cipher.DECRYPT_MODE, meta.dek, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(buildChunkAad(chunkIndex, meta.totalPlainBytes))
                val dec = cipher.doFinal(encBuf)
                out.write(dec)
                remaining -= dec.size.toLong()
                chunkIndex++
            }
        }
    }

    /**
     * Random-access `MediaDataSource` over an `SV2\u0002` envelope-encrypted blob,
     * keeping at most 2 decrypted `256 KB` chunks in RAM for `0 ms` video/audio seek.
     */
    private class Sv2MediaDataSource(blob: File, masterKey: SecretKey) : MediaDataSource() {
        private val raf = RandomAccessFile(blob, "r")
        private val meta = readAndUnwrapSv2Header(raf, masterKey)
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        private var cachedIdxA: Long = -1L
        private var cachedBytesA: ByteArray? = null
        private var cachedIdxB: Long = -1L
        private var cachedBytesB: ByteArray? = null

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position < 0L || position >= meta.totalPlainBytes) return -1

            val maxReadable = min(size.toLong(), meta.totalPlainBytes - position).toInt()
            var copied = 0
            var curPos = position

            while (copied < maxReadable) {
                val chunkIdx = curPos / meta.chunkPlainBytes
                val inChunkOff = (curPos % meta.chunkPlainBytes).toInt()
                val chunkPlain = getOrDecryptChunk(chunkIdx) ?: break
                val avail = chunkPlain.size - inChunkOff
                if (avail <= 0) break
                val take = min(avail, maxReadable - copied)
                System.arraycopy(chunkPlain, inChunkOff, buffer, offset + copied, take)
                copied += take
                curPos += take
            }
            return if (copied == 0) -1 else copied
        }

        private fun getOrDecryptChunk(chunkIdx: Long): ByteArray? {
            if (chunkIdx == cachedIdxA && cachedBytesA != null) return cachedBytesA
            if (chunkIdx == cachedIdxB && cachedBytesB != null) {
                // Promote B to MRU slot A
                val tmpIdx = cachedIdxA
                val tmpBytes = cachedBytesA
                cachedIdxA = cachedIdxB
                cachedBytesA = cachedBytesB
                cachedIdxB = tmpIdx
                cachedBytesB = tmpBytes
                return cachedBytesA
            }

            val chunkStartPlain = chunkIdx * meta.chunkPlainBytes.toLong()
            if (chunkStartPlain >= meta.totalPlainBytes) return null
            val expectedPlainLen = min(
                meta.chunkPlainBytes.toLong(),
                meta.totalPlainBytes - chunkStartPlain
            ).toInt()
            val diskOffset = SV2_ENV_HEADER_BYTES.toLong() +
                chunkIdx * (meta.chunkPlainBytes + GCM_TAG_BYTES).toLong()

            return runCatching {
                raf.seek(diskOffset)
                val enc = ByteArray(expectedPlainLen + GCM_TAG_BYTES)
                raf.readFully(enc)
                val iv = buildChunkIv(meta.baseIv, chunkIdx)
                cipher.init(Cipher.DECRYPT_MODE, meta.dek, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(buildChunkAad(chunkIdx, meta.totalPlainBytes))
                val dec = cipher.doFinal(enc)
                cachedIdxB = cachedIdxA
                cachedBytesB = cachedBytesA
                cachedIdxA = chunkIdx
                cachedBytesA = dec
                dec
            }.getOrNull()
        }

        override fun getSize(): Long = meta.totalPlainBytes

        @Synchronized
        override fun close() {
            cachedBytesA?.fill(0)
            cachedBytesB?.fill(0)
            cachedBytesA = null
            cachedBytesB = null
            runCatching { raf.close() }
        }
    }

    /** Creates an encrypted virtual folder inside [parentVaultFolder]. Returns false if it already exists. */
    @Synchronized
    fun createFolder(context: Context, parentVaultFolder: String, rawFolderName: String): Boolean {
        val cleanName = rawFolderName.trim().replace('/', '_').replace('\\', '_')
        if (cleanName.isEmpty() || cleanName == "." || cleanName == "..") return false
        val parentNorm = normalizeVaultFolder(parentVaultFolder)
        val fullTarget = normalizeVaultFolder(if (parentNorm.isEmpty()) cleanName else "$parentNorm/$cleanName")
        val existing = listEntries(context)
        val alreadyExists = existing.any { e ->
            val vf = normalizeVaultFolder(e.vaultFolder)
            if (e.isFolderMarker) {
                normalizeVaultFolder(if (vf.isEmpty()) e.originalName else "$vf/${e.originalName}") == fullTarget
            } else {
                vf == fullTarget || vf.startsWith("$fullTarget/")
            }
        }
        if (alreadyExists) return false
        val now = System.currentTimeMillis()
        val marker = Entry(
            id = UUID.randomUUID().toString().replace("-", ""),
            originalName = cleanName,
            originalParent = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath,
            size = 0L,
            lastModified = now,
            addedAt = now,
            vaultFolder = parentNorm,
            isFolderMarker = true
        )
        saveEntries(context, listOf(marker) + existing)
        return true
    }

    /** Streams decrypted plaintext of [entry] directly to [out] without writing temp files to disk. */
    fun streamEntryPlaintext(context: Context, entry: Entry, out: OutputStream): Boolean = runCatching {
        if (entry.isFolderMarker) return@runCatching true
        val blob = blobFile(context, entry.id)
        if (!isEnvelopeSv2Blob(blob)) return@runCatching false
        streamDecryptSv2ToOutput(blob, out)
        true
    }.getOrDefault(false)

    /** Encrypts [source] directly into a Keystore-wrapped SV2 vault blob without touching plaintext to disk. */
    fun importPlaintextEntryStream(
        context: Context,
        source: InputStream,
        originalName: String,
        originalParent: String,
        size: Long,
        lastModified: Long,
        addedAt: Long,
        vaultFolder: String
    ): Entry? {
        val id = UUID.randomUUID().toString().replace("-", "")
        val blob = blobFile(context, id)
        return try {
            encryptStreamEnvelopeSv2(source, size, blob, getOrCreateKey())
            Entry(
                id = id,
                originalName = originalName,
                originalParent = originalParent,
                size = size,
                lastModified = lastModified,
                addedAt = addedAt,
                vaultFolder = normalizeVaultFolder(vaultFolder),
                isFolderMarker = false
            )
        } catch (_: Throwable) {
            runCatching { blob.delete() }
            null
        }
    }

    /** Commits restored [imported] entries into the encrypted Vault manifest. */
    @Synchronized
    fun commitImportedEntries(context: Context, imported: List<Entry>) {
        if (imported.isEmpty()) return
        val existing = listEntries(context)
        saveEntries(context, imported + existing)
    }

    private fun encryptBytesToFile(plain: ByteArray, dest: File) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val enc = cipher.doFinal(plain)
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(cipher.iv)
            fos.write(enc)
        }
        try {
            SafeFileReplace.commit(tmp, dest)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun decryptBytesFromFile(src: File): ByteArray {
        val all = src.readBytes()
        val iv = all.copyOfRange(0, GCM_IV_BYTES)
        val body = all.copyOfRange(GCM_IV_BYTES, all.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(body)
    }
}

