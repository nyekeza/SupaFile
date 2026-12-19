package com.supafile.app.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.model.FileUtils

/**
 * Home-screen storage meter: free bytes + percent used, tap opens SupaAnalyzer.
 * Data comes from [FileUtils.storageStats] — the same numbers the drawer shows,
 * so the widget never invents figures.
 */
class StorageWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        updateAll(context, manager, appWidgetIds)
    }

    companion object {
        fun updateAll(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
            val stats = runCatching { FileUtils.storageStats() }.getOrNull()
            for (id in appWidgetIds) {
                manager.updateAppWidget(id, buildViews(context, stats))
            }
        }

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                android.content.ComponentName(context, StorageWidgetProvider::class.java)
            )
            if (ids.isNotEmpty()) updateAll(context, manager, ids)
        }

        private fun buildViews(context: Context, stats: com.supafile.app.model.StorageStats?): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_storage)
            val total = stats?.totalBytes ?: 0L
            val free = stats?.freeBytes ?: 0L
            val usedPct = if (total > 0L) ((total - free) * 100L / total).toInt().coerceIn(0, 100) else 0

            views.setTextViewText(R.id.widget_free_text, FileUtils.formatSize(free))
            views.setTextViewText(R.id.widget_pct_text, usedPct.toString() + "%")
            views.setTextViewText(
                R.id.widget_total_text,
                context.getString(R.string.widget_of_total_fmt, FileUtils.formatSize(total))
            )
            views.setTextViewText(R.id.widget_caption, context.getString(R.string.widget_open_caption))
            views.setProgressBar(R.id.widget_pct_bar, 100, usedPct, false)

            val intent = Intent(context, MainActivity::class.java).apply {
                putExtra("shortcut", "clean")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pending = PendingIntent.getActivity(
                context,
                REQ_STORAGE_WIDGET,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_storage_root, pending)
            return views
        }

        private const val REQ_STORAGE_WIDGET = 4101
    }
}
