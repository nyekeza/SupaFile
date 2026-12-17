package com.supafile.app.ui

import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.widget.TextView

/** Keep Android's native selection UI, but do not export vault text to other apps. */
internal object SelectionActions {
    fun protectVault(view: TextView, vaultMode: Boolean) {
        if (!vaultMode) return
        view.customSelectionActionModeCallback = object : ActionMode.Callback {
            private fun keepLocalActions(menu: Menu) {
                for (i in menu.size() - 1 downTo 0) {
                    val id = menu.getItem(i).itemId
                    if (id != android.R.id.copy && id != android.R.id.selectAll) menu.removeItem(id)
                }
            }
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                keepLocalActions(menu)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                keepLocalActions(menu)
                return true
            }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
            override fun onDestroyActionMode(mode: ActionMode) = Unit
        }
    }
}
