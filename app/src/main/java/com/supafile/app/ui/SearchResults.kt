package com.supafile.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.supafile.app.R
import com.supafile.app.model.FileItem
import com.supafile.app.util.ThemeHelper
import java.util.regex.Pattern

/**
 * The results list: a heading, its rows, another heading, its rows.
 *
 * Uses [FileAdapter.bindItemVisual] so photos, videos, PDFs, audio album art,
 * APK icons, and folders render identically to Browse and Categories, and supports
 * zero-flicker long-press multi-selection matching the rest of the app.
 */
class SearchAdapter(
    private val onClick: (FileItem) -> Unit,
    private val onLongClick: (FileItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** One row: a group heading, or one hit. */
    data class Row(
        val header: Boolean = false,
        val title: String = "",
        val count: Int = 0,
        val item: FileItem? = null,
        val meta: String = "",
        val snippet: String? = null,
        val snippetMarks: List<String> = emptyList()
    )

    private var rows: List<Row> = emptyList()
    /** The words to pick out of the names; set once per search, not per bind. */
    var queryWords: List<String> = emptyList()

    var selectionMode: Boolean = false
        private set
    private var selectedPaths: Set<String> = emptySet()

    private var accent: Int = Color.TRANSPARENT

    fun currentSelectableItems(): List<FileItem> =
        rows.mapNotNull { it.item }.distinctBy { it.path }

    /** Rebinds renamed rows in-place at their exact adapter positions in 0 ms with zero remove/add blink. */
    fun relocatePathsImmediate(
        renames: List<Pair<String, String>>,
        metaBuilder: (FileItem) -> String
    ): Boolean {
        if (renames.isEmpty() || rows.isEmpty()) return false
        var touched = false
        val nextRows = rows.toMutableList()
        for (i in nextRows.indices) {
            val r = nextRows[i]
            val it = r.item ?: continue
            val nextItem = com.supafile.app.model.FileUtils.relocateItem(it, renames)
            if (nextItem != it) {
                nextRows[i] = r.copy(
                    item = nextItem,
                    meta = metaBuilder(nextItem)
                )
                touched = true
            }
        }
        if (!touched) return false
        val old = rows
        rows = nextRows
        for (i in nextRows.indices) {
            if (old[i] != nextRows[i]) {
                notifyItemChanged(i)
            }
        }
        return true
    }

    fun submit(list: List<Row>) {
        val old = rows
        rows = list
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = list.size
            override fun areItemsTheSame(o: Int, n: Int): Boolean {
                val a = old[o]
                val b = list[n]
                if (a.header != b.header) return false
                return if (a.header) a.title == b.title else a.item?.path == b.item?.path
            }

            override fun areContentsTheSame(o: Int, n: Int): Boolean = old[o] == list[n]
        }).dispatchUpdatesTo(this)
    }

    fun updateSelection(nextSelected: Set<String>) {
        val prevMode = selectionMode
        val nextMode = nextSelected.isNotEmpty()
        val prevSelected = selectedPaths
        if (prevMode == nextMode && prevSelected == nextSelected) return

        selectionMode = nextMode
        selectedPaths = nextSelected.toSet()

        if (prevMode != nextMode) {
            for (i in rows.indices) {
                if (!rows[i].header) {
                    notifyItemChanged(i, PAYLOAD_SELECTION)
                }
            }
        } else {
            val changed = HashSet<String>().apply {
                addAll(prevSelected - selectedPaths)
                addAll(selectedPaths - prevSelected)
            }
            if (changed.isNotEmpty()) {
                for (i in rows.indices) {
                    val p = rows[i].item?.path
                    if (p != null && changed.contains(p)) {
                        notifyItemChanged(i, PAYLOAD_SELECTION)
                    }
                }
            }
        }
    }

    override fun getItemViewType(position: Int): Int = if (rows[position].header) 0 else 1

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            HeaderVH(inflater.inflate(R.layout.item_search_header, parent, false))
        } else {
            RowVH(inflater.inflate(R.layout.item_search_row, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        when (holder) {
            is HeaderVH -> holder.bind(row)
            is RowVH -> holder.bind(row)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_SELECTION } && holder is RowVH) {
            holder.bindSelectionOnly(rows[position])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.text_group_title)
        private val count: TextView = view.findViewById(R.id.text_group_count)

        fun bind(row: Row) {
            title.text = row.title
            count.text = row.count.toString()
        }
    }

    private inner class RowVH(view: View) : RecyclerView.ViewHolder(view) {
        private val card: MaterialCardView? = view as? MaterialCardView
        private val imageIcon: ImageView = view.findViewById(R.id.image_icon)
        private val imageThumb: ImageView = view.findViewById(R.id.image_thumb)
        private val name: TextView = view.findViewById(R.id.text_result_name)
        private val meta: TextView = view.findViewById(R.id.text_result_meta)
        private val snippet: TextView = view.findViewById(R.id.text_result_snippet)
        private val chevron: ImageView = view.findViewById(R.id.icon_result_chevron)
        private val checkSelect: CheckBox = view.findViewById(R.id.check_select)

        private val colorNormal: Int = ThemeHelper.resolveColor(view, "colorSurfaceContainer")
        private val colorSelected: Int = ThemeHelper.resolveColor(view, "colorSecondaryContainer")
        private var currentItem: FileItem? = null

        init {
            itemView.setOnClickListener {
                currentItem?.let(onClick)
            }
            itemView.setOnLongClickListener { v ->
                val item = currentItem ?: return@setOnLongClickListener false
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongClick(item)
                true
            }
        }

        fun bindSelectionOnly(row: Row) {
            val item = row.item ?: return
            currentItem = item
            val selected = selectionMode && selectedPaths.contains(item.path)
            card?.setCardBackgroundColor(if (selected) colorSelected else colorNormal)
            chevron.visibility = if (item.isDirectory && !selectionMode) View.VISIBLE else View.GONE
            checkSelect.visibility = if (selectionMode) View.VISIBLE else View.GONE
            checkSelect.isChecked = selected
        }

        fun bind(row: Row) {
            val item = row.item ?: return
            currentItem = item
            val ctx = itemView.context

            FileAdapter.bindItemVisual(
                item = item,
                imageIcon = imageIcon,
                imageThumb = imageThumb,
                thumbPx = 128
            )

            name.text = mark(item.name, queryWords, ctx)
            meta.text = row.meta
            if (row.snippet.isNullOrBlank()) {
                snippet.visibility = View.GONE
            } else {
                snippet.visibility = View.VISIBLE
                val compactLine = focusSingleLineSnippet(row.snippet, row.snippetMarks)
                snippet.text = mark(compactLine, row.snippetMarks, ctx)
            }
            bindSelectionOnly(row)
        }
    }

    // ------------------------------------------------------------------ marking

    /**
     * Shifts a multi-token snippet window so the first matched word always sits near
     * the start of the single visible line instead of getting clipped by `ellipsize="end"`.
     */
    private fun focusSingleLineSnippet(raw: String, words: List<String>): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.length <= 44 || words.isEmpty()) return clean
        var bestPos = -1
        for (w in words) {
            if (w.isBlank()) continue
            val idx = clean.indexOf(w, ignoreCase = true)
            if (idx >= 0 && (bestPos < 0 || idx < bestPos)) {
                bestPos = idx
            }
        }
        if (bestPos <= 20) return clean
        var cut = (bestPos - 16).coerceAtLeast(0)
        val nextSpace = clean.indexOf(' ', cut)
        if (nextSpace in (cut + 1) until bestPos) {
            cut = nextSpace + 1
        }
        val tail = clean.substring(cut).trimStart('…', ' ', '.', ',', ';', ':')
        return "…$tail"
    }

    /**
     * Every query word picked out of a line: bold, in the user's accent, over a
     * wash of it. Literal matching, so a query full of brackets or dots can never
     * turn into a regular expression.
     */
    private fun mark(text: String, words: List<String>, ctx: Context): CharSequence {
        val hits = words.filter { it.isNotBlank() }
        if (hits.isEmpty() || text.isEmpty()) return text
        val accentColor = accentFor(ctx)
        val wash = Color.argb(46, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        val out = SpannableString(text)
        var painted = false
        for (word in hits) {
            val m = Pattern.compile(Pattern.quote(word), Pattern.CASE_INSENSITIVE).matcher(text)
            while (m.find()) {
                if (m.end() <= m.start()) continue
                painted = true
                out.setSpan(
                    StyleSpan(Typeface.BOLD), m.start(), m.end(),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(
                    ForegroundColorSpan(accentColor), m.start(), m.end(),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(
                    BackgroundColorSpan(wash), m.start(), m.end(),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return if (painted) out else text
    }

    private fun accentFor(ctx: Context): Int {
        if (accent == Color.TRANSPARENT) {
            accent = ThemeHelper.resolveColor(ctx, "colorPrimary", Color.parseColor("#4F34C6"))
        }
        return accent
    }

    companion object {
        private val PAYLOAD_SELECTION = Any()
    }
}

