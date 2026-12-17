package com.supafile.app.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.supafile.app.R

/**
 * Shared Material 3 bottom-sheet action menu (`sheet_menu.xml`) with optional section headings
 * and automatic navigation-bar inset padding.
 */
object SheetMenu {

    data class Entry(
        val label: String,
        val icon: Int? = null,
        val checked: Boolean = false,
        val enabled: Boolean = true,
        val action: (() -> Unit)? = null
    )

    /** A group of rows under one quiet heading. A null title means "no heading". */
    data class Section(val title: String?, val entries: List<Entry>)

    fun show(activity: Activity, title: String?, entries: List<Entry>) {
        showSections(activity, title, listOf(Section(null, entries)))
    }

    fun showSections(activity: Activity, title: String?, sections: List<Section>) {
        if (activity.isFinishing || activity.isDestroyed) return
        val visible = sections.filter { it.entries.isNotEmpty() }
        if (visible.isEmpty()) return

        val sheet = BottomSheetDialog(activity)
        val root = LayoutInflater.from(activity).inflate(R.layout.sheet_menu, null)
        sheet.setContentView(root)

        val titleView = root.findViewById<TextView>(R.id.text_menu_title)
        if (title.isNullOrBlank()) {
            titleView.visibility = View.GONE
        } else {
            titleView.visibility = View.VISIBLE
            titleView.text = title
        }

        val rows = root.findViewById<LinearLayout>(R.id.menu_rows)
        val inflater = LayoutInflater.from(activity)
        for (section in visible) {
            if (!section.title.isNullOrBlank()) rows.addView(header(activity, section.title))
            for (entry in section.entries) rows.addView(row(activity, inflater, sheet, entry))
        }

        // The sheet reaches the bottom of the screen, so it owns its own nav inset.
        SheetChrome.clearNavigationBar(root)

        sheet.show()
    }

    /** The quiet heading between groups: small, letterspaced, never a button. */
    private fun header(activity: Activity, text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 12f
        letterSpacing = 0.06f
        setTextColor(ContextCompat.getColor(activity, R.color.icon_default))
        val horizontal = (22 * activity.resources.displayMetrics.density).toInt()
        val top = (14 * activity.resources.displayMetrics.density).toInt()
        val bottom = (4 * activity.resources.displayMetrics.density).toInt()
        setPadding(horizontal, top, horizontal, bottom)
    }

    private fun row(
        activity: Activity,
        inflater: LayoutInflater,
        sheet: BottomSheetDialog,
        entry: Entry
    ): View {
        val row = inflater.inflate(R.layout.item_menu_row, null, false)
        row.findViewById<TextView>(R.id.text_menu_row).text = entry.label
        row.findViewById<ImageView>(R.id.icon_menu_row).apply {
            visibility = if (entry.icon != null) View.VISIBLE else View.GONE
            entry.icon?.let { setImageResource(it) }
            setColorFilter(ContextCompat.getColor(activity, R.color.icon_default))
        }
        row.findViewById<ImageView>(R.id.icon_menu_check).visibility =
            if (entry.checked) View.VISIBLE else View.GONE
        row.isEnabled = entry.enabled
        row.alpha = if (entry.enabled) 1f else 0.5f
        row.setOnClickListener {
            sheet.dismiss()
            entry.action?.invoke()
        }
        return row
    }
}

