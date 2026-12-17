package com.supafile.app.ui

import android.view.View
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DocumentTools
import com.supafile.app.engine.DropBasket
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.ReadingHub
import com.supafile.app.engine.Repo
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import java.io.File

/**
 * Shared bottom-sheet navigation-bar inset helper.
 */
object SheetChrome {

    /** Pads [root] by the navigation-bar inset, keeping whatever it already had. */
    fun clearNavigationBar(root: View) {
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val navigation = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                baseBottom + navigation
            )
            insets
        }
    }
}

/**
 * Shared top and bottom selection action bars used by [MainActivity] and [OmniSearch].
 */
class SelectionChrome(
    private val activity: MainActivity,
    val topCard: MaterialCardView,
    val bottomCard: MaterialCardView,
    private val countText: TextView,
    private val currentSelection: () -> List<FileItem>,
    private val clearSelection: () -> Unit,
    private val onSelectAll: () -> Unit,
    private val onSelectSimilar: () -> Unit,
    private val isOnTrash: () -> Boolean = { false },
    private val isOnVault: () -> Boolean = { false },
    private val isOnApps: () -> Boolean = { false },
    private val isInArchive: () -> Boolean = { false },
    private val onExtractInArchive: (() -> Unit)? = null,
    private val onBeforeExtractFiles: (() -> Unit)? = null,
    private val onVaultInfo: (() -> Unit)? = null,
    private val onAppsShare: (() -> Unit)? = null,
    private val onAppsBeam: (() -> Unit)? = null,
    private val onAppsInfo: (() -> Unit)? = null,
    private val onAppsDelete: (() -> Unit)? = null,
    private val onRestore: (() -> Unit)? = null,
    private val onVaultDelete: (() -> Unit)? = null,
    private val canLocate: () -> Boolean = { false },
    private val onLocateSingle: ((FileItem) -> Unit)? = null,
    private val dismissHostBeforeLeave: (() -> Unit)? = null
) {
    private val btnTopShare: MaterialButton = topCard.findViewById(R.id.btn_top_share)
    private val btnTopBeam: MaterialButton = topCard.findViewById(R.id.btn_top_beam)
    private val btnTopPin: MaterialButton = topCard.findViewById(R.id.btn_top_pin)
    private val btnTopExtract: MaterialButton = topCard.findViewById(R.id.btn_top_extract)
    private val btnTopLock: MaterialButton = topCard.findViewById(R.id.btn_top_lock)
    private val btnTopInfo: MaterialButton = topCard.findViewById(R.id.btn_top_info)
    private val btnTopMore: MaterialButton = topCard.findViewById(R.id.btn_top_more)

    private val btnSelAll: MaterialButton = bottomCard.findViewById(R.id.btn_sel_all)
    private val btnSelSimilar: MaterialButton = bottomCard.findViewById(R.id.btn_sel_similar)
    private val btnSelRename: MaterialButton = bottomCard.findViewById(R.id.btn_sel_rename)
    private val btnSelCopy: MaterialButton = bottomCard.findViewById(R.id.btn_sel_copy)
    private val btnSelMove: MaterialButton = bottomCard.findViewById(R.id.btn_sel_move)
    private val btnSelRestore: MaterialButton = bottomCard.findViewById(R.id.btn_sel_restore)
    private val btnSelDelete: MaterialButton = bottomCard.findViewById(R.id.btn_sel_delete)
    private val btnSelPick: MaterialButton = bottomCard.findViewById(R.id.btn_sel_pick)

    init {
        btnTopShare.setOnClickListener {
            if (isOnApps()) {
                onAppsShare?.invoke()
                return@setOnClickListener
            }
            val items = currentSelection()
            if (items.isNotEmpty()) activity.shareSelection(items)
        }
        btnTopBeam.setOnClickListener {
            if (isOnApps()) {
                onAppsBeam?.invoke()
                return@setOnClickListener
            }
            val items = currentSelection()
            if (items.isNotEmpty()) {
                dismissHostBeforeLeave?.invoke()
                activity.beamSelection(items)
            }
        }
        btnTopPin.setOnClickListener {
            togglePinFolders()
        }
        btnTopExtract.setOnClickListener {
            if (isInArchive() && onExtractInArchive != null) {
                onExtractInArchive.invoke()
                return@setOnClickListener
            }
            val items = currentSelection()
            if (items.isNotEmpty() && items.all { activity.isArchive(it) }) {
                onBeforeExtractFiles?.invoke()
                activity.extractArchives(items)
            } else {
                activity.showSnackbar(activity.getString(R.string.msg_select_a_zip_file_to_extract))
            }
        }
        btnTopLock.setOnClickListener {
            toggleLockFolders()
        }
        btnTopInfo.setOnClickListener {
            if (isOnVault()) {
                onVaultInfo?.invoke()
                return@setOnClickListener
            }
            if (isOnApps()) {
                onAppsInfo?.invoke()
                return@setOnClickListener
            }
            val items = currentSelection()
            if (items.isNotEmpty()) MainDialogs.showPropertiesDialog(activity, items)
        }
        btnTopMore.setOnClickListener {
            openOverflowSheet()
        }

        // Bottom selection bar: [ Select all · Select similar · Rename · Copy · Cut · Delete ]
        btnSelAll.setOnClickListener { onSelectAll() }
        btnSelSimilar.setOnClickListener { onSelectSimilar() }
        btnSelRename.setOnClickListener {
            if (isOnTrash()) return@setOnClickListener
            val sel = currentSelection()
            val lockedItem = sel.firstOrNull { activity.prefs.containsOrIsLockedFolder(it.path) }
            if (lockedItem != null) {
                activity.notifyLockedFolderRestricted(lockedItem.name)
                return@setOnClickListener
            }
            when {
                sel.size == 1 -> MainDialogs.showRenameDialog(activity, sel[0])
                sel.size >= 2 -> BatchRenameDialog.show(activity, sel)
            }
        }
        btnSelCopy.setOnClickListener {
            val items = currentSelection()
            if (items.isNotEmpty()) {
                dismissHostBeforeLeave?.invoke()
                activity.stageClipboard(items, isCut = false)
            }
        }
        btnSelMove.setOnClickListener {
            val items = currentSelection()
            if (items.isNotEmpty()) {
                dismissHostBeforeLeave?.invoke()
                activity.stageClipboard(items, isCut = true)
            }
        }
        btnSelRestore.setOnClickListener {
            onRestore?.invoke()
        }
        btnSelDelete.setOnClickListener {
            if (isOnVault()) {
                onVaultDelete?.invoke()
                return@setOnClickListener
            }
            if (isOnApps()) {
                onAppsDelete?.invoke()
                return@setOnClickListener
            }
            val items = currentSelection()
            if (items.isNotEmpty()) {
                activity.deleteItems(items, permanent = isOnTrash())
            }
        }
        btnSelPick.setOnClickListener {
            val items = currentSelection()
            if (items.isNotEmpty()) {
                dismissHostBeforeLeave?.invoke()
                activity.confirmPickerSelection(items)
            }
        }
    }

    private fun togglePinFolders() {
        val dirs = currentSelection().filter {
            it.isDirectory && !it.path.startsWith("archive://")
        }
        if (dirs.isEmpty()) return
        val pinned = activity.prefs.pinnedFolders().toMutableList()
        val allPinned = dirs.all { pinned.contains(it.path) }
        if (allPinned) {
            dirs.forEach { pinned.remove(it.path) }
        } else {
            dirs.forEach { if (!pinned.contains(it.path)) pinned.add(it.path) }
        }
        activity.prefs.setPinnedFolders(pinned)
        activity.refreshHomeIfCached()
        AppExecutors.io {
            runCatching { BrowseFragment.prewarmPinnedFolders(activity.applicationContext) }
        }
        clearSelection()
        val label = dirs.singleOrNull()?.let { FileUtils.displayName(it.path, it.name) }
            ?: activity.resources.getQuantityString(R.plurals.msg_selected_items, dirs.size, dirs.size)
        activity.showSnackbar(
            activity.getString(
                if (!allPinned) R.string.msg_pinned_to_home else R.string.msg_unpinned_from_home,
                label
            )
        )
    }

    private fun toggleLockFolders() {
        val items = currentSelection()
        if (items.isEmpty()) return
        val rootAbs = FileUtils.internalRoot().absolutePath.trimEnd('/')
        val anyLocked = items.any {
            it.isDirectory && !it.path.startsWith("archive://") && activity.prefs.isFolderLocked(it.path)
        }
        val targetDirs = if (anyLocked) {
            items.filter {
                it.isDirectory && !it.path.startsWith("archive://") && activity.prefs.isFolderLocked(it.path)
            }
        } else {
            items.filter {
                it.isDirectory && !it.path.startsWith("archive://") && it.path.trimEnd('/') != rootAbs
            }
        }
        if (targetDirs.isEmpty()) return

        val locked = activity.prefs.lockedFolders().toMutableList()
        val targetPaths = targetDirs.map { it.path.trimEnd('/') }
        val allTargetsLocked = targetPaths.all { locked.contains(it) }
        if (allTargetsLocked) {
            targetPaths.forEach { locked.remove(it) }
        } else {
            targetPaths.forEach { if (!locked.contains(it)) locked.add(it) }
        }
        activity.prefs.setLockedFolders(locked)
        BrowseFragment.invalidateDirSnapshots()
        Repo.applyFolderLockChange(activity.applicationContext, targetPaths, nowLocked = !allTargetsLocked)
        clearSelection()
        activity.refreshCurrent()
        activity.refreshHomeIfCached()
        val label = targetDirs.singleOrNull()?.let { FileUtils.displayName(it.path, it.name) }
            ?: activity.resources.getQuantityString(
                R.plurals.msg_selected_items,
                targetDirs.size,
                targetDirs.size
            )
        activity.notifyFolderLockState(
            activity.getString(
                if (!allTargetsLocked) R.string.msg_folder_locked_index else R.string.msg_folder_unlocked_index,
                label
            )
        )
    }

    private fun openSingleWithExternalApp(single: FileItem) {
        if (single.isDirectory) return
        if (single.path.startsWith("archive://")) {
            ArchiveBrowserSheet.openArchiveEntryWith(activity, single)
        } else if (FileOps.open(activity, single)) {
            clearSelection()
        } else {
            activity.showSnackbar(activity.getString(R.string.msg_no_app_can_open_this_file))
        }
    }

    private fun buildOverflowEntries(items: List<FileItem>): List<SheetMenu.Entry> {
        if (items.isEmpty()) return emptyList()
        val onTrash = isOnTrash()
        val inArchive = isInArchive()
        val count = items.size
        val entries = ArrayList<SheetMenu.Entry>(8)

        // Conversion actions first — the hero of the overflow menu
        if (!onTrash && !inArchive && DocumentTools.canBuildPdfFromSelection(items)) {
            val anyPdf = items.any { DocumentTools.isPdfFile(it) }
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(
                        if (anyPdf) R.string.action_combine_pdfs else R.string.action_save_as_pdf
                    ),
                    icon = R.drawable.ic_file_pdf
                ) {
                    val cur = currentSelection()
                    if (cur.isNotEmpty()) {
                        dismissHostBeforeLeave?.invoke()
                        DocumentToolsUi.showImagesToPdfDialog(activity, cur)
                    }
                }
            )
        }

        if (!onTrash && !inArchive && items.all { DocumentTools.isJpegConvertible(it) }) {
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(R.string.action_save_as_jpg),
                    icon = R.drawable.ic_image
                ) {
                    val cur = currentSelection()
                    if (cur.isNotEmpty()) {
                        dismissHostBeforeLeave?.invoke()
                        DocumentToolsUi.convertImagesToJpg(activity, cur)
                    }
                }
            )
        }

        if (!onTrash && !inArchive) {
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(R.string.action_create_archive),
                    icon = R.drawable.ic_file_zip
                ) {
                    val cur = currentSelection()
                    if (cur.isNotEmpty()) {
                        dismissHostBeforeLeave?.invoke()
                        DocumentToolsUi.showMakeSmallerDialog(activity, cur, archiveOnly = true)
                    }
                }
            )
            if (items.any { DocumentTools.isShrinkable(it) }) {
                entries.add(
                    SheetMenu.Entry(
                        label = activity.getString(R.string.action_make_smaller),
                        icon = R.drawable.ic_shrink
                    ) {
                        val cur = currentSelection()
                        if (cur.isNotEmpty()) {
                            dismissHostBeforeLeave?.invoke()
                            DocumentToolsUi.showShrinkDialog(activity, cur)
                        }
                    }
                )
            }
        }

        // Open
        if (!onTrash && count == 1 && !items[0].isDirectory) {
            val single = items[0]
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(R.string.action_open_with),
                    icon = R.drawable.ic_open
                ) { openSingleWithExternalApp(single) }
            )
        }

        // Organize
        if (!onTrash && !inArchive && count == 1 && !items[0].isDirectory) {
            val single = items[0]
            val starred = ReadingHub.isStarred(activity, single.path)
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(
                        if (starred) R.string.action_unstar else R.string.action_star
                    ),
                    icon = if (starred) R.drawable.ic_star else R.drawable.ic_star_outline
                ) {
                    val nowStarred = ReadingHub.toggleStar(activity, single.path)
                    clearSelection()
                    activity.refreshHomeIfCached()
                    activity.showSnackbar(
                        activity.getString(
                            if (nowStarred) R.string.msg_starred else R.string.msg_unstarred
                        )
                    )
                }
            )
        }

        val basketCandidates = if (!onTrash && !inArchive) {
            items.filter { !it.path.startsWith("archive://") }
        } else emptyList()
        if (basketCandidates.isNotEmpty()) {
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(R.string.action_add_to_basket),
                    icon = R.drawable.ic_basket
                ) {
                    val added = DropBasket.add(activity, basketCandidates)
                    clearSelection()
                    activity.showSnackbar(
                        if (added > 0) activity.getString(R.string.msg_added_to_basket, added)
                        else activity.getString(R.string.msg_already_in_basket)
                    )
                }
            )
        }

        if (!onTrash && !inArchive && count == 1 && (canLocate() || onLocateSingle != null && dismissHostBeforeLeave != null)) {
            val single = items[0]
            val parent = File(single.path).parentFile
            if (parent != null && !activity.blocksBrowserPath(parent.absolutePath)) {
                entries.add(
                    SheetMenu.Entry(
                        label = activity.getString(R.string.action_show_in_folder),
                        icon = R.drawable.ic_folder
                    ) { onLocateSingle?.invoke(single) }
                )
            }
        }

        val storageRootPaths = FileUtils.storageRoots().map { it.path.trimEnd('/') }.toSet()
        val canMoveToVault = !onTrash && !inArchive && items.all {
            !it.path.startsWith("archive://") &&
                !storageRootPaths.contains(it.path.trimEnd('/')) &&
                !activity.prefs.containsOrIsLockedFolder(it.path)
        }
        if (canMoveToVault) {
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(R.string.action_move_to_vault),
                    icon = R.drawable.ic_shield
                ) {
                    val cur = currentSelection()
                    if (cur.isNotEmpty()) {
                        dismissHostBeforeLeave?.invoke()
                        activity.moveSelectionToVault(cur)
                    }
                }
            )
        }

        // More
        val rootAbs = FileUtils.internalRoot().absolutePath.trimEnd('/')
        val allRealDirs = !onTrash && !inArchive && items.all {
            it.isDirectory && !it.path.startsWith("archive://")
        }
        val canLock = allRealDirs && items.none { it.path.trimEnd('/') == rootAbs }
        if (canLock) {
            val allCurrentlyHidden = items.all { activity.prefs.isFolderLocked(it.path) }
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(
                        if (allCurrentlyHidden) R.string.action_unlock_indexing else R.string.action_lock_indexing
                    ),
                    icon = if (allCurrentlyHidden) R.drawable.ic_visibility else R.drawable.ic_visibility_off
                ) { toggleLockFolders() }
            )
        }

        if (!onTrash && !inArchive) {
            entries.add(
                SheetMenu.Entry(
                    label = activity.getString(R.string.action_properties),
                    icon = R.drawable.ic_info
                ) {
                    val cur = currentSelection()
                    if (cur.isNotEmpty()) MainDialogs.showPropertiesDialog(activity, cur)
                }
            )
        }

        return entries
    }

    private fun openOverflowSheet() {
        val items = currentSelection()
        val entries = buildOverflowEntries(items)
        if (entries.isEmpty()) return
        val title = items.singleOrNull()?.let { FileUtils.displayName(it.path, it.name) }
            ?: activity.resources.getQuantityString(R.plurals.msg_selected_items, items.size, items.size)
        SheetMenu.show(activity, title, entries)
    }

    private fun hideAllTopExcept(showInfo: Boolean = false, showUnlock: Boolean = false) {
        btnTopShare.visibility = View.GONE
        btnTopBeam.visibility = View.GONE
        btnTopPin.visibility = View.GONE
        btnTopExtract.visibility = View.GONE
        btnTopMore.visibility = View.GONE
        btnTopInfo.visibility = if (showInfo) View.VISIBLE else View.GONE
        btnTopLock.visibility = if (showUnlock) View.VISIBLE else View.GONE
        topCard.visibility = if (showInfo || showUnlock) View.VISIBLE else View.GONE
    }

    fun applyState(
        items: List<FileItem>,
        @Suppress("UNUSED_PARAMETER") origin: MainActivity.SelectionOrigin
    ) {
        if (items.isEmpty()) {
            topCard.visibility = View.GONE
            return
        }

        val count = items.size
        countText.text = count.toString()
        (countText.parent?.parent as? View)?.contentDescription =
            activity.getString(R.string.selection_count, count)

        val onTrash = isOnTrash()
        val onVault = isOnVault()
        val onApps = isOnApps()
        val inArchive = isInArchive()

        btnSelRestore.setIconResource(
            when {
                onApps -> R.drawable.ic_download
                onVault -> R.drawable.ic_vault_restore
                else -> R.drawable.ic_replay
            }
        )
        btnSelRestore.contentDescription = activity.getString(
            if (onApps) R.string.apps_action_backup_apk else R.string.action_restore
        )

        if (onApps) {
            btnSelAll.visibility = View.VISIBLE
            btnSelSimilar.visibility = View.GONE
            btnSelPick.visibility = View.GONE
            btnSelRename.visibility = View.GONE
            btnSelCopy.visibility = View.GONE
            btnSelMove.visibility = View.GONE
            btnSelRestore.visibility = View.VISIBLE
            btnSelDelete.visibility = View.VISIBLE
            hideAllTopExcept(showInfo = true)
            btnTopShare.visibility = View.VISIBLE
            btnTopBeam.visibility = View.VISIBLE
            topCard.visibility = View.VISIBLE
            return
        }

        val touchesLocked = !onTrash && !onVault && !inArchive && items.any {
            activity.prefs.containsOrIsLockedFolder(it.path)
        }

        if (onVault) {
            btnSelAll.visibility = View.VISIBLE
            btnSelSimilar.visibility = View.GONE
            btnSelPick.visibility = View.GONE
            btnSelRename.visibility = View.GONE
            btnSelCopy.visibility = View.GONE
            btnSelMove.visibility = View.GONE
            btnSelRestore.visibility = View.VISIBLE
            btnSelDelete.visibility = View.VISIBLE
            hideAllTopExcept(showInfo = true)
            return
        }

        if (activity.isPickerMode) {
            val multi = activity.pickerAllowMultiple
            btnSelAll.visibility = if (multi) View.VISIBLE else View.GONE
            btnSelSimilar.visibility = if (multi) View.VISIBLE else View.GONE
            btnSelRename.visibility = View.GONE
            btnSelCopy.visibility = View.GONE
            btnSelMove.visibility = View.GONE
            btnSelRestore.visibility = View.GONE
            btnSelDelete.visibility = View.GONE
            btnSelPick.visibility = View.VISIBLE
            btnSelPick.text = activity.getString(R.string.picker_action_done, count)
            hideAllTopExcept(showInfo = !inArchive)
            return
        }

        if (touchesLocked) {
            btnSelSimilar.visibility = View.VISIBLE
            btnSelAll.visibility = View.GONE
            btnSelRename.visibility = View.GONE
            btnSelCopy.visibility = View.VISIBLE
            btnSelMove.visibility = View.GONE
            btnSelRestore.visibility = View.GONE
            btnSelDelete.visibility = View.GONE
            btnSelPick.visibility = View.GONE
            val canUnlock = items.any {
                it.isDirectory && !it.path.startsWith("archive://") && activity.prefs.isFolderLocked(it.path)
            }
            val allRealDirs = items.all {
                it.isDirectory && !it.path.startsWith("archive://")
            }
            btnTopShare.visibility = View.VISIBLE
            btnTopBeam.visibility = View.VISIBLE
            if (allRealDirs) {
                val pinnedSet = activity.prefs.pinnedFolders().toSet()
                val allPinned = items.all { pinnedSet.contains(it.path) }
                btnTopPin.setIconResource(if (allPinned) R.drawable.ic_pin_off else R.drawable.ic_pin)
                btnTopPin.contentDescription = activity.getString(
                    if (allPinned) R.string.action_unpin_home else R.string.action_pin_home
                )
                btnTopPin.visibility = View.VISIBLE
            } else {
                btnTopPin.visibility = View.GONE
            }
            btnTopExtract.visibility = View.GONE
            btnTopLock.setIconResource(R.drawable.ic_visibility)
            btnTopLock.contentDescription = activity.getString(R.string.action_unlock_indexing)
            btnTopLock.visibility = if (canUnlock) View.VISIBLE else View.GONE
            btnTopInfo.visibility = View.GONE
            val hasOverflow = buildOverflowEntries(items).isNotEmpty()
            btnTopMore.visibility = if (hasOverflow) View.VISIBLE else View.GONE
            topCard.visibility = View.VISIBLE
            return
        }

        if (onTrash) {
            btnSelAll.visibility = View.VISIBLE
            btnSelSimilar.visibility = View.GONE
            btnSelPick.visibility = View.GONE
            btnSelRename.visibility = View.GONE
            btnSelCopy.visibility = View.GONE
            btnSelMove.visibility = View.GONE
            btnSelRestore.visibility = View.VISIBLE
            btnSelDelete.visibility = View.VISIBLE
            hideAllTopExcept(showInfo = true)
            return
        }

        // Standard Browse / Categories / Archive / OmniSearch
        btnSelAll.visibility = View.VISIBLE
        btnSelSimilar.visibility = View.VISIBLE
        btnSelPick.visibility = View.GONE
        btnSelRename.visibility = if (inArchive) View.GONE else View.VISIBLE
        btnSelRename.isEnabled = count >= 1
        btnSelRename.alpha = if (count >= 1) 1f else 0.38f
        btnSelCopy.visibility = View.VISIBLE
        btnSelMove.visibility = if (inArchive) View.GONE else View.VISIBLE
        btnSelRestore.visibility = View.GONE
        btnSelDelete.visibility = if (inArchive) View.GONE else View.VISIBLE

        btnTopShare.visibility = if (inArchive) View.GONE else View.VISIBLE
        btnTopBeam.visibility = if (inArchive) View.GONE else View.VISIBLE

        val allRealDirs = !inArchive && items.all {
            it.isDirectory && !it.path.startsWith("archive://")
        }
        if (allRealDirs) {
            val pinnedSet = activity.prefs.pinnedFolders().toSet()
            val allPinned = items.all { pinnedSet.contains(it.path) }
            btnTopPin.setIconResource(if (allPinned) R.drawable.ic_pin_off else R.drawable.ic_pin)
            btnTopPin.contentDescription = activity.getString(
                if (allPinned) R.string.action_unpin_home else R.string.action_pin_home
            )
            btnTopPin.visibility = View.VISIBLE
        } else {
            btnTopPin.visibility = View.GONE
        }

        val canExtract = inArchive || items.all { activity.isArchive(it) }
        btnTopExtract.visibility = if (canExtract) View.VISIBLE else View.GONE

        btnTopLock.visibility = View.GONE
        btnTopInfo.visibility = View.GONE

        val hasOverflow = buildOverflowEntries(items).isNotEmpty()
        btnTopMore.visibility = if (hasOverflow) View.VISIBLE else View.GONE

        val anyTopAction = btnTopShare.visibility == View.VISIBLE ||
            btnTopBeam.visibility == View.VISIBLE ||
            btnTopPin.visibility == View.VISIBLE ||
            btnTopExtract.visibility == View.VISIBLE ||
            btnTopMore.visibility == View.VISIBLE
        topCard.visibility = if (anyTopAction) View.VISIBLE else View.GONE
    }
}

