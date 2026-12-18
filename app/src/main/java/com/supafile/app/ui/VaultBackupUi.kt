package com.supafile.app.ui

import android.app.Activity
import android.os.Environment
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.VaultBackup
import com.supafile.app.engine.VaultBackup.RestoreOutcome
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.BiometricAuth
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Material 3 dialogs and background runners for `.supavault` backup export and restore.
 */
object VaultBackupUi {

    fun showExportDialog(activity: MainActivity, onCompleted: () -> Unit = {}) {
        val entries = VaultManager.listEntries(activity)
        if (entries.isEmpty()) {
            Notify.show(activity, activity.getString(R.string.vault_backup_empty_msg), iconRes = R.drawable.ic_shield)
            return
        }

        val dp = activity.resources.displayMetrics.density
        fun px(v: Float) = (v * dp).roundToInt()
        val onSurface = ThemeHelper.resolveColor(activity, "colorOnSurface")
        val onVariant = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")
        val surfaceLow = ThemeHelper.resolveColor(activity, "colorSurfaceContainerLow")

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18f), px(18f), px(18f), px(16f))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = ImageView(activity).apply {
            setBackgroundResource(R.drawable.bg_dialog_header_badge)
            setImageResource(R.drawable.ic_file_lock)
            setPadding(px(8f), px(8f), px(8f), px(8f))
        }
        header.addView(badge, LinearLayout.LayoutParams(px(36f), px(36f)).apply { marginEnd = px(12f) })

        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(activity).apply {
            text = activity.getString(R.string.vault_backup_title)
            setTextColor(onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            paint.isFakeBoldText = true
        })
        val fileCount = entries.count { !it.isFolderMarker }
        val totalSize = entries.sumOf { if (it.isFolderMarker) 0L else it.size.coerceAtLeast(0L) }
        titleCol.addView(TextView(activity).apply {
            text = activity.getString(R.string.vault_backup_meta, fileCount, FileUtils.formatSize(totalSize))
            setTextColor(onVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.vault_backup_desc)
            setTextColor(onVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(px(2f), px(10f), px(2f), px(4f))
        })

        fun makePasswordField(hintText: String, ime: Int): Pair<TextInputLayout, TextInputEditText> {
            val radius = 14f * dp
            val edit = TextInputEditText(activity).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                maxLines = 1
                imeOptions = ime
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            }
            val til = SafeTextInputLayout(activity).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_FILLED
                boxBackgroundColor = surfaceLow
                boxStrokeWidth = 0
                boxStrokeWidthFocused = 0
                setBoxCornerRadii(radius, radius, radius, radius)
                endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
                hint = hintText
                addView(
                    edit,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            return til to edit
        }

        val (tilPass, editPass) = makePasswordField(
            activity.getString(R.string.vault_backup_password_hint),
            EditorInfo.IME_ACTION_NEXT
        )
        val (tilConfirm, editConfirm) = makePasswordField(
            activity.getString(R.string.vault_backup_confirm_hint),
            EditorInfo.IME_ACTION_DONE
        )
        root.addView(tilPass, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(8f) })
        root.addView(tilConfirm, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(8f) })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val tonalAttr = ThemeHelper.resolveAttrId(activity, "materialButtonTonalStyle")
        val filledAttr = ThemeHelper.resolveAttrId(activity, "materialButtonStyle")
        val btnCancel = MaterialButton(activity, null, tonalAttr).apply {
            text = activity.getString(R.string.action_cancel)
            isAllCaps = false
        }
        val btnSave = MaterialButton(activity, null, filledAttr).apply {
            text = activity.getString(R.string.vault_backup_save_btn)
            isAllCaps = false
            isEnabled = false
            alpha = 0.5f
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(44f)).apply { marginEnd = px(8f) })
        btnRow.addView(btnSave, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(44f)))
        root.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(14f) })

        val dialog = DialogCard.custom(activity, root, keyboardCard = true) ?: return
        DialogCard.focusAndShowKeyboard(dialog, editPass)

        fun syncValid() {
            val p1 = editPass.text?.toString().orEmpty()
            val p2 = editConfirm.text?.toString().orEmpty()
            val tooShort = p1.isNotEmpty() && p1.length < 4
            val mismatch = p2.isNotEmpty() && p1 != p2
            tilPass.error = if (tooShort) activity.getString(R.string.vault_backup_err_short) else null
            tilConfirm.error = if (mismatch) activity.getString(R.string.vault_backup_err_mismatch) else null
            val ok = p1.length >= 4 && p1 == p2
            btnSave.isEnabled = ok
            btnSave.alpha = if (ok) 1f else 0.5f
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = syncValid()
            override fun afterTextChanged(s: Editable?) = Unit
        }
        editPass.addTextChangedListener(watcher)
        editConfirm.addTextChangedListener(watcher)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val p1 = editPass.text?.toString().orEmpty()
            val p2 = editConfirm.text?.toString().orEmpty()
            if (p1.length < 4 || p1 != p2) return@setOnClickListener
            val passChars = p1.toCharArray()
            dialog.dismiss()
            runExport(activity, passChars, onCompleted)
        }
    }

    private fun runExport(
        activity: MainActivity,
        passChars: CharArray,
        onCompleted: () -> Unit
    ) {
        val appCtx = activity.applicationContext
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        FileUtils.ensureDir(downloads)
        val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val destFile = FileUtils.uniqueFile(
            File(downloads, "SupaVault_Backup_$dateStamp.${VaultBackup.EXTENSION}")
        )
        val task = activity.startTask(
            title = activity.getString(R.string.vault_backup_title),
            iconRes = R.drawable.ic_file_lock,
            initialDetail = destFile.name,
            cancellable = true,
            indeterminate = false
        )

        AppExecutors.io {
            val ok = try {
                VaultBackup.exportVault(
                    context = appCtx,
                    destFile = destFile,
                    password = passChars,
                    cancelled = task.cancelled
                ) { pct, curName ->
                    task.update(percent = pct, detail = curName.ifEmpty { destFile.name })
                }
            } finally {
                passChars.fill('\u0000')
            }
            val wasCancelled = task.cancelled.get()
            task.finish()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                BrowseFragment.invalidateDirSnapshots()
                activity.refreshHomeIfCached()
                activity.updateDrawerStorage()
                onCompleted()
                if (ok && destFile.isFile) {
                    val item = FileItem.fromFile(destFile)
                    Notify.show(
                        context = activity,
                        message = activity.getString(
                            R.string.vault_backup_done,
                            destFile.name,
                            FileUtils.formatSize(destFile.length())
                        ),
                        actionLabel = activity.getString(R.string.action_share),
                        iconRes = R.drawable.ic_file_lock
                    ) {
                        VaultManager.launchingInternalVaultViewer = true
                        FileOps.share(activity, listOf(item))
                    }
                } else if (wasCancelled) {
                    Notify.show(activity, activity.getString(R.string.task_cancelled))
                } else {
                    Notify.show(activity, activity.getString(R.string.vault_backup_failed), error = true)
                }
            }
        }
    }

    fun showRestoreDialog(
        activity: Activity,
        backupFile: File,
        initialError: String? = null,
        onRestored: (() -> Unit)? = null
    ) {
        if (!VaultBackup.isBackupFile(backupFile)) {
            Notify.show(activity, activity.getString(R.string.vault_restore_invalid_file), error = true)
            return
        }

        BiometricAuth.authenticate(
            activity = activity,
            title = activity.getString(R.string.vault_restore_title),
            subtitle = activity.getString(R.string.vault_auth_subtitle),
            allowSessionGrace = BiometricAuth.hasRecentSession(),
            onSuccess = { showRestorePasswordCard(activity, backupFile, initialError, onRestored) }
        )
    }

    private fun showRestorePasswordCard(
        activity: Activity,
        backupFile: File,
        initialError: String?,
        onRestored: (() -> Unit)?
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dp = activity.resources.displayMetrics.density
        fun px(v: Float) = (v * dp).roundToInt()
        val onSurface = ThemeHelper.resolveColor(activity, "colorOnSurface")
        val onVariant = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")
        val surfaceLow = ThemeHelper.resolveColor(activity, "colorSurfaceContainerLow")

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18f), px(18f), px(18f), px(16f))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = ImageView(activity).apply {
            setBackgroundResource(R.drawable.bg_dialog_header_badge)
            setImageResource(R.drawable.ic_vault_restore)
            setPadding(px(8f), px(8f), px(8f), px(8f))
        }
        header.addView(badge, LinearLayout.LayoutParams(px(36f), px(36f)).apply { marginEnd = px(12f) })

        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(activity).apply {
            text = activity.getString(R.string.vault_restore_title)
            setTextColor(onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            paint.isFakeBoldText = true
        })
        titleCol.addView(TextView(activity).apply {
            text = "${backupFile.name} · ${FileUtils.formatSize(backupFile.length())}"
            setTextColor(onVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        val radius = 14f * dp
        val editPass = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            maxLines = 1
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        }
        val tilPass = SafeTextInputLayout(activity).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_FILLED
            boxBackgroundColor = surfaceLow
            boxStrokeWidth = 0
            boxStrokeWidthFocused = 0
            setBoxCornerRadii(radius, radius, radius, radius)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            hint = activity.getString(R.string.vault_backup_password_hint)
            error = initialError
            addView(
                editPass,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        root.addView(tilPass, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(14f) })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val tonalAttr = ThemeHelper.resolveAttrId(activity, "materialButtonTonalStyle")
        val filledAttr = ThemeHelper.resolveAttrId(activity, "materialButtonStyle")
        val btnCancel = MaterialButton(activity, null, tonalAttr).apply {
            text = activity.getString(R.string.action_cancel)
            isAllCaps = false
        }
        val btnGo = MaterialButton(activity, null, filledAttr).apply {
            text = activity.getString(R.string.vault_restore_go_btn)
            isAllCaps = false
            isEnabled = false
            alpha = 0.5f
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(44f)).apply { marginEnd = px(8f) })
        btnRow.addView(btnGo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(44f)))
        root.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(14f) })

        val dialog = DialogCard.custom(activity, root, keyboardCard = true) ?: return
        DialogCard.focusAndShowKeyboard(dialog, editPass)

        editPass.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                tilPass.error = null
                val ok = !s.isNullOrEmpty()
                btnGo.isEnabled = ok
                btnGo.alpha = if (ok) 1f else 0.5f
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        fun submit() {
            val raw = editPass.text?.toString().orEmpty()
            if (raw.isEmpty()) return
            val passChars = raw.toCharArray()
            dialog.dismiss()
            runRestore(activity, backupFile, passChars, onRestored)
        }

        editPass.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnGo.setOnClickListener { submit() }
    }

    private fun runRestore(
        activity: Activity,
        backupFile: File,
        passChars: CharArray,
        onRestored: (() -> Unit)?
    ) {
        val appCtx = activity.applicationContext
        val main = activity as? MainActivity
        val task = main?.startTask(
            title = activity.getString(R.string.vault_restore_title),
            iconRes = R.drawable.ic_vault_restore,
            initialDetail = backupFile.name,
            cancellable = true,
            indeterminate = false
        )
        val busy = if (main == null) {
            DialogCard.busy(activity, activity.getString(R.string.vault_restore_title))
        } else null
        val cancelled = task?.cancelled ?: AtomicBoolean(false)

        AppExecutors.io {
            val outcome = try {
                VaultBackup.restoreVault(
                    context = appCtx,
                    backupFile = backupFile,
                    password = passChars,
                    cancelled = cancelled
                ) { pct, curName ->
                    task?.update(percent = pct, detail = curName.ifEmpty { backupFile.name })
                }
            } catch (_: Exception) {
                RestoreOutcome.StorageError
            } finally {
                passChars.fill('\u0000')
            }
            task?.finish()
            activity.runOnUiThread {
                runCatching { busy?.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                when (outcome) {
                    is RestoreOutcome.Success -> {
                        main?.refreshCurrent()
                        onRestored?.invoke()
                        val msg = if (outcome.skippedDuplicates > 0) {
                            activity.getString(
                                R.string.vault_restore_done_with_skips,
                                outcome.restoredCount,
                                outcome.skippedDuplicates
                            )
                        } else {
                            activity.getString(R.string.vault_restore_done, outcome.restoredCount)
                        }
                        val canJumpVault = main != null && onRestored == null
                        Notify.show(
                            context = activity,
                            message = msg,
                            actionLabel = if (canJumpVault) activity.getString(R.string.action_open) else null,
                            iconRes = R.drawable.ic_shield
                        ) {
                            main?.goToVault()
                        }
                    }
                    RestoreOutcome.WrongPassword -> {
                        showRestorePasswordCard(
                            activity = activity,
                            backupFile = backupFile,
                            initialError = activity.getString(R.string.vault_restore_wrong_password),
                            onRestored = onRestored
                        )
                    }
                    RestoreOutcome.Cancelled -> {
                        Notify.show(activity, activity.getString(R.string.task_cancelled))
                    }
                    RestoreOutcome.InvalidOrCorrupt -> {
                        Notify.show(activity, activity.getString(R.string.vault_restore_invalid_file), error = true)
                    }
                    RestoreOutcome.StorageError -> {
                        Notify.show(activity, activity.getString(R.string.vault_restore_storage_error), error = true)
                    }
                }
            }
        }
    }
}

