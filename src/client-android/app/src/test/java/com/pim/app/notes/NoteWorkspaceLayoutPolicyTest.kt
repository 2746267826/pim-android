package com.pim.app.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteWorkspaceLayoutPolicyTest {
    @Test
    fun defaultWideWorkspaceLeavesRoomForTheEditor() {
        val sidebarWidth = noteWorkspaceSidebarWidth(workspaceWidthDp = 1200f, fraction = 0.28f)

        assertEquals(336f, sidebarWidth, 0.01f)
        assertTrue(1200f - sidebarWidth >= NativeNoteWorkspacePreferences.MINIMUM_EDITOR_WIDTH_DP)
    }

    @Test
    fun narrowWorkspaceUsesTheAvailableSidebarBounds() {
        val sidebarWidth = noteWorkspaceSidebarWidth(workspaceWidthDp = 1000f, fraction = 0.45f)

        assertEquals(NativeNoteWorkspacePreferences.MAXIMUM_SIDEBAR_WIDTH_DP, sidebarWidth, 0.01f)
        assertTrue(1000f - sidebarWidth >= NativeNoteWorkspacePreferences.MINIMUM_EDITOR_WIDTH_DP)
    }

    @Test
    fun requestedFractionIsClampedAndSmallWorkspacesKeepTheEditorReadable() {
        val smallestPermittedWidth = noteWorkspaceSidebarWidth(workspaceWidthDp = 700f, fraction = 0f)
        val largestPermittedWidth = noteWorkspaceSidebarWidth(workspaceWidthDp = 1400f, fraction = 1f)

        assertEquals(NativeNoteWorkspacePreferences.MINIMUM_SIDEBAR_WIDTH_DP, smallestPermittedWidth, 0.01f)
        assertEquals(NativeNoteWorkspacePreferences.MAXIMUM_SIDEBAR_WIDTH_DP, largestPermittedWidth, 0.01f)
        assertTrue(700f - smallestPermittedWidth >= NativeNoteWorkspacePreferences.MINIMUM_EDITOR_WIDTH_DP)
    }
}
