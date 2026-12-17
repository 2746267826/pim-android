package com.pim.app.notes

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import com.pim.app.R

internal object QuickNoteEntry {
    const val ACTION_CREATE = "com.pim.app.action.CREATE_NOTE"

    // Only the action crosses the system boundary. A request, note and owner are resolved inside PIM.
    fun intent(context: Context) = Intent(context, QuickNoteEntryActivity::class.java)
        .setAction(ACTION_CREATE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun pendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0, intent(context), PendingIntent.FLAG_IMMUTABLE,
    )
}

class QuickNoteShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == QuickNoteEntry.ACTION_CREATE) startActivity(QuickNoteEntry.intent(this))
        finish()
    }
}

class QuickNoteWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetManager.updateAppWidget(appWidgetIds, views(context))
    }

    companion object {
        internal fun views(context: Context) = RemoteViews(context.packageName, R.layout.quick_note_widget).apply {
            setOnClickPendingIntent(R.id.quick_note_action, QuickNoteEntry.pendingIntent(context))
        }
    }
}

class QuickNoteTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = getString(R.string.quick_note_label)
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { openNote() } else openNote()
    }

    private fun openNote() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(QuickNoteEntry.pendingIntent(this))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(QuickNoteEntry.intent(this))
        }
    }
}
