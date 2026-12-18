package com.supafile.app.engine

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * File operations: copy / move / trash / restore / zip / share / open.
 * All local, all undoable via Trash + UndoEntry log.
 */
object FileOps {

    /**
     * Byte-level progress for the long operations, plus a cancel check that costs
     * nothing to call in a tight loop. `total` is filled in before the work
     * starts, so a caller can show "42%" rather than an indeterminate spinner.
     */
    class Progress(
        val onBytes: (done: Long, total: Long) -> Unit = { _, _ -> },
        val isCancelled: () -> Boolean = { false }
    ) {
        var total: Long = 0L
        var done: Long = 0L
            private set
        var overwrittenCount: Int = 0
            private set
        var lastFailure: String? = null
            private set

        internal fun recordFailure(error: Exception) {
            lastFailure = error.message ?: error.javaClass.simpleName
        }

        internal fun recordOverwrite() { overwrittenCount++ }

        internal fun add(bytes: Long) {
            done += bytes
            onBytes(done, total)
        }

        val cancelled: Boolean get() = isCancelled()
    }

    /** Thrown out of a copy loop when the user pressed Cancel. */
    private class Cancelled : Exception()

    /** Total bytes of a file, or of everything under a folder. */
    fun sizeOf(file: File): Long {
        if (!file.exists()) return 0L
        if (!file.isDirectory) return file.length()
        var sum = 0L
        file.walkTopDown().forEach { if (it.isFile) sum += it.length() }
        return sum
    }

    /** Size estimate supporting both real disk files and virtual `archive://` entries. */
    fun sizeOfItem(item: FileItem): Long {
        if (item.path.startsWith("archive://")) return item.size.coerceAtLeast(0L)
        return sizeOf(File(item.path))
    }

    /** Staged archive extraction job when the user chooses "Extract to another folder…". */
    data class StagedExtract(
        val archiveFile: File,
        val summary: Archives.Summary,
        val selectedPrefixes: Set<String>?,
        val stripPrefix: String,
        val estimatedBytes: Long,
        val trashSourceAfter: Boolean
    )

    /** Clipboard for copy/cut/extract (in-memory, per session). */
    var clipboard: List<FileItem> = emptyList()
        private set
    var clipboardIsCut: Boolean = false
        private set
    @Volatile
    var stagedExtracts: List<StagedExtract> = emptyList()
        private set
    val stagedExtract: StagedExtract?
        get() = stagedExtracts.firstOrNull()
    @Volatile
    var deleteArchiveAfterExtract: Boolean = false

    /** True when the clipboard holds an archive or archive entries waiting to be extracted. */
    fun isExtractClipboard(): Boolean =
        stagedExtracts.isNotEmpty() || (clipboard.isNotEmpty() && clipboard.all { it.path.startsWith("archive://") })

    @Volatile
    private var cutPathsSet: Set<String> = emptySet()

    fun setClipboard(items: List<FileItem>, isCut: Boolean) {
        val snapshot = items.toList()
        stagedExtracts = emptyList()
        deleteArchiveAfterExtract = false
        clipboard = snapshot
        clipboardIsCut = isCut
        cutPathsSet = if (isCut) snapshot.mapTo(HashSet(snapshot.size)) { it.path } else emptySet()
    }

    fun stageExtract(job: StagedExtract, previewItems: List<FileItem>) {
        stageExtracts(listOf(job), previewItems, deleteAfter = job.trashSourceAfter)
    }

    fun stageExtracts(
        jobs: List<StagedExtract>,
        previewItems: List<FileItem>,
        deleteAfter: Boolean = false
    ) {
        stagedExtracts = jobs.toList()
        deleteArchiveAfterExtract = deleteAfter
        clipboard = previewItems.toList()
        clipboardIsCut = false
        cutPathsSet = emptySet()
    }

    /** Drops any staged extraction jobs whose source archive was deleted externally. */
    fun pruneMissingExtracts(): Boolean {
        val cur = stagedExtracts
        if (cur.isEmpty()) return false
        val validJobs = cur.filter { it.archiveFile.exists() }
        if (validJobs.size == cur.size) return false
        if (validJobs.isEmpty()) {
            clearClipboard()
            return true
        }
        val validArchivePaths = validJobs.mapTo(HashSet()) { it.archiveFile.absolutePath }
        stagedExtracts = validJobs
        clipboard = clipboard.filter { item ->
            if (item.path.startsWith("archive://")) {
                val archPath = item.path.removePrefix("archive://").substringBefore("!/")
                validArchivePaths.contains(archPath)
            } else {
                validArchivePaths.contains(item.path)
            }
        }
        if (clipboard.isEmpty()) clearClipboard()
        return true
    }

    fun removeFromClipboard(path: String) {
        val remaining = clipboard.filter { it.path != path }
        if (remaining.isEmpty()) {
            clearClipboard()
        } else {
            clipboard = remaining
            if (clipboardIsCut) {
                cutPathsSet = remaining.mapTo(HashSet(remaining.size)) { it.path }
            }
            val curJobs = stagedExtracts
            if (curJobs.isNotEmpty()) {
                if (path.startsWith("archive://")) {
                    val archPath = path.removePrefix("archive://").substringBefore("!/")
                    val updatedJobs = curJobs.mapNotNull { job ->
                        if (job.archiveFile.absolutePath != archPath || job.selectedPrefixes == null) {
                            job
                        } else {
                            val updatedSel = remaining
                                .filter { it.path.startsWith("archive://$archPath!/") }
                                .mapNotNull { it.path.substringAfter("!/", "").takeIf { rel -> rel.isNotEmpty() } }
                                .toSet()
                            if (updatedSel.isEmpty()) null else job.copy(selectedPrefixes = updatedSel)
                        }
                    }
                    if (updatedJobs.isEmpty()) clearClipboard() else stagedExtracts = updatedJobs
                } else {
                    val updatedJobs = curJobs.filter { it.archiveFile.absolutePath != path }
                    if (updatedJobs.isEmpty()) clearClipboard() else stagedExtracts = updatedJobs
                }
            }
        }
    }

    fun clearClipboard() {
        clipboard = emptyList()
        clipboardIsCut = false
        stagedExtracts = emptyList()
        deleteArchiveAfterExtract = false
        cutPathsSet = emptySet()
    }

    /** Keeps staged Copy/Cut items intact if they (or an ancestor folder) are renamed before Paste. */
    fun relocateClipboardPaths(renames: List<Pair<String, String>>) {
        if (renames.isEmpty() || clipboard.isEmpty()) return
        val updated = clipboard.map { FileUtils.relocateItem(it, renames) }
        if (updated != clipboard) {
            clipboard = updated
            if (clipboardIsCut) {
                cutPathsSet = updated.mapTo(HashSet(updated.size)) { it.path.trimEnd('/') }
            }
        }
    }

    /**
     * True while [path] (or an ancestor folder of [path]) is staged via Cut.
     * Cut items remain untouched on disk until pasted, while disappearing from
     * directory, category, and search views so they live cleanly in the clipboard.
     */
    fun isCutPending(path: String): Boolean {
        if (!clipboardIsCut) return false
        val set = cutPathsSet
        if (set.isEmpty()) return false
        if (set.contains(path)) return true
        for (cutPath in set) {
            if (path.length > cutPath.length &&
                path.startsWith(cutPath) &&
                path[cutPath.length] == '/'
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Copies into [destDir] and returns the paths it created, so a caller can
     * offer Undo as "delete exactly what this made" rather than guessing.
     * Transparently streams `archive://` entries out of their source archive.
     */
    fun copyTo(
        items: List<FileItem>,
        destDir: File,
        progress: Progress? = null,
        incomingLabel: String? = null,
        onConflict: ((Archives.ConflictQuery) -> Archives.ConflictDecision)? = null
    ): List<String> {
        val created = mutableListOf<String>()
        if (progress != null) progress.total = items.sumOf { sizeOfItem(it) }
        val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        var stickyFilePolicy: Archives.ConflictPolicy? = null
        var stickyFolderPolicy: Archives.ConflictPolicy? = null
        var abortedByConflict = false

        fun askFilePolicy(name: String, existing: File, srcSize: Long, srcMtime: Long): Archives.ConflictPolicy? {
            stickyFilePolicy?.let { return it }
            val cb = onConflict ?: return Archives.ConflictPolicy.KEEP_BOTH
            val decision = cb(
                Archives.ConflictQuery(
                    relativeName = name,
                    existingFile = existing,
                    archiveSize = srcSize,
                    archiveModified = srcMtime,
                    sourceLabel = incomingLabel
                )
            )
            if (decision.abortExtraction) {
                abortedByConflict = true
                return null
            }
            if (decision.applyToAll) stickyFilePolicy = decision.policy
            return decision.policy
        }

        fun askFolderPolicy(name: String, existingDir: File, incomingDir: File): Archives.ConflictPolicy? {
            stickyFolderPolicy?.let { return it }
            val cb = onConflict ?: return Archives.ConflictPolicy.KEEP_BOTH
            val decision = cb(
                Archives.ConflictQuery(
                    relativeName = name,
                    existingFile = existingDir,
                    archiveSize = 0L,
                    archiveModified = incomingDir.lastModified(),
                    sourceLabel = incomingLabel,
                    isFolderCollision = true,
                    incomingChildCount = incomingDir.list()?.size ?: 0
                )
            )
            if (decision.abortExtraction) {
                abortedByConflict = true
                return null
            }
            if (decision.applyToAll) stickyFolderPolicy = decision.policy
            return decision.policy
        }

        fun copyFileOverwrite(srcFile: File, existingTarget: File) {
            val tmp = File(existingTarget.parentFile ?: destDir, ".supacopy-${System.nanoTime()}-${srcFile.name}")
            try {
                copyFile(srcFile, tmp, progress)
                SafeFileReplace.commit(tmp, existingTarget)
                progress?.recordOverwrite()
            } catch (c: Cancelled) {
                runCatching { tmp.delete() }
                throw c
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw e
            }
        }

        fun mergeCopyDir(srcDir: File, targetDir: File, relPrefix: String) {
            if (!FileUtils.ensureDir(targetDir)) throw IOException("Cannot create folder: $targetDir")
            val children = srcDir.listFiles() ?: throw IOException("Cannot read folder: $srcDir")
            for (child in children) {
                if (progress?.cancelled == true || abortedByConflict) throw Cancelled()
                val childTarget = File(targetDir, child.name)
                val childRel = "$relPrefix/${child.name}"
                when {
                    !childTarget.exists() -> {
                        try {
                            if (child.isDirectory) copyDir(child, childTarget, progress)
                            else copyFile(child, childTarget, progress)
                            created.add(childTarget.absolutePath)
                        } catch (e: Exception) {
                            deleteRecursively(childTarget)
                            throw e
                        }
                    }
                    child.isDirectory && childTarget.isDirectory -> {
                        mergeCopyDir(child, childTarget, childRel)
                    }
                    child.isDirectory != childTarget.isDirectory -> {
                        val unique = FileUtils.uniqueFile(childTarget)
                        try {
                            if (child.isDirectory) copyDir(child, unique, progress)
                            else copyFile(child, unique, progress)
                            created.add(unique.absolutePath)
                        } catch (e: Exception) {
                            deleteRecursively(unique)
                            throw e
                        }
                    }
                    else -> {
                        val policy = askFilePolicy(childRel, childTarget, child.length(), child.lastModified())
                        if (abortedByConflict) throw Cancelled()
                        when (policy) {
                            null, Archives.ConflictPolicy.SKIP -> progress?.add(child.length())
                            Archives.ConflictPolicy.KEEP_BOTH -> {
                                val unique = FileUtils.uniqueFile(childTarget)
                                try {
                                    copyFile(child, unique, progress)
                                    created.add(unique.absolutePath)
                                } catch (e: Exception) {
                                    deleteRecursively(unique)
                                    throw e
                                }
                            }
                            Archives.ConflictPolicy.OVERWRITE -> {
                                copyFileOverwrite(child, childTarget)
                            }
                        }
                    }
                }
            }
        }

        for (item in items) {
            if (progress?.cancelled == true || abortedByConflict) break
            val virtualParsed = Archives.parseVirtualUri(item.path)
            if (virtualParsed != null) {
                val (archiveFile, rawRel) = virtualParsed
                if (!archiveFile.exists()) continue
                val cleanRel = rawRel.replace('\\', '/').trimStart('/')
                val trimmed = cleanRel.trimEnd('/')
                val slash = trimmed.lastIndexOf('/')
                val parentPrefix = if (slash >= 0) trimmed.substring(0, slash + 1) else ""
                var lastReported = 0L
                val outcome = Archives.extract(
                    archiveFile = archiveFile,
                    destDir = destDir,
                    conflictPolicy = stickyFilePolicy ?: Archives.ConflictPolicy.KEEP_BOTH,
                    selectedPrefixes = setOf(cleanRel),
                    stripPrefix = parentPrefix,
                    cancelled = cancelFlag,
                    onConflict = if (stickyFilePolicy == null) onConflict else null
                ) { prog ->
                    if (progress?.cancelled == true) {
                        cancelFlag.set(true)
                    } else if (progress != null && prog.bytesDone > lastReported) {
                        val delta = prog.bytesDone - lastReported
                        lastReported = prog.bytesDone
                        progress.add(delta)
                    }
                }
                if (outcome.cancelled) {
                    deletePaths(outcome.createdPaths)
                    break
                }
                created.addAll(outcome.createdPaths)
                continue
            }
            val src = File(item.path)
            if (!src.exists()) continue
            if (src.isDirectory && (destDir.absolutePath == src.absolutePath ||
                    destDir.absolutePath.startsWith("${src.absolutePath}/"))
            ) continue
            val candidate = File(destDir, src.name)
            val sameFile = candidate.exists() &&
                runCatching { src.canonicalPath == candidate.canonicalPath }
                    .getOrDefault(src.absolutePath == candidate.absolutePath)

            if (!sameFile && src.isDirectory && candidate.exists() && candidate.isDirectory) {
                val folderPolicy = askFolderPolicy(src.name, candidate, src)
                if (abortedByConflict) break
                when (folderPolicy) {
                    null, Archives.ConflictPolicy.SKIP -> {
                        progress?.add(sizeOf(src))
                        continue
                    }
                    Archives.ConflictPolicy.OVERWRITE -> {
                        try {
                            mergeCopyDir(src, candidate, src.name)
                        } catch (_: Cancelled) {
                            break
                        } catch (e: Exception) {
                            progress?.recordFailure(e)
                        }
                        continue
                    }
                    Archives.ConflictPolicy.KEEP_BOTH -> {
                        // Fall through to uniqueFile(candidate) copy below
                    }
                }
            }

            var overwriteTarget: File? = null
            val dest: File = when {
                !candidate.exists() -> candidate
                // Pasting into its own folder or mismatched file/folder types makes a numbered copy.
                sameFile || src.isDirectory || candidate.isDirectory -> FileUtils.uniqueFile(candidate)
                else -> {
                    val policy = askFilePolicy(src.name, candidate, src.length(), src.lastModified())
                    if (policy == null || policy == Archives.ConflictPolicy.SKIP) {
                        progress?.add(src.length())
                        continue
                    }
                    when (policy) {
                        Archives.ConflictPolicy.KEEP_BOTH -> FileUtils.uniqueFile(candidate)
                        Archives.ConflictPolicy.OVERWRITE -> {
                            overwriteTarget = candidate
                            File(destDir, ".supacopy-${System.nanoTime()}-${src.name}")
                        }
                        Archives.ConflictPolicy.SKIP -> continue
                    }
                }
            }
            try {
                if (src.isDirectory) copyDir(src, dest, progress) else copyFile(src, dest, progress)
                if (overwriteTarget != null) {
                    SafeFileReplace.commit(dest, overwriteTarget)
                    // Undo cannot restore the replaced original; never delete this path on Undo.
                    progress?.recordOverwrite()
                } else {
                    created.add(dest.absolutePath)
                }
            } catch (e: Cancelled) {
                // Half a file is not a file: undo what this entry started.
                deleteRecursively(dest)
                break
            } catch (e: Exception) {
                // This path was newly created (or is our temporary overwrite file).
                runCatching { deleteRecursively(dest) }
                progress?.recordFailure(e)
            }
        }
        return created
    }

    /** Deletes exactly the paths a copy created (Undo for a paste). */
    fun deletePaths(paths: List<String>): Int {
        var n = 0
        for (path in paths) {
            val f = File(path)
            if (!f.exists()) continue
            if (deleteRecursively(f)) n++
        }
        return n
    }

    /** Moves a list of (from, to) pairs back where they came from (Undo for a move). */
    fun movePathsBack(pairs: List<Pair<String, String>>): Int {
        var n = 0
        for ((from, to) in pairs) {
            val dest = File(to)
            val src = File(from)
            if (!dest.exists() || src.exists()) continue
            if (!FileUtils.ensureDir(src.parentFile ?: continue)) continue
            if (dest.renameTo(src)) {
                n++
            } else {
                try {
                    if (dest.isDirectory) copyDir(dest, src, null) else copyFile(dest, src, null)
                    if (deleteRecursively(dest)) n++
                } catch (_: Exception) {
                    // Only the newly-created partial copy is discarded.
                    runCatching { deleteRecursively(src) }
                }
            }
        }
        return n
    }

    fun moveTo(
        items: List<FileItem>,
        destDir: File,
        progress: Progress? = null,
        incomingLabel: String? = null,
        onConflict: ((Archives.ConflictQuery) -> Archives.ConflictDecision)? = null
    ): List<Pair<String, String>> {
        val moves = mutableListOf<Pair<String, String>>()
        if (progress != null) progress.total = items.sumOf { sizeOf(File(it.path)) }
        var stickyFilePolicy: Archives.ConflictPolicy? = null
        var stickyFolderPolicy: Archives.ConflictPolicy? = null
        var abortedByConflict = false

        fun askFileMovePolicy(name: String, existing: File, srcSize: Long, srcMtime: Long): Archives.ConflictPolicy? {
            stickyFilePolicy?.let { return it }
            val cb = onConflict ?: return Archives.ConflictPolicy.KEEP_BOTH
            val decision = cb(
                Archives.ConflictQuery(
                    relativeName = name,
                    existingFile = existing,
                    archiveSize = srcSize,
                    archiveModified = srcMtime,
                    sourceLabel = incomingLabel
                )
            )
            if (decision.abortExtraction) {
                abortedByConflict = true
                return null
            }
            if (decision.applyToAll) stickyFilePolicy = decision.policy
            return decision.policy
        }

        fun askFolderMovePolicy(name: String, existingDir: File, incomingDir: File): Archives.ConflictPolicy? {
            stickyFolderPolicy?.let { return it }
            val cb = onConflict ?: return Archives.ConflictPolicy.KEEP_BOTH
            val decision = cb(
                Archives.ConflictQuery(
                    relativeName = name,
                    existingFile = existingDir,
                    archiveSize = 0L,
                    archiveModified = incomingDir.lastModified(),
                    sourceLabel = incomingLabel,
                    isFolderCollision = true,
                    incomingChildCount = incomingDir.list()?.size ?: 0
                )
            )
            if (decision.abortExtraction) {
                abortedByConflict = true
                return null
            }
            if (decision.applyToAll) stickyFolderPolicy = decision.policy
            return decision.policy
        }

        fun moveUnit(s: File, d: File, overwriteExisting: Boolean): Boolean {
            return if (overwriteExisting) {
                val tmp = File(d.parentFile ?: destDir, ".supamove-${System.nanoTime()}-${s.name}")
                val fastRenamed = s.renameTo(tmp)
                try {
                    if (fastRenamed) progress?.add(tmp.length()) else copyFile(s, tmp, progress)
                    if (progress?.cancelled == true) throw Cancelled()
                    SafeFileReplace.commit(tmp, d)
                } catch (e: Exception) {
                    if (fastRenamed) {
                        // If restoration fails, retain the staged source for recovery.
                        if (!s.exists()) tmp.renameTo(s)
                    } else {
                        tmp.delete()
                    }
                    throw e
                }
                progress?.recordOverwrite()
                val removed = fastRenamed || deleteRecursively(s)
                if (!removed) progress?.recordFailure(IOException("The copy succeeded, but the original could not be removed: $s"))
                removed
            } else {
                val bytesBefore = if (progress != null) sizeOf(s) else 0L
                val fastRenamed = s.renameTo(d)
                if (fastRenamed) {
                    progress?.add(bytesBefore)
                    true
                } else {
                    try {
                        if (s.isDirectory) copyDir(s, d, progress) else copyFile(s, d, progress)
                    } catch (e: Exception) {
                        runCatching { deleteRecursively(d) }
                        throw e
                    }
                    val removed = deleteRecursively(s)
                    if (!removed) progress?.recordFailure(IOException("The copy succeeded, but the original could not be removed: $s"))
                    removed
                }
            }
        }

        fun mergeMoveDir(srcDir: File, targetDir: File, relPrefix: String) {
            if (!FileUtils.ensureDir(targetDir)) {
                progress?.recordFailure(IOException("Cannot create folder: $targetDir"))
                return
            }
            val children = srcDir.listFiles() ?: run {
                progress?.recordFailure(IOException("Cannot read folder: $srcDir"))
                return
            }
            for (child in children) {
                if (progress?.cancelled == true || abortedByConflict) return
                val childTarget = File(targetDir, child.name)
                val childRel = "$relPrefix/${child.name}"
                when {
                    !childTarget.exists() -> {
                        if (runCatching { moveUnit(child, childTarget, overwriteExisting = false) }.onFailure { if (it is Exception && it !is Cancelled) progress?.recordFailure(it) }.getOrDefault(false)) {
                            moves.add(child.absolutePath to childTarget.absolutePath)
                        }
                    }
                    child.isDirectory && childTarget.isDirectory -> {
                        mergeMoveDir(child, childTarget, childRel)
                    }
                    child.isDirectory != childTarget.isDirectory -> {
                        val unique = FileUtils.uniqueFile(childTarget)
                        if (runCatching { moveUnit(child, unique, overwriteExisting = false) }.onFailure { if (it is Exception && it !is Cancelled) progress?.recordFailure(it) }.getOrDefault(false)) {
                            moves.add(child.absolutePath to unique.absolutePath)
                        }
                    }
                    else -> {
                        val policy = askFileMovePolicy(childRel, childTarget, child.length(), child.lastModified())
                        if (abortedByConflict) return
                        when (policy) {
                            null, Archives.ConflictPolicy.SKIP -> progress?.add(child.length())
                            Archives.ConflictPolicy.KEEP_BOTH -> {
                                val unique = FileUtils.uniqueFile(childTarget)
                                if (runCatching { moveUnit(child, unique, overwriteExisting = false) }.onFailure { if (it is Exception && it !is Cancelled) progress?.recordFailure(it) }.getOrDefault(false)) {
                                    moves.add(child.absolutePath to unique.absolutePath)
                                }
                            }
                            Archives.ConflictPolicy.OVERWRITE -> {
                                runCatching { moveUnit(child, childTarget, overwriteExisting = true) }.onFailure { if (it is Exception && it !is Cancelled) progress?.recordFailure(it) }
                            }
                        }
                    }
                }
            }
            if (!abortedByConflict && progress?.cancelled != true && srcDir.listFiles().isNullOrEmpty()) {
                runCatching { srcDir.delete() }
            }
        }

        for (item in items) {
            if (progress?.cancelled == true || abortedByConflict) break
            val src = File(item.path)
            if (!src.exists()) continue
            // Never move a folder into itself
            if (src.isDirectory && (destDir.absolutePath == src.absolutePath ||
                    destDir.absolutePath.startsWith("${src.absolutePath}/"))
            ) continue

            val candidate = File(destDir, src.name)
            val sameFile = candidate.exists() &&
                runCatching { src.canonicalPath == candidate.canonicalPath }
                    .getOrDefault(src.absolutePath == candidate.absolutePath)
            if (sameFile) {
                progress?.add(if (src.isDirectory) 0L else src.length())
                continue
            }

            if (src.isDirectory && candidate.exists() && candidate.isDirectory) {
                val folderPolicy = askFolderMovePolicy(src.name, candidate, src)
                if (abortedByConflict) break
                when (folderPolicy) {
                    null, Archives.ConflictPolicy.SKIP -> {
                        progress?.add(sizeOf(src))
                        continue
                    }
                    Archives.ConflictPolicy.OVERWRITE -> {
                        mergeMoveDir(src, candidate, src.name)
                        continue
                    }
                    Archives.ConflictPolicy.KEEP_BOTH -> {
                        // Fall through to uniqueFile(candidate) move below
                    }
                }
            }

            var overwriteExisting = false
            val dest: File = when {
                !candidate.exists() -> candidate
                src.isDirectory || candidate.isDirectory || onConflict == null -> FileUtils.uniqueFile(candidate)
                else -> {
                    val policy = askFileMovePolicy(src.name, candidate, src.length(), src.lastModified())
                    if (abortedByConflict) break
                    when (policy) {
                        null, Archives.ConflictPolicy.SKIP -> {
                            progress?.add(src.length())
                            continue
                        }
                        Archives.ConflictPolicy.KEEP_BOTH -> FileUtils.uniqueFile(candidate)
                        Archives.ConflictPolicy.OVERWRITE -> {
                            overwriteExisting = true
                            candidate
                        }
                    }
                }
            }
            try {
                if (moveUnit(src, dest, overwriteExisting)) {
                    if (!overwriteExisting) {
                        moves.add(Pair(src.absolutePath, dest.absolutePath))
                    }
                }
            } catch (e: Exception) {
                if (e !is Cancelled) progress?.recordFailure(e)
            }
        }
        return moves
    }

    fun rename(item: FileItem, newName: String): Boolean {
        val src = File(item.path)
        val parent = src.parentFile ?: return false
        val dest = File(parent, newName)
        if (src.absolutePath == dest.absolutePath) return true
        val caseOnly = src.name.equals(newName, ignoreCase = true)
        if (!caseOnly && dest.exists()) return false
        if (caseOnly && dest.exists()) {
            val tmp = File(parent, ".suparename-${System.nanoTime()}")
            if (!src.renameTo(tmp)) return false
            if (tmp.renameTo(dest)) return true
            tmp.renameTo(src)
            return false
        }
        return src.renameTo(dest)
    }

    /** Strip characters that break filenames on FAT/exFAT/SD cards while preserving dotfiles (.nomedia). */
    fun sanitizeName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.', ' ')
        return if (cleaned == "." || cleaned == "..") "" else cleaned
    }

    fun createFolder(parent: File, name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        return FileUtils.ensureDir(File(parent, clean))
    }

    fun createFile(parent: File, name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        val f = FileUtils.uniqueFile(File(parent, clean))
        return try {
            f.createNewFile()
        } catch (e: Exception) {
            false
        }
    }

    const val SHARED_TRASH_NAME = ".SupaFileTrash"
    const val LEGACY_TRASH_NAME = ".supafile_trash"
    private const val DEFAULT_TRASH_DAYS = 30L
    private val NATIVE_TRASH_REGEX = Regex("^\\.trashed-(\\d+)-(.+)$", RegexOption.IGNORE_CASE)
    private val SKIP_WALK_DIRS = setOf(
        "node_modules", "__pycache__", ".git", ".gradle", "build", "caches", "cache", "code_cache"
    )

    fun isTrashDirName(name: String): Boolean =
        name.equals(SHARED_TRASH_NAME, ignoreCase = true) ||
            name.equals(LEGACY_TRASH_NAME, ignoreCase = true)

    /** Matches Android's native `.trashed-<expiryEpochSec>-<originalName>` convention. */
    fun isNativeTrashName(name: String): Boolean = NATIVE_TRASH_REGEX.matches(name)

    /** Matches Android MediaProvider `.trashed-*` or `.pending-*` entries. */
    fun isPendingOrTrashedName(name: String): Boolean =
        name.startsWith(".trashed-", ignoreCase = true) ||
            name.startsWith(".pending-", ignoreCase = true)

    /** Extracts `(expiryEpochSec, originalName)` from a `.trashed-<ts>-<name>` filename. */
    fun parseNativeTrashName(name: String): Pair<Long, String>? {
        val m = NATIVE_TRASH_REGEX.matchEntire(name) ?: return null
        val expSec = m.groupValues[1].toLongOrNull() ?: return null
        val origName = m.groupValues[2].takeIf { it.isNotEmpty() } ?: return null
        return expSec to origName
    }

    private fun allocateNativeTrashTarget(dir: File, originalName: String, baseExpirySec: Long): File {
        var exp = baseExpirySec
        var candidate = File(dir, ".trashed-$exp-$originalName")
        var guard = 0
        while (candidate.exists() && guard < 1000) {
            exp++
            guard++
            candidate = File(dir, ".trashed-$exp-$originalName")
        }
        return candidate
    }

    private fun notifyMediaScanner(context: Context, vararg paths: String) {
        val valid = paths.filter { it.isNotBlank() }.distinct().toTypedArray()
        if (valid.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(context.applicationContext, valid, null, null)
        }
    }

    // ---- trash bookkeeping ---------------------------------------------------
    // Items live in their actual folder as `.trashed-<expiryEpochSec>-<name>` (matching
    // Files by Google, Gallery & Android MediaStore). Manifest keys by full trashed path.

    /** One item waiting in the trash, plus everything we remember about it. */
    data class Trashed(
        val item: FileItem,
        val originalPath: String,
        val deletedAt: Long,
        val bytes: Long
    ) {
        /** "Documents", "DCIM/Camera", "Internal storage" — a place, never a date. */
        fun originLabel(): String {
            val refPath = originalPath.ifEmpty { item.path }
            return FileUtils.folderLabel(refPath).orEmpty()
        }
    }

    private data class Origin(val originalPath: String, val deletedAt: Long, val bytes: Long)

    private val trashLock = Any()
    private var originsCache: MutableMap<String, Origin>? = null
    @Volatile private var cachedTrashSnapshot: List<Trashed>? = null
    @Volatile private var lastDeepTrashReconcileUptime: Long = 0L

    private val SKIP_DEEP_TRASH_DIRS = setOf(
        "android", "node_modules", "build", "dist", "target", ".git", ".gradle",
        "codeonthegoprojects", "androidideprojects", "cache", "caches", "thumbnails"
    )

    /** Returns the warm in-memory Trash list in 0 ms when available. */
    fun peekCachedTrash(): List<Trashed>? = cachedTrashSnapshot

    private fun readOrigins(context: Context): MutableMap<String, Origin> {
        synchronized(trashLock) {
            originsCache?.let { return HashMap(it) }
            val out = HashMap<String, Origin>()
            val raw = AppPrefs(context).trashManifest
            if (raw.isNotEmpty()) {
                for (line in raw.split('\n')) {
                    if (line.isBlank()) continue
                    val parts = line.split('\t')
                    if (parts.size < 4) continue
                    out[parts[0]] = Origin(
                        originalPath = parts[1],
                        deletedAt = parts[2].toLongOrNull() ?: 0L,
                        bytes = parts[3].toLongOrNull() ?: 0L
                    )
                }
            }
            originsCache = out
            return HashMap(out)
        }
    }

    private fun writeOrigins(context: Context, entries: Map<String, Origin>) {
        synchronized(trashLock) {
            originsCache = HashMap(entries)
            val raw = entries.entries.joinToString("\n") { (key, o) ->
                val cleanKey = key.replace('\t', ' ').replace('\n', ' ')
                val cleanPath = o.originalPath.replace('\t', ' ').replace('\n', ' ')
                "$cleanKey\t$cleanPath\t${o.deletedAt}\t${o.bytes}"
            }
            AppPrefs(context).trashManifest = raw
        }
    }

    /**
     * Moves [item] to Trash IN PLACE inside its actual parent folder using Android's
     * native `.trashed-<expiryEpochSec>-<originalName>` convention (shared with
     * Files by Google, Google Photos, Samsung My Files, and MediaStore).
     */
    fun moveToTrash(context: Context, item: FileItem, notifyMedia: Boolean = true): File? {
        val src = File(item.path)
        if (!src.exists()) return null
        if (isNativeTrashName(src.name)) return src

        val isDir = src.isDirectory
        val bytes = if (isDir) {
            Repo.folderSize(context, src).takeIf { it > 0L } ?: folderBytesBounded(src, maxFiles = 1500)
        } else {
            item.size.takeIf { it > 0L } ?: src.length()
        }
        val nowMs = System.currentTimeMillis()
        val expirySec = (nowMs / 1000L) + AppPrefs.TRASH_RETENTION_DAYS.toLong() * 86_400L

        val sameParent = src.parentFile
        var dest: File? = null
        var ok = false

        if (sameParent != null && sameParent.canWrite()) {
            val candidate = allocateNativeTrashTarget(sameParent, src.name, expirySec)
            if (src.renameTo(candidate)) {
                dest = candidate
                ok = true
            }
        }
        if (!ok) {
            val fallbackDir = File(FileUtils.internalRoot(), "Download").takeIf { FileUtils.ensureDir(it) }
                ?: FileUtils.internalRoot()
            val candidate = allocateNativeTrashTarget(fallbackDir, src.name, expirySec)
            ok = src.renameTo(candidate) || run {
                try {
                    if (isDir) copyDir(src, candidate, null) else copyFile(src, candidate, null)
                    deleteRecursively(src)
                } catch (_: Exception) {
                    false
                }
            }
            if (ok) dest = candidate
        }

        val finalDest = dest ?: return null
        val destAbs = finalDest.absolutePath
        synchronized(trashLock) {
            val origins = readOrigins(context)
            origins[destAbs] = Origin(src.absolutePath, nowMs, bytes)
            writeOrigins(context, origins)
            cachedTrashSnapshot?.let { prev ->
                val uiItem = FileItem(
                    name = src.name,
                    path = destAbs,
                    isDirectory = isDir,
                    size = if (isDir) 0L else bytes,
                    lastModified = nowMs,
                    extension = if (isDir) "" else FileItem.extensionOf(src.name)
                )
                val entry = Trashed(uiItem, src.absolutePath, nowMs, bytes)
                cachedTrashSnapshot = listOf(entry) + prev.filter { it.item.path != destAbs }
            }
        }
        if (notifyMedia) {
            notifyMediaScanner(context, src.absolutePath, destAbs)
        }
        return finalDest
    }

    /** Notifies MediaStore in a single batch after multi-file trash operations. */
    fun notifyTrashBatch(context: Context, paths: Collection<String>) {
        if (paths.isNotEmpty()) {
            notifyMediaScanner(context, *paths.toTypedArray())
        }
    }

    /** Queries Android MediaStore (API 30+) for system-trashed files (`.trashed-*`). */
    private fun queryMediaStoreTrashedPaths(context: Context): Set<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptySet()
        val out = HashSet<String>()
        try {
            val uri = MediaStore.Files.getContentUri("external")
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            }
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                args,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0)
                    if (!p.isNullOrBlank()) out.add(p)
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /**
     * Lightweight, zero-stat String-first scan over shallow user directories to catch any
     * `.trashed-<ts>-<name>` folder renamed outside MediaStore. Never blocks first paint.
     */
    private fun discoverFilesystemTrashedPaths(): Set<String> {
        val out = HashSet<String>()
        val roots = FileUtils.storageRoots().map { File(it.path) }.ifEmpty { listOf(FileUtils.internalRoot()) }
        val stack = ArrayDeque<Pair<File, Int>>()
        for (r in roots) {
            if (r.isDirectory && r.canRead()) stack.add(r to 0)
        }
        var dirsVisited = 0
        while (stack.isNotEmpty() && dirsVisited < 220) {
            val (dir, depth) = stack.removeFirst()
            if (depth > 3) continue
            dirsVisited++
            val names = try {
                dir.list()
            } catch (_: Exception) {
                null
            } ?: continue
            val parentAbs = dir.absolutePath.trimEnd('/')
            for (name in names) {
                if (name.startsWith(".trashed-", ignoreCase = true) && isNativeTrashName(name)) {
                    out.add("$parentAbs/$name")
                    continue
                }
                if (depth >= 3) continue
                if (name.startsWith(".")) continue
                val lower = name.lowercase()
                if (lower in SKIP_DEEP_TRASH_DIRS || lower in SKIP_WALK_DIRS) continue
                val childPath = "$parentAbs/$name"
                if (Excluder.isAndroidPrivatePath(childPath)) continue
                val child = File(childPath)
                if (child.isDirectory) {
                    stack.add(child to (depth + 1))
                }
            }
        }
        return out
    }

    private fun buildTrashEntriesFromPaths(context: Context, candidatePaths: Set<String>): List<Trashed> {
        val originsSnapshot = synchronized(trashLock) { readOrigins(context) }
        if (candidatePaths.isEmpty()) {
            synchronized(trashLock) {
                if (originsSnapshot.isNotEmpty()) writeOrigins(context, emptyMap())
                cachedTrashSnapshot = emptyList()
            }
            return emptyList()
        }

        val validFiles = ArrayList<File>(candidatePaths.size)
        val validPathSet = HashSet<String>(candidatePaths.size)
        for (p in candidatePaths) {
            val f = File(p)
            if (f.exists() && validPathSet.add(f.absolutePath)) {
                validFiles.add(f)
            }
        }

        val nowMs = System.currentTimeMillis()
        val out = ArrayList<Trashed>(validFiles.size)

        synchronized(trashLock) {
            val origins = readOrigins(context)
            var dirty = false
            if (origins.keys.retainAll(validPathSet)) {
                dirty = true
            }
            for (f in validFiles) {
                val path = f.absolutePath
                val parsed = parseNativeTrashName(f.name)
                val existing = origins[path]
                val cleanDisplayName = when {
                    parsed != null -> parsed.second
                    existing != null && existing.originalPath.isNotEmpty() -> File(existing.originalPath).name.ifEmpty { f.name }
                    else -> f.name
                }
                val origPath = existing?.originalPath?.takeIf { it.isNotEmpty() }
                    ?: File(f.parentFile ?: FileUtils.internalRoot(), cleanDisplayName).absolutePath

                val inferredDeletedAt = when {
                    existing != null && existing.deletedAt > 0L -> existing.deletedAt
                    parsed != null -> {
                        val fromExpiry = (parsed.first - DEFAULT_TRASH_DAYS * 86_400L) * 1000L
                        val mtime = f.lastModified()
                        if (mtime in 946684800000L..nowMs) mtime else fromExpiry.coerceIn(0L, nowMs)
                    }
                    else -> f.lastModified().coerceAtMost(nowMs)
                }
                val isDir = f.isDirectory
                val bytes = existing?.bytes?.takeIf { it > 0L }
                    ?: if (isDir) {
                        Repo.folderSize(context, f).takeIf { it > 0L } ?: folderBytesBounded(f, maxFiles = 800)
                    } else {
                        f.length()
                    }

                if (existing == null) {
                    origins[path] = Origin(origPath, inferredDeletedAt, bytes)
                    dirty = true
                }

                val uiItem = FileItem(
                    name = cleanDisplayName,
                    path = path,
                    isDirectory = isDir,
                    size = if (isDir) 0L else bytes,
                    lastModified = inferredDeletedAt,
                    extension = if (isDir) "" else FileItem.extensionOf(cleanDisplayName)
                )
                out.add(
                    Trashed(
                        item = uiItem,
                        originalPath = origPath,
                        deletedAt = inferredDeletedAt,
                        bytes = bytes
                    )
                )
            }
            if (dirty) writeOrigins(context, origins)
            val sorted = out.sortedByDescending { it.deletedAt }
            cachedTrashSnapshot = sorted
            return sorted
        }
    }

    /**
     * Instant (< 4 ms) Trash snapshot backed by in-memory manifest + Android MediaStore
     * trashed index, with zero recursive directory walks.
     */
    fun trashEntriesFast(context: Context): List<Trashed> {
        val discoveredPaths = LinkedHashSet<String>()
        val originsSnapshot = synchronized(trashLock) { readOrigins(context) }
        for (key in originsSnapshot.keys) {
            if (key.startsWith("/")) discoveredPaths.add(key)
        }
        discoveredPaths.addAll(queryMediaStoreTrashedPaths(context))
        return buildTrashEntriesFromPaths(context, discoveredPaths)
    }

    /**
     * Optional background pass (throttled to once every 90s) catching any external
     * `.trashed-*` folder not reported by MediaStore. Returns non-null ONLY when a
     * previously unknown trashed path was actually discovered.
     */
    fun reconcileFilesystemTrashIfNeeded(context: Context, force: Boolean = false): List<Trashed>? {
        val now = android.os.SystemClock.uptimeMillis()
        if (!force && lastDeepTrashReconcileUptime > 0L && now - lastDeepTrashReconcileUptime < 90_000L) {
            return null
        }
        lastDeepTrashReconcileUptime = now
        val fsPaths = discoverFilesystemTrashedPaths()
        if (fsPaths.isEmpty()) return null
        val known = cachedTrashSnapshot?.mapTo(HashSet()) { it.item.path } ?: emptySet()
        if (fsPaths.all { it in known }) return null

        val merged = LinkedHashSet<String>(known.size + fsPaths.size)
        merged.addAll(known)
        val originsSnapshot = synchronized(trashLock) { readOrigins(context) }
        for (key in originsSnapshot.keys) {
            if (key.startsWith("/")) merged.add(key)
        }
        merged.addAll(queryMediaStoreTrashedPaths(context))
        merged.addAll(fsPaths)
        return buildTrashEntriesFromPaths(context, merged)
    }

    /** Where a restore landed, and whether the name had to change to get there. */
    data class RestoreResult(val dest: File, val renamed: Boolean)

    /** Resolves an item to its top-level Trash entry, including descendants. */
    fun trashEntryContaining(context: Context, file: File): Trashed? {
        val entries = peekCachedTrash() ?: trashEntriesFast(context)
        val child = runCatching { file.canonicalFile }.getOrNull() ?: return null
        return entries.filter { entry ->
            val root = runCatching { File(entry.item.path).canonicalFile }.getOrNull() ?: return@filter false
            child == root || (root.isDirectory && child.path.startsWith(root.path.trimEnd('/') + "/"))
        }.maxByOrNull { it.item.path.length }
    }

    /**
     * Restores [item] into [destDir], or right back in place inside its original folder
     * when [destDir] is null, stripping the `.trashed-<timestamp>-` prefix cleanly.
     */
    fun restoreTo(context: Context, item: FileItem, destDir: File?): RestoreResult? {
        val src = File(item.path)
        if (!src.exists()) return null

        val owner = trashEntryContaining(context, src)
        if (owner != null && src.absolutePath != owner.item.path) {
            if (destDir != null || owner.originalPath.isBlank()) return null
            val root = File(owner.item.path)
            val originalRoot = File(owner.originalPath)
            val original = TrashPathRules.originalPath(root, originalRoot, src) ?: return null
            val parent = original.parentFile ?: return null
            if ((!parent.isDirectory && !parent.mkdirs()) || !parent.canWrite()) return null
            if (TrashPathRules.originalPath(root, originalRoot, src) != original) return null
            val dest = FileUtils.uniqueFile(original)
            // Refuse unsafe cross-volume fallback; the original stays in Trash on failure.
            if (!src.renameTo(dest)) return null
            notifyMediaScanner(context, src.absolutePath, dest.absolutePath)
            return RestoreResult(dest, dest.name != original.name)
        }

        val recordedOrigin = synchronized(trashLock) {
            readOrigins(context)[src.absolutePath]?.originalPath.orEmpty()
        }
        val cleanName = parseNativeTrashName(src.name)?.second
            ?: recordedOrigin.takeIf { it.isNotEmpty() }?.let { File(it).name }
            ?: item.name.takeIf { !isNativeTrashName(it) }
            ?: src.name

        val target = if (destDir != null) {
            destDir
        } else {
            val sameDir = src.parentFile
            val origParent = if (recordedOrigin.isNotEmpty()) File(recordedOrigin).parentFile else sameDir
            when {
                origParent != null && (origParent.exists() || origParent.mkdirs()) && origParent.canWrite() -> origParent
                sameDir != null && sameDir.exists() && sameDir.canWrite() -> sameDir
                else -> FileUtils.internalRoot()
            }
        }
        FileUtils.ensureDir(target)
        val original = File(target, cleanName)
        if (destDir == null && src.isDirectory && !java.nio.file.Files.isSymbolicLink(src.toPath()) &&
            original.isDirectory && !java.nio.file.Files.isSymbolicLink(original.toPath())) {
            val merged = try {
                TrashFolderMerge.merge(src, original, FileUtils::uniqueFile)
            } catch (_: Exception) {
                return null
            }
            forgetTrashEntry(context, src.absolutePath)
            notifyMediaScanner(context, src.absolutePath, original.absolutePath)
            return RestoreResult(original, merged.renamedConflicts)
        }
        val dest = FileUtils.uniqueFile(original)
        val ok = src.renameTo(dest) || run {
            try {
                if (src.isDirectory) copyDir(src, dest, null) else copyFile(src, dest, null)
                deleteRecursively(src)
            } catch (_: Exception) {
                false
            }
        }
        if (!ok) return null
        forgetTrashEntry(context, src.absolutePath)
        notifyMediaScanner(context, src.absolutePath, dest.absolutePath)
        return RestoreResult(dest, dest.name != cleanName)
    }

    fun forgetTrashEntry(context: Context, trashPathOrName: String) {
        synchronized(trashLock) {
            val origins = readOrigins(context)
            var changed = origins.remove(trashPathOrName) != null
            val baseName = File(trashPathOrName).name
            if (origins.remove(baseName) != null) changed = true
            if (changed) writeOrigins(context, origins)
            cachedTrashSnapshot?.let { prev ->
                cachedTrashSnapshot = prev.filter {
                    it.item.path != trashPathOrName && File(it.item.path).name != baseName
                }
            }
        }
    }

    private fun deleteTrashTree(target: File): Boolean {
        if (java.nio.file.Files.isSymbolicLink(target.toPath())) return target.delete()
        if (target.isDirectory) {
            val children = target.listFiles() ?: return false
            for (child in children) if (!deleteTrashTree(child)) return false
        }
        return target.delete()
    }

    fun deleteForever(context: Context, item: FileItem): Boolean {
        val f = File(item.path)
        val path = f.absolutePath
        val owner = trashEntryContaining(context, f)
        val ok = deleteTrashTree(f)
        if (ok) {
            if (owner == null || owner.item.path == path) forgetTrashEntry(context, path)
            notifyMediaScanner(context, path)
        }
        return ok
    }

    /** Empty the whole trash. Returns (items removed, bytes freed). */
    fun emptyTrash(context: Context): Pair<Int, Long> {
        var n = 0
        var freed = 0L
        val deletedPaths = ArrayList<String>()
        val current = cachedTrashSnapshot ?: trashEntriesFast(context)
        for (t in current) {
            val f = File(t.item.path)
            val p = f.absolutePath
            val ok = deleteTrashTree(f)
            if (ok) {
                n++
                freed += t.bytes
                deletedPaths.add(p)
                forgetTrashEntry(context, p)
            }
        }
        if (deletedPaths.isNotEmpty()) {
            notifyMediaScanner(context, *deletedPaths.toTypedArray())
        }
        return Pair(n, freed)
    }

    @Volatile private var purging = false

    /**
     * Auto-empty: drop anything trashed more than [days] days ago (or past its
     * `.trashed-<expirySec>-` timestamp when retention is active).
     */
    fun purgeExpiredTrash(context: Context, days: Int = AppPrefs.TRASH_RETENTION_DAYS): Pair<Int, Long> {
        if (days <= 0 || purging) return Pair(0, 0L)
        purging = true
        try {
            val nowMs = System.currentTimeMillis()
            val cutoff = nowMs - days.toLong() * 24L * 60L * 60L * 1000L
            val nowSec = nowMs / 1000L
            var n = 0
            var freed = 0L
            val purgedPaths = ArrayList<String>()
            val snapshot = cachedTrashSnapshot ?: trashEntriesFast(context)
            for (t in snapshot) {
                val f = File(t.item.path)
                val parsedExp = parseNativeTrashName(f.name)?.first ?: Long.MAX_VALUE
                val expiredByAge = t.deletedAt in 1..cutoff
                val expiredByFileStamp = parsedExp <= nowSec
                if (!expiredByAge && !expiredByFileStamp) continue
                val p = f.absolutePath
                val ok = deleteTrashTree(f)
                if (ok) {
                    n++
                    freed += t.bytes
                    forgetTrashEntry(context, p)
                    purgedPaths.add(p)
                }
            }
            if (purgedPaths.isNotEmpty()) {
                notifyMediaScanner(context, *purgedPaths.toTypedArray())
            }
            return Pair(n, freed)
        } finally {
            purging = false
        }
    }

    /** Bounded byte scan so an unindexed folder in Trash never blocks for seconds. */
    private fun folderBytesBounded(dir: File, maxFiles: Int): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty() && visited < maxFiles) {
            val cur = stack.removeFirst()
            val kids = try { cur.listFiles() } catch (_: Exception) { null } ?: continue
            for (k in kids) {
                visited++
                if (k.isDirectory) stack.add(k)
                else total += k.length().coerceAtLeast(0L)
                if (visited >= maxFiles) break
            }
        }
        return total
    }

    /** Recursive byte count — so a trashed folder never reports 0 B. */
    fun folderBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        dir.listFiles()?.forEach { total += folderBytes(it) }
        return total
    }

    fun deleteRecursively(f: File): Boolean {
        if (!f.exists()) return true
        if (f.isDirectory) {
            val children = f.listFiles() ?: emptyArray()
            for (c in children) deleteRecursively(c)
        }
        return f.delete()
    }

    fun archiveInputBytes(items: List<FileItem>): Long {
        fun walkBytes(f: File): Long {
            if (!f.exists() || java.nio.file.Files.isSymbolicLink(f.toPath())) return 0L
            if (f.isFile) return f.length().coerceAtLeast(0L)
            var sum = 0L
            for (c in f.listFiles().orEmpty()) {
                sum += walkBytes(c)
            }
            return sum
        }
        return items.sumOf { walkBytes(File(it.path)) }
    }

    /** Compresses [items] into a `.zip` in [destDir] (plain Deflate/Store or WinZip AES-256). */
    fun compress(
        items: List<FileItem>,
        destDir: File,
        name: String? = null,
        level: Int = java.util.zip.Deflater.BEST_COMPRESSION,
        password: CharArray? = null,
        cancelled: java.util.concurrent.atomic.AtomicBoolean? = null,
        onProgress: ((Int) -> Unit)? = null,
        format: ArchiveFormat = ArchiveFormat.ZIP
    ): File? {
        if (items.isEmpty()) return null
        if (format != ArchiveFormat.ZIP) {
            if (password != null && password.isNotEmpty()) return null
            val fallback = if (items.size == 1) File(items[0].path).name else "Archive"
            val archiveName = format.fileName(name?.takeIf { it.isNotBlank() } ?: fallback)
            val output = FileUtils.uniqueFile(File(destDir, archiveName))
            val totalBytes = archiveInputBytes(items).coerceAtLeast(1L)
            return if (NativeArchiveWriter.write(items, output, format, totalBytes, cancelled, onProgress)) output else null
        }
        val zipName = when {
            !name.isNullOrBlank() -> if (name.trim().endsWith(".zip", true)) name.trim()
            else name.trim() + ".zip"
            items.size == 1 && !items[0].isDirectory ->
                items[0].name.substringBeforeLast('.') + ".zip"
            items.size == 1 -> items[0].name + ".zip"
            else -> "Archive.zip"
        }
        val total = archiveInputBytes(items).coerceAtLeast(1L)
        val zipFile = FileUtils.uniqueFile(File(destDir, zipName))

        if (password != null && password.isNotEmpty()) {
            val ok = ZipEncrypt.writeEncryptedZip(
                items = items,
                outZipFile = zipFile,
                password = password,
                level = level,
                totalInputBytes = total,
                cancelled = cancelled,
                onProgress = onProgress
            )
            return if (ok && zipFile.exists()) zipFile else null
        }

        var written = 0L
        var lastReported = -1
        return try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile), 64 * 1024)).use { zip ->
                zip.setLevel(level)
                for (item in items) {
                    if (cancelled?.get() == true) throw Cancelled()
                    val f = File(item.path)
                    if (f.isDirectory) {
                        addDirToZip(f, f.name, zip, cancelled) { bytes ->
                            written += bytes
                            val pct = ((written * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastReported) {
                                lastReported = pct
                                onProgress?.invoke(pct)
                            }
                        }
                    } else {
                        addFileToZip(f, f.name, zip, cancelled) { bytes ->
                            written += bytes
                            val pct = ((written * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastReported) {
                                lastReported = pct
                                onProgress?.invoke(pct)
                            }
                        }
                    }
                }
            }
            onProgress?.invoke(100)
            zipFile
        } catch (e: Exception) {
            // A half-written archive is worse than none: it looks like a backup.
            runCatching { zipFile.delete() }
            null
        }
    }

    /**
     * Expands [items] into concrete files ready for Android's Sharesheet.
     * Directories cannot be shared as raw FileProvider URIs (receiving apps reject
     * directory descriptors with EISDIR), so any selected folder expands into the
     * regular files inside it (capped at [maxFiles] so huge trees stay responsive).
     */
    fun collectShareableFiles(items: List<FileItem>, maxFiles: Int = 250): List<File> {
        val out = ArrayList<File>()
        fun walk(file: File) {
            if (out.size >= maxFiles || !file.exists()) return
            if (file.isDirectory) {
                val children = file.listFiles() ?: return
                for (child in children) {
                    if (out.size >= maxFiles) break
                    if (child.name.startsWith(".")) continue
                    walk(child)
                }
            } else if (file.isFile) {
                out.add(file)
            }
        }
        for (item in items) {
            if (out.size >= maxFiles) break
            walk(File(item.path))
        }
        return out
    }

    private fun resolveSafeShareFile(context: Context, raw: File): File? {
        val f = runCatching { raw.canonicalFile }.getOrNull() ?: return null
        if (!f.isFile || !f.canRead()) return null
        val abs = f.absolutePath
        val privateDataRoot = context.dataDir.absolutePath.trimEnd('/')
        if (abs == privateDataRoot || abs.startsWith("$privateDataRoot/")) return null
        return f
    }

    fun shareFiles(context: Context, files: List<File>): Boolean {
        if (files.isEmpty()) return false
        val validFiles = ArrayList<File>(files.size)
        val uris = ArrayList<android.net.Uri>(files.size)
        for (raw in files) {
            val f = resolveSafeShareFile(context, raw) ?: continue
            try {
                uris.add(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f))
                validFiles.add(f)
            } catch (_: Exception) {
                // skip
            }
        }
        if (uris.isEmpty()) return false
        val clip = android.content.ClipData.newRawUri("", uris[0]).apply {
            for (i in 1 until uris.size) {
                addItem(android.content.ClipData.Item(uris[i]))
            }
        }
        val intent = if (uris.size == 1) {
            val ext = FileItem.extensionOf(validFiles[0].name)
            Intent(Intent.ACTION_SEND).apply {
                type = FileUtils.mimeTypeOf(ext)
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }.apply {
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, context.getString(com.supafile.app.R.string.action_share)).apply {
            if (context !is android.app.Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            putExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(
                    android.content.ComponentName(context, com.supafile.app.ui.ExternalOpenActivity::class.java)
                )
            )
        }
        context.startActivity(chooser)
        return true
    }

    fun share(context: Context, items: List<FileItem>): Boolean {
        if (items.isEmpty()) return false
        val files = collectShareableFiles(items)
        return shareFiles(context, files)
    }

    fun open(context: Context, item: FileItem): Boolean {
        val f = resolveSafeShareFile(context, File(item.path)) ?: return false
        val ext = FileItem.extensionOf(item.name).ifEmpty { item.extension.lowercase(Locale.ROOT) }
        if (ext == "apk" && context is com.supafile.app.MainActivity) {
            context.installApkFile(f)
            return true
        }
        val uri = try {
            FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f)
        } catch (_: Exception) {
            return false
        }
        val mime = FileUtils.mimeTypeOf(ext)
        val pm = context.packageManager

        fun buildViewIntent(type: String): Intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            clipData = android.content.ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        fun hasExternalHandler(intent: Intent): Boolean =
            pm.queryIntentActivities(intent, 0)
                .any { it.activityInfo?.packageName != context.packageName }

        var viewIntent = buildViewIntent(mime)
        if (!hasExternalHandler(viewIntent) && mime != "*/*") {
            viewIntent = buildViewIntent("*/*")
        }
        if (!hasExternalHandler(viewIntent)) {
            return false
        }

        val chooser = Intent.createChooser(
            viewIntent,
            context.getString(com.supafile.app.R.string.action_open_with)
        ).apply {
            if (context !is android.app.Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            putExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(
                    android.content.ComponentName(context, com.supafile.app.MainActivity::class.java),
                    android.content.ComponentName(context, com.supafile.app.ui.ExternalOpenActivity::class.java)
                )
            )
        }
        return try {
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun copyFile(src: File, dest: File, progress: Progress?) {
        FileUtils.ensureDir(dest.parentFile ?: File("."))
        val total = src.length()
        if (total > 0L) {
            val transferred = try {
                FileInputStream(src).channel.use { inCh ->
                    FileOutputStream(dest).channel.use { outCh ->
                        var pos = 0L
                        val chunk = 4L * 1024L * 1024L
                        while (pos < total) {
                            if (progress?.cancelled == true) throw Cancelled()
                            val count = minOf(chunk, total - pos)
                            val n = inCh.transferTo(pos, count, outCh)
                            if (n <= 0L) break
                            pos += n
                            progress?.add(n)
                        }
                        pos == total
                    }
                }
            } catch (c: Cancelled) {
                throw c
            } catch (_: Throwable) {
                false
            }
            if (transferred) {
                runCatching { dest.setLastModified(src.lastModified()) }
                return
            }
        }
        FileInputStream(src).use { input ->
            BufferedOutputStream(FileOutputStream(dest), 64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (progress?.cancelled == true) throw Cancelled()
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    progress?.add(read.toLong())
                }
            }
        }
        runCatching { dest.setLastModified(src.lastModified()) }
    }

    private fun copyDir(src: File, dest: File, progress: Progress?) {
        // Never treat an unreadable folder as an empty, successfully copied folder.
        val children = src.listFiles() ?: throw IOException("Cannot read folder: $src")
        if (!FileUtils.ensureDir(dest)) throw IOException("Cannot create folder: $dest")
        for (child in children) {
            if (progress?.cancelled == true) throw Cancelled()
            val target = File(dest, child.name)
            if (child.isDirectory) copyDir(child, target, progress) else copyFile(child, target, progress)
        }
    }

    private fun addFileToZip(
        file: File,
        entryName: String,
        zip: ZipOutputStream,
        cancelled: java.util.concurrent.atomic.AtomicBoolean?,
        onBytes: (Long) -> Unit
    ) {
        FileInputStream(file).use { input ->
            val entry = ZipEntry(entryName)
            // Keep the original timestamp: an archive that resets every date is
            // an archive you cannot sort afterwards.
            runCatching { entry.time = file.lastModified() }
            zip.putNextEntry(entry)
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (cancelled?.get() == true) throw Cancelled()
                val read = input.read(buffer)
                if (read <= 0) break
                zip.write(buffer, 0, read)
                onBytes(read.toLong())
            }
            zip.closeEntry()
        }
    }

    private fun addDirToZip(
        dir: File,
        baseName: String,
        zip: ZipOutputStream,
        cancelled: java.util.concurrent.atomic.AtomicBoolean?,
        onBytes: (Long) -> Unit
    ) {
        if (cancelled?.get() == true) throw Cancelled()
        val children = dir.listFiles().orEmpty()
        // An empty folder still deserves its entry, or the tree loses a branch.
        if (children.isEmpty()) {
            runCatching {
                zip.putNextEntry(ZipEntry("$baseName/"))
                zip.closeEntry()
            }
            return
        }
        for (child in children) {
            if (cancelled?.get() == true) throw Cancelled()
            val entryName = "$baseName/${child.name}"
            if (child.isDirectory) addDirToZip(child, entryName, zip, cancelled, onBytes)
            else addFileToZip(child, entryName, zip, cancelled, onBytes)
        }
    }
}

