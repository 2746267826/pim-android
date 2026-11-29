package com.pim.app.notes

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class ExternalNoteCreation(
    val noteId: String,
    val reused: Boolean,
)

/**
 * Remembers the note identity for one system-triggered creation request. A request token is
 * created per external launch and preserved across activity recreation/login/permission
 * return, so repeated delivery of that one launch reuses its note. A later user-initiated
 * launch has a new token and therefore creates the next note. The journal stores only local
 * note ids and a pending request token; it never stores credentials or note content.
 */
@Singleton
class ExternalNoteCreationStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal var clock: () -> Long = System::currentTimeMillis

    @Synchronized
    fun createOrResume(
        requestToken: String,
        noteExists: (String) -> Boolean,
        create: () -> String,
    ): ExternalNoteCreation {
        require(requestToken.isNotBlank())
        val recorded = prefs.getString(tokenKey(requestToken), null)
        if (recorded != null && noteExists(recorded)) {
            return ExternalNoteCreation(recorded, reused = true)
        }

        val noteId = create()
        prefs.edit()
            .putString(tokenKey(requestToken), noteId)
            .commit()
        trimTokenJournal()
        return ExternalNoteCreation(noteId, reused = false)
    }

    fun markPendingLogin(requestToken: String) {
        prefs.edit()
            .putString(KEY_PENDING_TOKEN, requestToken)
            .putLong(KEY_PENDING_AT, clock())
            .commit()
    }

    fun pendingLoginToken(now: Long = clock()): String? {
        val token = prefs.getString(KEY_PENDING_TOKEN, null) ?: return null
        val age = now - prefs.getLong(KEY_PENDING_AT, 0L)
        if (age !in 0..PENDING_LOGIN_TTL_MILLIS) {
            clearPendingLogin(token)
            return null
        }
        return token
    }

    fun clearPendingLogin(requestToken: String? = null) {
        val current = prefs.getString(KEY_PENDING_TOKEN, null)
        if (requestToken == null || current == requestToken) {
            prefs.edit().remove(KEY_PENDING_TOKEN).remove(KEY_PENDING_AT).commit()
        }
    }

    fun newRequestToken(): String = UUID.randomUUID().toString()

    private fun trimTokenJournal() {
        // A bounded journal is enough for the short-lived duplication/return paths. If the
        // budget is exhausted, forget old request tokens rather than growing preferences.
        val tokens = prefs.all.keys.filter { it.startsWith(TOKEN_PREFIX) }
        if (tokens.size <= MAX_TOKENS) return
        val editor = prefs.edit()
        tokens.sorted().dropLast(MAX_TOKENS).forEach(editor::remove)
        editor.commit()
    }

    private fun tokenKey(requestToken: String) = TOKEN_PREFIX + requestToken

    companion object {
        private const val PREFS_NAME = "pim_quick_note_entries"
        private const val TOKEN_PREFIX = "note:"
        private const val KEY_PENDING_TOKEN = "pending_login_token"
        private const val KEY_PENDING_AT = "pending_login_at"
        private const val MAX_TOKENS = 64
        internal const val PENDING_LOGIN_TTL_MILLIS = 15 * 60 * 1_000L
    }
}
