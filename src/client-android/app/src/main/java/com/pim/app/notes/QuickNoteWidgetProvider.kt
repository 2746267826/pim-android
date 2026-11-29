package com.pim.app.notes

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import com.pim.app.R

class QuickNoteWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, quickNoteView(context))
        }
    }

    companion object {
        private const val CLICK_REQUEST_CODE = 0x514E

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, QuickNoteWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            ids.forEach { manager.updateAppWidget(it, quickNoteView(context)) }
        }

        private fun quickNoteView(context: Context): RemoteViews {
            val pending = PendingIntent.getActivity(
                context,
                CLICK_REQUEST_CODE,
                QuickNoteEntry.intent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return RemoteViews(context.packageName, R.layout.quick_note_widget).apply {
                setOnClickPendingIntent(R.id.quick_note_widget_action, pending)
            }
        }
    }
}
