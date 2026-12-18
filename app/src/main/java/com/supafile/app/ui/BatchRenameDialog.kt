package com.supafile.app.ui

import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.model.FileItem
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Multi-select batch rename dialog supporting numbered sequences and find-and-replace,
 * using temporary hops when target names overlap selected source files.
 */
object BatchRenameDialog {

    private data class PlanRow(
        val item: FileItem,
        val srcFile: File,
        val newName: String,
        val dstFile: File
    )

    fun show(activity: MainActivity, items: List<FileItem>) {
        if (items.size < 2) return
        val lockedItem = items.firstOrNull { activity.prefs.containsOrIsLockedFolder(it.path) }
        if (lockedItem != null) {
            activity.notifyLockedFolderRestricted(lockedItem.name)
            return
        }
        val ordered = items.sortedWith(
            compareBy<FileItem> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) }
        )

        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_batch_rename, null)
        val dialog = DialogCard.custom(activity, panel, keyboardCard = true) ?: return

        val titleView = panel.findViewById<TextView>(R.id.text_batch_rename_title)
        val chipsMode = panel.findViewById<ChipGroup>(R.id.chips_batch_mode)
        val groupNumbered = panel.findViewById<View>(R.id.group_batch_numbered)
        val groupReplace = panel.findViewById<View>(R.id.group_batch_replace)
        val editBase = panel.findViewById<TextInputEditText>(R.id.edit_batch_base)
        val editStart = panel.findViewById<TextInputEditText>(R.id.edit_batch_start)
        val editFind = panel.findViewById<TextInputEditText>(R.id.edit_batch_find)
        val editReplace = panel.findViewById<TextInputEditText>(R.id.edit_batch_replace)
        val checkIgnoreCase = panel.findViewById<MaterialCheckBox>(R.id.check_batch_ignore_case)
        val previewHeader = panel.findViewById<TextView>(R.id.text_batch_preview_header)
        val previewLines = panel.findViewById<TextView>(R.id.text_batch_preview_lines)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_batch_cancel)
        val btnApply = panel.findViewById<MaterialButton>(R.id.btn_batch_apply)

        titleView.text = activity.getString(R.string.batch_rename_title, ordered.size)

        // Smart initial base name from common prefix or first item's stem
        val firstStem = splitStemAndExt(ordered.first()).first
            .replace(Regex("[_\\-\\s]*\\d+$"), "")
            .ifBlank { splitStemAndExt(ordered.first()).first }
        editBase.setText(firstStem)
        editBase.setSelection(firstStem.length)

        val colorNormal = ThemeHelper.resolveColor(
            panel,
            "colorOnSurface",
            0xFF1C1B1F.toInt()
        )
        val colorError = ThemeHelper.resolveColor(
            panel,
            "colorError",
            0xFFB3261E.toInt()
        )

        val sourceCanonOrAbs = ordered.mapTo(HashSet()) { File(it.path).absolutePath.lowercase(Locale.ROOT) }
        var currentPlan: List<PlanRow> = emptyList()
        var valid = false

        fun rebuildPlan() {
            val numberedMode = chipsMode.checkedChipId == R.id.chip_batch_numbered
            groupNumbered.visibility = if (numberedMode) View.VISIBLE else View.GONE
            groupReplace.visibility = if (numberedMode) View.GONE else View.VISIBLE

            val rows = ArrayList<PlanRow>(ordered.size)
            if (numberedMode) {
                val base = editBase.text?.toString()?.trim().orEmpty()
                val startNum = editStart.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 1
                val maxNum = startNum + ordered.size - 1
                val padWidth = maxOf(2, maxNum.toString().length)
                for ((idx, item) in ordered.withIndex()) {
                    val (_, extSuffix) = splitStemAndExt(item)
                    val numStr = (startNum + idx).toString().padStart(padWidth, '0')
                    val prefix = if (base.isEmpty()) "" else "${base}_"
                    val candidate = "$prefix$numStr$extSuffix"
                    val src = File(item.path)
                    val dst = File(src.parentFile ?: continue, candidate)
                    rows.add(PlanRow(item, src, candidate, dst))
                }
            } else {
                val needle = editFind.text?.toString().orEmpty()
                val replacement = editReplace.text?.toString().orEmpty()
                val ignoreCase = checkIgnoreCase.isChecked
                for (item in ordered) {
                    val (stem, extSuffix) = splitStemAndExt(item)
                    val newStem = if (needle.isEmpty()) {
                        stem
                    } else {
                        stem.replace(needle, replacement, ignoreCase = ignoreCase)
                    }
                    val candidate = "$newStem$extSuffix"
                    val src = File(item.path)
                    val dst = File(src.parentFile ?: continue, candidate)
                    rows.add(PlanRow(item, src, candidate, dst))
                }
            }

            // Validate names & check collisions
            var hasIllegal = false
            var hasCollision = false
            val seenTargets = HashSet<String>(rows.size * 2)
            var changedCount = 0

            for (row in rows) {
                val n = row.newName
                val stemOnly = n.substringBeforeLast('.', n)
                if (n.isBlank() || stemOnly.isBlank() || n == "." || n == ".." ||
                    n.contains('/') || n.contains('\u0000') ||
                    n.startsWith(".trashed-", ignoreCase = true)
                ) {
                    hasIllegal = true
                    break
                }
                val dstKey = row.dstFile.absolutePath.lowercase(Locale.ROOT)
                if (!seenTargets.add(dstKey)) {
                    hasCollision = true
                    break
                }
                if (row.dstFile.exists() && !sourceCanonOrAbs.contains(dstKey)) {
                    hasCollision = true
                    break
                }
                if (row.srcFile.name != row.newName) changedCount++
            }

            currentPlan = rows
            valid = !hasIllegal && !hasCollision && changedCount > 0
            btnApply.isEnabled = valid
            btnApply.alpha = if (valid) 1f else 0.45f

            when {
                hasIllegal || hasCollision -> {
                    previewHeader.text = activity.getString(R.string.batch_rename_preview_label)
                    previewLines.setTextColor(colorError)
                    previewLines.text = activity.getString(R.string.msg_batch_rename_collision)
                }
                else -> {
                    previewHeader.text = "${activity.getString(R.string.batch_rename_preview_label)} ($changedCount / ${rows.size})"
                    previewLines.setTextColor(colorNormal)
                    val sample = rows.take(4).joinToString("\n") { r ->
                        "${r.srcFile.name}  →  ${r.newName}"
                    }
                    val tail = if (rows.size > 4) "\n… +${rows.size - 4} more" else ""
                    previewLines.text = sample + tail
                }
            }
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = rebuildPlan()
        }
        val imeSubmit = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        val imeListener = android.widget.TextView.OnEditorActionListener { _, actionId, _ ->
            if (actionId == imeSubmit && valid) {
                btnApply.performClick()
                true
            } else false
        }
        editBase.setOnEditorActionListener(imeListener)
        editStart.setOnEditorActionListener(imeListener)
        editFind.setOnEditorActionListener(imeListener)
        editReplace.setOnEditorActionListener(imeListener)
        editBase.addTextChangedListener(watcher)
        editStart.addTextChangedListener(watcher)
        editFind.addTextChangedListener(watcher)
        editReplace.addTextChangedListener(watcher)
        checkIgnoreCase.setOnCheckedChangeListener { _, _ -> rebuildPlan() }
        chipsMode.setOnCheckedStateChangeListener { _, _ -> rebuildPlan() }

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnApply.setOnClickListener {
            if (!valid) return@setOnClickListener
            val planSnapshot = currentPlan.filter { it.srcFile.name != it.newName }
            if (planSnapshot.isEmpty()) return@setOnClickListener
            dialog.dismiss()
            executeBatchRename(activity, planSnapshot)
        }

        rebuildPlan()
        DialogCard.focusAndShowKeyboard(dialog, editBase, 0, firstStem.length)
    }

    private fun splitStemAndExt(item: FileItem): Pair<String, String> {
        if (item.isDirectory) return item.name to ""
        return com.supafile.app.engine.Archives.splitNameAndExtension(item.name)
    }

    private fun executeBatchRename(activity: MainActivity, plan: List<PlanRow>) {
        com.supafile.app.util.AppExecutors.nav {
            val token = UUID.randomUUID().toString().take(8)
            val staged = ArrayList<Pair<PlanRow, File>>(plan.size)

            // Phase 1: move to collision-free temporary siblings
            for ((idx, row) in plan.withIndex()) {
                val parent = row.srcFile.parentFile ?: continue
                val tmp = File(parent, ".suparename-$token-$idx")
                if (row.srcFile.renameTo(tmp)) {
                    staged.add(row to tmp)
                }
            }

            // Phase 2: move temporary siblings to final target names
            val renames = ArrayList<Pair<String, String>>(staged.size)
            for ((row, tmp) in staged) {
                if (tmp.renameTo(row.dstFile)) {
                    renames.add(row.srcFile.absolutePath to row.dstFile.absolutePath)
                } else {
                    tmp.renameTo(row.srcFile)
                }
            }

            activity.runOnUiThread {
                if (renames.isNotEmpty()) {
                    activity.onPathsRenamed(renames)
                } else {
                    activity.endSelection()
                }
                activity.showSnackbar(activity.getString(R.string.msg_batch_renamed, renames.size))
            }
        }
    }
}

