package com.pim.app.notes

import android.content.Context
import android.content.Intent

/**
 * The three Android system entry points all route through this activity. The activity is
 * deliberately not an editor: it only resolves one note identity, then opens the existing
 * native editor. Once that note is durable and selected, the editor starts the same recording
 * session as its record button. A missing permission is explained without starting audio, and
 * the user must tap record again after granting it.
 */
object QuickNoteEntry {
    const val ACTION_CREATE_NOTE = "com.pim.app.action.CREATE_NOTE"
    const val EXTRA_REQUEST_TOKEN = "com.pim.app.extra.QUICK_NOTE_REQUEST_TOKEN"

    fun intent(context: Context, requestToken: String? = null): Intent =
        Intent(context, QuickNoteEntryActivity::class.java)
            .setAction(ACTION_CREATE_NOTE)
            .apply { requestToken?.let { putExtra(EXTRA_REQUEST_TOKEN, it) } }
}
