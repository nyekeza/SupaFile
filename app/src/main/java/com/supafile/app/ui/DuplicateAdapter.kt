package com.supafile.app.ui

import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.imageview.ShapeableImageView
import com.supafile.app.R
import com.supafile.app.model.DuplicateGroup
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.ThemeHelper
import java.io.File

/**
 * Storage Analyzer adapter:
 * - Single rows keep checkboxes hidden until long-press or Select All starts [selectionMode].
 * - Duplicate & Similar sets expand by default, show every file copy with its distinct
 *   storage-relative folder path, NEVER suggest Keep vs Duplicate, NEVER highlight the
 *   whole group card, and let the user select individual file copies one by one.
 */
class DuplicateAdapter(
    private val onRowClick: ((Row) -> Unit)? = null,
    private val onCopyClick: ((FileItem) -> Unit)? = null,
    private val onLocateFolder: ((String) -> Unit)? = null,
    private val onSelectionChanged: (() -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class Row {
        data class Dup(val group: DuplicateGroup) : Row()
        data class Single(
            val title: String,
            val subtitle: String,
            val path: String,
            val size: Long = 0L,
            val badge: String = "FILE",
            val selectable: Boolean = true,
            val autoSelectSafe: Boolean = true
        ) : Row()
    }

    private var rows: List<Row> = emptyList()
    var selectedPaths: MutableSet<String> = mutableSetOf()
    private var lastAnchorPath: String? = null
    // Duplicate groups start EXPANDED by default; collapsedHashes tracks manual folds
    private val collapsedHashes: MutableSet<String> = mutableSetOf()

    val selectionMode: Boolean
        get() = selectedPaths.isNotEmpty()

    fun submit(newRows: List<Row>) {
        rows = newRows
        selectedPaths = mutableSetOf()
        lastAnchorPath = null
        collapsedHashes.clear()
        notifyDataSetChanged()
        onSelectionChanged?.invoke()
    }

    /** Updates visible rows for quick category filters while preserving collapse state & selections. */
    fun submitFiltered(filteredRows: List<Row>) {
        rows = filteredRows
        val visibleSelectablePaths = HashSet<String>()
        for (row in filteredRows) {
            when (row) {
                is Row.Dup -> for (f in row.group.files) visibleSelectablePaths.add(f.path)
                is Row.Single -> if (row.selectable) visibleSelectablePaths.add(row.path)
            }
        }
        selectedPaths.retainAll(visibleSelectablePaths)
        notifyDataSetChanged()
        onSelectionChanged?.invoke()
    }

    fun currentRows(): List<Row> = rows

    /** Returns any disk paths currently displayed that were deleted externally. */
    fun findMissingDiskPaths(): Set<String> {
        val missing = HashSet<String>()
        for (row in rows) {
            when (row) {
                is Row.Dup -> {
                    for (f in row.group.files) {
                        if (!File(f.path).exists()) {
                            missing.add(f.path)
                        }
                    }
                }
                is Row.Single -> {
                    if (!File(row.path).exists()) {
                        missing.add(row.path)
                    }
                }
            }
        }
        return missing
    }

    /**
     * Smoothly prunes cleaned/deleted paths in-place without resetting scroll position.
     */
    fun prunePaths(removed: Set<String>) {
        if (removed.isEmpty()) return
        selectedPaths.removeAll(removed)
        val updated = ArrayList<Row>(rows.size)
        for (row in rows) {
            when (row) {
                is Row.Dup -> {
                    val remaining = row.group.files.filterNot { it.path in removed }
                    if (remaining.size >= 2) {
                        updated.add(Row.Dup(row.group.copy(files = remaining)))
                    } else {
                        collapsedHashes.remove(row.group.hash)
                        for (rem in remaining) selectedPaths.remove(rem.path)
                    }
                }
                is Row.Single -> {
                    if (row.path !in removed) {
                        updated.add(row)
                    }
                }
            }
        }
        rows = updated
        notifyDataSetChanged()
        onSelectionChanged?.invoke()
    }

    /** Rebinds renamed rows in-place at their exact adapter positions in 0 ms. */
    fun relocatePaths(renames: List<Pair<String, String>>) {
        if (renames.isEmpty() || rows.isEmpty()) return
        selectedPaths.clear()
        val next = rows.toMutableList()
        var anyChanged = false
        for (i in next.indices) {
            when (val r = next[i]) {
                is Row.Dup -> {
                    val mappedFiles = r.group.files.map { FileUtils.relocateItem(it, renames) }
                    if (mappedFiles != r.group.files) {
                        next[i] = Row.Dup(r.group.copy(files = mappedFiles))
                        anyChanged = true
                    }
                }
                is Row.Single -> {
                    val nextPath = FileUtils.relocatePath(r.path, renames)
                    if (nextPath != r.path) {
                        val oldName = r.path.trimEnd('/').substringAfterLast('/')
                        val newName = nextPath.trimEnd('/').substringAfterLast('/')
                        next[i] = r.copy(
                            title = if (r.title == oldName) newName else r.title,
                            path = nextPath
                        )
                        anyChanged = true
                    }
                }
            }
        }
        if (!anyChanged) return
        val old = rows
        rows = next
        for (i in next.indices) {
            if (old[i] != next[i]) notifyItemChanged(i)
        }
        onSelectionChanged?.invoke()
    }

    fun selectableCount(): Int = rows.sumOf { row ->
        when (row) {
            is Row.Dup -> row.group.files.size
            is Row.Single -> if (row.selectable) 1 else 0
        }
    }

    /** Counts Duplicate / Similar groups where EVERY copy in the set is checked. */
    fun groupsWithZeroKeptCount(): Int = rows.count { row ->
        row is Row.Dup && row.group.files.isNotEmpty() && row.group.files.all { selectedPaths.contains(it.path) }
    }

    fun hasDuplicateRows(): Boolean = rows.any { it is Row.Dup }

    fun areAllDuplicatesExpanded(): Boolean =
        hasDuplicateRows() && collapsedHashes.isEmpty()

    fun setAllDuplicatesExpanded(expand: Boolean) {
        if (expand) {
            collapsedHashes.clear()
        } else {
            for (row in rows) {
                if (row is Row.Dup) collapsedHashes.add(row.group.hash)
            }
        }
        notifyDataSetChanged()
    }

    /**
     * Select All applies only to single-file lists (Safe Clean, Leftovers, Large/Old, Categories).
     * Duplicate & Similar sets never auto-pick copies because copies live in different paths.
     */
    fun selectAll() {
        var changed = false
        for (row in rows) {
            if (row is Row.Single && row.selectable && row.autoSelectSafe) {
                if (selectedPaths.add(row.path)) changed = true
            }
        }
        if (!changed) {
            for (row in rows) {
                if (row is Row.Single && row.selectable) {
                    if (selectedPaths.add(row.path)) changed = true
                }
            }
        }
        if (changed) {
            if (lastAnchorPath == null) {
                lastAnchorPath = rows.firstOrNull { it is Row.Single && selectedPaths.contains(it.path) }
                    ?.let { (it as Row.Single).path }
            }
            notifyDataSetChanged()
            onSelectionChanged?.invoke()
        }
    }

    /** Selects every visible selectable single row (used by the long-press Select All pill). */
    fun selectAllAllRows() {
        var changed = false
        for (row in rows) {
            if (row is Row.Single && row.selectable) {
                if (selectedPaths.add(row.path)) changed = true
            }
        }
        if (changed) {
            if (lastAnchorPath == null) {
                lastAnchorPath = rows.firstOrNull { it is Row.Single && selectedPaths.contains(it.path) }
                    ?.let { (it as Row.Single).path }
            }
            notifyDataSetChanged()
            onSelectionChanged?.invoke()
        }
    }

    /**
     * Selects all visible selectable rows matching the anchor's kind:
     * - Directories match empty-vs-non-empty directories (e.g. all empty folders or all leftover app folders).
     * - Files match exact file extension (`*.apk` -> `*.apk`, `*.log` -> `*.log`).
     */
    fun selectSimilar(): Int {
        val anchor = (lastAnchorPath?.let { ap ->
            rows.firstOrNull { it is Row.Single && it.selectable && it.path == ap }
        } ?: rows.firstOrNull { it is Row.Single && it.selectable && selectedPaths.contains(it.path) })
            as? Row.Single ?: return 0

        val isAnchorDir = anchor.badge == "DIR"
        val anchorExt = if (isAnchorDir) "" else FileItem.extensionOf(anchor.path)
        val matched = ArrayList<String>()

        if (isAnchorDir) {
            val anchorEmpty = anchor.size <= 0L
            for (row in rows) {
                if (row is Row.Single && row.selectable && row.badge == "DIR" && (row.size <= 0L) == anchorEmpty) {
                    matched.add(row.path)
                }
            }
            if (matched.size <= 1) {
                matched.clear()
                for (row in rows) {
                    if (row is Row.Single && row.selectable && row.badge == "DIR") matched.add(row.path)
                }
            }
        } else {
            for (row in rows) {
                if (row is Row.Single && row.selectable && row.badge != "DIR") {
                    val ext = FileItem.extensionOf(row.path)
                    if (ext.equals(anchorExt, ignoreCase = true)) {
                        matched.add(row.path)
                    }
                }
            }
        }

        if (matched.isEmpty()) return 0
        var changed = false
        for (p in matched) {
            if (selectedPaths.add(p)) changed = true
        }
        if (changed) {
            notifyDataSetChanged()
            onSelectionChanged?.invoke()
        }
        return selectedPaths.size
    }

    fun clearSelection() {
        if (selectedPaths.isEmpty()) return
        selectedPaths.clear()
        lastAnchorPath = null
        notifyDataSetChanged()
        onSelectionChanged?.invoke()
    }

    /**
     * Selects every copy in [group] except the single most recent one. The newest stays
     * unselected so Clean keeps it — the quick "Keep newest" action for duplicate sets.
     */
    fun selectAllButNewest(group: DuplicateGroup) {
        var changed = false
        val files = group.files
        val newest = files.maxByOrNull { it.lastModified }?.path
        for (f in files) {
            if (f.path == newest) continue
            if (selectedPaths.add(f.path)) changed = true
        }
        if (changed) {
            notifyDataSetChanged()
            onSelectionChanged?.invoke()
        }
    }

    /** Returns (exactItemsSelectedCount, exactSelectedBytes). */
    fun selectionStats(): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        for (row in rows) {
            when (row) {
                is Row.Dup -> {
                    for (f in row.group.files) {
                        if (selectedPaths.contains(f.path)) {
                            count += 1
                            bytes += f.size.takeIf { it > 0L } ?: row.group.fileSize
                        }
                    }
                }
                is Row.Single -> if (row.selectable && selectedPaths.contains(row.path)) {
                    count += 1
                    bytes += row.size
                }
            }
        }
        return count to bytes
    }

    override fun getItemViewType(position: Int): Int = if (rows[position] is Row.Dup) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            DupVH(inflater.inflate(R.layout.item_duplicate, parent, false))
        } else {
            SingleVH(inflater.inflate(R.layout.item_analyzer_row, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        if (holder is DupVH && row is Row.Dup) {
            bindDuplicate(holder, row)
        } else if (holder is SingleVH && row is Row.Single) {
            bindSingle(holder, row)
        }
    }

    private fun toggleSinglePathSelection(path: String, itemPosition: Int) {
        val wasMode = selectionMode
        if (selectedPaths.contains(path)) {
            selectedPaths.remove(path)
            if (lastAnchorPath == path) {
                lastAnchorPath = selectedPaths.lastOrNull()
            }
        } else {
            selectedPaths.add(path)
            lastAnchorPath = path
        }
        val nowMode = selectionMode
        if (wasMode != nowMode) {
            notifyDataSetChanged()
        } else if (itemPosition != RecyclerView.NO_POSITION) {
            notifyItemChanged(itemPosition)
        } else {
            notifyDataSetChanged()
        }
        onSelectionChanged?.invoke()
    }

    private fun bindDuplicate(holder: DupVH, row: Row.Dup) {
        val g = row.group
        val files = g.files
        val first = files.firstOrNull() ?: return
        val expanded = !collapsedHashes.contains(g.hash)

        // Never highlight the whole duplicate card — only individual selected file rows highlight!
        holder.cardRoot.setCardBackgroundColor(
            ThemeHelper.resolveColor(holder.cardRoot, "colorSurfaceContainerLow")
        )

        FileAdapter.bindItemVisual(
            item = first,
            imageIcon = holder.imageIcon,
            imageThumb = holder.imageThumb
        )
        paintDuplicateHeaderState(holder, g, files)

        holder.btnToggleCopies.text = if (expanded) {
            holder.itemView.context.getString(R.string.analyzer_hide_copies)
        } else {
            holder.itemView.context.getString(R.string.analyzer_show_copies, files.size)
        }

        holder.layoutCopies.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) {
            populateCopyRows(holder, g, files)
        } else {
            holder.layoutCopies.removeAllViews()
        }

        val toggleExpand = View.OnClickListener {
            if (collapsedHashes.contains(g.hash)) {
                collapsedHashes.remove(g.hash)
            } else {
                collapsedHashes.add(g.hash)
            }
            @Suppress("DEPRECATION")
            val idx = holder.adapterPosition
            if (idx != RecyclerView.NO_POSITION) notifyItemChanged(idx)
        }
        holder.btnToggleCopies.setOnClickListener(toggleExpand)
        holder.headerGroup.setOnClickListener(toggleExpand)
        holder.btnKeepNewest.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectAllButNewest(g)
        }
        holder.itemView.setOnClickListener(null)
        holder.itemView.isClickable = false
        holder.itemView.setOnLongClickListener(null)
        holder.itemView.isLongClickable = false
    }

    private fun paintDuplicateHeaderState(
        holder: DupVH,
        g: DuplicateGroup,
        files: List<FileItem>
    ) {
        val first = files.first()
        holder.textTitle.text = first.name

        val selectedInGroup = files.filter { selectedPaths.contains(it.path) }
        val selectedBytes = selectedInGroup.sumOf { it.size.takeIf { s -> s > 0L } ?: g.fileSize }
        val totalBytes = files.sumOf { it.size.takeIf { s -> s > 0L } ?: g.fileSize }

        val parts = ArrayList<String>(3)
        parts.add("${files.size} files")
        if (g.fileSize > 0L && files.all { it.size == g.fileSize }) {
            parts.add("${FileUtils.formatSize(g.fileSize)} each")
        } else if (totalBytes > 0L) {
            parts.add("${FileUtils.formatSize(totalBytes)} total")
        }
        if (selectedInGroup.isNotEmpty()) {
            parts.add("${selectedInGroup.size} selected (${FileUtils.formatSize(selectedBytes)})")
        }
        holder.textSubtitle.text = parts.joinToString(" · ")

        val subColor = if (selectedInGroup.isNotEmpty()) {
            ThemeHelper.resolveColor(holder.cardRoot, "colorPrimary")
        } else {
            ThemeHelper.resolveColor(holder.cardRoot, "colorOnSurfaceVariant")
        }
        holder.textSubtitle.setTextColor(subColor)
    }

    /**
     * Renders every file copy with its own live preview, exact size, distinct folder path,
     * and individual checkbox — zero Keep/Duplicate suggestions.
     */
    private fun populateCopyRows(
        parentHolder: DupVH,
        group: DuplicateGroup,
        files: List<FileItem>
    ) {
        val container = parentHolder.layoutCopies
        container.removeAllViews()
        val ctx = container.context
        val inflater = LayoutInflater.from(ctx)

        for (file in files) {
            val rowView = inflater.inflate(R.layout.item_analyzer_row, container, false)
            val badgeContainer = rowView.findViewById<View>(R.id.badge_container)
            val iconView = rowView.findViewById<ImageView>(R.id.image_icon)
            val thumbView = rowView.findViewById<ShapeableImageView>(R.id.image_thumb)
            val nameView = rowView.findViewById<TextView>(R.id.text_name)
            val sizeView = rowView.findViewById<TextView>(R.id.text_size)
            val metaView = rowView.findViewById<TextView>(R.id.text_meta)
            val chevronView = rowView.findViewById<ImageView>(R.id.icon_chevron)
            val checkView = rowView.findViewById<CheckBox>(R.id.check_select)

            chevronView.visibility = View.GONE
            FileAdapter.bindItemVisual(
                item = file,
                imageIcon = iconView,
                imageThumb = thumbView
            )
            nameView.text = file.name

            val bytes = file.size.takeIf { it > 0L } ?: group.fileSize
            sizeView.visibility = if (bytes > 0L) View.VISIBLE else View.GONE
            if (bytes > 0L) sizeView.text = FileUtils.formatSize(bytes)

            val relFolder = relativeFolderPath(file.path)
            metaView.text = listOfNotNull(
                relFolder.takeIf { it.isNotBlank() },
                file.formattedDate().takeIf { it.isNotBlank() }
            ).joinToString(" · ")

            fun applyRowSelectionVisual(checked: Boolean) {
                if (checked) {
                    rowView.setBackgroundResource(R.drawable.bg_selected)
                } else {
                    val outValue = TypedValue()
                    ctx.theme.resolveAttribute(
                        android.R.attr.selectableItemBackground,
                        outValue,
                        true
                    )
                    rowView.setBackgroundResource(outValue.resourceId)
                }
            }

            val initiallySelected = selectedPaths.contains(file.path)
            applyRowSelectionVisual(initiallySelected)

            checkView.visibility = View.VISIBLE
            checkView.setOnCheckedChangeListener(null)
            checkView.isChecked = initiallySelected

            fun setFileChecked(nextChecked: Boolean) {
                if (nextChecked) {
                    selectedPaths.add(file.path)
                } else {
                    selectedPaths.remove(file.path)
                }
                checkView.setOnCheckedChangeListener(null)
                checkView.isChecked = nextChecked
                applyRowSelectionVisual(nextChecked)
                paintDuplicateHeaderState(parentHolder, group, files)
                checkView.setOnCheckedChangeListener { _, isChecked ->
                    setFileChecked(isChecked)
                }
                onSelectionChanged?.invoke()
            }

            if (onLocateFolder != null) {
                metaView.setOnClickListener {
                    if (selectionMode) {
                        setFileChecked(!selectedPaths.contains(file.path))
                    } else {
                        onLocateFolder.invoke(file.path)
                    }
                }
            }

            checkView.setOnCheckedChangeListener { _, isChecked ->
                setFileChecked(isChecked)
            }

            // Tapping the thumbnail always previews the file so the user can inspect it
            badgeContainer.setOnClickListener {
                onCopyClick?.invoke(file)
            }

            // Tapping the row toggles individual selection when selecting, or previews when idle;
            // long-pressing always toggles individual selection of THIS file only.
            rowView.setOnClickListener {
                if (selectionMode) {
                    setFileChecked(!selectedPaths.contains(file.path))
                } else {
                    onCopyClick?.invoke(file)
                }
            }
            rowView.setOnLongClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                setFileChecked(!selectedPaths.contains(file.path))
                true
            }

            container.addView(rowView)
        }
    }

    private fun bindSingle(holder: SingleVH, row: Row.Single) {
        val inSel = selectionMode
        val checked = inSel && row.selectable && selectedPaths.contains(row.path)
        val isDir = row.badge == "DIR"

        val f = File(row.path)
        val iconItem = FileItem.fromFile(f).let {
            if (isDir) it.copy(name = row.title, isDirectory = true) else it
        }

        FileAdapter.bindItemVisual(
            item = iconItem,
            imageIcon = holder.imageIcon,
            imageThumb = holder.imageThumb
        )

        holder.textName.text = row.title
        holder.textMeta.text = row.subtitle

        holder.textSize.visibility = if (row.size > 0L) View.VISIBLE else View.GONE
        if (row.size > 0L) {
            holder.textSize.text = FileUtils.formatSize(row.size)
        }

        if (checked) {
            holder.root.setBackgroundResource(R.drawable.bg_selected)
        } else {
            val outValue = TypedValue()
            holder.root.context.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                outValue,
                true
            )
            holder.root.setBackgroundResource(outValue.resourceId)
        }

        holder.checkSelect.setOnCheckedChangeListener(null)
        if (inSel && row.selectable) {
            holder.iconChevron.visibility = View.GONE
            holder.iconChevron.setOnClickListener(null)
            holder.checkSelect.visibility = View.VISIBLE
            holder.checkSelect.isChecked = checked
            holder.checkSelect.isClickable = false
            holder.checkSelect.isFocusable = false
        } else {
            holder.checkSelect.visibility = View.GONE
            if (isDir) {
                holder.iconChevron.setImageResource(R.drawable.ic_chevron_right)
                holder.iconChevron.visibility = View.VISIBLE
                holder.iconChevron.setOnClickListener(null)
                holder.iconChevron.isClickable = false
            } else if (onLocateFolder != null) {
                holder.iconChevron.setImageResource(R.drawable.ic_folder)
                holder.iconChevron.visibility = View.VISIBLE
                holder.iconChevron.setOnClickListener { onLocateFolder.invoke(row.path) }
            } else {
                holder.iconChevron.visibility = View.GONE
                holder.iconChevron.setOnClickListener(null)
            }
        }

        holder.itemView.setOnClickListener {
            if (selectionMode && row.selectable) {
                @Suppress("DEPRECATION")
                toggleSinglePathSelection(row.path, holder.adapterPosition)
            } else {
                onRowClick?.invoke(row)
            }
        }

        holder.itemView.setOnLongClickListener { v ->
            if (row.selectable) {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                @Suppress("DEPRECATION")
                toggleSinglePathSelection(row.path, holder.adapterPosition)
                true
            } else {
                false
            }
        }
    }

    private fun relativeFolderPath(path: String): String {
        val parent = File(path).parentFile?.absolutePath ?: return ""
        val rootPath = FileUtils.internalRoot().absolutePath
        return when {
            parent == rootPath -> "Internal storage"
            parent.startsWith("$rootPath/") -> parent.removePrefix("$rootPath/")
            else -> parent
        }
    }

    override fun getItemCount(): Int = rows.size

    class DupVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val cardRoot: MaterialCardView = itemView.findViewById(R.id.item_root)
        val headerGroup: View = itemView.findViewById(R.id.header_group)
        val imageIcon: ImageView = itemView.findViewById(R.id.image_icon)
        val imageThumb: ShapeableImageView = itemView.findViewById(R.id.image_thumb)
        val textTitle: TextView = itemView.findViewById(R.id.text_title)
        val textSubtitle: TextView = itemView.findViewById(R.id.text_subtitle)
        val btnToggleCopies: TextView = itemView.findViewById(R.id.btn_toggle_copies)
        val btnKeepNewest: TextView = itemView.findViewById(R.id.btn_keep_newest)
        val layoutCopies: LinearLayout = itemView.findViewById(R.id.layout_copies)
    }

    class SingleVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val root: View = itemView.findViewById(R.id.item_root)
        val imageIcon: ImageView = itemView.findViewById(R.id.image_icon)
        val imageThumb: ShapeableImageView = itemView.findViewById(R.id.image_thumb)
        val textName: TextView = itemView.findViewById(R.id.text_name)
        val textSize: TextView = itemView.findViewById(R.id.text_size)
        val textMeta: TextView = itemView.findViewById(R.id.text_meta)
        val iconChevron: ImageView = itemView.findViewById(R.id.icon_chevron)
        val checkSelect: CheckBox = itemView.findViewById(R.id.check_select)
    }
}

