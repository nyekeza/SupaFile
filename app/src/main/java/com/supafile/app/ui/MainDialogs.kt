package com.supafile.app.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.Archives
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.engine.SmartFileNamer
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.FileIcons
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.util.zip.Deflater

/**
 * Extracted dialog & bottom-sheet controllers for [MainActivity]:
 * Clipboard Queue, Browse `+` Sheet, Trash Sort Sheet, Name / Rename,
 * `.zip` Compress, Single-Pass Multi-Hash Properties, Selection Actions Sheet,
 * and Storage Root Picker.
 */
object MainDialogs {

    private fun formatDestinationFolder(act: MainActivity, dir: File): String {
        val internalRoot = FileUtils.internalRoot().absolutePath
        val internalLabel = act.getString(R.string.storage_internal)
        val abs = dir.absolutePath
        return if (abs == internalRoot) {
            internalLabel
        } else {
            FileUtils.displayName(dir).ifEmpty { internalLabel }
        }
    }

    fun showClipboardDialog(act: MainActivity) {
        val stagedExt = FileOps.stagedExtract
        if (stagedExt != null) {
            if (!stagedExt.archiveFile.exists()) {
                FileOps.clearClipboard()
                act.notifyClipboardChanged()
                act.syncBrowseChrome()
                return
            }
        } else {
            val validNow = FileOps.clipboard.filter {
                it.path.startsWith("archive://") || File(it.path).exists()
            }
            if (validNow.size != FileOps.clipboard.size) {
                if (validNow.isEmpty()) FileOps.clearClipboard()
                else FileOps.setClipboard(validNow, FileOps.clipboardIsCut)
                act.notifyClipboardChanged()
            }
        }
        if (FileOps.clipboard.isEmpty()) {
            act.syncBrowseChrome()
            return
        }

        val (canPasteDirect, targetDir) = act.resolveClipboardTarget()

        val panel = LayoutInflater.from(act).inflate(R.layout.dialog_clipboard, null)
        val dialog = DialogCard.custom(act, panel) ?: return

        val badgeIcon = panel.findViewById<ImageView>(R.id.icon_clipboard_badge)
        val textSub = panel.findViewById<TextView>(R.id.text_clipboard_dialog_sub)
        val cardDest = panel.findViewById<MaterialCardView>(R.id.card_clipboard_dest)
        val iconDest = panel.findViewById<ImageView>(R.id.icon_clipboard_dest)
        val textDestLabel = panel.findViewById<TextView>(R.id.text_clipboard_dest_label)
        val textDestName = panel.findViewById<TextView>(R.id.text_clipboard_dest_name)
        val scrollItems = panel.findViewById<View>(R.id.scroll_clipboard_items)
        val containerItems = panel.findViewById<LinearLayout>(R.id.container_clipboard_items)
        val checkDeleteArchive = panel.findViewById<MaterialCheckBox>(R.id.check_clipboard_delete_archive)
        val btnClear = panel.findViewById<MaterialButton>(R.id.btn_clipboard_dialog_clear)
        val btnPaste = panel.findViewById<MaterialButton>(R.id.btn_clipboard_dialog_paste)

        val isExtracting = FileOps.isExtractClipboard()
        badgeIcon?.setImageResource(if (isExtracting) R.drawable.ic_extract else R.drawable.ic_paste)
        val isRoot = targetDir.absolutePath == FileUtils.internalRoot().absolutePath
        iconDest.setImageResource(
            if (isRoot) R.drawable.ic_dir_folder_yellow else FileIcons.iconForFolderName(targetDir.name)
        )
        textDestLabel.setText(
            when {
                !canPasteDirect -> R.string.clipboard_open_folder_label
                isExtracting -> R.string.clipboard_extract_into_label
                else -> R.string.clipboard_paste_into_label
            }
        )
        textDestName.text = formatDestinationFolder(act, targetDir)

        if (!canPasteDirect) {
            cardDest.isClickable = true
            cardDest.isFocusable = true
            cardDest.setOnClickListener {
                dialog.dismiss()
                act.goToBrowse(resetToRoot = false)
            }
        }

        val dp = act.resources.displayMetrics.density
        val onSurface = ThemeHelper.resolveColor(panel, "colorOnSurface", 0xFFE6E1E5.toInt())
        val onVariant = ThemeHelper.resolveColor(panel, "colorOnSurfaceVariant", 0xFFCAC4D0.toInt())

        fun renderItems() {
            val items = FileOps.clipboard
            if (items.isEmpty()) {
                dialog.dismiss()
                act.notifyClipboardChanged()
                return
            }
            val curStaged = FileOps.stagedExtract
            val extractingNow = FileOps.isExtractClipboard()
            val isCut = FileOps.clipboardIsCut
            textSub.text = if (extractingNow) {
                act.resources.getQuantityString(
                    R.plurals.clipboard_extract_count,
                    items.size,
                    items.size
                )
            } else {
                act.getString(
                    if (isCut) R.string.clipboard_cut_count else R.string.clipboard_copied_count,
                    items.size
                )
            }
            scrollItems.layoutParams = scrollItems.layoutParams.apply {
                height = if (items.size > 4) (184 * dp).toInt() else ViewGroup.LayoutParams.WRAP_CONTENT
            }
            val cacheRoot = act.cacheDir.absolutePath
            val fullArchiveJobs = FileOps.stagedExtracts.filter {
                it.selectedPrefixes.isNullOrEmpty() && !it.archiveFile.absolutePath.startsWith(cacheRoot)
            }
            if (extractingNow && fullArchiveJobs.isNotEmpty()) {
                checkDeleteArchive?.visibility = View.VISIBLE
                val plural = fullArchiveJobs.size > 1
                checkDeleteArchive?.setText(
                    if (plural) R.string.extract_trash_archives_after else R.string.extract_trash_after
                )
                val wantDelete = FileOps.deleteArchiveAfterExtract ||
                    fullArchiveJobs.all { it.trashSourceAfter }
                checkDeleteArchive?.setOnCheckedChangeListener(null)
                checkDeleteArchive?.isChecked = wantDelete
                checkDeleteArchive?.setOnCheckedChangeListener { _, isChecked ->
                    FileOps.deleteArchiveAfterExtract = isChecked
                }
            } else {
                checkDeleteArchive?.visibility = View.GONE
            }
            containerItems.removeAllViews()
            items.forEach { item ->
                val row = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val padV = (7 * dp).toInt()
                    val padH = (4 * dp).toInt()
                    setPadding(padH, padV, padH, padV)
                }
                val icon = ImageView(act).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        (24 * dp).toInt(),
                        (24 * dp).toInt()
                    )
                    setImageResource(FileIcons.iconFor(item))
                }
                val textCol = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        marginStart = (10 * dp).toInt()
                        marginEnd = (6 * dp).toInt()
                    }
                }
                val nameTv = TextView(act).apply {
                    text = item.name
                    setTextColor(onSurface)
                    textSize = 14f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }
                val metaTv = TextView(act).apply {
                    text = when {
                        curStaged != null && curStaged.selectedPrefixes == null && !item.path.startsWith("archive://") ->
                            ArchiveBrowserSheet.formatSummaryLine(curStaged.summary)
                        item.isDirectory -> act.getString(R.string.cat_folders)
                        else -> FileUtils.formatSize(item.size)
                    }
                    setTextColor(onVariant)
                    textSize = 11.5f
                    maxLines = 1
                }
                textCol.addView(nameTv)
                textCol.addView(metaTv)

                val removeBtn = ImageView(act).apply {
                    val box = (32 * dp).toInt()
                    val pad = (7 * dp).toInt()
                    layoutParams = LinearLayout.LayoutParams(box, box)
                    setPadding(pad, pad, pad, pad)
                    setImageResource(R.drawable.ic_close)
                    imageTintList = ColorStateList.valueOf(onVariant)
                    contentDescription = act.getString(R.string.action_close)
                    val rippleId = ThemeHelper.resolveAttrId(act, "selectableItemBackgroundBorderless")
                    if (rippleId != 0) {
                        val tv = TypedValue()
                        if (act.theme.resolveAttribute(rippleId, tv, true) && tv.resourceId != 0) {
                            setBackgroundResource(tv.resourceId)
                        }
                    }
                    setOnClickListener {
                        FileOps.removeFromClipboard(item.path)
                        act.notifyClipboardChanged()
                        renderItems()
                    }
                }

                row.addView(icon)
                row.addView(textCol)
                row.addView(removeBtn)
                containerItems.addView(row)
            }
        }

        renderItems()

        btnClear.setOnClickListener {
            FileOps.clearClipboard()
            dialog.dismiss()
            act.notifyClipboardChanged()
            act.showSnackbar(act.getString(R.string.msg_clipboard_cleared))
        }

        btnPaste.setText(
            when {
                !canPasteDirect -> R.string.action_open_destination
                FileOps.isExtractClipboard() -> R.string.action_extract_here
                else -> R.string.action_paste_here
            }
        )
        btnPaste.setOnClickListener {
            dialog.dismiss()
            if (canPasteDirect) {
                act.pasteHere(targetDir)
            } else {
                act.goToBrowse(resetToRoot = false)
            }
        }
    }

    fun showBrowsePlusSheet(act: MainActivity) {
        val entries = listOf(
            SheetMenu.Entry(
                label = act.getString(R.string.action_new_folder),
                icon = R.drawable.ic_folder_new
            ) {
                showNameDialog(
                    act = act,
                    title = act.getString(R.string.title_new_folder),
                    hint = act.getString(R.string.hint_folder_name),
                    contextDir = act.browseDir,
                    iconRes = R.drawable.ic_folder_new,
                    showExtensionBox = false
                ) { raw ->
                    val clean = FileOps.sanitizeName(raw)
                    if (clean.isNotEmpty() && FileOps.createFolder(act.browseDir, clean)) {
                        act.syncIndex()
                        act.refreshCurrent()
                        act.showSnackbar(act.getString(R.string.msg_created_named, clean))
                    } else {
                        act.showSnackbar(act.getString(R.string.msg_create_failed_named, raw))
                    }
                }
            },
            SheetMenu.Entry(
                label = act.getString(R.string.action_new_file),
                icon = R.drawable.ic_doc
            ) {
                showNameDialog(
                    act = act,
                    title = act.getString(R.string.title_new_file),
                    initial = "",
                    hint = act.getString(R.string.hint_file_name),
                    contextDir = act.browseDir,
                    iconRes = R.drawable.ic_doc,
                    showExtensionBox = false
                ) { fullName ->
                    val clean = FileOps.sanitizeName(fullName)
                    if (clean.isNotEmpty() && FileOps.createFile(act.browseDir, clean)) {
                        act.syncIndex()
                        act.refreshCurrent()
                        if (clean.startsWith(".") && !act.prefs.showHidden) {
                            act.showSnackbar(
                                act.getString(R.string.msg_dotfile_created_hidden, clean),
                                act.getString(R.string.action_reveal_hidden)
                            ) {
                                act.prefs.showHidden = true
                                act.refreshCurrent()
                            }
                        } else {
                            act.showSnackbar(act.getString(R.string.msg_created_named, clean))
                        }
                    } else {
                        act.showSnackbar(act.getString(R.string.msg_create_failed_named, fullName))
                    }
                }
            }
        )
        SheetMenu.show(act, FileUtils.displayName(act.browseDir), entries)
    }

    private const val INVALID_FILENAME_CHARS = "/\\:*?\"<>|"

    private fun hasInvalidFilenameChars(raw: String): Boolean =
        raw.any { it in INVALID_FILENAME_CHARS } || raw == "." || raw == ".."

    fun showNameDialog(
        act: MainActivity,
        title: String,
        initial: String = "",
        hint: String = "",
        contextDir: File? = null,
        iconRes: Int = R.drawable.ic_edit,
        existingName: String? = null,
        showExtensionBox: Boolean = false,
        renameTarget: FileItem? = null,
        isNameTaken: ((String) -> Boolean)? = null,
        onConfirm: (String) -> Unit
    ) {
        val panel = LayoutInflater.from(act).inflate(R.layout.dialog_name, null)
        val dialog = DialogCard.custom(act, panel, keyboardCard = true) ?: return

        val badgeView = panel.findViewById<ImageView>(R.id.icon_name_badge)
        val titleView = panel.findViewById<TextView>(R.id.text_name_title)
        val cardNameInput = panel.findViewById<MaterialCardView>(R.id.card_name_input)
        val editName = panel.findViewById<EditText>(R.id.edit_name)
        val containerExt = panel.findViewById<MaterialCardView>(R.id.container_ext)
        val textExtDisplay = panel.findViewById<TextView>(R.id.text_ext_display)
        val textExtDot = panel.findViewById<TextView>(R.id.text_ext_dot)
        val editExt = panel.findViewById<EditText>(R.id.edit_ext)
        val textError = panel.findViewById<TextView>(R.id.text_name_error)
        val layoutSuggestions = panel.findViewById<View>(R.id.layout_name_suggestions)
        val chipsSuggestions = panel.findViewById<ChipGroup>(R.id.chips_name_suggestions)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_name_cancel)
        val btnOk = panel.findViewById<MaterialButton>(R.id.btn_name_ok)

        badgeView.setImageResource(iconRes)
        titleView.text = title
        if (hint.isNotEmpty()) {
            editName.hint = hint
        }

        val dotIdx = initial.lastIndexOf('.')
        val hasSplitExt = showExtensionBox && dotIdx > 0 && dotIdx < initial.length - 1
        val initialStem = if (hasSplitExt) initial.substring(0, dotIdx) else initial
        val initialExtNoDot = if (hasSplitExt) initial.substring(dotIdx + 1) else ""
        var editingExt = false

        val colorSurfaceLow = ThemeHelper.resolveColor(panel, "colorSurfaceContainerLow")
        val colorSecondaryContainer = ThemeHelper.resolveColor(panel, "colorSecondaryContainer")
        val colorErrorContainer = ThemeHelper.resolveColor(panel, "colorErrorContainer")

        editName.setText(initialStem)
        if (hasSplitExt) {
            containerExt.visibility = View.VISIBLE
            textExtDisplay.text = ".$initialExtNoDot"
            editExt.setText(initialExtNoDot)
        } else {
            containerExt.visibility = View.GONE
        }

        fun currentExtNoDot(): String = when {
            !hasSplitExt -> ""
            editingExt -> editExt.text?.toString()?.trim()?.trimStart('.').orEmpty()
            else -> initialExtNoDot
        }

        fun composedValue(): String {
            val stem = editName.text?.toString()?.trim().orEmpty()
            if (stem.isEmpty()) return ""
            if (!hasSplitExt) return stem
            val ext = currentExtNoDot()
            return if (ext.isEmpty()) stem else "$stem.$ext"
        }

        val checkDir = contextDir ?: act.browseDir

        fun validateError(): String? {
            val stem = editName.text?.toString()?.trim().orEmpty()
            if (stem.isEmpty()) return null
            if (hasInvalidFilenameChars(stem)) {
                return act.getString(R.string.err_invalid_filename_chars)
            }
            if (hasSplitExt) {
                val ext = currentExtNoDot()
                if (ext.isNotEmpty() && (hasInvalidFilenameChars(ext) || ext.contains('.'))) {
                    return act.getString(R.string.err_invalid_filename_chars)
                }
            }
            val candidate = composedValue()
            if (hasInvalidFilenameChars(candidate)) {
                return act.getString(R.string.err_invalid_filename_chars)
            }
            if (existingName == null || !candidate.equals(existingName, ignoreCase = false)) {
                val taken = isNameTaken?.invoke(candidate)
                    ?: File(checkDir, candidate).exists()
                if (taken && !candidate.equals(existingName, ignoreCase = true)) {
                    return act.getString(R.string.msg_rename_failed_name_taken)
                }
            }
            return null
        }

        fun syncSurfaceStates(err: String?) {
            val hasErr = err != null
            cardNameInput.strokeWidth = 0
            cardNameInput.setCardBackgroundColor(
                if (hasErr && (!editingExt || !editExt.hasFocus())) colorErrorContainer
                else colorSurfaceLow
            )
            if (hasSplitExt) {
                containerExt.strokeWidth = 0
                val extMatchesInitial =
                    editExt.text?.toString()?.trim()?.trimStart('.') == initialExtNoDot
                containerExt.setCardBackgroundColor(
                    when {
                        hasErr && editingExt -> colorErrorContainer
                        editingExt && (editExt.hasFocus() || !extMatchesInitial) -> colorSurfaceLow
                        else -> colorSecondaryContainer
                    }
                )
            }
        }

        fun syncReady() {
            val composed = composedValue()
            val err = validateError()
            if (err != null) {
                textError.text = err
                textError.visibility = View.VISIBLE
            } else {
                textError.visibility = View.GONE
            }
            syncSurfaceStates(err)
            val ready = composed.isNotEmpty() && err == null
            btnOk.isEnabled = ready
            btnOk.alpha = if (ready) 1f else 0.5f
        }

        if (hasSplitExt) {
            containerExt.setOnClickListener {
                if (!editingExt) {
                    editingExt = true
                    textExtDisplay.visibility = View.GONE
                    textExtDot.visibility = View.VISIBLE
                    editExt.visibility = View.VISIBLE
                    containerExt.setCardBackgroundColor(colorSurfaceLow)
                }
                val extLen = editExt.text?.length ?: 0
                DialogCard.focusAndShowKeyboard(dialog, editExt, 0, extLen)
                syncReady()
            }
        }

        editName.setOnFocusChangeListener { _, _ -> syncSurfaceStates(validateError()) }
        editExt.setOnFocusChangeListener { _, _ -> syncSurfaceStates(validateError()) }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = syncReady()
            override fun afterTextChanged(s: Editable?) = Unit
        }
        editName.addTextChangedListener(watcher)
        editExt.addTextChangedListener(watcher)

        val submitAction = {
            val value = composedValue()
            if (value.isNotEmpty() && validateError() == null) {
                dialog.dismiss()
                onConfirm(value)
                true
            } else {
                false
            }
        }
        editName.setOnEditorActionListener { _, _, _ -> submitAction() }
        editExt.setOnEditorActionListener { _, _, _ -> submitAction() }

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnOk.setOnClickListener { submitAction() }

        syncReady()
        val selStart = if (!hasSplitExt && initialStem.startsWith(".") && initialStem.length > 1) 1 else 0
        DialogCard.focusAndShowKeyboard(dialog, editName, selStart, initialStem.length)

        if (renameTarget != null && !renameTarget.isDirectory && layoutSuggestions != null && chipsSuggestions != null) {
            AppExecutors.io {
                val suggestions = SmartFileNamer.suggestNames(renameTarget, checkDir)
                if (suggestions.isEmpty()) return@io
                act.runOnUiThread {
                    if (!dialog.isShowing || act.isFinishing || act.isDestroyed) return@runOnUiThread
                    chipsSuggestions.removeAllViews()
                    for (suggestion in suggestions) {
                        val chip = Chip(act).apply {
                            text = suggestion
                            isCheckable = false
                            isClickable = true
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setEnsureMinTouchTargetSize(false)
                            setOnClickListener {
                                editName.setText(suggestion)
                                editName.requestFocus()
                                editName.setSelection(suggestion.length)
                                syncReady()
                            }
                        }
                        chipsSuggestions.addView(chip)
                    }
                    layoutSuggestions.visibility = View.VISIBLE
                }
            }
        }
    }

    fun showRenameDialog(act: MainActivity, item: FileItem) {
        if (act.prefs.containsOrIsLockedFolder(item.path)) {
            act.notifyLockedFolderRestricted(item.name)
            return
        }
        val parentDir = File(item.path).parentFile
        showNameDialog(
            act = act,
            title = act.getString(R.string.title_rename),
            initial = item.name,
            hint = act.getString(R.string.hint_rename_name),
            contextDir = parentDir,
            iconRes = R.drawable.ic_edit,
            existingName = item.name,
            showExtensionBox = !item.isDirectory,
            renameTarget = item
        ) { newName ->
            if (newName == item.name) {
                act.endSelection()
                return@showNameDialog
            }
            val parent = File(item.path).parentFile
            if (parent != null && FileOps.rename(item, newName)) {
                val newPath = File(parent, newName).absolutePath
                act.onPathsRenamed(listOf(item.path to newPath))
                act.showSnackbar(act.getString(R.string.msg_renamed))
            } else {
                Notify.show(act, act.getString(R.string.msg_rename_failed_name_taken), error = true)
            }
        }
    }

    fun showCompressDialog(
        act: MainActivity,
        items: List<FileItem>,
        destDirOverride: File? = null
    ) {
        if (items.isEmpty()) return
        val panel = LayoutInflater.from(act).inflate(R.layout.dialog_compress, null)
        val dialog = DialogCard.custom(act, panel, keyboardCard = true) ?: return

        val metaView = panel.findViewById<TextView>(R.id.text_compress_meta)
        val inputLayout = panel.findViewById<TextInputLayout>(R.id.input_layout_compress_name)
        val editName = panel.findViewById<TextInputEditText>(R.id.edit_compress_name)
        val editPassword = panel.findViewById<TextInputEditText>(R.id.edit_compress_password)
        val inputLayoutPassword = panel.findViewById<TextInputLayout>(R.id.input_layout_compress_password)
        val checkPassword = panel.findViewById<MaterialCheckBox>(R.id.check_compress_password)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_compress_cancel)
        val btnGo = panel.findViewById<MaterialButton>(R.id.btn_compress_go)

        val activeCat = (act.currentFragment() as? BrowseFragment)?.activeCategoryOrAlbumOrigin()
        val sharedParentName = items.mapNotNull { File(it.path).parentFile?.name }
            .distinct()
            .singleOrNull()
            ?.takeIf { it.isNotEmpty() && it != "0" }
        val defaultName = when {
            items.size == 1 && !items[0].isDirectory -> items[0].name.substringBeforeLast('.')
            items.size == 1 -> FileUtils.displayName(items[0].path, items[0].name)
            activeCat != null -> sharedParentName ?: Repo.categoryTitle(activeCat)
            sharedParentName != null -> sharedParentName
            FileUtils.isInternalRoot(act.browseDir.absolutePath) -> "Archive"
            else -> act.browseDir.name.ifEmpty { "Archive" }
        }
        editName.setText(defaultName)
        editName.setSelection(0, defaultName.length)

        fun syncCompressReady() {
            val raw = editName.text?.toString()?.trim().orEmpty()
            val bad = raw.isNotEmpty() && hasInvalidFilenameChars(raw)
            inputLayout.error = if (bad) act.getString(R.string.err_invalid_filename_chars) else null
            if (!bad) {
                inputLayout.helperText = act.getString(R.string.compress_helper)
            }
            btnGo.isEnabled = !bad
            btnGo.alpha = if (!bad) 1f else 0.5f
        }

        editName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = syncCompressReady()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        syncCompressReady()
        DialogCard.focusAndShowKeyboard(dialog, editName, 0, defaultName.length)

        checkPassword.setOnCheckedChangeListener { _, isChecked ->
            inputLayoutPassword.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) {
                editPassword.requestFocus()
            }
        }

        val hasFolders = items.any { it.isDirectory }
        val approxBytes = items.sumOf { if (it.isDirectory) 0L else it.size }
        metaView.text = if (items.size == 1) {
            act.getString(R.string.compress_one_meta, FileUtils.formatSize(approxBytes))
        } else {
            act.getString(R.string.compress_meta, items.size, FileUtils.formatSize(approxBytes))
        }
        if (hasFolders) {
            AppExecutors.io {
                val bytes = FileOps.archiveInputBytes(items)
                act.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    metaView.text = if (items.size == 1) {
                        act.getString(R.string.compress_one_meta, FileUtils.formatSize(bytes))
                    } else {
                        act.getString(R.string.compress_meta, items.size, FileUtils.formatSize(bytes))
                    }
                }
            }
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnGo.setOnClickListener {
            val raw = editName.text?.toString()?.trim().orEmpty()
            if (raw.isNotEmpty() && hasInvalidFilenameChars(raw)) return@setOnClickListener
            val chosenName = raw.ifEmpty { defaultName }
            if (checkPassword.isChecked && editPassword.text.isNullOrEmpty()) {
                editPassword.error = act.getString(R.string.archive_password_required)
                editPassword.requestFocus()
                return@setOnClickListener
            }
            val level = Deflater.BEST_COMPRESSION
            val passwordChars = if (checkPassword.isChecked)
                editPassword.text?.toString()?.takeIf { it.isNotEmpty() }?.toCharArray() else null
            val privateFiles = act.filesDir.absolutePath
            val privateCache = act.cacheDir.absolutePath
            val destDir = destDirOverride
                ?: File(items[0].path).parentFile?.takeIf { p ->
                    val abs = p.absolutePath
                    !act.blocksBrowserPath(abs) &&
                        !abs.startsWith(privateFiles) &&
                        !abs.startsWith(privateCache)
                }
                ?: act.browseDir
            dialog.dismiss()

            val ctx = act.applicationContext
            val displayArchiveName = if (chosenName.endsWith(".zip", ignoreCase = true)) {
                chosenName
            } else {
                "$chosenName.zip"
            }
            val task = act.startTask(
                title = "${act.getString(R.string.action_compress)} $displayArchiveName",
                iconRes = R.drawable.ic_archive,
                initialDetail = if (items.size == 1) items[0].name else "${items.size} items",
                cancellable = true,
                indeterminate = false
            )
            AppExecutors.io {
                val beforeBytes = FileOps.archiveInputBytes(items)
                val archive = try {
                    FileOps.compress(
                        items = items,
                        destDir = destDir,
                        name = chosenName,
                        level = level,
                        password = passwordChars,
                        cancelled = task.cancelled,
                        onProgress = { pct ->
                            task.update(
                                percent = pct,
                                detail = "${FileUtils.formatSize(beforeBytes)} → $displayArchiveName"
                            )
                        }
                    )
                } finally {
                    passwordChars?.fill('\u0000')
                }
                Repo.indexDirectory(ctx, destDir)
                val wasCancelled = task.cancelled.get()
                task.finish()
                act.runOnUiThread {
                    if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                    act.endSelection()
                    act.refreshCurrent()
                    if (archive != null) {
                        act.showSnackbar(
                            act.getString(
                                R.string.compress_done,
                                archive.name,
                                FileUtils.formatSize(beforeBytes),
                                FileUtils.formatSize(archive.length())
                            )
                        )
                    } else if (wasCancelled) {
                        act.showSnackbar(act.getString(R.string.task_cancelled))
                    } else {
                        Notify.show(act, act.getString(R.string.compress_failed), error = true)
                    }
                }
            }
        }
    }

    fun showPropertiesDialog(act: Activity, items: List<FileItem>) {
        if (items.isEmpty()) return
        val panel = LayoutInflater.from(act).inflate(R.layout.dialog_properties, null)
        val dialog = DialogCard.custom(act, panel) ?: return

        panel.findViewById<View>(R.id.btn_properties_close)?.setOnClickListener {
            dialog.dismiss()
        }
        val btnDone = panel.findViewById<MaterialButton>(R.id.btn_properties_done)
        btnDone.setOnClickListener { dialog.dismiss() }

        val chipSize = panel.findViewById<Chip>(R.id.chip_fact_size)
        val chipKind = panel.findViewById<Chip>(R.id.chip_fact_kind)
        val chipModified = panel.findViewById<Chip>(R.id.chip_fact_modified)
        val textProps = panel.findViewById<TextView>(R.id.text_properties)

        if (items.size == 1) {
            val single = items[0]
            val singleFile = File(single.path)

            chipSize.text = if (single.isDirectory) "…" else single.formattedSize()
            chipKind.text = if (single.isDirectory) {
                act.getString(R.string.meta_folder)
            } else {
                single.extension.uppercase().ifEmpty { act.getString(R.string.label_type_file) }
            }
            chipModified.text = act.getString(R.string.fact_modified, single.formattedDate())
            textProps.text = QuickView.describe(act, single, single.size)
            btnDone.visibility = View.VISIBLE
            if (single.isDirectory) {
                val appCtx = act.applicationContext
                AppExecutors.io {
                    val bytes = FileOps.folderBytes(singleFile)
                    val dirMeta = QuickView.describeMediaOrPackage(appCtx, singleFile)
                    act.runOnUiThread {
                        chipSize.text = FileUtils.formatSize(bytes)
                        textProps.text = QuickView.describe(act, single, bytes, dirMeta)
                    }
                }
            } else {
                val appCtx = act.applicationContext
                AppExecutors.io {
                    val richParts = ArrayList<String>(2)
                    if (Archives.isInspectableArchive(singleFile)) {
                        QuickView.describeArchive(singleFile)?.takeIf { it.isNotBlank() }?.let { richParts.add(it) }
                    }
                    QuickView.describeMediaOrPackage(appCtx, singleFile)?.takeIf { it.isNotBlank() }?.let { richParts.add(it) }
                    val combined = richParts.joinToString("\n\n")
                    if (combined.isNotBlank()) {
                        act.runOnUiThread {
                            textProps.text = QuickView.describe(act, single, single.size, combined)
                        }
                    }
                }
            }
        } else {
            btnDone.visibility = View.VISIBLE
            val folders = items.count { it.isDirectory }
            val files = items.size - folders
            chipSize.text = "…"
            chipKind.text = act.getString(R.string.items_count, items.size)
            chipModified.visibility = View.GONE
            textProps.text = act.getString(R.string.properties_selection_counts, files, folders)
            AppExecutors.io {
                val totalBytes = items.sumOf { FileOps.sizeOf(File(it.path)) }
                act.runOnUiThread {
                    val formattedSize = FileUtils.formatSize(totalBytes)
                    chipSize.text = formattedSize
                    textProps.text = buildString {
                        append(
                            act.getString(
                                R.string.properties_selection_details,
                                items.size,
                                files,
                                folders,
                                formattedSize,
                                totalBytes
                            )
                        )
                        items.take(12).forEach { append("• ${it.name}\n") }
                        if (items.size > 12) {
                            append(act.getString(R.string.properties_selection_more, items.size - 12))
                        }
                    }
                }
            }
        }
    }

    fun showStoragePickerOrInfo(act: MainActivity) {
        val roots = FileUtils.storageRoots()
        if (roots.size <= 1) return
        val labels = roots.map { root ->
            val st = FileUtils.storageStats(File(root.path))
            "${root.label} · ${FileUtils.formatSize(st.freeBytes)} ${act.getString(R.string.storage_free)}"
        }
        val currentIdx = roots.indexOfFirst { act.browseDir.absolutePath.startsWith(it.path) }
        DialogCard.choose(
            context = act,
            title = act.getString(R.string.title_storage),
            options = labels,
            checked = currentIdx
        ) { which ->
            val chosen = roots[which]
            act.openPathInBrowser(chosen.path)
            act.showSnackbar(act.getString(R.string.msg_switched_storage, chosen.label))
        }
    }
}

