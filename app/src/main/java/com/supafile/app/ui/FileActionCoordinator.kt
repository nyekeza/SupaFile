package com.supafile.app.ui

import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.Archives
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.BiometricAuth
import com.supafile.app.util.Notify
import java.io.File

/**
 * Coordinates all file-mutation workflows hosted by [MainActivity]:
 * clipboard staging, paste & conflict-aware copy/move with Undo, Trash move/restore/purge,
 * permanent deletion, Vault staging/encryption, Wi-Fi Beam, Share, and archive extraction.
 */
internal class FileActionCoordinator(private val activity: MainActivity) {

    fun moveSelectionToVault(items: List<FileItem>) {
        val storageRoots = FileUtils.storageRoots().map { it.path.trimEnd('/') }.toSet()
        val eligible = items.filter {
            !it.path.startsWith("archive://") && !storageRoots.contains(it.path.trimEnd('/'))
        }
        if (eligible.isEmpty()) return
        val locked = eligible.firstOrNull { activity.prefs.containsOrIsLockedFolder(it.path) }
        if (locked != null) {
            activity.notifyLockedFolderRestricted(locked.name)
            return
        }
        if (!BiometricAuth.ensureDeviceSecured(activity)) return

        activity.endSelection()

        val appCtx = activity.applicationContext
        val staged = VaultManager.stageInstantMoveToVault(appCtx, eligible)
        if (staged.isEmpty()) return
        activity.refreshCurrent()
        Notify.show(
            context = activity,
            message = activity.getString(R.string.vault_moved_count, staged.size),
            topCentered = true,
            iconRes = R.drawable.ic_shield
        )

        AppExecutors.io {
            val movedCount = VaultManager.commitStagedMoveToVault(appCtx, staged)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                BrowseFragment.invalidateDirSnapshots()
                if (movedCount == 0) {
                    activity.refreshCurrent()
                } else {
                    (activity.currentFragment() as? VaultFragment)?.refresh()
                    activity.refreshHomeIfCached()
                    activity.updateDrawerStorage()
                }
            }
        }
    }

    fun beamSelection(items: List<FileItem>) {
        if (items.isEmpty()) return
        val cleanItems = items.filter { !it.path.startsWith("archive://") }
        if (cleanItems.isEmpty()) return
        activity.endSelection()
        WifiTransferSheet.show(activity, cleanItems)
    }

    fun shareSelection(items: List<FileItem>) {
        if (items.isEmpty()) return
        if (items.none { it.isDirectory }) {
            if (FileOps.share(activity, items)) {
                activity.endSelection()
            }
            return
        }
        AppExecutors.io {
            val files = FileOps.collectShareableFiles(items)
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                if (files.isEmpty()) {
                    activity.showSnackbar(activity.getString(R.string.meta_folder_empty))
                } else if (FileOps.shareFiles(activity, files)) {
                    activity.endSelection()
                }
            }
        }
    }

    fun stageClipboard(items: List<FileItem>, isCut: Boolean) {
        if (items.isEmpty()) return
        val virtualArchive = Archives.parseVirtualUri(items.first().path)?.first
        if (virtualArchive == null && isCut) {
            val lockedItem = items.firstOrNull { activity.prefs.containsOrIsLockedFolder(it.path) }
            if (lockedItem != null) {
                activity.notifyLockedFolderRestricted(lockedItem.name)
                return
            }
        }
        if (virtualArchive != null) {
            val fb = activity.folderBrowse()
            if (fb != null &&
                fb.currentArchiveFile()?.absolutePath == virtualArchive.absolutePath &&
                activity.hasActiveSelection()
            ) {
                fb.extractSelectedArchiveItems()
                return
            }
            val sel = items
                .mapNotNull { it.path.substringAfter("!/", "").takeIf { rel -> rel.isNotEmpty() } }
                .toSet()
            val firstTrimmed = sel.firstOrNull()?.trimEnd('/').orEmpty()
            val parentStrip = firstTrimmed.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            ArchiveBrowserSheet.stageForExtraction(
                activity = activity,
                archiveFile = virtualArchive,
                selectedPrefixes = sel,
                stripPrefix = parentStrip
            )
        } else {
            FileOps.setClipboard(items, isCut = isCut)
            activity.endSelection()
            activity.notifyClipboardChanged()
        }
    }

    fun deleteItems(items: List<FileItem>, permanent: Boolean) {
        if (items.isEmpty()) return
        val count = items.size
        val who = if (count == 1) items[0].name else activity.getString(R.string.items_count, count)
        val appCtx = activity.applicationContext

        if (permanent) {
            val trashFrag = activity.currentFragment() as? TrashFragment
            val totalBytes = items.sumOf { item ->
                trashFrag?.bytesOf(item.path)?.takeIf { it > 0L }
                    ?: if (item.isDirectory) Repo.folderSize(appCtx, File(item.path)) else item.size
            }
            DialogCard.confirm(
                context = activity,
                title = activity.getString(R.string.confirm_erase_title, who),
                body = activity.getString(R.string.confirm_erase_body, FileUtils.formatSize(totalBytes)),
                action = activity.getString(R.string.action_erase),
                danger = true
            ) {
                runPermanentDelete(items)
            }
            return
        }

        val lockedItem = items.firstOrNull { activity.prefs.containsOrIsLockedFolder(it.path) }
        if (lockedItem != null) {
            activity.notifyLockedFolderRestricted(lockedItem.name)
            return
        }
        if (activity.prefs.confirmDelete) {
            val totalBytes = items.sumOf {
                if (it.isDirectory) Repo.folderSize(appCtx, File(it.path)).takeIf { b -> b > 0 } ?: 0L
                else it.size
            }
            DialogCard.confirm(
                context = activity,
                title = activity.getString(R.string.confirm_delete_title, who),
                body = activity.getString(R.string.confirm_delete_body, FileUtils.formatSize(totalBytes)),
                action = activity.getString(R.string.action_move_to_trash),
                danger = true
            ) {
                runMoveToTrash(items)
            }
        } else {
            runMoveToTrash(items)
        }
    }

    private fun runMoveToTrash(items: List<FileItem>) {
        val ctx = activity.applicationContext
        val total = items.size.coerceAtLeast(1)
        val task = activity.startTask(
            title = activity.getString(R.string.action_move_to_trash),
            iconRes = R.drawable.ic_trash,
            initialDetail = "${items.size} items",
            cancellable = items.size > 1,
            indeterminate = items.size <= 1
        )
        AppExecutors.io {
            val trashedFiles = mutableListOf<FileItem>()
            val removedPaths = ArrayList<String>(items.size)
            val mediaNotifyPaths = ArrayList<String>(items.size * 2)
            val parents = HashSet<String>()
            for ((idx, item) in items.withIndex()) {
                if (task.cancelled.get()) break
                if (items.size > 1) {
                    task.update(
                        percent = ((idx * 100) / total).coerceIn(0, 100),
                        detail = "${idx + 1} / $total · ${item.name}"
                    )
                }
                val dest = FileOps.moveToTrash(ctx, item, notifyMedia = false) ?: continue
                trashedFiles.add(FileItem.fromFile(dest))
                removedPaths.add(item.path)
                mediaNotifyPaths.add(item.path)
                mediaNotifyPaths.add(dest.absolutePath)
                File(item.path).parentFile?.let { parents.add(it.absolutePath) }
            }
            Repo.forgetPaths(ctx, removedPaths)
            FileOps.notifyTrashBatch(ctx, mediaNotifyPaths)
            BrowseFragment.invalidateDirSnapshots()
            for (p in parents) Repo.indexDirectory(ctx, File(p))
            val wasCancelled = task.cancelled.get()
            task.finish()
            activity.runOnUiThread {
                activity.endSelection()
                activity.refreshCurrent()
                if (trashedFiles.isEmpty()) {
                    if (wasCancelled) {
                        activity.showSnackbar(activity.getString(R.string.task_cancelled))
                    } else {
                        Notify.show(activity, activity.getString(R.string.msg_trash_failed), error = true)
                    }
                } else {
                    activity.showSnackbar(
                        activity.getString(R.string.msg_moved_to_trash),
                        activity.getString(R.string.action_undo)
                    ) {
                        restoreItemsFromTrash(trashedFiles)
                    }
                }
            }
        }
    }

    private fun runPermanentDelete(items: List<FileItem>) {
        val ctx = activity.applicationContext
        val total = items.size.coerceAtLeast(1)
        val task = activity.startTask(
            title = activity.getString(R.string.action_delete_forever),
            iconRes = R.drawable.ic_delete,
            initialDetail = "${items.size} items",
            cancellable = items.size > 1,
            indeterminate = items.size <= 1
        )
        AppExecutors.io {
            var deleted = 0
            var freed = 0L
            for ((idx, item) in items.withIndex()) {
                if (task.cancelled.get()) break
                if (items.size > 1) {
                    task.update(
                        percent = ((idx * 100) / total).coerceIn(0, 100),
                        detail = "${idx + 1} / $total · ${item.name}"
                    )
                }
                val bytes = FileOps.sizeOf(File(item.path))
                if (FileOps.deleteForever(ctx, item)) {
                    deleted++
                    freed += bytes
                }
            }
            val finalDeleted = deleted
            val finalFreed = freed
            task.finish()
            activity.runOnUiThread {
                activity.endSelection()
                activity.refreshCurrent()
                activity.updateDrawerStorage()
                if (finalDeleted > 0) {
                    val countText = activity.resources.getQuantityString(
                        R.plurals.msg_deleted_items,
                        finalDeleted,
                        finalDeleted
                    )
                    activity.showSnackbar(
                        activity.getString(R.string.msg_erased_summary, countText, FileUtils.formatSize(finalFreed))
                    )
                }
            }
        }
    }

    fun restoreItemsFromTrash(items: List<FileItem>) {
        if (items.isEmpty()) return
        val ctx = activity.applicationContext
        val total = items.size.coerceAtLeast(1)
        val task = activity.startTask(
            title = activity.getString(R.string.action_restore),
            iconRes = R.drawable.ic_replay,
            initialDetail = "${items.size} items",
            cancellable = items.size > 1,
            indeterminate = items.size <= 1
        )
        AppExecutors.io {
            var restored = 0
            var renamed = 0
            var failed = 0
            val parents = HashSet<String>()
            for ((idx, item) in items.withIndex()) {
                if (task.cancelled.get()) break
                if (items.size > 1) {
                    task.update(
                        percent = ((idx * 100) / total).coerceIn(0, 100),
                        detail = "${idx + 1} / $total · ${item.name}"
                    )
                }
                val res = FileOps.restoreTo(ctx, item, null)
                if (res == null) { failed++; continue }
                restored++
                if (res.renamed) renamed++
                res.dest.parentFile?.let { parents.add(it.absolutePath) }
            }
            for (p in parents) Repo.indexDirectory(ctx, File(p))
            DirSnapshotCache.invalidate()
            com.supafile.app.engine.StorageAnalyzerEngine.invalidateCache()
            val finalRestored = restored
            val finalRenamed = renamed
            val finalFailed = failed
            task.finish()
            activity.runOnUiThread {
                activity.endSelection()
                activity.refreshCurrent()
                activity.updateDrawerStorage()
                if (finalFailed > 0) {
                    activity.showSnackbar(activity.getString(R.string.trash_restore_failed_count, finalFailed))
                } else if (finalRestored > 0) {
                    val base = activity.resources.getQuantityString(
                        R.plurals.msg_restored_items,
                        finalRestored,
                        finalRestored
                    )
                    val suffix = if (finalRenamed > 0) {
                        activity.getString(R.string.msg_renamed_clash_suffix, finalRenamed)
                    } else ""
                    activity.showSnackbar(base + suffix)
                }
            }
        }
    }

    fun restoreAllFromTrash(entries: List<FileOps.Trashed>) {
        if (entries.isEmpty()) return
        restoreItemsFromTrash(entries.map { it.item })
    }

    fun confirmEmptyTrash(count: Int, bytes: Long) {
        if (count <= 0) {
            activity.showSnackbar(activity.getString(R.string.msg_trash_empty))
            return
        }
        DialogCard.confirm(
            context = activity,
            title = activity.getString(R.string.trash_empty_confirm_title),
            body = activity.getString(R.string.trash_empty_confirm_msg, count, FileUtils.formatSize(bytes)),
            action = activity.getString(R.string.action_empty_trash),
            danger = true
        ) {
            val ctx = activity.applicationContext
            val task = activity.startTask(
                title = activity.getString(R.string.action_empty_trash),
                iconRes = R.drawable.ic_trash,
                initialDetail = FileUtils.formatSize(bytes),
                cancellable = false,
                indeterminate = true
            )
            AppExecutors.io {
                val (removed, freed) = FileOps.emptyTrash(ctx)
                task.finish()
                activity.runOnUiThread {
                    activity.endSelection()
                    activity.refreshCurrent()
                    activity.updateDrawerStorage()
                    val countText = activity.resources.getQuantityString(
                        R.plurals.msg_deleted_items,
                        removed,
                        removed
                    )
                    activity.showSnackbar(
                        activity.getString(R.string.msg_erased_summary, countText, FileUtils.formatSize(freed))
                    )
                }
            }
        }
    }

    fun purgeTrash() {
        val ctx = activity.applicationContext
        AppExecutors.index {
            FileOps.trashEntriesFast(ctx)
            FileOps.purgeExpiredTrash(ctx)
        }
    }

    fun pasteHere(destOverride: File? = null) {
        val clip = FileOps.clipboard
        if (clip.isEmpty()) return
        val fb = activity.folderBrowse()
        val target = destOverride
            ?: if (fb != null && !fb.isShowingArchive() && !fb.isShowingCategoryOrAlbum()) {
                fb.currentDirectory()
            } else {
                activity.browseDir
            }
        if (FileOps.stagedExtract != null) {
            ArchiveBrowserSheet.runStagedExtraction(activity, target)
            return
        }
        runTransferToDir(
            items = clip,
            dest = target,
            isCut = FileOps.clipboardIsCut,
            clearClipboardOnFinish = true
        )
    }

    private fun runTransferToDir(
        items: List<FileItem>,
        dest: File,
        isCut: Boolean,
        clearClipboardOnFinish: Boolean
    ) {
        if (items.isEmpty()) return
        val ctx = activity.applicationContext

        if (!isCut) {
            val needed = items.sumOf { FileOps.sizeOfItem(it) }
            val free = FileUtils.storageStats(dest).freeBytes
            if (free > 0L && needed > free) {
                Notify.show(
                    activity,
                    activity.getString(R.string.msg_not_enough_space, FileUtils.formatSize(needed)),
                    error = true
                )
                return
            }
        }

        val destDisplay = FileUtils.displayName(dest)
        val task = activity.startTask(
            title = if (isCut) {
                "${activity.getString(R.string.action_move_to)} $destDisplay"
            } else {
                "${activity.getString(R.string.action_copy_to)} $destDisplay"
            },
            iconRes = if (isCut) R.drawable.ic_cut else R.drawable.ic_copy,
            initialDetail = "${items.size} items",
            cancellable = true,
            indeterminate = true
        )

        val progress = FileOps.Progress(
            onBytes = { done, total ->
                val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else null
                val detail = if (total > 0L) {
                    "${FileUtils.formatSize(done)} / ${FileUtils.formatSize(total)}"
                } else ""
                task.update(percent = pct, detail = detail)
            },
            isCancelled = { task.cancelled.get() }
        )

        val incomingLabel = activity.getString(R.string.conflict_incoming_label)
        AppExecutors.io {
            if (isCut) {
                val moves = FileOps.moveTo(
                    items = items,
                    destDir = dest,
                    progress = progress,
                    incomingLabel = incomingLabel,
                    onConflict = { q -> ArchiveBrowserSheet.resolveConflictInteractive(activity, q) }
                )
                for ((from, to) in moves) {
                    activity.prefs.relocateLockedPaths(from, to)
                    Repo.forget(ctx, from)
                    if (clearClipboardOnFinish) FileOps.removeFromClipboard(from)
                }
                for (it in items) {
                    if (!File(it.path).exists()) {
                        Repo.forget(ctx, it.path)
                        if (clearClipboardOnFinish) FileOps.removeFromClipboard(it.path)
                    }
                }
                Repo.indexDirectory(ctx, dest)
                // Keep skipped or unsuccessful cut items available for another attempt.
                val wasCancelled = task.cancelled.get()
                task.finish()
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    activity.endSelection()
                    activity.notifyClipboardChanged()
                    activity.refreshCurrent()
                    activity.updateDrawerStorage()
                    if (progress.lastFailure != null) {
                        activity.showSnackbar(activity.getString(R.string.file_operation_partial_failure, progress.lastFailure))
                    } else if (progress.overwrittenCount > 0) {
                        activity.showSnackbar(
                            activity.resources.getQuantityString(R.plurals.msg_moved_items,
                                moves.size + progress.overwrittenCount, moves.size + progress.overwrittenCount)
                        )
                    } else if (moves.isNotEmpty()) {
                        activity.showSnackbar(
                            activity.resources.getQuantityString(R.plurals.msg_moved_items, moves.size, moves.size),
                            activity.getString(R.string.action_undo)
                        ) {
                            AppExecutors.io {
                                FileOps.movePathsBack(moves)
                                for ((from, to) in moves) {
                                    activity.prefs.relocateLockedPaths(to, from)
                                }
                                Repo.indexDirectory(ctx, dest)
                                moves.mapNotNull { File(it.first).parentFile }.distinct()
                                    .forEach { Repo.indexDirectory(ctx, it) }
                                activity.runOnUiThread {
                                    if (!activity.isFinishing && !activity.isDestroyed) activity.refreshCurrent()
                                }
                            }
                        }
                    } else if (wasCancelled) {
                        activity.showSnackbar(activity.getString(R.string.task_cancelled))
                    }
                }
            } else {
                val created = FileOps.copyTo(
                    items = items,
                    destDir = dest,
                    progress = progress,
                    incomingLabel = incomingLabel,
                    onConflict = { q -> ArchiveBrowserSheet.resolveConflictInteractive(activity, q) }
                )
                Repo.indexDirectory(ctx, dest)
                if (!task.cancelled.get() && progress.lastFailure == null && clearClipboardOnFinish) FileOps.clearClipboard()
                val wasCancelled = task.cancelled.get()
                task.finish()
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    activity.endSelection()
                    activity.notifyClipboardChanged()
                    activity.refreshCurrent()
                    activity.updateDrawerStorage()
                    if (progress.lastFailure != null) {
                        activity.showSnackbar(activity.getString(R.string.file_operation_partial_failure, progress.lastFailure))
                    } else if (progress.overwrittenCount > 0) {
                        activity.showSnackbar(
                            activity.resources.getQuantityString(R.plurals.msg_copied_items,
                                created.size + progress.overwrittenCount, created.size + progress.overwrittenCount)
                        )
                    } else if (created.isNotEmpty()) {
                        activity.showSnackbar(
                            activity.resources.getQuantityString(R.plurals.msg_copied_items, created.size, created.size),
                            activity.getString(R.string.action_undo)
                        ) {
                            AppExecutors.io {
                                FileOps.deletePaths(created)
                                created.forEach { Repo.forget(ctx, it) }
                                Repo.indexDirectory(ctx, dest)
                                activity.runOnUiThread { activity.refreshCurrent() }
                            }
                        }
                    } else if (wasCancelled) {
                        activity.showSnackbar(activity.getString(R.string.task_cancelled))
                    }
                }
            }
        }
    }

    fun extractArchives(items: List<FileItem>) {
        if (items.isEmpty()) return
        if (items.size == 1) {
            ArchiveBrowserSheet.stageForExtraction(activity, File(items[0].path))
        } else {
            activity.endSelection()
            ArchiveBrowserSheet.stageMultipleForExtraction(activity, items.map { File(it.path) })
        }
    }
}

