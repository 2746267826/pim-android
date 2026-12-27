package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class NoteWorkspacePreferencesTest {
    private val preferences = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("workspace-test-" + UUID.randomUUID(), Context.MODE_PRIVATE)
    private val store = NoteWorkspacePreferenceStore(preferences)
    private val ownerA = "11111111-1111-4111-8111-111111111111"
    private val ownerB = "22222222-2222-4222-8222-222222222222"
    private val bindingA = BoundUploadSession("https://pim.example", ownerA)

    @Test
    fun preferenceIsIsolatedByServerAccountAndDevice() {
        val saved = NoteWorkspacePreference(
            sidebarExpanded = false,
            sidebarWidthDp = 372f,
            sidebarMode = NoteWorkspaceSidebarMode.Materials,
            lastNoteId = "note-a",
            lastFolderId = "folder-a",
        )
        store.save(bindingA, "device-a", saved)

        assertEquals(saved, store.load(bindingA, "device-a"))
        assertNotEquals(saved, store.load(bindingA, "device-b"))
        assertNotEquals(saved, store.load(BoundUploadSession("https://other.example", ownerA), "device-a"))
        assertNotEquals(saved, store.load(BoundUploadSession("https://pim.example", ownerB), "device-a"))
        assertNotEquals(saved, store.load(null, "device-a"))
    }

    @Test
    fun effectiveWidthKeepsEditorReadableAndClampsToAvailableSpace() {
        assertEquals(300f, NoteWorkspaceLayoutPolicy.effectiveWidth(300f, 1200f), 0f)
        assertEquals(450f, NoteWorkspaceLayoutPolicy.effectiveWidth(460f, 1000f), 0f)
        assertEquals(240f, NoteWorkspaceLayoutPolicy.effectiveWidth(160f, 1000f), 0f)
        assertEquals(280f, NoteWorkspaceLayoutPolicy.effectiveWidth(300f, 800f), 0f)
        assertEquals(0f, NoteWorkspaceLayoutPolicy.effectiveWidth(300f, 400f), 0f)
    }
}
