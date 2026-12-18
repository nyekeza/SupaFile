package com.supafile.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.supafile.app.R
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.ViewMode
import com.supafile.app.util.FileIcons
import kotlin.math.roundToInt

/**
 * File list/grid adapter.
 * Uses DiffUtil so scrolling and refreshes stay smooth on large folders,
 * and can show instant recursive folder sizes supplied by the SQLite index.
 */
class FileAdapter(
    private val onClick: (FileItem) -> Unit,
    private val onLongClick: (FileItem) -> Unit,
    private val onShare: (FileItem) -> Unit = {},
    private val showShare: Boolean = true
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class Row {
        data class Header(val id: String, val label: String) : Row()
        data class Entry(val item: FileItem) : Row()
    }

    var items: List<FileItem> = emptyList()
        private set
    private var rows: List<Row> = emptyList()

    var viewMode: ViewMode = ViewMode.LIST
    var gridColumns: Int = 3
    /** Folder & file icon/thumbnail size scale in percent (70–150, default 100). */
    var itemScalePercent: Int = 100
    var selectionMode: Boolean = false
    var selectedPaths: Set<String> = emptySet()
    var showExtensions: Boolean = true
    var folderSizes: Map<String, Long> = emptyMap()
    /** path -> how many files a folder holds, so a row can say "18 items". */
    var folderCounts: Map<String, Int> = emptyMap()
    /** 0 small · 1 medium · 2 large */
    var textScale: Int = 1
    /** When false, sizes are dropped from the detail line (names stay). */
    var showSizes: Boolean = true
    /** path -> the folder a file came from, for lists that are not a folder. */
    var originHints: Map<String, String> = emptyMap()
    /** path -> one more thing the row should say, after the origin (Trash: "12 days left"). */
    var trailHints: Map<String, String> = emptyMap()
    /** Normalized (`trimEnd('/')`) paths of folders hidden from Categories. */
    var lockedPaths: Set<String> = emptySet()
    /** When true (Categories / Albums sorted by Date), inserts lightweight Today / Yesterday / Month headings. */
    var groupByDateSections: Boolean = false
    var dateLabels: FileUtils.DateLabels = FileUtils.DateLabels()

    private var displayedSizes: Map<String, Long> = emptyMap()
    private var displayedCounts: Map<String, Int> = emptyMap()
    private var displayedOrigins: Map<String, String> = emptyMap()
    private var displayedTrails: Map<String, String> = emptyMap()
    private var displayedLocked: Set<String> = emptySet()

    /** Global typography / layout toggles that require a full ViewHolder rebind. */
    private fun styleSignature(): Int =
        (itemScalePercent.coerceIn(70, 150) * 100000) +
            (gridColumns * 10000) +
            (viewMode.ordinal * 1000) +
            (textScale * 100) +
            (if (showSizes) 10 else 0) +
            (if (showExtensions) 2 else 0) +
            (if (groupByDateSections) 1 else 0)

    private var lastStyle: Int = -1

    private fun buildRows(list: List<FileItem>): List<Row> {
        if (!groupByDateSections || list.isEmpty()) {
            return list.map { Row.Entry(it) }
        }
        val sectioner = FileUtils.DateSectioner(System.currentTimeMillis(), dateLabels)
        val out = ArrayList<Row>(list.size + 12)
        var lastSectionId: String? = null
        for (item in list) {
            if (!item.isDirectory) {
                val sec = sectioner.sectionFor(item.lastModified)
                if (sec.id != lastSectionId) {
                    lastSectionId = sec.id
                    out.add(Row.Header(sec.id, sec.label))
                }
            }
            out.add(Row.Entry(item))
        }
        return out
    }

    fun isSectionHeader(position: Int): Boolean = rows.getOrNull(position) is Row.Header

    fun itemAtAdapterPosition(position: Int): FileItem? = when (val r = rows.getOrNull(position)) {
        is Row.Entry -> r.item
        is Row.Header -> (rows.getOrNull(position + 1) as? Row.Entry)?.item
        null -> null
    }

    fun sectionLabelAtAdapterPosition(position: Int): String? {
        if (!groupByDateSections || rows.isEmpty()) return null
        val start = position.coerceIn(0, rows.lastIndex)
        for (i in start downTo 0) {
            val r = rows[i]
            if (r is Row.Header) return r.label
        }
        return null
    }

    fun submit(list: List<FileItem>) {
        val style = styleSignature()
        val nextRows = buildRows(list)
        val nextSizes = folderSizes
        val nextCounts = folderCounts
        val nextOrigins = originHints
        val nextTrails = trailHints
        val nextLocked = lockedPaths
        if (style != lastStyle) {
            lastStyle = style
            items = list
            rows = nextRows
            displayedSizes = nextSizes
            displayedCounts = nextCounts
            displayedOrigins = nextOrigins
            displayedTrails = nextTrails
            displayedLocked = nextLocked
            notifyDataSetChanged()
            return
        }
        val oldRows = rows
        val prevSizes = displayedSizes
        val prevCounts = displayedCounts
        val prevOrigins = displayedOrigins
        val prevTrails = displayedTrails
        val prevLocked = displayedLocked
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldRows.size
            override fun getNewListSize(): Int = nextRows.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val a = oldRows[oldItemPosition]
                val b = nextRows[newItemPosition]
                return when {
                    a is Row.Header && b is Row.Header -> a.id == b.id
                    a is Row.Entry && b is Row.Entry -> a.item.path == b.item.path
                    else -> false
                }
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val aRow = oldRows[oldItemPosition]
                val bRow = nextRows[newItemPosition]
                if (aRow is Row.Header && bRow is Row.Header) {
                    return aRow.label == bRow.label && (oldItemPosition == 0) == (newItemPosition == 0)
                }
                if (aRow !is Row.Entry || bRow !is Row.Entry) return false
                val a = aRow.item
                val b = bRow.item
                if (a.name != b.name || a.size != b.size || a.lastModified != b.lastModified ||
                    a.isDirectory != b.isDirectory
                ) return false
                val p = a.path
                if (a.isDirectory) {
                    val clean = p.trimEnd('/')
                    if (prevLocked.contains(clean) != nextLocked.contains(clean)) return false
                    if ((prevCounts[p] ?: -1) != (nextCounts[p] ?: -1)) return false
                    if (!nextLocked.contains(clean) && (prevSizes[p] ?: -1L) != (nextSizes[p] ?: -1L)) {
                        return false
                    }
                }
                return prevOrigins[p] == nextOrigins[p] && prevTrails[p] == nextTrails[p]
            }

            override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
                val aRow = oldRows[oldItemPosition] as? Row.Entry ?: return null
                val bRow = nextRows[newItemPosition] as? Row.Entry ?: return null
                val a = aRow.item
                val b = bRow.item
                if (!a.isDirectory || !b.isDirectory) return null
                if (a.name != b.name || a.lastModified != b.lastModified) return null
                val p = a.path
                val clean = p.trimEnd('/')
                if (prevLocked.contains(clean) != nextLocked.contains(clean)) return null
                if (prevOrigins[p] != nextOrigins[p] || prevTrails[p] != nextTrails[p]) return null
                return PAYLOAD_FOLDER_META
            }
        })
        items = list
        rows = nextRows
        displayedSizes = nextSizes
        displayedCounts = nextCounts
        displayedOrigins = nextOrigins
        displayedTrails = nextTrails
        displayedLocked = nextLocked
        diff.dispatchUpdatesTo(this)
    }

    fun clearImmediate() {
        if (items.isEmpty() && rows.isEmpty() && selectedPaths.isEmpty()) return
        items = emptyList()
        rows = emptyList()
        selectedPaths = emptySet()
        selectionMode = false
        displayedSizes = emptyMap()
        displayedCounts = emptyMap()
        displayedOrigins = emptyMap()
        displayedTrails = emptyMap()
        displayedLocked = emptySet()
        lastStyle = -1
        notifyDataSetChanged()
    }

    fun setSelected(paths: Set<String>) {
        val prevPaths = selectedPaths
        val prevMode = selectionMode
        val nextMode = paths.isNotEmpty()
        if (prevMode == nextMode && prevPaths == paths) return
        selectedPaths = paths
        selectionMode = nextMode
        if (rows.isEmpty()) return
        if (prevMode != nextMode) {
            for (i in rows.indices) {
                if (rows[i] is Row.Entry) notifyItemChanged(i, PAYLOAD_SELECTION)
            }
        } else {
            for (i in rows.indices) {
                val entry = rows[i] as? Row.Entry ?: continue
                val p = entry.item.path
                if (prevPaths.contains(p) != paths.contains(p)) {
                    notifyItemChanged(i, PAYLOAD_SELECTION)
                }
            }
        }
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is Row.Header -> VIEW_TYPE_DATE_HEADER
        is Row.Entry -> if (viewMode == ViewMode.GRID) VIEW_TYPE_GRID else VIEW_TYPE_LIST
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        if (viewType == VIEW_TYPE_DATE_HEADER) {
            return HeaderVH(inflater.inflate(R.layout.item_date_header, parent, false))
        }
        val layout = if (viewType == VIEW_TYPE_GRID) R.layout.item_file_grid else R.layout.item_file
        return VH(inflater.inflate(layout, parent, false), onClick, onLongClick, onShare, showShare)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && holder is VH) {
            val item = (rows[position] as? Row.Entry)?.item ?: return
            if (payloads.all { it === PAYLOAD_SELECTION }) {
                holder.bindSelectionOnly(
                    item = item,
                    selectionMode = selectionMode,
                    selected = selectedPaths.contains(item.path),
                    viewMode = viewMode
                )
                return
            }
            if (item.isDirectory && payloads.all { it === PAYLOAD_FOLDER_META }) {
                val isLockedDir = lockedPaths.contains(item.path.trimEnd('/'))
                holder.bindFolderMetaOnly(
                    item = item,
                    folderSize = if (isLockedDir) -1L else (folderSizes[item.path] ?: -1L),
                    folderCount = folderCounts[item.path] ?: -1,
                    isLockedFolder = isLockedDir,
                    showSizes = showSizes,
                    origin = if (isLockedDir) null else originHints[item.path],
                    trail = if (isLockedDir) null else trailHints[item.path]
                )
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> (holder as HeaderVH).bind(row.label, isFirst = position == 0, textScale = textScale)
            is Row.Entry -> {
                val item = row.item
                val isLockedDir = item.isDirectory && lockedPaths.contains(item.path.trimEnd('/'))
                (holder as VH).bind(
                    item = item,
                    selectionMode = selectionMode,
                    selected = selectedPaths.contains(item.path),
                    showExt = showExtensions,
                    folderSize = if (isLockedDir) -1L else (folderSizes[item.path] ?: -1L),
                    folderCount = folderCounts[item.path] ?: -1,
                    isLockedFolder = isLockedDir,
                    viewMode = viewMode,
                    gridColumns = gridColumns,
                    itemScalePercent = itemScalePercent,
                    textScale = textScale,
                    showSizes = showSizes,
                    origin = if (isLockedDir) null else originHints[item.path],
                    trail = if (isLockedDir) null else trailHints[item.path]
                )
            }
        }
    }

    override fun getItemCount(): Int = rows.size

    private class HeaderVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val textHeader: TextView = itemView as TextView

        fun bind(label: String, isFirst: Boolean, textScale: Int) {
            textHeader.text = label
            val scale = when (textScale) {
                0 -> 0.90f
                2 -> 1.15f
                else -> 1f
            }
            textHeader.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f * scale)
            val d = itemView.resources.displayMetrics.density
            val hPad = (12f * d).roundToInt()
            val topPad = ((if (isFirst) 6f else 14f) * d).roundToInt()
            val botPad = (6f * d).roundToInt()
            textHeader.setPadding(hPad, topPad, hPad, botPad)
        }
    }

    companion object {
        const val VAULT_URI_PREFIX = "vault://"
        const val VAULT_DIR_URI_PREFIX = "vault-dir://"
        const val FOLDER_COUNT_PENDING = -2
        private const val VIEW_TYPE_LIST = 0
        private const val VIEW_TYPE_GRID = 1
        private const val VIEW_TYPE_DATE_HEADER = 2

        private val PAYLOAD_SELECTION = Any()
        private val PAYLOAD_FOLDER_META = Any()
        private val FOLDER_TYPEFACE: android.graphics.Typeface =
            android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)

        private fun bindVaultVisualThumb(
            imageThumb: ImageView,
            imageIcon: ImageView?,
            entryId: String
        ) {
            ThumbLoader.release(imageThumb)
            val tagKey = "$VAULT_URI_PREFIX$entryId"
            imageThumb.tag = tagKey
            val cached = com.supafile.app.engine.VaultManager.peekThumbFromRam(entryId)
            if (cached != null) {
                imageThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                imageThumb.setImageBitmap(cached)
                imageThumb.visibility = View.VISIBLE
                imageIcon?.visibility = View.GONE
                return
            }
            imageThumb.setImageDrawable(null)
            imageThumb.visibility = View.GONE
            imageIcon?.visibility = View.VISIBLE
            val appCtx = imageThumb.context.applicationContext
            com.supafile.app.util.AppExecutors.io {
                val bmp = com.supafile.app.engine.VaultManager.loadEncryptedThumbnailById(appCtx, entryId)
                    ?: return@io
                imageThumb.post {
                    if (imageThumb.tag == tagKey) {
                        imageThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                        imageThumb.setImageBitmap(bmp)
                        imageThumb.visibility = View.VISIBLE
                        imageIcon?.visibility = View.GONE
                    }
                }
            }
        }

        /**
         * Shared icon + thumbnail pipeline used across Browse, Categories, Starred,
         * Vault, and OmniSearch results so every file and folder renders identically.
         */
        fun bindItemVisual(
            item: FileItem,
            imageIcon: ImageView?,
            imageThumb: ImageView?,
            textBadge: TextView? = null,
            thumbPx: Int = 192,
            isLockedFolder: Boolean = false,
            folderLockBadge: View? = null
        ) {
            val category = if (item.isDirectory) null else FileUtils.categoryOf(item)
            val isImage = category == Category.IMAGES
            val isVideo = category == Category.VIDEOS
            val isPdf = !item.isDirectory && item.extension.equals("pdf", ignoreCase = true)
            val isAudio = category == Category.AUDIO

            if (item.isDirectory) {
                if (imageThumb != null) {
                    imageThumb.visibility = View.GONE
                    ThumbLoader.release(imageThumb)
                }
                textBadge?.visibility = View.GONE
                imageIcon?.apply {
                    visibility = View.VISIBLE
                    setPadding(0, 0, 0, 0)
                    imageTintList = null
                    tag = null
                    setImageResource(FileIcons.iconFor(item))
                }
                folderLockBadge?.visibility = if (isLockedFolder) View.VISIBLE else View.GONE
            } else if (item.path.startsWith(VAULT_URI_PREFIX) && imageThumb != null && (isImage || isVideo)) {
                folderLockBadge?.visibility = View.GONE
                textBadge?.visibility = View.GONE
                imageIcon?.apply {
                    setPadding(0, 0, 0, 0)
                    imageTintList = null
                    tag = null
                    setImageResource(FileIcons.iconFor(item))
                }
                bindVaultVisualThumb(imageThumb, imageIcon, item.path.removePrefix(VAULT_URI_PREFIX))
            } else if (!item.path.startsWith("archive://") &&
                !item.path.startsWith(VAULT_URI_PREFIX) &&
                imageThumb != null &&
                (isImage || isVideo)
            ) {
                folderLockBadge?.visibility = View.GONE
                textBadge?.visibility = View.GONE
                imageIcon?.apply {
                    setPadding(0, 0, 0, 0)
                    imageTintList = null
                    tag = null
                    setImageResource(FileIcons.iconFor(item))
                }
                if (isImage) ThumbLoader.load(imageThumb, item.path, thumbPx, imageIcon)
                else ThumbLoader.loadVideo(imageThumb, item.path, thumbPx, imageIcon)
            } else {
                val isArchivePath = item.path.startsWith("archive://")
                val isVirtualPath = isArchivePath ||
                    item.path.startsWith(VAULT_URI_PREFIX) ||
                    item.path.startsWith(VAULT_DIR_URI_PREFIX)
                val isAppPkg = !isVirtualPath && FileIcons.isAppPackage(item)
                folderLockBadge?.visibility = View.GONE
                textBadge?.visibility = View.GONE
                imageIcon?.let { view ->
                    view.visibility = View.VISIBLE
                    val padPx = if (isAppPkg) {
                        (2 * view.resources.displayMetrics.density).toInt()
                    } else {
                        0
                    }
                    view.setPadding(padPx, padPx, padPx, padPx)
                    view.imageTintList = null
                    val cached = if (isVirtualPath) null else FileIcons.appIconCached(item)
                    if (cached != null) {
                        view.setImageDrawable(cached)
                    } else {
                        view.setImageResource(FileIcons.iconFor(item))
                        if (isAppPkg) {
                            val context = view.context.applicationContext
                            view.tag = item.path
                            com.supafile.app.util.AppExecutors.io {
                                val icon = FileIcons.appIcon(context, item)
                                if (icon != null) {
                                    view.post {
                                        if (view.tag == item.path) view.setImageDrawable(icon)
                                    }
                                }
                            }
                        }
                    }
                }
                if (imageThumb != null) {
                    if (isArchivePath && isImage) {
                        ThumbLoader.loadArchiveImage(imageThumb, imageIcon, item.path, thumbPx)
                    } else if (!isVirtualPath && (isPdf || isAudio)) {
                        ThumbLoader.loadOverlay(
                            imageThumb,
                            item.path,
                            thumbPx,
                            if (isPdf) ThumbLoader.Kind.PDF else ThumbLoader.Kind.AUDIO_ART
                        )
                    } else {
                        imageThumb.visibility = View.GONE
                        ThumbLoader.release(imageThumb)
                    }
                }
            }
        }
    }

    class VH(
        itemView: View,
        onClick: (FileItem) -> Unit,
        onLongClick: (FileItem) -> Unit,
        onShare: (FileItem) -> Unit,
        private val showShare: Boolean
    ) : RecyclerView.ViewHolder(itemView) {
        private var currentItem: FileItem? = null
        private val badgeContainer: View? = itemView.findViewById(R.id.badge_container)
        private val textBadge: TextView = itemView.findViewById(R.id.text_badge)
        private val textName: TextView = itemView.findViewById(R.id.text_name)
        private val textMeta: TextView = itemView.findViewById(R.id.text_meta)
        private val iconChevron: ImageView? = itemView.findViewById(R.id.icon_chevron)
        private val iconShare: ImageView? = itemView.findViewById(R.id.icon_share)
        private val checkSelect: CheckBox = itemView.findViewById(R.id.check_select)
        private val imageThumb: ImageView? = itemView.findViewById(R.id.image_thumb)
        private val imageIcon: ImageView? = itemView.findViewById(R.id.image_icon)
        private val folderLockBadge: View? = itemView.findViewById(R.id.folder_lock_badge)

        init {
            itemView.setOnClickListener {
                currentItem?.let(onClick)
            }
            iconShare?.setOnClickListener {
                currentItem?.let(onShare)
            }
            itemView.setOnLongClickListener {
                val item = currentItem ?: return@setOnLongClickListener false
                onLongClick(item)
                true
            }
        }

        private fun applySurfaceAndPadding(selected: Boolean, mode: ViewMode) {
            val bgRes = if (selected) R.drawable.bg_selected else R.drawable.bg_row
            itemView.setBackgroundResource(bgRes)
            // Always restore exact DP padding AFTER setBackgroundResource so <inset>
            // drawables (bg_selected) never clobber recycled row/card alignment.
            val density = itemView.resources.displayMetrics.density
            val hPad = ((if (mode == ViewMode.GRID) 4 else 8) * density).toInt()
            val vPad = (8 * density).toInt()
            itemView.setPadding(hPad, vPad, hPad, vPad)
        }

        fun bindSelectionOnly(
            item: FileItem,
            selectionMode: Boolean,
            selected: Boolean,
            viewMode: ViewMode
        ) {
            currentItem = item
            iconChevron?.visibility =
                if (item.isDirectory && !selectionMode && viewMode != ViewMode.GRID) View.VISIBLE
                else View.GONE
            iconShare?.visibility =
                if (showShare && !selectionMode && !(item.isDirectory && viewMode == ViewMode.LIST)) View.VISIBLE else View.GONE
            checkSelect.visibility = if (selectionMode) View.VISIBLE else View.GONE
            checkSelect.isChecked = selected
            applySurfaceAndPadding(selected, viewMode)
        }

        // Called for full and metadata-only binds so asynchronous counts update dimming.
        private fun applyItemAlpha(item: FileItem, folderCount: Int) {
            val isEmptyFolder = item.isDirectory && folderCount == 0
            val isHidden = item.name.startsWith(".")
            itemView.alpha = 1f
            val iconAlpha = when {
                isEmptyFolder -> 0.44f
                isHidden -> 0.70f
                else -> 1f
            }
            val labelAlpha = when {
                isEmptyFolder -> 0.50f
                isHidden -> 0.72f
                else -> 1f
            }
            imageIcon?.alpha = iconAlpha
            imageThumb?.alpha = iconAlpha
            textName.alpha = labelAlpha
            textMeta.alpha = labelAlpha
            iconChevron?.alpha = if (isEmptyFolder) 0.22f else 0.48f
        }

        fun bindFolderMetaOnly(
            item: FileItem,
            folderSize: Long,
            folderCount: Int,
            isLockedFolder: Boolean,
            showSizes: Boolean,
            origin: String?,
            trail: String?
        ) {
            currentItem = item
            applyItemAlpha(item, folderCount)
            val ctx = itemView.context
            val res = ctx.resources
            val pending = folderCount == FOLDER_COUNT_PENDING && !isLockedFolder &&
                origin.isNullOrBlank() && trail.isNullOrBlank()
            if (isLockedFolder) {
                val lockLabel = ctx.getString(R.string.meta_folder_locked)
                textMeta.text = when {
                    folderCount == 0 -> ctx.getString(R.string.meta_folder_empty) + " · " + lockLabel
                    folderCount > 0 -> res.getQuantityString(R.plurals.meta_folder_items, folderCount, folderCount) + " · " + lockLabel
                    else -> lockLabel
                }
                textMeta.visibility = View.VISIBLE
            } else {
                textMeta.text = when {
                    pending -> "\u00a0"
                    folderCount == 0 -> ctx.getString(R.string.meta_folder_empty)
                    folderCount > 0 && folderSize > 0L && showSizes ->
                        res.getQuantityString(R.plurals.meta_folder_items, folderCount, folderCount) +
                            " · " + FileUtils.formatSize(folderSize)
                    folderCount > 0 ->
                        res.getQuantityString(R.plurals.meta_folder_items, folderCount, folderCount)
                    folderSize > 0L && showSizes ->
                        ctx.getString(R.string.meta_folder_size, FileUtils.formatSize(folderSize))
                    else -> ctx.getString(R.string.meta_folder)
                }
                if (!origin.isNullOrBlank()) {
                    val from = ctx.getString(R.string.meta_from, origin)
                    textMeta.text = if (textMeta.text.isEmpty()) from else "${textMeta.text} · $from"
                }
                if (!trail.isNullOrBlank()) {
                    textMeta.text = if (textMeta.text.isEmpty()) trail else "${textMeta.text} · $trail"
                }
                textMeta.visibility = if (pending) View.INVISIBLE else if (textMeta.text.isNotEmpty()) View.VISIBLE else View.GONE
            }
        }

        fun bind(
            item: FileItem,
            selectionMode: Boolean,
            selected: Boolean,
            showExt: Boolean,
            folderSize: Long,
            folderCount: Int = -1,
            isLockedFolder: Boolean = false,
            viewMode: ViewMode,
            gridColumns: Int = 3,
            itemScalePercent: Int = 100,
            textScale: Int,
            showSizes: Boolean,
            origin: String? = null,
            trail: String? = null
        ) {
            currentItem = item
            val displayName = if (!showExt && !item.isDirectory && item.extension.isNotEmpty()) {
                item.name.substringBeforeLast('.')
            } else {
                item.name
            }
            textName.text = displayName
            textName.typeface = if (item.isDirectory) FOLDER_TYPEFACE else android.graphics.Typeface.DEFAULT

            applyItemAlpha(item, folderCount)

            // --- view-mode typography -------------------------------------------------
            val mode = viewMode
            val scale = when (textScale) {
                0 -> 0.86f
                2 -> 1.18f
                else -> 1f
            }
            textName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f * scale)
            textMeta.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f * scale)

            val res = itemView.context.resources
            val ctx = itemView.context
            val pending = item.isDirectory && folderCount == FOLDER_COUNT_PENDING && !isLockedFolder &&
                origin.isNullOrBlank() && trail.isNullOrBlank()
            textMeta.text = when {
                pending -> "\u00a0"
                item.isDirectory && isLockedFolder -> {
                    val lockLabel = ctx.getString(R.string.meta_folder_locked)
                    when {
                        folderCount == 0 -> ctx.getString(R.string.meta_folder_empty) + " · " + lockLabel
                        folderCount > 0 -> res.getQuantityString(R.plurals.meta_folder_items, folderCount, folderCount) + " · " + lockLabel
                        else -> lockLabel
                    }
                }
                item.isDirectory && folderCount == 0 ->
                    ctx.getString(R.string.meta_folder_empty)
                item.isDirectory && folderCount > 0 && folderSize > 0L && showSizes ->
                    res.getQuantityString(R.plurals.meta_folder_items, folderCount, folderCount) +
                        " · " + FileUtils.formatSize(folderSize)
                item.isDirectory && folderCount > 0 ->
                    res.getQuantityString(R.plurals.meta_folder_items, folderCount, folderCount)
                item.isDirectory && folderSize > 0L && showSizes ->
                    ctx.getString(R.string.meta_folder_size, FileUtils.formatSize(folderSize))
                item.isDirectory -> ctx.getString(R.string.meta_folder)
                showSizes -> item.formattedSize()
                else -> ""
            }
            if (!isLockedFolder) {
                if (!origin.isNullOrBlank()) {
                    val from = ctx.getString(R.string.meta_from, origin)
                    textMeta.text = if (textMeta.text.isEmpty()) from
                    else "${textMeta.text} · $from"
                }
                if (!trail.isNullOrBlank()) {
                    textMeta.text = if (textMeta.text.isEmpty()) trail
                    else "${textMeta.text} · $trail"
                }
            }
            textMeta.visibility = if (pending) View.INVISIBLE else if (textMeta.text.isNotEmpty()) View.VISIBLE else View.GONE

            // Equal visual sizing for folders and files, scaled by the user's View Mode slider.
            val density = res.displayMetrics.density
            val iconScale = itemScalePercent.coerceIn(70, 150) / 100f
            val baseBoxDp = if (mode == ViewMode.GRID) {
                when (gridColumns) {
                    2 -> 112f
                    3 -> 84f
                    4 -> 64f
                    else -> 50f
                }
            } else {
                48f
            }
            val rawBoxPx = (baseBoxDp * iconScale * density).roundToInt()
            val boxPx = if (mode == ViewMode.GRID) {
                val cols = gridColumns.coerceIn(2, 5)
                val maxCellBoxPx = ((res.displayMetrics.widthPixels / cols) - (16 * density).roundToInt())
                    .coerceAtLeast((34 * density).roundToInt())
                rawBoxPx.coerceIn((30 * density).roundToInt(), maxCellBoxPx)
            } else {
                rawBoxPx.coerceIn((28 * density).roundToInt(), (84 * density).roundToInt())
            }

            badgeContainer?.layoutParams?.let { lp ->
                if (lp.width != boxPx || lp.height != boxPx) {
                    lp.width = boxPx
                    lp.height = boxPx
                    badgeContainer.layoutParams = lp
                }
            }

            val cornerBadgePx = (boxPx * 0.36f).roundToInt()
                .coerceIn((14 * density).roundToInt(), (42 * density).roundToInt())
            folderLockBadge?.layoutParams?.let { lp ->
                if (lp.width != cornerBadgePx || lp.height != cornerBadgePx) {
                    lp.width = cornerBadgePx
                    lp.height = cornerBadgePx
                    folderLockBadge.layoutParams = lp
                }
            }

            val targetThumbPx = (boxPx * 1.25f).roundToInt().coerceIn(160, 512)
            bindItemVisual(
                item = item,
                imageIcon = imageIcon,
                imageThumb = imageThumb,
                textBadge = textBadge,
                thumbPx = targetThumbPx,
                isLockedFolder = isLockedFolder,
                folderLockBadge = folderLockBadge
            )

            iconChevron?.visibility =
                if (item.isDirectory && !selectionMode && mode != ViewMode.GRID) View.VISIBLE
                else View.GONE
            iconShare?.visibility =
                if (showShare && !selectionMode && !(item.isDirectory && mode == ViewMode.LIST)) View.VISIBLE else View.GONE
            checkSelect.visibility = if (selectionMode) View.VISIBLE else View.GONE
            checkSelect.isChecked = selected
            checkSelect.isClickable = false
            checkSelect.isFocusable = false
            applySurfaceAndPadding(selected, mode)
        }
    }
}

