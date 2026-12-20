package com.supafile.app.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.card.MaterialCardView
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.shape.ShapeAppearanceModel
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DropBasket
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.ReadingHub
import com.supafile.app.engine.Repo
import com.supafile.app.model.Category
import com.supafile.app.model.CategorySummary
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.StorageRoot
import com.supafile.app.model.StorageStats
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.FileIcons
import com.supafile.app.util.Notify
import com.supafile.app.util.PermissionHelper
import com.supafile.app.util.ThemeHelper
import java.io.File
import kotlin.math.roundToInt

/**
 * Everyday productivity Home screen: Drop Basket banner, Quick Access starred files,
 * removable drives, pinned folders, and the balanced 8-card Categories grid (led by Just Arrived & Downloads).
 */
class HomeFragment : Fragment() {

    private class CategoryCardHolder(val itemView: View) {
        val innerBox: View? = itemView.findViewById(R.id.category_inner)
        val badgeContainer: View = itemView.findViewById(R.id.badge_container)
        val textName: TextView = itemView.findViewById(R.id.text_name)
        val textMeta: TextView = itemView.findViewById(R.id.text_meta)
        val imageIcon: ImageView? = itemView.findViewById(R.id.image_cat_icon)
    }

    private lateinit var progressIndex: LinearProgressIndicator
    private lateinit var sectionStarred: View
    private lateinit var rowStarred: LinearLayout
    private lateinit var sectionRecent: View
    private lateinit var rowRecent: LinearLayout
    private lateinit var sectionVolumes: View
    private lateinit var rowVolumes: LinearLayout
    private lateinit var sectionPinned: View
    private lateinit var rowPinned: LinearLayout
    private lateinit var gridCategories: LinearLayout
    private val categorySlots = ArrayList<CategoryCardHolder>(CATEGORY_SLOT_COUNT)

    private var renderedItems: List<CategorySummary> = emptyList()
    private var renderedScalePct: Int = -1
    private var renderedTextScale: Int = -1
    private var renderedShowSizes: Boolean? = null
    private var renderedStrictPicker: Boolean? = null
    private var renderedPinnedSignature: String = ""
    private var renderedVolumesSignature: String = ""
    private var renderedStarredSignature: String = ""
    private var renderedRecentSignature: String = ""

    private var lastWarmedSummaryHash: Int = 0
    private var lastWarmedPinnedSig: String = ""
    private var generation: Int = 0

    private val indexListener: () -> Unit = {
        activity?.runOnUiThread { if (isAdded && !isHidden) refresh() }
    }

    fun cancelPendingWork() {
        generation++
        if (::progressIndex.isInitialized) progressIndex.visibility = View.GONE
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        progressIndex = view.findViewById(R.id.progress_index)
        sectionStarred = view.findViewById(R.id.section_starred)
        rowStarred = view.findViewById(R.id.row_starred)
        sectionRecent = view.findViewById(R.id.section_recent)
        rowRecent = view.findViewById(R.id.row_recent)
        sectionVolumes = view.findViewById(R.id.section_volumes)
        rowVolumes = view.findViewById(R.id.row_volumes)
        sectionPinned = view.findViewById(R.id.section_pinned)
        rowPinned = view.findViewById(R.id.row_pinned)
        gridCategories = view.findViewById(R.id.grid_categories)
        view.findViewById<ScrollView>(R.id.home_scroll)?.let { BottomChromeAutoHide.attach(this, it) }
        view.findViewById<View>(R.id.action_clear_recent)?.setOnClickListener { clearRecent(requireActivity() as MainActivity) }

        categorySlots.clear()
        resetSignatures()
        buildCategorySlots(LayoutInflater.from(view.context))
        Repo.addIndexListener(indexListener)
    }

    override fun onDestroyView() {
        resetSignatures()
        categorySlots.clear()
        Repo.removeIndexListener(indexListener)
        super.onDestroyView()
    }

    private fun resetSignatures() {
        renderedItems = emptyList()
        renderedScalePct = -1
        renderedTextScale = -1
        renderedShowSizes = null
        renderedStrictPicker = null
        renderedPinnedSignature = ""
        renderedVolumesSignature = ""
        renderedStarredSignature = ""
        renderedRecentSignature = ""
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) refresh()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) refresh()
    }

    private fun fontScaleFor(tScale: Int): Float = when (tScale) {
        0 -> 0.89f
        2 -> 1.14f
        else -> 1f
    }

    private fun buildCategorySlots(inflater: LayoutInflater) {
        gridCategories.removeAllViews()
        val m = (5f * resources.displayMetrics.density).roundToInt()
        var built = 0
        for (rowIdx in 0 until 4) {
            val row = LinearLayout(gridCategories.context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            for (colIdx in 0 until 2) {
                if (built < CATEGORY_SLOT_COUNT) {
                    val card = inflater.inflate(R.layout.item_category, row, false)
                    card.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { setMargins(m, m, m, m) }
                    row.addView(card)
                    categorySlots.add(CategoryCardHolder(card))
                    built++
                } else {
                    row.addView(Space(gridCategories.context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(m, m, m, m) }
                    })
                }
            }
            gridCategories.addView(row)
        }
    }

    private fun bindCategories(act: MainActivity, list: List<CategorySummary>) {
        if (categorySlots.isEmpty()) return
        val scalePct = act.prefs.itemScalePercent
        val tScale = act.prefs.textScale
        val sSizes = act.prefs.showSizes
        val strictPicker = act.hasStrictPickerMimeFilter()
        if (list == renderedItems && scalePct == renderedScalePct && tScale == renderedTextScale &&
            sSizes == renderedShowSizes && strictPicker == renderedStrictPicker
        ) return

        renderedItems = list
        renderedScalePct = scalePct
        renderedTextScale = tScale
        renderedShowSizes = sSizes
        renderedStrictPicker = strictPicker

        val n = minOf(categorySlots.size, list.size)
        for (i in 0 until n) {
            val holder = categorySlots[i]
            val item = list[i]
            val mayMatch = !strictPicker || act.pickerCategoryMayMatch(item.category)
            holder.itemView.alpha = if (mayMatch) 1f else 0.45f
            bindCategoryCard(holder, item, scalePct, tScale, sSizes) { clicked ->
                val host = activity as? MainActivity ?: return@bindCategoryCard
                if (host.isPickerMode && host.hasStrictPickerMimeFilter() &&
                    !host.pickerCategoryMayMatch(clicked.category)
                ) {
                    host.notifyPickerMimeMismatch()
                } else {
                    host.openCategory(clicked.category)
                }
            }
        }
    }

    private fun bindCategoryCard(
        holder: CategoryCardHolder,
        item: CategorySummary,
        itemScalePercent: Int,
        textScale: Int,
        showSizes: Boolean,
        onClick: (CategorySummary) -> Unit
    ) {
        val ctx = holder.itemView.context
        val d = ctx.resources.displayMetrics.density
        val iconScale = itemScalePercent.coerceIn(70, 150) / 100f
        val fontScale = fontScaleFor(textScale)

        val badgePx = (44f * (0.68f + 0.32f * iconScale) * d).roundToInt()
            .coerceIn((30 * d).roundToInt(), (52 * d).roundToInt())
        holder.badgeContainer.layoutParams?.let { lp ->
            if (lp.width != badgePx || lp.height != badgePx) {
                lp.width = badgePx; lp.height = badgePx
                holder.badgeContainer.layoutParams = lp
            }
        }
        val iconPadPx = (badgePx * 0.22f).roundToInt().coerceAtLeast((6 * d).roundToInt())
        holder.imageIcon?.setPadding(iconPadPx, iconPadPx, iconPadPx, iconPadPx)

        val hPadPx = (11f * (0.82f + 0.18f * iconScale) * d).roundToInt().coerceIn((8 * d).roundToInt(), (13 * d).roundToInt())
        val vPadPx = (14f * (0.70f + 0.30f * iconScale) * d).roundToInt().coerceIn((9 * d).roundToInt(), (18 * d).roundToInt())
        holder.innerBox?.setPadding(hPadPx, vPadPx, hPadPx, vPadPx)
        (holder.itemView as? MaterialCardView)?.radius = 22f * (0.78f + 0.22f * iconScale) * d

        holder.textName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f * fontScale)
        holder.textMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * fontScale)
        holder.textName.text = item.title
        holder.imageIcon?.setImageResource(FileIcons.iconForCategory(item.category))

        val countWord = if (item.fileCount == 1) "1 item" else "${item.fileCount} items"
        holder.textMeta.text = if (showSizes) "$countWord · ${FileUtils.formatSize(item.totalSize)}" else countWord

        val bg = (holder.badgeContainer.background as? GradientDrawable)?.mutate() as? GradientDrawable
            ?: GradientDrawable().apply { shape = GradientDrawable.RECTANGLE }
        bg.cornerRadius = 16f * (0.72f + 0.28f * iconScale) * d
        bg.setColor(ContextCompat.getColor(ctx, FileIcons.badgeColorResForCategory(item.category)))
        if (holder.badgeContainer.background !== bg) holder.badgeContainer.background = bg
        holder.itemView.setOnClickListener { onClick(item) }
    }

    private fun buildOptimisticPinned(rawPaths: List<String>): List<FileItem> {
        if (rawPaths.isEmpty()) return emptyList()
        val list = ArrayList<FileItem>(rawPaths.size)
        for (raw in rawPaths) {
            val clean = raw.trimEnd('/')
            if (clean.isEmpty()) continue
            val name = clean.substringAfterLast('/').ifEmpty { clean }
            if (name.startsWith(".trashed-", ignoreCase = true)) continue
            if (FileOps.clipboardIsCut && FileOps.isCutPending(clean)) continue
            list.add(FileItem(name = name, path = clean, isDirectory = true, size = 0L, lastModified = 0L, extension = ""))
        }
        return list
    }

    fun refresh() {
        val act = activity as? MainActivity ?: return
        if (view == null || !::progressIndex.isInitialized) return
        val ctx = requireContext().applicationContext

        progressIndex.visibility = if (Repo.indexing) View.VISIBLE else View.GONE
        val rawPinned = act.prefs.pinnedFolders()

        bindPinnedFolders(act, buildOptimisticPinned(rawPinned))
        bindCategories(act, Repo.instantCategorySummaries(act.prefs))

        val isPicker = act.isPickerMode
        val hasAccess = PermissionHelper.hasStorageAccess(act)
        val snapshot = ++generation

        AppExecutors.io {
            val volumes = FileUtils.refreshStorageVolumes(ctx)
                .filter { it.isRemovable }
                .map { it to FileUtils.storageStats(File(it.path)) }
            val summaries = Repo.categorySummaries(ctx)
            val validPinned = if (rawPinned.isEmpty()) emptyList() else {
                rawPinned.map { File(it) }
                    .filter { it.exists() && it.isDirectory && !it.name.startsWith(".trashed-", ignoreCase = true) }
                    .map { FileItem.fromFile(it) }
            }
            val starredItems = if (hasAccess) {
                val raw = ReadingHub.starredFiles(ctx, act.prefs)
                if (isPicker && act.hasStrictPickerMimeFilter()) {
                    raw.filter { act.pickerMatchesMime(it) }
                } else {
                    raw
                }
            } else {
                emptyList()
            }
            val recentItems = if (hasAccess) {
                val raw = ReadingHub.recentFiles(ctx, act.prefs, RECENT_ROW_LIMIT)
                if (isPicker && act.hasStrictPickerMimeFilter()) {
                    raw.filter { act.pickerMatchesMime(it) }
                } else {
                    raw
                }
            } else {
                emptyList()
            }

            act.runOnUiThread {
                if (!isAdded || view == null || snapshot != generation) return@runOnUiThread
                bindStarred(act, starredItems)
                bindRecent(act, recentItems)
                bindRemovableVolumes(act, volumes)
                if (validPinned.size != rawPinned.size) {
                    act.prefs.setPinnedFolders(validPinned.map { it.path })
                }
                val visiblePinned = if (FileOps.clipboardIsCut) {
                    validPinned.filter { !FileOps.isCutPending(it.path) }
                } else validPinned
                bindPinnedFolders(act, visiblePinned)
                bindCategories(act, summaries)

                val summaryHash = summaries.hashCode()
                if (summaryHash != lastWarmedSummaryHash) {
                    lastWarmedSummaryHash = summaryHash
                    Repo.warmCategoriesAsync(ctx)
                }
                val pinnedSig = validPinned.joinToString("|") { it.path }
                if (pinnedSig.isNotEmpty() && pinnedSig != lastWarmedPinnedSig) {
                    lastWarmedPinnedSig = pinnedSig
                    AppExecutors.io { runCatching { BrowseFragment.prewarmPinnedFolders(ctx) } }
                }
            }
        }
    }

    private fun bindStarred(act: MainActivity, items: List<FileItem>) {
        if (!::sectionStarred.isInitialized || !::rowStarred.isInitialized) return
        val fontScale = fontScaleFor(act.prefs.textScale)
        val sig = buildString {
            append(act.prefs.textScale).append('|')
            for (f in items) append(f.path).append(':').append(f.lastModified).append(';')
        }
        if (sig == renderedStarredSignature) return
        renderedStarredSignature = sig

        rowStarred.removeAllViews()
        if (items.isEmpty()) {
            sectionStarred.visibility = View.GONE
            return
        }
        sectionStarred.visibility = View.VISIBLE
        val ctx = rowStarred.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d).roundToInt()

        val colorCard = ThemeHelper.resolveColor(ctx, "colorSurfaceContainerLow")
        val colorOnSurface = ThemeHelper.resolveColor(ctx, "colorOnSurface")
        val imageSiblings = items.filter { !it.isDirectory && FileUtils.categoryOf(it) == Category.IMAGES }

        for (item in items) {
            val pill = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), dp(9f), dp(14f), dp(9f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(99f).toFloat()
                    setColor(colorCard)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    act.onFileClicked(
                        item,
                        if (FileUtils.categoryOf(item) == Category.IMAGES) imageSiblings else null
                    )
                }
                setOnLongClickListener {
                    if (act.isPickerMode) {
                        performClick()
                    } else {
                        showQuickItemActions(act, item, imageSiblings)
                    }
                    true
                }
            }
            pill.addView(
                ImageView(ctx).apply { setImageResource(FileIcons.iconFor(item)) },
                LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { marginEnd = dp(8f) }
            )
            pill.addView(TextView(ctx).apply {
                text = item.name
                setTextColor(colorOnSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * fontScale)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                maxWidth = dp(170f)
            })
            rowStarred.addView(
                pill,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8f) }
            )
        }
    }

    private fun bindRecent(act: MainActivity, items: List<FileItem>) {
        if (!::sectionRecent.isInitialized || !::rowRecent.isInitialized) return
        val fontScale = fontScaleFor(act.prefs.textScale)
        val sig = buildString {
            append(act.prefs.textScale).append('|')
            for (f in items) append(f.path).append(':').append(f.lastModified).append(';')
        }
        if (sig == renderedRecentSignature) return
        renderedRecentSignature = sig

        rowRecent.removeAllViews()
        if (items.isEmpty()) {
            sectionRecent.visibility = View.GONE
            return
        }
        sectionRecent.visibility = View.VISIBLE
        val ctx = rowRecent.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d).roundToInt()

        val colorCard = ThemeHelper.resolveColor(ctx, "colorSurfaceContainerLow")
        val colorOnSurface = ThemeHelper.resolveColor(ctx, "colorOnSurface")
        val colorMuted = ThemeHelper.resolveColor(ctx, "colorOnSurfaceVariant")
        val colorThumbBg = ThemeHelper.resolveColor(ctx, "colorSurfaceContainerHigh")
        val imageSiblings = items.filter { !it.isDirectory && FileUtils.categoryOf(it) == Category.IMAGES }

        val boxPx = dp(84f)
        val thumbTargetPx = (boxPx * 1.25f).roundToInt().coerceIn(160, 512)
        val iconPx = dp(30f)
        val cornerPx = dp(14f).toFloat()

        for (item in items) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(6f), dp(6f), dp(6f), dp(8f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18f).toFloat()
                    setColor(colorCard)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    act.onFileClicked(
                        item,
                        if (FileUtils.categoryOf(item) == Category.IMAGES) imageSiblings else null
                    )
                }
                setOnLongClickListener {
                    if (act.isPickerMode) {
                        performClick()
                    } else {
                        showQuickItemActions(act, item, imageSiblings)
                    }
                    true
                }
            }

            val box = FrameLayout(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = cornerPx
                    setColor(colorThumbBg)
                }
            }
            val icon = ImageView(ctx).apply {
                setImageResource(FileIcons.iconFor(item))
                layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)
            }
            val thumb = ShapeableImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
                contentDescription = null
                setShapeAppearanceModel(
                    ShapeAppearanceModel.builder().setAllCornerSizes(cornerPx).build()
                )
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            box.addView(icon)
            box.addView(thumb)
            bindRecentThumb(item, thumb, icon, thumbTargetPx)
            card.addView(box, LinearLayout.LayoutParams(boxPx, boxPx))

            card.addView(TextView(ctx).apply {
                text = item.name
                setTextColor(colorOnSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * fontScale)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(boxPx, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(6f) }
            })
            card.addView(TextView(ctx).apply {
                text = relativeTimeLabel(item.lastModified)
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * fontScale)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(boxPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            })

            rowRecent.addView(
                card,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8f) }
            )
        }
    }

    /** Binds the best available preview (photo, video frame, PDF page, album art) for a recent item. */
    private fun bindRecentThumb(
        item: FileItem,
        thumb: ShapeableImageView,
        icon: ImageView,
        targetPx: Int
    ) {
        if (item.isDirectory) {
            thumb.visibility = View.GONE
            ThumbLoader.release(thumb)
            icon.visibility = View.VISIBLE
            return
        }
        when (FileUtils.categoryOf(item)) {
            Category.IMAGES -> ThumbLoader.load(thumb, item.path, targetPx, icon)
            Category.VIDEOS -> ThumbLoader.loadVideo(thumb, item.path, targetPx, icon)
            Category.AUDIO -> ThumbLoader.loadOverlay(thumb, item.path, targetPx, ThumbLoader.Kind.AUDIO_ART)
            else -> if (item.extension.equals("pdf", ignoreCase = true)) {
                ThumbLoader.loadOverlay(thumb, item.path, targetPx, ThumbLoader.Kind.PDF)
            } else {
                thumb.visibility = View.GONE
                ThumbLoader.release(thumb)
                icon.visibility = View.VISIBLE
            }
        }
    }

    private fun clearRecent(act: MainActivity) {
        ReadingHub.clearRecent(act)
        refresh()
        act.showSnackbar(getString(R.string.msg_recent_cleared))
    }

    private fun relativeTimeLabel(timestamp: Long): String {
        if (timestamp <= 0L) return ""
        val diff = System.currentTimeMillis() - timestamp
        if (diff < 60_000L) return getString(R.string.time_just_now)
        val minutes = diff / 60_000L
        if (minutes < 60L) return getString(R.string.time_minutes_ago, minutes)
        val hours = minutes / 60L
        if (hours < 24L) return getString(R.string.time_hours_ago, hours)
        val days = hours / 24L
        if (days < 7L) return getString(R.string.time_days_ago, days)
        val fmt = java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault())
        return fmt.format(java.util.Date(timestamp))
    }

    private fun showQuickItemActions(
        act: MainActivity,
        item: FileItem,
        siblings: List<FileItem>?,
        extraBottom: SheetMenu.Entry? = null
    ) {
        val starred = ReadingHub.isStarred(act, item.path)
        val parentDir = File(item.path).parentFile
        val entries = buildList {
            add(SheetMenu.Entry(getString(R.string.action_supabeam), R.drawable.ic_supabeam) {
                act.beamSelection(listOf(item))
            })
            add(SheetMenu.Entry(getString(R.string.action_lock_in_vault), R.drawable.ic_shield) {
                act.moveSelectionToVault(listOf(item))
            })
            add(SheetMenu.Entry(getString(R.string.action_add_to_basket), R.drawable.ic_basket) {
                val added = DropBasket.add(act, listOf(item))
                Notify.show(
                    act,
                    if (added > 0) getString(R.string.msg_added_to_basket, added)
                    else getString(R.string.msg_already_in_basket),
                    iconRes = R.drawable.ic_basket
                )
            })
            add(
                SheetMenu.Entry(
                    getString(if (starred) R.string.action_unstar else R.string.action_star),
                    if (starred) R.drawable.ic_star else R.drawable.ic_star_outline
                ) {
                    val now = ReadingHub.toggleStar(act, item.path)
                    refresh()
                    Notify.show(
                        act,
                        getString(if (now) R.string.msg_starred else R.string.msg_unstarred),
                        iconRes = if (now) R.drawable.ic_star else R.drawable.ic_star_outline
                    )
                }
            )
            if (parentDir != null && !act.blocksBrowserPath(parentDir.absolutePath)) {
                add(SheetMenu.Entry(getString(R.string.action_show_in_folder), R.drawable.ic_folder) {
                    act.openPathInBrowser(parentDir.absolutePath)
                })
            }
            add(SheetMenu.Entry(getString(R.string.action_share), R.drawable.ic_share) {
                FileOps.share(act, listOf(item))
            })
            if (extraBottom != null) add(extraBottom)
        }
        SheetMenu.show(act, item.name, entries)
    }

    private fun bindPinnedFolders(act: MainActivity, items: List<FileItem>) {
        if (!::sectionPinned.isInitialized || !::rowPinned.isInitialized) return
        val scalePct = act.prefs.itemScalePercent.coerceIn(70, 150)
        val tScale = act.prefs.textScale
        val lockedSet = act.prefs.lockedFoldersSet()
        val sig = buildString {
            append(scalePct).append(':').append(tScale).append('|')
            for (f in items) {
                append(f.path).append('#').append(if (lockedSet.contains(f.path.trimEnd('/'))) '1' else '0').append(';')
            }
        }
        if (sig == renderedPinnedSignature) return
        renderedPinnedSignature = sig

        if (items.isEmpty()) {
            sectionPinned.visibility = View.GONE
            rowPinned.removeAllViews()
            return
        }
        sectionPinned.visibility = View.VISIBLE
        rowPinned.removeAllViews()
        val inflater = LayoutInflater.from(act)
        val d = act.resources.displayMetrics.density
        val fontScale = fontScaleFor(tScale)
        val iconPx = (22f * (scalePct / 100f) * d).roundToInt().coerceIn((16 * d).roundToInt(), (30 * d).roundToInt())

        for (folder in items) {
            val pill = inflater.inflate(R.layout.item_pinned_folder, rowPinned, false)
            val icon = pill.findViewById<ImageView>(R.id.icon_pinned_folder)
            val lockBadge = pill.findViewById<View>(R.id.icon_pinned_lock)
            val label = pill.findViewById<TextView>(R.id.text_pinned_folder)

            icon.layoutParams?.let { lp -> lp.width = iconPx; lp.height = iconPx; icon.layoutParams = lp }
            icon.imageTintList = null
            icon.setImageResource(FileIcons.iconFor(folder))
            lockBadge?.visibility = if (act.prefs.isFolderLocked(folder.path)) View.VISIBLE else View.GONE
            val displayLabel = FileUtils.displayName(folder.path, folder.name)
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f * fontScale)
            label.text = displayLabel

            pill.setOnClickListener { act.openPathInBrowser(folder.path) }
            pill.setOnLongClickListener {
                if (act.isPickerMode) {
                    pill.performClick()
                    return@setOnLongClickListener true
                }
                val isHiddenFromCat = act.prefs.isFolderLocked(folder.path)
                val toggleHideEntry = SheetMenu.Entry(
                    getString(if (isHiddenFromCat) R.string.action_unlock_indexing else R.string.action_lock_indexing),
                    if (isHiddenFromCat) R.drawable.ic_visibility else R.drawable.ic_visibility_off
                ) {
                    val clean = folder.path.trimEnd('/')
                    val next = act.prefs.lockedFolders().toMutableList()
                    val nowHidden = if (isHiddenFromCat) {
                        next.removeAll { it == clean }
                        false
                    } else {
                        if (!next.contains(clean)) next.add(clean)
                        true
                    }
                    act.prefs.setLockedFolders(next)
                    BrowseFragment.invalidateDirSnapshots()
                    Repo.applyFolderLockChange(act.applicationContext, listOf(clean), nowLocked = nowHidden)
                    act.refreshCurrent()
                    refresh()
                    act.notifyFolderLockState(
                        getString(
                            if (nowHidden) R.string.msg_folder_locked_index else R.string.msg_folder_unlocked_index,
                            displayLabel
                        )
                    )
                }
                val beamEntry = SheetMenu.Entry(getString(R.string.action_supabeam), R.drawable.ic_supabeam) {
                    val dir = File(folder.path)
                    if (dir.exists()) act.beamSelection(listOf(FileItem.fromFile(dir)))
                }
                val unpinEntry = SheetMenu.Entry(getString(R.string.action_unpin_home), R.drawable.ic_pin_off) {
                    act.prefs.togglePinnedFolder(folder.path)
                    act.showSnackbar(getString(R.string.msg_unpinned_from_home, displayLabel))
                    refresh()
                }
                SheetMenu.show(act, displayLabel, listOf(beamEntry, toggleHideEntry, unpinEntry))
                true
            }
            rowPinned.addView(pill)
        }
    }

    private fun bindRemovableVolumes(
        act: MainActivity,
        volumes: List<Pair<StorageRoot, StorageStats>>
    ) {
        if (!::sectionVolumes.isInitialized || !::rowVolumes.isInitialized) return
        val scalePct = act.prefs.itemScalePercent.coerceIn(70, 150)
        val tScale = act.prefs.textScale
        val sig = buildString {
            append(scalePct).append(':').append(tScale).append('|')
            for ((vol, stats) in volumes) {
                append(vol.path).append('#').append(vol.label).append('#')
                    .append(stats.freeBytes).append('/').append(stats.totalBytes).append(';')
            }
        }
        if (sig == renderedVolumesSignature) return
        renderedVolumesSignature = sig

        rowVolumes.removeAllViews()
        if (volumes.isEmpty()) {
            sectionVolumes.visibility = View.GONE
            return
        }
        sectionVolumes.visibility = View.VISIBLE
        val ctx = rowVolumes.context
        val d = ctx.resources.displayMetrics.density
        val iconScale = scalePct / 100f
        val fontScale = fontScaleFor(tScale)
        fun dp(v: Float): Int = (v * d).roundToInt()

        val colorCard = ThemeHelper.resolveColor(ctx, "colorSurfaceContainerLow")
        val colorPrimary = ThemeHelper.resolveColor(ctx, "colorPrimary")
        val colorOnSurface = ThemeHelper.resolveColor(ctx, "colorOnSurface")
        val colorMuted = ThemeHelper.resolveColor(ctx, "colorOnSurfaceVariant")
        val iconPx = dp(26f * (0.80f + 0.20f * iconScale)).coerceIn(dp(20f), dp(34f))
        val vPad = dp(12f * (0.78f + 0.22f * iconScale)).coerceIn(dp(9f), dp(16f))

        for ((vol, stats) in volumes) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), vPad, dp(14f), vPad)
                background = GradientDrawable().apply { cornerRadius = dp(18f).toFloat(); setColor(colorCard) }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(4f), dp(3f), dp(4f), dp(3f)) }
                setOnClickListener { act.openPathInBrowser(vol.path) }
            }
            card.addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_usb)
                setColorFilter(colorPrimary)
                layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply { marginEnd = dp(12f) }
            })
            card.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(ctx).apply {
                    text = vol.label
                    setTextColor(colorOnSurface)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f * fontScale)
                    setTypeface(typeface, Typeface.BOLD)
                })
                addView(TextView(ctx).apply {
                    text = if (stats.totalBytes > 0L) {
                        "${FileUtils.formatSize(stats.freeBytes)} ${getString(R.string.storage_free)} · ${FileUtils.formatSize(stats.totalBytes)}"
                    } else vol.path
                    setTextColor(colorMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * fontScale)
                })
            })
            rowVolumes.addView(card)
        }
    }

    companion object {
        private const val CATEGORY_SLOT_COUNT = 8
        private const val RECENT_ROW_LIMIT = 12
    }
}

