package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ExternalNoteCreationStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ExternalNoteCreationStore(context)
    private val existing = mutableSetOf<String>()
    private var now = 1_000L

    @Before
    fun clearJournal() {
        context.getSharedPreferences("pim_quick_note_entries", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun oneRequestTokenCannotCreateASecondNote() {
        store.clock = { now }
        val first = store.createOrResume("token-a", existing::contains) { "note-1".also(existing::add) }
        val again = store.createOrResume("token-a", existing::contains) { "note-2".also(existing::add) }
        assertEquals("note-1", first.noteId)
        assertEquals("note-1", again.noteId)
        assertTrue(again.reused)
        assertEquals(1, existing.size)
    }

    @Test
    fun oneCompletedLaunchDoesNotSwallowTheNextUserInitiatedLaunch() {
        store.clock = { now }
        val first = store.createOrResume("first", existing::contains) { "note-1".also(existing::add) }
        now += 500
        val second = store.createOrResume("second", existing::contains) { "note-2".also(existing::add) }
        assertEquals("note-1", first.noteId)
        assertEquals("note-2", second.noteId)
        assertFalse(second.reused)
    }

    @Test
    fun aDeletedNoteIsNeverReusedAsTheTarget() {
        store.clock = { now }
        val first = store.createOrResume("first", existing::contains) { "note-1".also(existing::add) }
        existing.remove(first.noteId)
        val retry = store.createOrResume("first", existing::contains) { "note-2".also(existing::add) }
        assertEquals("note-2", retry.noteId)
        assertFalse(retry.reused)
    }

    @Test
    fun pendingLoginIntentExpiresAndCanBeCleared() {
        store.clock = { now }
        store.markPendingLogin("token-a")
        assertEquals("token-a", store.pendingLoginToken())
        store.clearPendingLogin("other")
        assertEquals("token-a", store.pendingLoginToken())
        store.clearPendingLogin("token-a")
        assertNull(store.pendingLoginToken())
        store.markPendingLogin("token-b")
        now += ExternalNoteCreationStore.PENDING_LOGIN_TTL_MILLIS + 1
        assertNull(store.pendingLoginToken())
    }
}
