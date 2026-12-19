package com.supafile.app.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.SupaBeamService

/**
 * One-tap SupaBeam widget: no state, no data to go stale — tapping opens the app
 * with the beam sheet up, ready to send or receive.
 */
class SupaBeamWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            manager.updateAppWidget(id, buildViews(context))
        }
    }

    companion object {
        private fun buildViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_supabeam)
            val intent = Intent(context, MainActivity::class.java).apply {
                putExtra(SupaBeamService.EXTRA_OPEN_SUPABEAM, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pending = PendingIntent.getActivity(
                context,
                REQ_SUPABEAM_WIDGET,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_supabeam_root, pending)
            return views
        }

        private const val REQ_SUPABEAM_WIDGET = 4102
    }
}
