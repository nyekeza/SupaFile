package com.supafile.app.ui

import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.Archives
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.engine.ZipDecrypt
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.FileIcons
import com.supafile.app.util.Notify
import java.io.File
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates archive inspection prompts, password dialogs, interactive file/folder
 * conflict resolution, single-entry previews, and foreground archive extraction.
 */
object ArchiveBrowserSheet {

    fun showPrompt(
        activity: MainActivity,
        archiveFile: File,
        onCancelExternal: (() -> Unit)? = null
    ) {
        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_archive_prompt, null)
        val dialog = DialogCard.custom(activity, panel) ?: return
        var actionChosen = false
        if (onCancelExternal != null) {
            dialog.setOnDismissListener { if (!actionChosen) onCancelExternal() }
        }

        val iconView = panel.findViewById<ImageView>(R.id.icon_archive_prompt)
        val titleView = panel.findViewById<TextView>(R.id.text_archive_prompt_title)
        val metaView = panel.findViewById<TextView>(R.id.text_archive_prompt_meta)
        val btnView = panel.findViewById<MaterialButton>(R.id.btn_archive_view)
        val btnExtract = panel.findViewById<MaterialButton>(R.id.btn_archive_extract)

        val item = FileItem.fromFile(archiveFile)
        val apkDrawable = FileIcons.appIconCached(item)
        if (apkDrawable != null) iconView.setImageDrawable(apkDrawable)
        else iconView.setImageResource(FileIcons.iconFor(item))
        titleView.text = archiveFile.name
        metaView.text = FileUtils.formatSize(archiveFile.length())

        var cachedSummary: Archives.Summary? = null
        AppExecutors.io {
            val res = Archives.inspect(archiveFile)
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                when (res) {
                    is Archives.LoadResult.Ok -> {
                        cachedSummary = res.summary
                        metaView.text = formatSummaryLine(res.summary)
                    }
                    is Archives.LoadResult.Encrypted -> {
                        metaView.text = activity.getString(R.string.archive_encrypted_title)
                    }
                    is Archives.LoadResult.Error -> metaView.text = res.message
                }
            }
        }

        btnView.setOnClickListener {
            actionChosen = true
            dialog.dismiss()
            activity.openArchiveInBrowser(archiveFile, cachedSummary)
        }
        btnExtract.setOnClickListener {
            actionChosen = true
            activity.clearExternalCloseOnBack()
            dialog.dismiss()
            stageForExtraction(activity, archiveFile, preloadedSummary = cachedSummary, deleteSourceAfter = false)
        }
    }

    fun promptPassword(
        activity: MainActivity,
        archiveFile: File,
        wrongAttempt: Boolean = false,
        onCancelled: (() -> Unit)? = null,
        onUnlocked: (CharArray) -> Unit
    ) {
        if (activity.isDestroyed || activity.isFinishing) return
        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_archive_password, null)
        val dialog = DialogCard.custom(activity, panel, keyboardCard = true) ?: return

        val subView = panel.findViewById<TextView>(R.id.text_archive_pw_sub)
        val inputLayout = panel.findViewById<TextInputLayout>(R.id.input_layout_archive_pw)
        val editPw = panel.findViewById<TextInputEditText>(R.id.edit_archive_pw)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_archive_pw_cancel)
        val btnOk = panel.findViewById<MaterialButton>(R.id.btn_archive_pw_ok)

        subView.text = archiveFile.name
        if (wrongAttempt) inputLayout.error = activity.getString(R.string.archive_password_wrong)

        var submitted = false
        fun submit() {
            val chars = editPw.text?.toString().orEmpty().toCharArray()
            if (chars.isEmpty()) {
                inputLayout.error = activity.getString(R.string.archive_password_hint)
                return
            }
            submitted = true
            Archives.rememberPassword(archiveFile, chars)
            dialog.dismiss()
            activity.refreshCurrent()
            onUnlocked(chars)
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (!submitted) onCancelled?.invoke()
        }
        btnOk.setOnClickListener { submit() }
        editPw.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) { submit(); true } else false
        }
        DialogCard.focusAndShowKeyboard(dialog, editPw)
    }

    fun formatSummaryLine(s: Archives.Summary): String {
        val parts = ArrayList<String>(4)
        parts.add("${s.fileCount} ${if (s.fileCount == 1) "file" else "files"}")
        if (s.folderCount > 0) parts.add("${s.folderCount} ${if (s.folderCount == 1) "folder" else "folders"}")
        val sizePart = if (s.uncompressedBytes > 0L) {
            val saved = if (s.savedPercent > 0) " (${s.savedPercent}% saved)" else ""
            "${FileUtils.formatSize(s.compressedBytes)} → ${FileUtils.formatSize(s.uncompressedBytes)}$saved"
        } else {
            FileUtils.formatSize(s.compressedBytes)
        }
        parts.add(sizePart)
        if (s.hasEncrypted) parts.add("Encrypted")
        return parts.joinToString(" · ")
    }

    private fun estimateSelectedBytes(summary: Archives.Summary, prefixes: Set<String>): Long {
        var sum = 0L
        for (e in summary.entries) {
            if (e.isDir || e.size <= 0L) continue
            val norm = e.normalizedPath
            val match = prefixes.any { p ->
                val clean = p.replace('\\', '/').trimStart('/')
                if (clean.endsWith("/")) norm.startsWith(clean) else norm == clean || norm.startsWith("$clean/")
            }
            if (match) sum += e.size
        }
        return sum
    }

    private fun buildPreviewItemsForClipboard(
        archiveFile: File,
        summary: Archives.Summary,
        selectedPrefixes: Set<String>?
    ): List<FileItem> {
        if (selectedPrefixes.isNullOrEmpty()) return listOf(FileItem.fromFile(archiveFile))
        val byNorm = summary.entries.associateBy { it.normalizedPath.trimEnd('/') }
        return selectedPrefixes.map { rawPrefix ->
            val clean = rawPrefix.replace('\\', '/').trimStart('/')
            val trimmed = clean.trimEnd('/')
            val name = trimmed.substringAfterLast('/').ifEmpty { archiveFile.name }
            val isDir = rawPrefix.endsWith("/") || byNorm[trimmed]?.isDir == true
            val bytes = if (isDir) 0L else (byNorm[trimmed]?.size ?: 0L)
            FileItem(
                name = name,
                path = "archive://${archiveFile.absolutePath}!/$clean",
                isDirectory = isDir,
                size = bytes,
                lastModified = archiveFile.lastModified(),
                extension = if (isDir) "" else FileItem.extensionOf(name)
            )
        }
    }

    fun stageForExtraction(
        activity: MainActivity,
        archiveFile: File,
        preloadedSummary: Archives.Summary? = null,
        selectedPrefixes: Set<String>? = null,
        stripPrefix: String = "",
        deleteSourceAfter: Boolean = false
    ) {
        if (preloadedSummary == null) {
            AppExecutors.io {
                val res = Archives.inspect(archiveFile)
                activity.runOnUiThread {
                    when (res) {
                        is Archives.LoadResult.Encrypted -> promptPassword(activity, archiveFile, wrongAttempt = false) {
                            stageForExtraction(activity, archiveFile, null, selectedPrefixes, stripPrefix, deleteSourceAfter)
                        }
                        is Archives.LoadResult.Error -> DialogCard.notice(
                            activity,
                            activity.getString(R.string.viewer_extract_failed_title),
                            res.message
                        )
                        is Archives.LoadResult.Ok -> stageForExtraction(
                            activity, archiveFile, res.summary, selectedPrefixes, stripPrefix, deleteSourceAfter
                        )
                    }
                }
            }
            return
        }

        val commitToClipboard = {
            val estBytes = if (!selectedPrefixes.isNullOrEmpty()) {
                estimateSelectedBytes(preloadedSummary, selectedPrefixes)
            } else {
                preloadedSummary.uncompressedBytes
            }
            val preview = buildPreviewItemsForClipboard(archiveFile, preloadedSummary, selectedPrefixes)
            FileOps.stageExtract(
                job = FileOps.StagedExtract(
                    archiveFile = archiveFile,
                    summary = preloadedSummary,
                    selectedPrefixes = selectedPrefixes,
                    stripPrefix = stripPrefix,
                    estimatedBytes = estBytes,
                    trashSourceAfter = deleteSourceAfter && selectedPrefixes.isNullOrEmpty()
                ),
                previewItems = preview
            )
            activity.endSelection()
            activity.exitArchiveIfShowing(archiveFile)
            activity.notifyClipboardChanged()
            activity.ensureBrowseVisibleForClipboard()
            activity.showSnackbar(
                activity.resources.getQuantityString(R.plurals.clipboard_extract_count, preview.size, preview.size)
            )
        }

        if (preloadedSummary.hasEncrypted && Archives.passwordFor(archiveFile) == null) {
            promptPassword(activity, archiveFile, wrongAttempt = false) { commitToClipboard() }
        } else {
            commitToClipboard()
        }
    }

    fun stageMultipleForExtraction(activity: MainActivity, archiveFiles: List<File>) {
        val uniqueFiles = archiveFiles.distinctBy { it.absolutePath }.filter { it.exists() }
        if (uniqueFiles.isEmpty()) return
        if (uniqueFiles.size == 1) {
            stageForExtraction(activity, uniqueFiles[0])
            return
        }

        AppExecutors.io {
            val inspected = uniqueFiles.map { f -> f to Archives.inspect(f) }
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                val readySummaries = LinkedHashMap<String, Archives.Summary>()
                val needPassword = ArrayList<File>()
                var firstError: String? = null

                for ((file, res) in inspected) {
                    when (res) {
                        is Archives.LoadResult.Ok -> {
                            readySummaries[file.absolutePath] = res.summary
                            if (res.summary.hasEncrypted && Archives.passwordFor(file) == null) needPassword.add(file)
                        }
                        is Archives.LoadResult.Encrypted -> needPassword.add(file)
                        is Archives.LoadResult.Error -> if (firstError == null) firstError = res.message
                    }
                }

                fun finalizeBatch() {
                    val jobs = ArrayList<FileOps.StagedExtract>(uniqueFiles.size)
                    val previews = ArrayList<FileItem>(uniqueFiles.size)
                    for (file in uniqueFiles) {
                        val summary = readySummaries[file.absolutePath] ?: continue
                        jobs.add(
                            FileOps.StagedExtract(
                                archiveFile = file,
                                summary = summary,
                                selectedPrefixes = null,
                                stripPrefix = "",
                                estimatedBytes = summary.uncompressedBytes,
                                trashSourceAfter = false
                            )
                        )
                        previews.add(FileItem.fromFile(file))
                    }
                    if (jobs.isEmpty()) {
                        DialogCard.notice(
                            activity,
                            activity.getString(R.string.viewer_extract_failed_title),
                            firstError ?: activity.getString(R.string.viewer_archive_broken_title)
                        )
                        return
                    }
                    FileOps.stageExtracts(jobs, previews, deleteAfter = false)
                    activity.endSelection()
                    for (j in jobs) activity.exitArchiveIfShowing(j.archiveFile)
                    activity.notifyClipboardChanged()
                    activity.ensureBrowseVisibleForClipboard()
                    activity.showSnackbar(
                        activity.resources.getQuantityString(R.plurals.clipboard_extract_count, previews.size, previews.size)
                    )
                }

                fun promptNextPassword(idx: Int) {
                    if (idx >= needPassword.size) {
                        finalizeBatch()
                        return
                    }
                    val file = needPassword[idx]
                    promptPassword(activity, file, wrongAttempt = false) {
                        if (readySummaries.containsKey(file.absolutePath)) {
                            promptNextPassword(idx + 1)
                        } else {
                            AppExecutors.io {
                                val retry = Archives.inspect(file)
                                activity.runOnUiThread {
                                    if (retry is Archives.LoadResult.Ok) readySummaries[file.absolutePath] = retry.summary
                                    promptNextPassword(idx + 1)
                                }
                            }
                        }
                    }
                }
                promptNextPassword(0)
            }
        }
    }

    private fun computeSmartDest(job: FileOps.StagedExtract, destDir: File): Triple<File, String, File> {
        val isPartial = !job.selectedPrefixes.isNullOrEmpty()
        val topNodes = if (!isPartial) Archives.listLevel(job.summary, "") else emptyList()
        val singleRoot = if (!isPartial) topNodes.singleOrNull()?.takeIf { it.isDirectory } else null
        val archiveStem = Archives.archiveStem(job.archiveFile)

        return when {
            isPartial -> Triple(destDir, job.stripPrefix, destDir)
            singleRoot != null && destDir.name.equals(singleRoot.name, ignoreCase = true) ->
                Triple(destDir, singleRoot.fullPath, destDir)
            singleRoot != null -> {
                val naturalTarget = File(destDir, singleRoot.name)
                if (naturalTarget.exists()) {
                    val freshDir = FileUtils.uniqueFile(naturalTarget)
                    Triple(freshDir, singleRoot.fullPath, freshDir)
                } else {
                    Triple(destDir, "", naturalTarget)
                }
            }
            destDir.name.equals(archiveStem, ignoreCase = true) || topNodes.size <= 1 ->
                Triple(destDir, "", destDir)
            else -> {
                val freshDir = FileUtils.uniqueFile(File(destDir, archiveStem))
                Triple(freshDir, "", freshDir)
            }
        }
    }

    fun runStagedExtraction(activity: MainActivity, destDir: File) {
        FileOps.pruneMissingExtracts()
        val jobs = FileOps.stagedExtracts
        if (jobs.isEmpty()) {
            activity.notifyClipboardChanged()
            Notify.show(activity, activity.getString(R.string.viewer_archive_broken_title), error = true)
            return
        }

        val deleteAfter = FileOps.deleteArchiveAfterExtract
        val singleMode = jobs.size == 1
        val totalEstimated = jobs.sumOf { job ->
            if (!job.selectedPrefixes.isNullOrEmpty()) estimateSelectedBytes(job.summary, job.selectedPrefixes)
            else job.estimatedBytes
        }
        val probeDir = if (destDir.exists()) destDir else (destDir.parentFile ?: activity.currentBrowseDir())
        val free = FileUtils.storageStats(probeDir).freeBytes
        if (free > 0L && totalEstimated > free) {
            Notify.show(
                activity,
                activity.getString(R.string.msg_not_enough_space, FileUtils.formatSize(totalEstimated)),
                error = true
            )
            return
        }

        val task = activity.startTask(
            title = if (singleMode) "Extracting ${jobs[0].archiveFile.name}" else "Extracting ${jobs.size} archives",
            iconRes = R.drawable.ic_extract,
            initialDetail = FileUtils.displayName(destDir),
            cancellable = true,
            indeterminate = false
        )

        val ctx = activity.applicationContext
        val startNs = System.nanoTime()
        val cacheRoot = activity.cacheDir.absolutePath

        AppExecutors.io {
            var totalExtracted = 0
            var totalSkipped = 0
            var bytesCompletedBeforeCurrent = 0L
            var stickyDecision: Archives.ConflictDecision? = null
            val remainingFailed = ArrayList<FileOps.StagedExtract>()
            val trashedFiles = ArrayList<File>()
            var outOfSpace = false
            var firstErrorTitle: String? = null
            var firstErrorMsg: String? = null
            var singlePwRetry: Pair<FileOps.StagedExtract, Boolean>? = null
            var singleFocusDir: File = destDir

            for ((idx, job) in jobs.withIndex()) {
                if (task.cancelled.get()) {
                    remainingFailed.addAll(jobs.subList(idx, jobs.size))
                    break
                }
                val (actualDestDir, effectiveStrip, focusDir) = computeSmartDest(job, destDir)
                if (singleMode) singleFocusDir = focusDir
                val jobEst = if (!job.selectedPrefixes.isNullOrEmpty()) {
                    estimateSelectedBytes(job.summary, job.selectedPrefixes)
                } else {
                    job.estimatedBytes
                }

                val outcome = Archives.extract(
                    archiveFile = job.archiveFile,
                    destDir = actualDestDir,
                    conflictPolicy = Archives.ConflictPolicy.KEEP_BOTH,
                    selectedPrefixes = job.selectedPrefixes,
                    stripPrefix = effectiveStrip,
                    password = Archives.passwordFor(job.archiveFile),
                    cancelled = task.cancelled,
                    onConflict = { query ->
                        val remembered = stickyDecision
                        if (remembered != null && remembered.applyToAll) remembered
                        else resolveConflictInteractive(activity, query).also { if (it.applyToAll) stickyDecision = it }
                    }
                ) { prog ->
                    val globalBytesDone = bytesCompletedBeforeCurrent + prog.bytesDone
                    val globalPct = if (singleMode) prog.percent else if (totalEstimated > 0L) {
                        ((globalBytesDone * 100L) / totalEstimated).toInt().coerceIn(0, 100)
                    } else prog.percent
                    val speedEta = formatSpeedAndEta(globalBytesDone, totalEstimated.coerceAtLeast(prog.bytesTotal), startNs)
                    val lead = if (singleMode) {
                        if (prog.filesTotal > 0) "${prog.filesDone} / ${prog.filesTotal}" else "${prog.filesDone}"
                    } else {
                        "${idx + 1}/${jobs.size}: ${job.archiveFile.name}"
                    }
                    val detailParts = ArrayList<String>(3)
                    detailParts.add(lead)
                    if (speedEta.isNotEmpty()) detailParts.add(speedEta)
                    if (prog.currentName.isNotEmpty()) detailParts.add(prog.currentName)
                    task.update(percent = globalPct, detail = detailParts.joinToString(" · "))
                }

                bytesCompletedBeforeCurrent += jobEst
                val succeeded = !outcome.cancelled &&
                    !outcome.passwordRequired &&
                    !outcome.wrongPassword &&
                    !outcome.encryptedError &&
                    !outcome.outOfSpace &&
                    !outcome.zipBombBlocked &&
                    (outcome.filesExtracted > 0 || outcome.skippedCount > 0)

                if (succeeded) {
                    totalExtracted += outcome.filesExtracted
                    totalSkipped += outcome.skippedCount
                    val isCachedTemp = job.archiveFile.absolutePath.startsWith(cacheRoot)
                    if ((deleteAfter || job.trashSourceAfter) && !isCachedTemp && job.archiveFile.exists()) {
                        val srcParent = job.archiveFile.parentFile
                        if (FileOps.moveToTrash(ctx, FileItem.fromFile(job.archiveFile)) != null) {
                            trashedFiles.add(job.archiveFile)
                            Repo.forget(ctx, job.archiveFile.absolutePath)
                            srcParent?.let { Repo.indexDirectory(ctx, it) }
                        }
                    }
                    if (focusDir != destDir && focusDir.exists()) Repo.indexDirectory(ctx, focusDir)
                } else {
                    remainingFailed.add(job)
                    if (singleMode && (outcome.passwordRequired || outcome.wrongPassword)) {
                        singlePwRetry = job to outcome.wrongPassword
                        break
                    }
                    if (outcome.outOfSpace) {
                        outOfSpace = true
                        if (idx + 1 < jobs.size) remainingFailed.addAll(jobs.subList(idx + 1, jobs.size))
                        break
                    }
                    if (firstErrorMsg == null) {
                        if (outcome.encryptedError) {
                            firstErrorTitle = activity.getString(R.string.archive_encrypted_title)
                            firstErrorMsg = activity.getString(R.string.archive_encrypted_body)
                        } else {
                            firstErrorTitle = activity.getString(R.string.viewer_extract_failed_title)
                            firstErrorMsg = outcome.errorMessage
                                ?: if (outcome.zipBombBlocked) "Suspicious compression ratio blocked"
                                else activity.getString(R.string.viewer_extract_failed_body, job.archiveFile.name)
                        }
                    }
                }
            }

            if (remainingFailed.isEmpty()) {
                FileOps.clearClipboard()
            } else if (!singleMode) {
                val previews = remainingFailed.map { FileItem.fromFile(it.archiveFile) }
                FileOps.stageExtracts(remainingFailed, previews, deleteAfter = deleteAfter)
            }

            if (destDir.exists()) Repo.indexDirectory(ctx, destDir)
            destDir.parentFile?.let { Repo.indexDirectory(ctx, it) }
            val wasCancelled = task.cancelled.get()
            task.finish()

            activity.runOnUiThread {
                activity.endSelection()
                for (trashed in trashedFiles) activity.exitArchiveIfShowing(trashed)
                activity.notifyClipboardChanged()
                activity.refreshCurrent()

                val pwRetry = singlePwRetry
                when {
                    pwRetry != null -> {
                        val (retryJob, wrongPw) = pwRetry
                        if (wrongPw) Archives.clearPassword(retryJob.archiveFile)
                        promptPassword(activity, retryJob.archiveFile, wrongAttempt = wrongPw) {
                            runStagedExtraction(activity, destDir)
                        }
                    }
                    outOfSpace -> Notify.show(
                        activity,
                        activity.getString(R.string.msg_not_enough_space, FileUtils.formatSize(totalEstimated)),
                        error = true
                    )
                    wasCancelled -> activity.showSnackbar(activity.getString(R.string.task_cancelled))
                    totalExtracted > 0 || totalSkipped > 0 -> {
                        val baseMsg = if (totalExtracted > 0) {
                            activity.resources.getQuantityString(R.plurals.msg_extracted_files, totalExtracted, totalExtracted)
                        } else {
                            "Skipped $totalSkipped existing files"
                        }
                        val msg = if (totalExtracted > 0 && totalSkipped > 0) "$baseMsg ($totalSkipped skipped)" else baseMsg
                        val openTarget = if (singleMode && singleFocusDir.exists() && singleFocusDir.isDirectory) {
                            singleFocusDir
                        } else {
                            destDir
                        }
                        activity.showSnackbar(msg, activity.getString(R.string.action_open_folder)) {
                            activity.openExtractedFolder(openTarget)
                        }
                    }
                    firstErrorMsg != null -> DialogCard.notice(
                        activity,
                        firstErrorTitle ?: activity.getString(R.string.viewer_extract_failed_title),
                        firstErrorMsg!!
                    )
                }
            }
        }
    }

    fun resolveConflictInteractive(
        activity: MainActivity,
        query: Archives.ConflictQuery
    ): Archives.ConflictDecision {
        if (activity.isDestroyed || activity.isFinishing) {
            return Archives.ConflictDecision(Archives.ConflictPolicy.SKIP, applyToAll = true, abortExtraction = true)
        }
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference(Archives.ConflictDecision(Archives.ConflictPolicy.SKIP, applyToAll = false))
        val existingDirCount = if (query.isFolderCollision) {
            query.existingFile.list()?.size ?: 0
        } else 0

        activity.runOnUiThread {
            if (activity.isDestroyed || activity.isFinishing) {
                resultRef.set(Archives.ConflictDecision(Archives.ConflictPolicy.SKIP, applyToAll = true, abortExtraction = true))
                latch.countDown()
                return@runOnUiThread
            }
            val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_extract_conflict, null)
            val dialog = DialogCard.custom(activity, panel)
            if (dialog == null) {
                latch.countDown()
                return@runOnUiThread
            }

            val headerIcon = panel.findViewById<android.widget.ImageView>(R.id.icon_conflict_header)
            val titleView = panel.findViewById<TextView>(R.id.text_conflict_title)
            val nameView = panel.findViewById<TextView>(R.id.text_conflict_filename)
            val existingLabel = panel.findViewById<TextView>(R.id.text_conflict_existing_label)
            val existingMeta = panel.findViewById<TextView>(R.id.text_conflict_existing_meta)
            val incomingLabel = panel.findViewById<TextView>(R.id.text_conflict_incoming_label)
            val archiveMeta = panel.findViewById<TextView>(R.id.text_conflict_archive_meta)
            val checkApplyAll = panel.findViewById<MaterialCheckBox>(R.id.check_conflict_apply_all)
            val btnSkip = panel.findViewById<TextView>(R.id.btn_conflict_skip)
            val btnKeepBoth = panel.findViewById<TextView>(R.id.btn_conflict_keep_both)
            val btnReplace = panel.findViewById<TextView>(R.id.btn_conflict_replace)

            nameView.text = query.relativeName
            val fmt = DateFormat.getMediumDateFormat(activity)
            val timeFmt = DateFormat.getTimeFormat(activity)
            fun formatStamp(ms: Long): String =
                if (ms > 0L) "${fmt.format(Date(ms))} ${timeFmt.format(Date(ms))}" else ""

            val existMtime = query.existingFile.lastModified()
            if (query.isFolderCollision) {
                headerIcon?.setImageResource(R.drawable.ic_folder)
                titleView?.text = activity.getString(R.string.conflict_folder_title)
                existingLabel?.text = activity.getString(R.string.conflict_existing_folder_label)
                incomingLabel?.text = activity.getString(R.string.conflict_incoming_folder_label)
                btnReplace.text = activity.getString(R.string.conflict_merge)

                existingMeta.text = listOf(
                    activity.getString(R.string.conflict_folder_items_count, existingDirCount),
                    formatStamp(existMtime)
                ).filter { it.isNotEmpty() }.joinToString(" · ")

                archiveMeta.text = listOf(
                    activity.getString(R.string.conflict_folder_items_count, query.incomingChildCount),
                    formatStamp(query.archiveModified)
                ).filter { it.isNotEmpty() }.joinToString(" · ")
            } else {
                if (!query.sourceLabel.isNullOrBlank()) incomingLabel?.text = query.sourceLabel
                val existLen = query.existingFile.length()
                existingMeta.text = listOf(FileUtils.formatSize(existLen), formatStamp(existMtime))
                    .filter { it.isNotEmpty() }
                    .joinToString(" · ")

                val archNote = when {
                    query.archiveModified > existMtime + 2_000L -> " (newer)"
                    existMtime > query.archiveModified + 2_000L && query.archiveModified > 0L -> " (older)"
                    else -> ""
                }
                archiveMeta.text = listOf(FileUtils.formatSize(query.archiveSize), formatStamp(query.archiveModified))
                    .filter { it.isNotEmpty() }
                    .joinToString(" · ") + archNote
            }

            var settled = false
            fun choose(policy: Archives.ConflictPolicy) {
                if (settled) return
                settled = true
                resultRef.set(Archives.ConflictDecision(policy, applyToAll = checkApplyAll.isChecked))
                dialog.dismiss()
                latch.countDown()
            }

            btnSkip.setOnClickListener { choose(Archives.ConflictPolicy.SKIP) }
            btnKeepBoth.setOnClickListener { choose(Archives.ConflictPolicy.KEEP_BOTH) }
            btnReplace.setOnClickListener { choose(Archives.ConflictPolicy.OVERWRITE) }
            dialog.setOnDismissListener {
                if (!settled) {
                    settled = true
                    resultRef.set(Archives.ConflictDecision(Archives.ConflictPolicy.SKIP, applyToAll = false))
                    latch.countDown()
                }
            }
        }

        return try {
            latch.await()
            resultRef.get()
        } catch (_: InterruptedException) {
            Archives.ConflictDecision(Archives.ConflictPolicy.SKIP, applyToAll = true, abortExtraction = true)
        }
    }

    private fun formatSpeedAndEta(bytesDone: Long, bytesTotal: Long, startNs: Long): String {
        val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
        if (elapsedSec < 0.25 || bytesDone <= 0L) return ""
        val bps = bytesDone / elapsedSec
        if (bps <= 1.0) return ""
        val speedStr = when {
            bps >= 1024.0 * 1024.0 -> String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0))
            bps >= 1024.0 -> String.format(Locale.US, "%.0f KB/s", bps / 1024.0)
            else -> "${bps.toLong()} B/s"
        }
        if (bytesTotal > bytesDone) {
            val remSec = ((bytesTotal - bytesDone) / bps).toLong().coerceAtLeast(1L)
            val etaStr = if (remSec >= 60L) "~${remSec / 60}m ${remSec % 60}s" else "~${remSec}s"
            return "$speedStr · $etaStr"
        }
        return speedStr
    }

    fun previewArchiveEntry(
        activity: MainActivity,
        archiveFile: File,
        entryPath: String,
        displayName: String,
        openChooserOnly: Boolean = false
    ) {
        val task = activity.startTask(
            title = activity.getString(R.string.archive_previewing),
            iconRes = R.drawable.ic_open,
            initialDetail = displayName,
            cancellable = false,
            indeterminate = true
        )
        val pw = Archives.passwordFor(archiveFile)
        val isImage = FileUtils.categoryOfExtension(FileItem.extensionOf(displayName)) == Category.IMAGES
        AppExecutors.io {
            var authRequired = false
            var wrongPw = false
            val cached = try {
                val mainFile = Archives.extractPreviewToCache(
                    archiveFile = archiveFile,
                    entryPath = entryPath,
                    cacheRoot = activity.cacheDir,
                    password = pw,
                    throwOnAuthError = true
                )
                if (mainFile != null && isImage && !openChooserOnly) {
                    Archives.warmSiblingImagesToCache(
                        archiveFile = archiveFile,
                        entryPath = entryPath,
                        cacheRoot = activity.cacheDir,
                        password = pw
                    )
                }
                mainFile
            } catch (_: ZipDecrypt.PasswordRequiredException) {
                authRequired = true
                null
            } catch (_: ZipDecrypt.WrongPasswordException) {
                wrongPw = true
                null
            }
            task.finish()
            activity.runOnUiThread {
                if (authRequired || wrongPw) {
                    if (wrongPw) Archives.clearPassword(archiveFile)
                    promptPassword(activity, archiveFile, wrongAttempt = wrongPw) {
                        previewArchiveEntry(activity, archiveFile, entryPath, displayName, openChooserOnly)
                    }
                    return@runOnUiThread
                }
                if (cached == null || !cached.exists()) {
                    Notify.show(activity, activity.getString(R.string.archive_preview_failed), error = true)
                    return@runOnUiThread
                }
                if (openChooserOnly) {
                    val fileItem = FileItem.fromFile(cached)
                    if (FileOps.open(activity, fileItem)) {
                        activity.endSelection()
                    } else {
                        Notify.show(activity, activity.getString(R.string.msg_no_app_can_open_this_file), error = true)
                    }
                } else {
                    val item = FileItem.fromFile(cached)
                    if (!QuickView.openBuiltIn(activity, item) && !FileOps.open(activity, item)) {
                        Notify.show(activity, activity.getString(R.string.msg_no_app_can_open_this_file), error = true)
                    }
                }
            }
        }
    }

    fun openArchiveEntryWith(activity: MainActivity, virtualItem: FileItem) {
        val (archiveFile, entryPath) = Archives.parseVirtualUri(virtualItem.path) ?: return
        previewArchiveEntry(activity, archiveFile, entryPath, virtualItem.name, openChooserOnly = true)
    }
}

