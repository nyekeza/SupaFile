package com.supafile.app.ui

import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DropBasket

/**
 * Single "pending work" FAB that stands in for both the clipboard buffer and the Drop Basket.
 *
 * The two sources are never used at the same time in practice, so instead of stacking two
 * mini FABs this resolves the current state into one [Kind] and routes taps accordingly.
 * Clipboard keeps its fast paths (tap opens it directly, long-press pastes here).
 */
internal object TrayFab {

    enum class Kind { CLIPBOARD, BASKET, BOTH }

    fun kindOf(clipCount: Int, basketCount: Int): Kind? = when {
        clipCount > 0 && basketCount > 0 -> Kind.BOTH
        clipCount > 0 -> Kind.CLIPBOARD
        basketCount > 0 -> Kind.BASKET
        else -> null
    }

    fun iconFor(kind: Kind): Int = when (kind) {
        Kind.CLIPBOARD, Kind.BOTH -> R.drawable.ic_paste
        Kind.BASKET -> R.drawable.ic_basket
    }

    /** Container + on-container color attribute names, so basket and clipboard stay visually distinct. */
    fun colorAttrs(kind: Kind): Pair<String, String> = when (kind) {
        Kind.CLIPBOARD -> "colorTertiaryContainer" to "colorOnTertiaryContainer"
        Kind.BASKET -> "colorSecondaryContainer" to "colorOnSecondaryContainer"
        Kind.BOTH -> "colorPrimaryContainer" to "colorOnPrimaryContainer"
    }

    fun contentDescription(activity: MainActivity, kind: Kind): String = when (kind) {
        Kind.CLIPBOARD -> activity.getString(R.string.clipboard_title)
        Kind.BASKET -> activity.getString(R.string.basket_title)
        Kind.BOTH -> activity.getString(R.string.tray_title)
    }

    fun onClick(activity: MainActivity, kind: Kind) {
        when (kind) {
            Kind.CLIPBOARD -> MainDialogs.showClipboardDialog(activity)
            Kind.BASKET -> DropBasketSheet.show(activity)
            Kind.BOTH -> showCombined(activity)
        }
    }

    /**
     * Both sources are populated: offer one row per source instead of guessing.
     * Each row states its own item count so the choice is unambiguous.
     */
    private fun showCombined(activity: MainActivity) {
        val clipCount = com.supafile.app.engine.FileOps.clipboard.size
        val basketCount = DropBasket.count(activity)
        val entries = ArrayList<SheetMenu.Entry>(2)
        if (clipCount > 0) {
            entries.add(
                SheetMenu.Entry(
                    activity.getString(R.string.tray_clipboard_row, clipCount),
                    R.drawable.ic_paste
                ) { MainDialogs.showClipboardDialog(activity) }
            )
        }
        if (basketCount > 0) {
            entries.add(
                SheetMenu.Entry(
                    activity.getString(R.string.tray_basket_row, basketCount),
                    R.drawable.ic_basket
                ) { DropBasketSheet.show(activity) }
            )
        }
        SheetMenu.show(activity, activity.getString(R.string.tray_title), entries)
    }
}
