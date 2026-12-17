package com.supafile.app.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.AdapterView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DocumentTools
import com.supafile.app.engine.DocumentTools.ImageCropSpec
import com.supafile.app.engine.DocumentTools.PdfPageLayout
import com.supafile.app.engine.DocumentTools.PdfQuality
import com.supafile.app.engine.DocumentTools.ShrinkPreset
import com.supafile.app.engine.DocumentTools.ShrinkResult
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.ArchiveFormat
import com.supafile.app.engine.PdfOcrEngine
import com.supafile.app.engine.Repo
import com.supafile.app.engine.SmartFileNamer
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import kotlin.math.roundToInt

/**
 * Straightforward Material 3 dialogs and background runners for everyday file utilities:
 * - Combine 1+ photos into one clean PDF (`showImagesToPdfDialog`)
 * - Shrink oversized photos or PDFs under upload limits (`showShrinkDialog`)
 * - Convert `.heic` / `.webp` / `.png` photos to `.jpg` in one tap (`convertImagesToJpg`)
 */
object DocumentToolsUi {

    private const val INVALID_FILENAME_CHARS = "/\\:*?\"<>|"

    private fun hasInvalidChars(raw: String): Boolean =
        raw.any { it in INVALID_FILENAME_CHARS } || raw == "." || raw == ".."

    private fun refreshHostIfMain(activity: Activity) {
        BrowseFragment.invalidateDirSnapshots()
        val main = activity as? MainActivity ?: return
        main.endSelection()
        main.refreshCurrent()
        main.refreshHomeIfCached()
        main.updateDrawerStorage()
    }

    fun showImagesToPdfDialog(
        activity: Activity,
        initialItems: List<FileItem>,
        destDirOverride: File? = null
    ) {
        val ordered = initialItems.filter { DocumentTools.isPdfCombinable(it) }.toMutableList()
        if (!DocumentTools.canBuildPdfFromSelection(ordered)) return

        val hasAnyPdf = ordered.any { DocumentTools.isPdfFile(it) }
        val hasAnyImage = ordered.any { DocumentTools.isPdfConvertibleImage(it) }
        PdfOcrEngine.warmUp(activity)

        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_images_to_pdf, null)
        val dialog = DialogCard.custom(activity, panel, keyboardCard = ordered.size == 1 && !hasAnyImage) ?: return

        val titleView = panel.findViewById<TextView>(R.id.text_pdf_dialog_title)
        val metaView = panel.findViewById<TextView>(R.id.text_pdf_meta)
        val frameSinglePreview = panel.findViewById<FrameLayout>(R.id.frame_pdf_single_preview)
        val imgSinglePreview = panel.findViewById<ImageView>(R.id.img_pdf_single_preview)
        val btnSingleCrop = panel.findViewById<MaterialButton>(R.id.btn_pdf_single_crop)
        val groupStrip = panel.findViewById<View>(R.id.group_pdf_strip)
        val recyclerPages = panel.findViewById<RecyclerView>(R.id.recycler_pdf_pages)
        val textStripHint = panel.findViewById<TextView>(R.id.text_pdf_strip_hint)
        val inputLayout = panel.findViewById<TextInputLayout>(R.id.input_layout_pdf_name)
        val editName = panel.findViewById<TextInputEditText>(R.id.edit_pdf_name)
        val chipOcrName = panel.findViewById<Chip>(R.id.chip_pdf_ocr_name)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_pdf_cancel)
        val btnSave = panel.findViewById<MaterialButton>(R.id.btn_pdf_save)

        val dp = activity.resources.displayMetrics.density
        fun px(v: Float): Int = (v * dp).roundToInt()

        var cropSpecs: Map<String, ImageCropSpec> = emptyMap()
        var singlePreviewBitmap: Bitmap? = null
        var singlePreviewGen = 0
        var ocrSuggestGen = 0
        val stripThumbCache = HashMap<String, Bitmap>()
        val stripInFlight = HashSet<String>()

        if (hasAnyPdf) {
            titleView.setText(R.string.action_combine_pdfs)
        }

        val totalBytes = ordered.sumOf { it.size.coerceAtLeast(0L) }
        metaView.text = when {
            hasAnyPdf -> activity.getString(R.string.pdf_combine_meta, ordered.size, FileUtils.formatSize(totalBytes))
            ordered.size == 1 -> activity.getString(R.string.pdf_one_meta, FileUtils.formatSize(totalBytes))
            else -> activity.getString(R.string.pdf_multi_meta, ordered.size, FileUtils.formatSize(totalBytes))
        }

        val defaultStem = suggestDefaultPdfStem(ordered, hasAnyPdf)
        editName.setText(defaultStem)
        editName.setSelection(0, defaultStem.length)

        fun syncValid() {
            val raw = editName.text?.toString()?.trim().orEmpty()
            val bad = raw.isNotEmpty() && hasInvalidChars(raw)
            inputLayout.error = if (bad) activity.getString(R.string.err_invalid_filename_chars) else null
            btnSave.isEnabled = !bad
            btnSave.alpha = if (!bad) 1f else 0.5f
        }

        editName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = syncValid()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        syncValid()

        // Async 1-tap suggested title extracted from the first page (OCR for photos, text stream for PDFs)
        fun refreshSuggestedTitle() {
            val firstItem = ordered.firstOrNull() ?: return
            val firstFile = File(firstItem.path)
            val firstSpec = cropSpecs[firstFile.absolutePath]
            val isImage = DocumentTools.isPdfConvertibleImage(firstItem)
            val isPdf = DocumentTools.isPdfFile(firstItem)
            if (!isImage && !isPdf) return

            val myGen = ++ocrSuggestGen
            AppExecutors.io {
                val rawSuggested = if (isImage) {
                    DocumentTools.suggestOcrStemForImage(activity, firstFile, firstSpec)
                } else {
                    SmartFileNamer.suggestNames(firstItem, firstFile.parentFile).firstOrNull()
                }
                val cleanSuggested = rawSuggested
                    ?.trim()
                    ?.takeIf { it.length >= 3 && !hasInvalidChars(it) }
                activity.runOnUiThread {
                    if (!dialog.isShowing || myGen != ocrSuggestGen) return@runOnUiThread
                    val currentText = editName.text?.toString()?.trim().orEmpty()
                    if (cleanSuggested != null && !cleanSuggested.equals(currentText, ignoreCase = true)) {
                        chipOcrName.text = cleanSuggested
                        chipOcrName.visibility = View.VISIBLE
                        chipOcrName.setOnClickListener {
                            editName.setText(cleanSuggested)
                            editName.setSelection(cleanSuggested.length)
                            chipOcrName.visibility = View.GONE
                        }
                    } else {
                        chipOcrName.visibility = View.GONE
                    }
                }
            }
        }

        fun currentImageFiles(): List<File> =
            ordered.filter { DocumentTools.isPdfConvertibleImage(it) }.map { File(it.path) }

        var refreshPreviewUi: (() -> Unit)? = null

        fun openCropperFor(targetFile: File? = null) {
            val imgs = currentImageFiles()
            if (imgs.isEmpty()) return
            val startIdx = if (targetFile != null) {
                imgs.indexOfFirst { it.absolutePath == targetFile.absolutePath }.coerceAtLeast(0)
            } else 0
            PdfFreeCropDialog.show(
                activity = activity,
                imageFiles = imgs,
                initialIndex = startIdx,
                initialSpecs = cropSpecs
            ) { updated ->
                cropSpecs = updated
                refreshPreviewUi?.invoke()
                refreshSuggestedTitle()
            }
        }

        val primaryColor = ThemeHelper.resolveColor(panel, "colorPrimary")
        val onPrimaryColor = ThemeHelper.resolveColor(panel, "colorOnPrimary")
        val secContainer = ThemeHelper.resolveColor(panel, "colorSecondaryContainer")
        val onSecContainer = ThemeHelper.resolveColor(panel, "colorOnSecondaryContainer")

        if (ordered.size == 1 && hasAnyImage) {
            // --- Single-photo visual preview stage ---
            frameSinglePreview.visibility = View.VISIBLE
            groupStrip.visibility = View.GONE

            fun bindSinglePhotoPreview() {
                val photo = File(ordered[0].path)
                val spec = cropSpecs[photo.absolutePath]
                val adjusted = spec?.isIdentity == false
                btnSingleCrop.text = activity.getString(
                    if (adjusted) R.string.pdf_crop_adjusted_pill else R.string.pdf_crop_adjust_pill
                )
                btnSingleCrop.setIconResource(if (adjusted) R.drawable.ic_check else R.drawable.ic_crop)
                btnSingleCrop.backgroundTintList = ColorStateList.valueOf(if (adjusted) primaryColor else secContainer)
                btnSingleCrop.setTextColor(if (adjusted) onPrimaryColor else onSecContainer)
                btnSingleCrop.iconTint = ColorStateList.valueOf(if (adjusted) onPrimaryColor else onSecContainer)

                val myGen = ++singlePreviewGen
                AppExecutors.io {
                    val bmp = DocumentTools.renderCroppedPreviewBitmap(photo, spec, maxSidePx = 720)
                    activity.runOnUiThread {
                        if (!dialog.isShowing || myGen != singlePreviewGen) {
                            bmp?.recycle()
                            return@runOnUiThread
                        }
                        imgSinglePreview.setImageBitmap(bmp)
                        val prev = singlePreviewBitmap
                        singlePreviewBitmap = bmp
                        if (prev != null && prev !== bmp && !prev.isRecycled) prev.recycle()
                    }
                }
            }

            frameSinglePreview.setOnClickListener { openCropperFor(File(ordered[0].path)) }
            btnSingleCrop.setOnClickListener { openCropperFor(File(ordered[0].path)) }
            refreshPreviewUi = ::bindSinglePhotoPreview
            bindSinglePhotoPreview()
        } else if (ordered.size >= 2) {
            // --- Multi-page horizontal visual strip with tap-to-crop & drag-to-reorder ---
            frameSinglePreview.visibility = View.GONE
            groupStrip.visibility = View.VISIBLE
            textStripHint.setText(
                if (hasAnyImage) R.string.pdf_strip_hint_photos else R.string.pdf_strip_hint_pdfs
            )

            val surfaceLow = ThemeHelper.resolveColor(panel, "colorSurfaceContainerLow")
            val outlineVar = ThemeHelper.resolveColor(panel, "colorOutlineVariant")
            val onSurface = ThemeHelper.resolveColor(panel, "colorOnSurface")

            class PageThumbVH(
                val card: FrameLayout,
                val thumbImg: ImageView,
                val pageBadge: TextView,
                val checkBadge: ImageView,
                val nameTag: TextView
            ) : RecyclerView.ViewHolder(card)

            val stripAdapter = object : RecyclerView.Adapter<PageThumbVH>() {
                override fun getItemCount(): Int = ordered.size

                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageThumbVH {
                    val card = FrameLayout(activity).apply {
                        layoutParams = RecyclerView.LayoutParams(px(86f), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                            marginEnd = px(8f)
                        }
                        background = GradientDrawable().apply {
                            cornerRadius = 12f * dp
                            setColor(surfaceLow)
                            setStroke(px(1f).coerceAtLeast(1), outlineVar)
                        }
                        clipToOutline = true
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                outline.setRoundRect(0, 0, view.width, view.height, 12f * dp)
                            }
                        }
                    }

                    val thumbImg = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(px(5f), px(5f), px(5f), px(5f))
                    }
                    card.addView(
                        thumbImg,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )

                    val pageBadge = TextView(activity).apply {
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        minWidth = px(20f)
                        setPadding(px(6f), px(2f), px(6f), px(2f))
                        background = GradientDrawable().apply {
                            cornerRadius = 10f * dp
                            setColor(0xB8000000.toInt())
                        }
                    }
                    card.addView(
                        pageBadge,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.START
                        ).apply {
                            val m = px(5f)
                            setMargins(m, m, m, m)
                        }
                    )

                    val checkBadge = ImageView(activity).apply {
                        setImageResource(R.drawable.ic_check)
                        imageTintList = ColorStateList.valueOf(onPrimaryColor)
                        val p = px(3f)
                        setPadding(p, p, p, p)
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(primaryColor)
                        }
                        visibility = View.GONE
                    }
                    card.addView(
                        checkBadge,
                        FrameLayout.LayoutParams(px(18f), px(18f), Gravity.BOTTOM or Gravity.END).apply {
                            val m = px(5f)
                            setMargins(m, m, m, m)
                        }
                    )

                    val nameTag = TextView(activity).apply {
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        setPadding(px(5f), px(2f), px(5f), px(3f))
                        setBackgroundColor(0x99000000.toInt())
                        visibility = View.GONE
                    }
                    card.addView(
                        nameTag,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM
                        )
                    )

                    return PageThumbVH(card, thumbImg, pageBadge, checkBadge, nameTag)
                }

                override fun onBindViewHolder(holder: PageThumbVH, position: Int) {
                    val item = ordered[position]
                    val f = File(item.path)
                    val isImg = DocumentTools.isPdfConvertibleImage(item)
                    val spec = if (isImg) cropSpecs[f.absolutePath] else null
                    val adjusted = spec?.isIdentity == false

                    holder.pageBadge.text = "${position + 1}"
                    holder.checkBadge.visibility = if (isImg && adjusted) View.VISIBLE else View.GONE
                    if (!isImg) {
                        holder.nameTag.text = item.name.substringBeforeLast('.')
                        holder.nameTag.visibility = View.VISIBLE
                    } else {
                        holder.nameTag.visibility = View.GONE
                    }

                    val cacheKey = "${f.absolutePath}|${spec?.hashCode() ?: 0}"
                    holder.card.tag = cacheKey
                    val cached = stripThumbCache[cacheKey]
                    if (cached != null && !cached.isRecycled) {
                        holder.thumbImg.imageTintList = null
                        holder.thumbImg.setImageBitmap(cached)
                    } else {
                        holder.thumbImg.setImageResource(if (isImg) R.drawable.ic_image else R.drawable.ic_file_pdf)
                        holder.thumbImg.imageTintList = ColorStateList.valueOf(onSurface and 0x00FFFFFF or 0x40000000)
                        if (stripInFlight.add(cacheKey)) {
                            AppExecutors.io {
                                val bmp = if (isImg) {
                                    DocumentTools.renderCroppedPreviewBitmap(f, spec, maxSidePx = 320)
                                } else {
                                    DocumentTools.renderPdfCoverBitmap(f, maxSidePx = 320)
                                }
                                activity.runOnUiThread {
                                    stripInFlight.remove(cacheKey)
                                    if (!dialog.isShowing) {
                                        bmp?.recycle()
                                        return@runOnUiThread
                                    }
                                    if (bmp != null) {
                                        val prev = stripThumbCache.put(cacheKey, bmp)
                                        if (prev != null && prev !== bmp && !prev.isRecycled) prev.recycle()
                                        val idxNow = ordered.indexOfFirst {
                                            val curSpec = if (DocumentTools.isPdfConvertibleImage(it)) cropSpecs[File(it.path).absolutePath] else null
                                            "${File(it.path).absolutePath}|${curSpec?.hashCode() ?: 0}" == cacheKey
                                        }
                                        if (idxNow >= 0) notifyItemChanged(idxNow)
                                    }
                                }
                            }
                        }
                    }

                    holder.card.setOnClickListener {
                        val pos = holder.bindingAdapterPosition
                        if (pos !in ordered.indices) return@setOnClickListener
                        val clicked = ordered[pos]
                        if (DocumentTools.isPdfConvertibleImage(clicked)) {
                            openCropperFor(File(clicked.path))
                        }
                    }
                }
            }

            fun syncVisiblePageBadges() {
                for (i in 0 until recyclerPages.childCount) {
                    val child = recyclerPages.getChildAt(i) ?: continue
                    val vh = recyclerPages.getChildViewHolder(child) as? PageThumbVH ?: continue
                    val pos = vh.bindingAdapterPosition
                    if (pos >= 0) vh.pageBadge.text = "${pos + 1}"
                }
            }

            recyclerPages.layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            recyclerPages.adapter = stripAdapter

            val touchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
                private var touchedFirstPage = false

                override fun getMovementFlags(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder
                ): Int = makeMovementFlags(ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0)

                override fun isLongPressDragEnabled(): Boolean = true

                override fun onMove(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder
                ): Boolean {
                    val from = viewHolder.bindingAdapterPosition
                    val to = target.bindingAdapterPosition
                    if (from !in ordered.indices || to !in ordered.indices || from == to) return false
                    if (from == 0 || to == 0) touchedFirstPage = true
                    val moved = ordered.removeAt(from)
                    ordered.add(to, moved)
                    stripAdapter.notifyItemMoved(from, to)
                    syncVisiblePageBadges()
                    return true
                }

                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

                override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                    super.onSelectedChanged(viewHolder, actionState)
                    if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                        touchedFirstPage = false
                        viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        viewHolder.itemView.animate().scaleX(1.05f).scaleY(1.05f).setDuration(110L).start()
                        viewHolder.itemView.elevation = 6f * dp
                    }
                }

                override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                    super.clearView(recyclerView, viewHolder)
                    viewHolder.itemView.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    viewHolder.itemView.elevation = 0f
                    syncVisiblePageBadges()
                    if (touchedFirstPage) {
                        touchedFirstPage = false
                        refreshSuggestedTitle()
                    }
                }
            })
            touchHelper.attachToRecyclerView(recyclerPages)

            refreshPreviewUi = { stripAdapter.notifyDataSetChanged() }
        } else {
            DialogCard.focusAndShowKeyboard(dialog, editName, 0, defaultStem.length)
        }

        refreshSuggestedTitle()

        dialog.setOnDismissListener {
            singlePreviewGen++
            ocrSuggestGen++
            imgSinglePreview.setImageDrawable(null)
            recyclerPages.adapter = null
            singlePreviewBitmap?.let { if (!it.isRecycled) it.recycle() }
            singlePreviewBitmap = null
            stripThumbCache.values.forEach { bmp -> if (!bmp.isRecycled) bmp.recycle() }
            stripThumbCache.clear()
            stripInFlight.clear()
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val raw = editName.text?.toString()?.trim().orEmpty()
            if (raw.isNotEmpty() && hasInvalidChars(raw)) return@setOnClickListener
            val pdfStem = raw.ifEmpty { defaultStem }
            val files = ordered.map { File(it.path) }
            val outDir = destDirOverride ?: DocumentTools.resolveWritableOutputDir(activity, files[0])
            val finalCrops = cropSpecs
            dialog.dismiss()

            runCombinedPdf(
                activity = activity,
                files = files,
                outDir = outDir,
                pdfStem = pdfStem,
                layout = PdfPageLayout.ORIGINAL_FIT,
                quality = PdfQuality.STANDARD,
                cleanScan = false,
                cropSpecs = finalCrops,
                isCombineTitle = hasAnyPdf
            )
        }
    }

    private fun suggestDefaultPdfStem(items: List<FileItem>, hasAnyPdf: Boolean): String {
        if (items.size == 1) {
            val first = items[0]
            val stem = first.name.substringBeforeLast('.')
            if (!SmartFileNamer.isCrypticStem(stem) && stem.isNotBlank()) {
                return stem
            }
            val dateStr = SimpleDateFormat("MMM d yyyy", Locale.ENGLISH).format(
                Date(first.lastModified.takeIf { it > 0L } ?: System.currentTimeMillis())
            )
            return "Scan - $dateStr"
        }
        if (hasAnyPdf) {
            val firstStem = items[0].name.substringBeforeLast('.')
            if (!SmartFileNamer.isCrypticStem(firstStem) && firstStem.isNotBlank()) {
                return "${firstStem}_combined"
            }
        }
        val dateStr = SimpleDateFormat("MMM d yyyy", Locale.ENGLISH).format(Date())
        return "Document - $dateStr"
    }

    private fun runCombinedPdf(
        activity: Activity,
        files: List<File>,
        outDir: File,
        pdfStem: String,
        layout: PdfPageLayout,
        quality: PdfQuality,
        cleanScan: Boolean,
        cropSpecs: Map<String, ImageCropSpec>,
        isCombineTitle: Boolean
    ) {
        val appCtx = activity.applicationContext
        val main = activity as? MainActivity
        val taskTitle = activity.getString(
            if (isCombineTitle) R.string.action_combine_pdfs else R.string.action_save_as_pdf
        )
        val task = main?.startTask(
            title = taskTitle,
            iconRes = R.drawable.ic_file_pdf,
            initialDetail = "$pdfStem.pdf",
            cancellable = true,
            indeterminate = false
        )
        val busy = if (main == null) {
            DialogCard.busy(activity, taskTitle)
        } else null
        val cancelled = task?.cancelled ?: AtomicBoolean(false)

        AppExecutors.io {
            val created = DocumentTools.createCombinedPdf(
                context = appCtx,
                sourceFiles = files,
                destDir = outDir,
                rawPdfName = pdfStem,
                layout = layout,
                quality = quality,
                cleanScan = cleanScan,
                cropSpecs = cropSpecs,
                cancelled = cancelled,
                onProgress = { pct -> task?.update(percent = pct, detail = "$pdfStem.pdf") }
            )
            val wasCancelled = cancelled.get()
            task?.finish()
            activity.runOnUiThread {
                runCatching { busy?.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                refreshHostIfMain(activity)
                if (created != null) {
                    val createdItem = FileItem.fromFile(created)
                    Notify.show(
                        context = activity,
                        message = activity.getString(
                            R.string.pdf_saved_done,
                            created.name,
                            FileUtils.formatSize(created.length())
                        ),
                        actionLabel = activity.getString(R.string.action_open),
                        iconRes = R.drawable.ic_file_pdf
                    ) {
                        PdfActivity.open(activity, createdItem, externalSession = false)
                    }
                } else if (wasCancelled) {
                    Notify.show(activity, activity.getString(R.string.task_cancelled))
                } else {
                    Notify.show(activity, activity.getString(R.string.pdf_save_failed), error = true)
                }
            }
        }
    }

    /** Prompts for a page or page range (`e.g. 3 or 1-3, 5`) and extracts a standalone PDF. */
    fun showExtractPdfPagesDialog(
        activity: Activity,
        pdfFile: File,
        pageCount: Int,
        currentPageIndex: Int
    ) {
        if (pageCount <= 0 || !pdfFile.isFile) return
        val curOneBased = (currentPageIndex + 1).coerceIn(1, pageCount)
        DialogCard.input(
            context = activity,
            title = activity.getString(R.string.pdf_extract_title, pageCount),
            hint = activity.getString(R.string.pdf_extract_hint, curOneBased),
            initial = curOneBased.toString(),
            action = activity.getString(R.string.pdf_save_go)
        ) { rawSpec ->
            val indices = DocumentTools.parsePageRangeSpec(rawSpec, pageCount)
            if (indices == null) {
                Notify.show(
                    activity,
                    activity.getString(R.string.pdf_extract_invalid_range, pageCount),
                    error = true
                )
                return@input
            }
            val baseStem = pdfFile.nameWithoutExtension.ifBlank { "Document" }
            val outStem = if (indices.size == 1) {
                "${baseStem}_p${indices[0] + 1}"
            } else {
                "${baseStem}_pages"
            }
            val outDir = DocumentTools.resolveWritableOutputDir(activity, pdfFile)
            val appCtx = activity.applicationContext
            val busy = DialogCard.busy(activity, activity.getString(R.string.action_save_as_pdf))
            AppExecutors.io {
                val created = DocumentTools.extractPdfPages(
                    context = appCtx,
                    sourcePdf = pdfFile,
                    pageIndices = indices,
                    destDir = outDir,
                    rawPdfName = outStem
                )
                activity.runOnUiThread {
                    runCatching { busy?.dismiss() }
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    BrowseFragment.invalidateDirSnapshots()
                    if (created != null) {
                        val item = FileItem.fromFile(created)
                        Notify.show(
                            context = activity,
                            message = activity.getString(
                                R.string.pdf_saved_done,
                                created.name,
                                FileUtils.formatSize(created.length())
                            ),
                            actionLabel = activity.getString(R.string.action_open),
                            iconRes = R.drawable.ic_file_pdf
                        ) {
                            PdfActivity.open(activity, item, externalSession = false)
                        }
                    } else {
                        Notify.show(activity, activity.getString(R.string.pdf_save_failed), error = true)
                    }
                }
            }
        }
    }

    /**
     * Unified "Make it smaller" dialog — replaces the separate Shrink and Compress
     * entry points with a single smart action. Detects what the files support
     * (shrink for images/PDFs, compress for any files) and shows the right
     * options in one dialog with a Balanced default and "Make it smallest" toggle.
     */
    fun showMakeSmallerDialog(
        activity: Activity,
        initialItems: List<FileItem>,
        archiveOnly: Boolean = false
    ) {
        val shrinkable = if (archiveOnly) emptyList() else initialItems.filter { DocumentTools.isShrinkable(it) }
        val compressible = if (archiveOnly) initialItems else initialItems.filter { (activity as? MainActivity)?.isAlreadyCompressed(it) != true }
        if (shrinkable.isEmpty() && compressible.isEmpty()) return

        val canShrink = shrinkable.isNotEmpty()
        val canCompress = compressible.isNotEmpty()

        // Use the compress dialog layout as the base and add shrink chips when needed
        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_compress, null)
        val dialog = DialogCard.custom(activity, panel, keyboardCard = canCompress) ?: return

        // Relabel for the unified action
        panel.findViewById<TextView>(R.id.text_compress_meta)?.let { metaView ->
            val totalBytes = initialItems.sumOf { it.size.coerceAtLeast(0L) }
            metaView.text = if (initialItems.size == 1) {
                activity.getString(R.string.compress_one_meta, FileUtils.formatSize(totalBytes))
            } else {
                activity.getString(R.string.compress_meta, initialItems.size, FileUtils.formatSize(totalBytes))
            }
        }

        val inputLayout = panel.findViewById<TextInputLayout>(R.id.input_layout_compress_name)
        val editName = panel.findViewById<TextInputEditText>(R.id.edit_compress_name)
        val checkPassword = panel.findViewById<MaterialCheckBox>(R.id.check_compress_password)
        val inputLayoutPassword = panel.findViewById<TextInputLayout>(R.id.input_layout_compress_password)
        val editPassword = panel.findViewById<TextInputEditText>(R.id.edit_compress_password)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_compress_cancel)
        val btnGo = panel.findViewById<MaterialButton>(R.id.btn_compress_go)
        panel.findViewById<TextView>(R.id.text_compress_title).setText(
            if (archiveOnly) R.string.action_create_archive else R.string.action_make_smaller
        )
        var archiveFormat = ArchiveFormat.ZIP
        if (archiveOnly) {
            val container = inputLayout.parent as LinearLayout
            val index = container.indexOfChild(inputLayout)
            val label = TextView(activity).apply {
                setText(R.string.archive_format_label)
                setPadding(0, (12 * activity.resources.displayMetrics.density).roundToInt(), 0, 0)
            }
            val spinner = Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                    listOf(ArchiveFormat.ZIP.label, ArchiveFormat.SEVEN_Z.label, activity.getString(R.string.archive_more_formats)))
                setSelection(0)
            }
            val moreSpinner = Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                    listOf(activity.getString(R.string.archive_tar_uncompressed), ArchiveFormat.TAR_GZ.label))
                setSelection(0)
                visibility = View.GONE
            }
            val note = TextView(activity).apply {
                setText(R.string.archive_format_zip_only_password)
                textSize = 12f
                visibility = View.GONE
            }
            container.addView(label, index)
            container.addView(spinner, index + 1)
            container.addView(moreSpinner, index + 2)
            container.addView(note, index + 3)
            fun updateFormat() {
                val more = spinner.selectedItemPosition == 2
                moreSpinner.visibility = if (more) View.VISIBLE else View.GONE
                archiveFormat = when {
                    more && moreSpinner.selectedItemPosition == 1 -> ArchiveFormat.TAR_GZ
                    more -> ArchiveFormat.TAR
                    spinner.selectedItemPosition == 1 -> ArchiveFormat.SEVEN_Z
                    else -> ArchiveFormat.ZIP
                }
                val isZip = archiveFormat == ArchiveFormat.ZIP
                if (!isZip) checkPassword.isChecked = false
                checkPassword.visibility = if (isZip) View.VISIBLE else View.GONE
                inputLayoutPassword.visibility = if (isZip && checkPassword.isChecked) View.VISIBLE else View.GONE
                note.visibility = if (isZip) View.GONE else View.VISIBLE
                inputLayout.helperText = activity.getString(R.string.archive_format_hint, archiveFormat.suffix)
            }
            val formatListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateFormat()
            }
            spinner.onItemSelectedListener = formatListener
            moreSpinner.onItemSelectedListener = formatListener
        }

        // Set up default name for compress
        if (canCompress) {
            val mainAct = activity as? MainActivity
            val activeCat = (mainAct?.currentFragment() as? BrowseFragment)?.activeCategoryOrAlbumOrigin()
            val sharedParentName = compressible.mapNotNull { File(it.path).parentFile?.name }
                .distinct().singleOrNull()?.takeIf { it.isNotEmpty() && it != "0" }
            val defaultName = when {
                compressible.size == 1 && !compressible[0].isDirectory ->
                    compressible[0].name.substringBeforeLast('.')
                compressible.size == 1 -> FileUtils.displayName(compressible[0].path, compressible[0].name)
                activeCat != null -> sharedParentName ?: Repo.categoryTitle(activeCat)
                sharedParentName != null -> sharedParentName
                else -> "Archive"
            }
            editName.setText(defaultName)
            editName.setSelection(0, defaultName.length)

            fun syncReady() {
                val raw = editName.text?.toString()?.trim().orEmpty()
                val bad = raw.isNotEmpty() && hasInvalidChars(raw)
                inputLayout.error = if (bad) activity.getString(R.string.err_invalid_filename_chars) else null
                btnGo.isEnabled = !bad
                btnGo.alpha = if (!bad) 1f else 0.5f
            }
            editName.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = syncReady()
                override fun afterTextChanged(s: Editable?) = Unit
            })
            syncReady()

            checkPassword.setOnCheckedChangeListener { _, isChecked ->
                inputLayoutPassword.visibility = if (isChecked) View.VISIBLE else View.GONE
                if (isChecked) editPassword.requestFocus()
            }

            btnGo.text = activity.getString(if (archiveOnly) R.string.action_create_archive else R.string.action_make_smaller)
        } else {
            // Shrink-only: hide name and password fields
            inputLayout.visibility = View.GONE
            checkPassword.visibility = View.GONE
            inputLayoutPassword.visibility = View.GONE
            btnGo.text = activity.getString(R.string.action_make_smaller)
        }

        // If both shrink and compress are available, add a toggle chip row
        if (canShrink && canCompress) {
            val shrinkChipRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (12 * activity.resources.displayMetrics.density).roundToInt(), 0, 0)
            }
            val chipShrink = Chip(activity).apply {
                text = activity.getString(R.string.action_shrink_size)
                isCheckable = true
                isChecked = true
            }
            val chipCompress = Chip(activity).apply {
                text = activity.getString(R.string.action_compress)
                isCheckable = true
            }
            shrinkChipRow.addView(chipShrink)
            shrinkChipRow.addView(chipCompress)
            // Insert before the Go button
            val goBtn = btnGo
            val parent = goBtn.parent as? LinearLayout
            if (parent != null) {
                val idx = parent.indexOfChild(goBtn)
                parent.addView(shrinkChipRow, idx)
            }
            var doShrink = true
            chipShrink.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) doShrink = true
            }
            chipCompress.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) doShrink = false
            }
            // Override the Go button to handle the chip selection
            btnGo.setOnClickListener {
                if (doShrink) {
                    dialog.dismiss()
                    runShrinkFiles(activity, shrinkable, pickShrinkPreset(activity, panel, shrinkable))
                } else {
                    runCompressFromMakeSmaller(activity, compressible, panel, dialog, editName, editPassword, checkPassword, archiveFormat)
                }
            }
        } else if (canShrink) {
            // Shrink-only: override Go to shrink
            btnGo.setOnClickListener {
                dialog.dismiss()
                runShrinkFiles(activity, shrinkable, DocumentTools.defaultShrinkPresetFor(
                    shrinkable.maxOf { it.size.coerceAtLeast(File(it.path).length()) }
                ))
            }
        } else {
            // Compress-only: use the existing compress Go logic
            btnGo.setOnClickListener {
                runCompressFromMakeSmaller(activity, compressible, panel, dialog, editName, editPassword, checkPassword, archiveFormat)
            }
        }

        btnCancel.setOnClickListener { dialog.dismiss() }
    }

    private fun pickShrinkPreset(activity: Activity, panel: View, items: List<FileItem>): DocumentTools.ShrinkPreset {
        // When called from the unified dialog (no shrink chips visible), use smart default
        val maxBytes = items.maxOf { it.size.coerceAtLeast(File(it.path).length()) }
        return DocumentTools.defaultShrinkPresetFor(maxBytes)
    }

    private fun runCompressFromMakeSmaller(
        activity: Activity,
        items: List<FileItem>,
        panel: View,
        dialog: android.app.Dialog,
        editName: TextInputEditText,
        editPassword: TextInputEditText,
        checkPassword: MaterialCheckBox,
        format: ArchiveFormat
    ) {
        val raw = editName.text?.toString()?.trim().orEmpty()
        if (raw.isNotEmpty() && hasInvalidChars(raw)) return
        val chosenName = raw.ifEmpty { "Archive" }
        if (format == ArchiveFormat.ZIP && checkPassword.isChecked && editPassword.text.isNullOrEmpty()) {
            editPassword.error = activity.getString(R.string.archive_password_required)
            editPassword.requestFocus()
            return
        }
        val level = Deflater.BEST_COMPRESSION
        val passwordChars = if (format == ArchiveFormat.ZIP && checkPassword.isChecked)
            editPassword.text?.toString()?.takeIf { it.isNotEmpty() }?.toCharArray() else null
        val main = activity as? MainActivity
        val destDir = File(items[0].path).parentFile?.takeIf { p ->
            val abs = p.absolutePath
            main != null && !main.blocksBrowserPath(abs) &&
                !abs.startsWith(main.filesDir.absolutePath) &&
                !abs.startsWith(main.cacheDir.absolutePath)
        } ?: main?.browseDir ?: File(items[0].path).parentFile ?: return
        dialog.dismiss()

        val ctx = activity.applicationContext
        val displayArchiveName = format.fileName(chosenName)
        val task = main?.startTask(
            title = "${activity.getString(R.string.action_create_archive)} $displayArchiveName",
            iconRes = R.drawable.ic_file_zip,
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
                    name = displayArchiveName,
                    level = level,
                    format = format,
                    password = passwordChars,
                    cancelled = task?.cancelled ?: java.util.concurrent.atomic.AtomicBoolean(false),
                    onProgress = { pct ->
                        task?.update(
                            percent = pct,
                            detail = "${FileUtils.formatSize(beforeBytes)} → $displayArchiveName"
                        )
                    }
                )
            } finally {
                passwordChars?.fill('\u0000')
            }
            Repo.indexDirectory(ctx, destDir)
            val wasCancelled = task?.cancelled?.get() ?: false
            task?.finish()
            val mainAct = activity as? MainActivity
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                refreshHostIfMain(activity)
                if (archive != null) {
                    mainAct?.showSnackbar(
                        activity.getString(
                            R.string.compress_done,
                            archive.name,
                            FileUtils.formatSize(beforeBytes),
                            FileUtils.formatSize(archive.length())
                        )
                    )
                } else if (wasCancelled) {
                    mainAct?.showSnackbar(activity.getString(R.string.task_cancelled))
                } else {
                    Notify.show(activity, activity.getString(R.string.compress_failed), error = true)
                }
            }
        }
    }

    fun showShrinkDialog(activity: Activity, initialItems: List<FileItem>) {
        val eligible = initialItems.filter { DocumentTools.isShrinkable(it) }
        if (eligible.isEmpty()) return

        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_shrink_size, null)
        val dialog = DialogCard.custom(activity, panel) ?: return

        val metaView = panel.findViewById<TextView>(R.id.text_shrink_meta)
        val chipsPreset = panel.findViewById<ChipGroup>(R.id.chips_shrink_preset)
        val btnCancel = panel.findViewById<MaterialButton>(R.id.btn_shrink_cancel)
        val btnGo = panel.findViewById<MaterialButton>(R.id.btn_shrink_go)

        val totalBytes = eligible.sumOf { it.size.coerceAtLeast(File(it.path).length()) }
        val maxBytes = eligible.maxOf { it.size.coerceAtLeast(File(it.path).length()) }
        metaView.text = if (eligible.size == 1) {
            activity.getString(R.string.shrink_one_meta, FileUtils.formatSize(totalBytes))
        } else {
            activity.getString(R.string.shrink_multi_meta, eligible.size, FileUtils.formatSize(totalBytes))
        }

        val defaultChipId = R.id.chip_shrink_smart
        chipsPreset.check(defaultChipId)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnGo.setOnClickListener {
            val preset = when (chipsPreset.checkedChipId) {
                R.id.chip_shrink_500kb -> ShrinkPreset.UNDER_500_KB
                R.id.chip_shrink_half -> ShrinkPreset.HALF_SIZE
                R.id.chip_shrink_2mb -> ShrinkPreset.UNDER_2_MB
                else -> DocumentTools.defaultShrinkPresetFor(maxBytes)
            }
            dialog.dismiss()
            runShrinkFiles(activity, eligible, preset)
        }
    }

    private fun runShrinkFiles(
        activity: Activity,
        items: List<FileItem>,
        preset: ShrinkPreset
    ) {
        val appCtx = activity.applicationContext
        val main = activity as? MainActivity
        val task = main?.startTask(
            title = activity.getString(R.string.action_shrink_size),
            iconRes = R.drawable.ic_shrink,
            initialDetail = if (items.size == 1) items[0].name else "${items.size} files",
            cancellable = true,
            indeterminate = items.size == 1
        )
        val busy = if (main == null) {
            DialogCard.busy(activity, activity.getString(R.string.action_shrink_size))
        } else null
        val cancelled = task?.cancelled ?: AtomicBoolean(false)

        AppExecutors.io {
            val savedFiles = ArrayList<File>(items.size)
            var sumBefore = 0L
            var sumAfter = 0L
            var singleOutcome: ShrinkResult? = null
            val total = items.size.coerceAtLeast(1)

            for ((idx, item) in items.withIndex()) {
                if (cancelled.get()) break
                val src = File(item.path)
                val out = DocumentTools.shrinkFile(
                    context = appCtx,
                    sourceFile = src,
                    preset = preset,
                    cancelled = cancelled,
                    onProgress = { subPct ->
                        val overall = ((idx * 100 + subPct) / total).coerceIn(0, 99)
                        task?.update(percent = overall, detail = item.name)
                    }
                )
                if (items.size == 1) singleOutcome = out
                if (out is ShrinkResult.Saved) {
                    savedFiles.add(out.file)
                    sumBefore += out.beforeBytes
                    sumAfter += out.afterBytes
                }
            }
            val wasCancelled = cancelled.get()
            task?.finish()

            activity.runOnUiThread {
                runCatching { busy?.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                refreshHostIfMain(activity)

                if (wasCancelled && savedFiles.isEmpty()) {
                    Notify.show(activity, activity.getString(R.string.task_cancelled))
                    return@runOnUiThread
                }

                if (items.size == 1) {
                    when (val res = singleOutcome) {
                        is ShrinkResult.Saved -> {
                            val shrunkItem = FileItem.fromFile(res.file)
                            Notify.show(
                                context = activity,
                                message = activity.getString(
                                    R.string.shrink_done_single,
                                    res.file.name,
                                    FileUtils.formatSize(res.beforeBytes),
                                    FileUtils.formatSize(res.afterBytes)
                                ),
                                actionLabel = activity.getString(R.string.action_share),
                                iconRes = R.drawable.ic_shrink
                            ) {
                                FileOps.share(activity, listOf(shrunkItem))
                            }
                        }
                        is ShrinkResult.AlreadyUnderLimit -> Notify.show(
                            activity,
                            activity.getString(R.string.shrink_already_under, FileUtils.formatSize(res.currentBytes)),
                            iconRes = R.drawable.ic_check
                        )
                        is ShrinkResult.AlreadyCompact -> Notify.show(
                            activity,
                            activity.getString(R.string.shrink_already_compact, FileUtils.formatSize(res.currentBytes)),
                            iconRes = R.drawable.ic_info
                        )
                        ShrinkResult.PasswordProtected -> Notify.show(
                            activity,
                            activity.getString(R.string.shrink_pdf_locked),
                            error = true
                        )
                        else -> Notify.show(
                            activity,
                            activity.getString(R.string.shrink_failed),
                            error = true
                        )
                    }
                } else if (savedFiles.isNotEmpty()) {
                    Notify.show(
                        context = activity,
                        message = activity.getString(
                            R.string.shrink_done_multi,
                            savedFiles.size,
                            FileUtils.formatSize(sumBefore),
                            FileUtils.formatSize(sumAfter)
                        ),
                        iconRes = R.drawable.ic_shrink
                    )
                } else {
                    Notify.show(activity, activity.getString(R.string.shrink_failed), error = true)
                }
            }
        }
    }

    fun convertImagesToJpg(activity: Activity, initialItems: List<FileItem>) {
        val eligible = initialItems.filter { DocumentTools.isJpegConvertible(it) }
        if (eligible.isEmpty()) return

        val appCtx = activity.applicationContext
        val main = activity as? MainActivity
        val task = main?.startTask(
            title = activity.getString(R.string.action_save_as_jpg),
            iconRes = R.drawable.ic_image,
            initialDetail = if (eligible.size == 1) eligible[0].name else "${eligible.size} photos",
            cancellable = eligible.size > 1,
            indeterminate = eligible.size <= 1
        )
        val busy = if (main == null) {
            DialogCard.busy(activity, activity.getString(R.string.action_save_as_jpg))
        } else null
        val cancelled = task?.cancelled ?: AtomicBoolean(false)

        AppExecutors.io {
            val saved = ArrayList<File>(eligible.size)
            val total = eligible.size.coerceAtLeast(1)
            for ((idx, item) in eligible.withIndex()) {
                if (cancelled.get()) break
                if (eligible.size > 1) {
                    task?.update(
                        percent = ((idx * 100) / total).coerceIn(0, 99),
                        detail = "${idx + 1} / $total · ${item.name}"
                    )
                }
                val out = DocumentTools.convertImageToJpg(appCtx, File(item.path))
                if (out != null) saved.add(out)
            }
            task?.finish()
            activity.runOnUiThread {
                runCatching { busy?.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                refreshHostIfMain(activity)
                when {
                    saved.size == 1 && eligible.size == 1 -> {
                        val f = saved[0]
                        val createdItem = FileItem.fromFile(f)
                        Notify.show(
                            context = activity,
                            message = activity.getString(
                                R.string.jpg_saved_single,
                                f.name,
                                FileUtils.formatSize(f.length())
                            ),
                            actionLabel = activity.getString(R.string.action_share),
                            iconRes = R.drawable.ic_image
                        ) {
                            FileOps.share(activity, listOf(createdItem))
                        }
                    }
                    saved.isNotEmpty() -> {
                        Notify.show(
                            context = activity,
                            message = activity.getString(R.string.jpg_saved_multi, saved.size),
                            iconRes = R.drawable.ic_image
                        )
                    }
                    else -> {
                        Notify.show(activity, activity.getString(R.string.jpg_save_failed), error = true)
                    }
                }
            }
        }
    }
}

