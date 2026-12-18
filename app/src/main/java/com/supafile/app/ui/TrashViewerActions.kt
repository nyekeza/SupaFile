package com.supafile.app.ui

import android.app.Activity
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.Notify
import java.io.File

/** Restricts a trashed viewer to restore, erase, and properties actions. */
internal object TrashViewerActions {
    fun contains(activity: Activity, item: FileItem): Boolean =
        FileOps.isNativeTrashName(File(item.path).name) ||
            FileOps.trashEntryContaining(activity.applicationContext, File(item.path)) != null

    fun attach(chrome: ViewerChrome, activity: Activity, item: FileItem) {
        fun perform(restore: Boolean) {
            AppExecutors.io {
                val ctx = activity.applicationContext
                val success = runCatching {
                    if (restore) FileOps.restoreTo(ctx, item, null) != null else FileOps.deleteForever(ctx, item)
                }.getOrDefault(false)
                if (success) {
                    Repo.invalidateMemoryCaches()
                    BrowseFragment.invalidateDirSnapshots()
                }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (success) activity.finish()
                    else Notify.show(activity, "Could not complete the Trash action", error = true)
                }
            }
        }
        chrome.action(R.drawable.ic_replay, activity.getString(R.string.action_restore)) { perform(true) }
        chrome.action(R.drawable.ic_trash, activity.getString(R.string.action_delete_forever)) {
            DialogCard.confirm(activity, activity.getString(R.string.confirm_erase_title, item.name),
                activity.getString(R.string.confirm_erase_body, FileUtils.formatSize(item.size)),
                activity.getString(R.string.action_erase), danger = true) { perform(false) }
        }
        chrome.action(R.drawable.ic_info, activity.getString(R.string.action_properties)) {
            MainDialogs.showPropertiesDialog(activity, listOf(item))
        }
    }
}
