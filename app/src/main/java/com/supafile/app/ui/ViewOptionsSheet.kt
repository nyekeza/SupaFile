package com.supafile.app.ui

import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.model.SortMode
import com.supafile.app.model.SortState
import com.supafile.app.model.ViewMode
import com.supafile.app.util.ThemeHelper
import kotlin.math.roundToInt

/**
 * Compact Sort sheet (`sheet_sort.xml`) with a selectable `View options` button
 * that opens the dedicated View Options sheet (`sheet_view_options.xml`),
 * keeping the primary Sort sheet short on small screens while served by a single
 * top-bar button.
 */
object ViewOptionsSheet {

    fun showSortMenu(activity: MainActivity, browse: BrowseFragment) {
        val (sortMode, sortAsc) = browse.currentSortState()
        showSortSheetInternal(
            activity = activity,
            initialSortMode = sortMode,
            initialSortAscending = sortAsc,
            onSortChanged = { nextMode, nextAsc -> browse.applySortFromSheet(nextMode, nextAsc) },
            onOpenViewOptions = { show(activity, browse) }
        )
    }

    fun showSortMenuForVault(activity: MainActivity, vault: VaultFragment) {
        val (sortMode, sortAsc) = vault.currentSortState()
        showSortSheetInternal(
            activity = activity,
            initialSortMode = sortMode,
            initialSortAscending = sortAsc,
            onSortChanged = { nextMode, nextAsc -> vault.applySortFromSheet(nextMode, nextAsc) },
            onOpenViewOptions = { showForVault(activity, vault) }
        )
    }

    fun showSortMenuForTrash(activity: MainActivity, trash: TrashFragment) {
        val prefs = activity.prefs
        val state = prefs.sort
        showSortSheetInternal(
            activity = activity,
            initialSortMode = state.mode,
            initialSortAscending = state.ascending,
            onSortChanged = { nextMode, nextAsc ->
                prefs.sort = SortState(nextMode, nextAsc)
                trash.applySortFromSheet()
            },
            onOpenViewOptions = { showForTrash(activity, trash) }
        )
    }

    /** Trash has no albums or hidden-file switch, and no date grouping, so those rows stay hidden. */
    fun showForTrash(activity: MainActivity, trash: TrashFragment) {
        showViewOptionsInternal(
            activity = activity,
            initialMode = trash.currentViewMode(),
            showAlbumsSwitch = false,
            showHiddenSwitch = false,
            onViewChanged = { trash.applySortFromSheet() },
            onHiddenChanged = null,
            showGroupDatesSwitch = false
        )
    }

    fun show(activity: MainActivity, browse: BrowseFragment) {
        showViewOptionsInternal(
            activity = activity,
            initialMode = browse.currentViewMode(),
            showAlbumsSwitch = browse.isImagesView(),
            showHiddenSwitch = true,
            onViewChanged = { browse.applyViewSettings() },
            onHiddenChanged = {
                BrowseFragment.invalidateDirSnapshots()
                browse.refresh(silent = false)
                activity.refreshHomeIfCached()
            },
            // Grouping only affects Categories, so the switch is hidden everywhere else.
            showGroupDatesSwitch = browse.isShowingCategory()
        )
    }

    fun showForVault(activity: MainActivity, vault: VaultFragment) {
        showViewOptionsInternal(
            activity = activity,
            initialMode = vault.currentViewMode(),
            showAlbumsSwitch = false,
            showHiddenSwitch = false,
            onViewChanged = { vault.applyViewSettings() },
            onHiddenChanged = null,
            showGroupDatesSwitch = false
        )
    }

    private fun showSortSheetInternal(
        activity: MainActivity,
        initialSortMode: SortMode,
        initialSortAscending: Boolean,
        onSortChanged: (SortMode, Boolean) -> Unit,
        onOpenViewOptions: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val sheet = BottomSheetDialog(activity)
        val panel = LayoutInflater.from(activity).inflate(R.layout.sheet_sort, null)
        sheet.setContentView(panel)
        SheetChrome.clearNavigationBar(panel)

        var currentSortMode = initialSortMode
        var currentSortAsc = initialSortAscending

        val sortChips = panel.findViewById<ChipGroup>(R.id.chips_sort_mode)
        sortChips.check(
            when (currentSortMode) {
                SortMode.NAME -> R.id.chip_sort_name
                SortMode.DATE -> R.id.chip_sort_date
                SortMode.SIZE -> R.id.chip_sort_size
            }
        )
        val dirGroup = panel.findViewById<MaterialButtonToggleGroup>(R.id.group_sort_direction)
        dirGroup.check(if (currentSortAsc) R.id.btn_sort_asc else R.id.btn_sort_desc)

        sortChips.setOnCheckedStateChangeListener { _, checked ->
            val next = when (checked.firstOrNull()) {
                R.id.chip_sort_name -> SortMode.NAME
                R.id.chip_sort_date -> SortMode.DATE
                R.id.chip_sort_size -> SortMode.SIZE
                else -> return@setOnCheckedStateChangeListener
            }
            if (currentSortMode != next) {
                currentSortMode = next
                onSortChanged(currentSortMode, currentSortAsc)
            }
        }
        dirGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val nextAsc = checkedId == R.id.btn_sort_asc
            if (currentSortAsc != nextAsc) {
                currentSortAsc = nextAsc
                onSortChanged(currentSortMode, currentSortAsc)
            }
        }

        panel.findViewById<View>(R.id.btn_open_view_options)?.apply {
            visibility = View.VISIBLE
            setOnClickListener {
                sheet.dismiss()
                onOpenViewOptions()
            }
        }

        sheet.show()
    }

    private fun showViewOptionsInternal(
        activity: MainActivity,
        initialMode: ViewMode,
        showAlbumsSwitch: Boolean,
        showHiddenSwitch: Boolean,
        onViewChanged: () -> Unit,
        onHiddenChanged: (() -> Unit)?,
        showGroupDatesSwitch: Boolean = true
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val sheet = BottomSheetDialog(activity)
        val view = LayoutInflater.from(activity).inflate(R.layout.sheet_view_options, null)
        sheet.setContentView(view)
        SheetChrome.clearNavigationBar(view)

        val prefs = activity.prefs
        val chipsMode = view.findViewById<ChipGroup>(R.id.chips_mode)
        val chipsColumns = view.findViewById<ChipGroup>(R.id.chips_columns)
        val chipsText = view.findViewById<ChipGroup>(R.id.chips_text)
        val rowColumns = view.findViewById<View>(R.id.row_columns)
        val sliderSize = view.findViewById<Slider>(R.id.slider_item_size)
        val textSizeValue = view.findViewById<TextView>(R.id.text_item_size_value)
        val switchSizes = view.findViewById<MaterialSwitch>(R.id.switch_sizes)
        val switchGroupDates = view.findViewById<MaterialSwitch>(R.id.switch_group_dates)
        val switchAlbums = view.findViewById<MaterialSwitch>(R.id.switch_albums)
        val switchHidden = view.findViewById<MaterialSwitch>(R.id.switch_hidden)

        fun modeOf(id: Int): ViewMode = if (id == R.id.chip_grid) ViewMode.GRID else ViewMode.LIST
        fun idOf(mode: ViewMode): Int = if (mode == ViewMode.GRID) R.id.chip_grid else R.id.chip_list

        val colorAccent = ThemeHelper.resolveColor(activity, "colorPrimary")
        val colorMuted = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")

        fun syncScaleLabel(pct: Int) {
            if (pct == 100) {
                textSizeValue.text = activity.getString(R.string.view_item_size_percent, pct)
                textSizeValue.setTextColor(colorMuted)
            } else {
                textSizeValue.text = activity.getString(R.string.view_item_size_reset, pct)
                textSizeValue.setTextColor(colorAccent)
            }
        }

        val initialScale = ((prefs.itemScalePercent / 5.0).roundToInt() * 5).coerceIn(70, 150)
        sliderSize.value = initialScale.toFloat()
        syncScaleLabel(initialScale)

        chipsMode.check(idOf(initialMode))
        chipsColumns.check(
            when (prefs.gridColumns) {
                2 -> R.id.chip_col_2
                4 -> R.id.chip_col_4
                5 -> R.id.chip_col_5
                else -> R.id.chip_col_3
            }
        )
        chipsText.check(
            when (prefs.textScale) {
                0 -> R.id.chip_text_small
                2 -> R.id.chip_text_large
                else -> R.id.chip_text_medium
            }
        )
        rowColumns.visibility = if (initialMode == ViewMode.GRID) View.VISIBLE else View.GONE
        switchSizes.isChecked = prefs.showSizes

        if (showAlbumsSwitch) {
            switchAlbums.visibility = View.VISIBLE
            switchAlbums.isChecked = prefs.albumGrouping
            switchAlbums.setOnCheckedChangeListener { _, checked ->
                prefs.albumGrouping = checked
                onViewChanged()
            }
        } else {
            switchAlbums.visibility = View.GONE
        }

        if (showHiddenSwitch && onHiddenChanged != null) {
            switchHidden.visibility = View.VISIBLE
            switchHidden.isChecked = prefs.showHidden
            switchHidden.setOnCheckedChangeListener { _, checked ->
                if (prefs.showHidden != checked) {
                    prefs.showHidden = checked
                    onHiddenChanged()
                }
            }
        } else {
            switchHidden.visibility = View.GONE
        }

        chipsMode.setOnCheckedStateChangeListener { _, checked ->
            val id = checked.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val mode = modeOf(id)
            prefs.viewMode = mode.name
            rowColumns.visibility = if (mode == ViewMode.GRID) View.VISIBLE else View.GONE
            onViewChanged()
        }

        chipsColumns.setOnCheckedStateChangeListener { _, checked ->
            val id = checked.firstOrNull() ?: return@setOnCheckedStateChangeListener
            prefs.gridColumns = when (id) {
                R.id.chip_col_2 -> 2
                R.id.chip_col_4 -> 4
                R.id.chip_col_5 -> 5
                else -> 3
            }
            onViewChanged()
        }

        sliderSize.addOnChangeListener { _, value, fromUser ->
            val pct = ((value / 5f).roundToInt() * 5).coerceIn(70, 150)
            syncScaleLabel(pct)
            if (fromUser && prefs.itemScalePercent != pct) {
                prefs.itemScalePercent = pct
                onViewChanged()
                activity.refreshHomeIfCached()
            }
        }

        textSizeValue.setOnClickListener {
            if (prefs.itemScalePercent != 100) {
                prefs.itemScalePercent = 100
                sliderSize.value = 100f
                syncScaleLabel(100)
                onViewChanged()
                activity.refreshHomeIfCached()
            }
        }

        chipsText.setOnCheckedStateChangeListener { _, checked ->
            val id = checked.firstOrNull() ?: return@setOnCheckedStateChangeListener
            prefs.textScale = when (id) {
                R.id.chip_text_small -> 0
                R.id.chip_text_large -> 2
                else -> 1
            }
            onViewChanged()
            activity.refreshHomeIfCached()
        }

        switchSizes.setOnCheckedChangeListener { _, checked ->
            prefs.showSizes = checked
            onViewChanged()
            activity.refreshHomeIfCached()
        }

        switchGroupDates.isChecked = prefs.groupByDate
        if (showGroupDatesSwitch) {
            switchGroupDates.visibility = View.VISIBLE
            switchGroupDates.setOnCheckedChangeListener { _, checked ->
                prefs.groupByDate = checked
                onViewChanged()
            }
        } else {
            switchGroupDates.visibility = View.GONE
        }

        sheet.show()
    }
}

