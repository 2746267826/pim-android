package com.pim.app.notes

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteWorkspaceActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<NativeNotesActivity>? = null
    private var displayOverridden = false
    private var workspacePreferencesTouched = false

    @After fun closeScenario() {
        try {
            scenario?.close()
        } finally {
            scenario = null
            if (displayOverridden) {
                shell("wm size reset")
                shell("wm density reset")
                displayOverridden = false
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            }
            if (workspacePreferencesTouched) {
                clearWorkspacePreferences()
                workspacePreferencesTouched = false
            }
        }
    }

    @Test fun compactEntryCreatesEditsAcrossRecreationAndReturnsToTheLibrary() {
        var activity: NativeNotesActivity? = null
        scenario = ActivityScenario.launch(NativeNotesActivity::class.java)
        scenario!!.onActivity { activity = it }
        compose.waitUntil(15_000) { activity?.model?.notes?.state?.value?.loaded == true }
        compose.waitUntil(5_000) { activity?.model?.busy?.value == false }

        compose.waitUntil(5_000) { compose.onAllNodesWithTag("notes-create").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { activity?.model?.selectedId?.value != null }
        val noteId = checkNotNull(activity?.model?.selectedId?.value) {
            "Creating a note from the library did not open an editor"
        }
        compose.waitUntil(5_000) { activity?.model?.selectedId?.value == noteId }
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-list").assertDoesNotExist()
        compose.onNodeWithTag("note-title", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("note-title", useUnmergedTree = true).performTextReplacement("跨重建草稿")
        compose.waitUntil(15_000) {
            val state = activity?.model?.notes?.state?.value
            val document = state?.documents?.get(noteId)
            document?.title == "跨重建草稿" && state.savedRevisions[noteId] == document.revision
        }

        scenario!!.recreate()
        scenario!!.onActivity { activity = it }
        compose.waitForIdle()
        compose.waitUntil(10_000) { activity?.model?.selectedId?.value == noteId }
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains("跨重建草稿", substring = true)

        closeSoftKeyboard()
        compose.onNodeWithContentDescription("返回记录列表").performClick()
        compose.waitUntil(5_000) { activity?.model?.selectedId?.value == null }
        compose.onNodeWithTag("notes-library").assertIsDisplayed()
    }

    @Test fun wideEntryDragsCollapsesAndRestoresTheListAcrossRelaunch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        clearWorkspacePreferences()
        workspacePreferencesTouched = true
        useWideDisplay()

        var activity: NativeNotesActivity? = null
        scenario = ActivityScenario.launch(NativeNotesActivity::class.java)
        scenario!!.onActivity { activity = it }
        compose.waitUntil(15_000) { activity?.model?.notes?.state?.value?.loaded == true }
        compose.waitUntil(5_000) { activity?.model?.busy?.value == false }

        compose.waitUntil(5_000) { compose.onAllNodesWithTag("notes-create").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { activity?.model?.selectedId?.value != null }
        val noteId = checkNotNull(activity?.model?.selectedId?.value) {
            "Creating a note from the tablet library did not open an editor"
        }
        compose.waitUntil(15_000) {
            activity?.model?.selectedId?.value == noteId &&
                compose.onAllNodesWithTag("note-workspace-list").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()

        val before = compose.onNodeWithTag("note-workspace-list").fetchSemanticsNode().boundsInRoot.width
        compose.onNodeWithTag("note-workspace-divider").performTouchInput {
            down(center)
            moveBy(Offset(160f, 0f), 200)
            up()
        }
        compose.waitUntil(5_000) {
            compose.onNodeWithTag("note-workspace-list").fetchSemanticsNode().boundsInRoot.width > before
        }

        compose.onNodeWithTag("note-workspace-list-collapse").performClick()
        compose.onNodeWithTag("note-workspace-list").assertDoesNotExist()
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()

        scenario!!.close()
        scenario = ActivityScenario.launch(
            NativeNotesActivity.intent(context, noteId, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        scenario!!.onActivity { activity = it }
        compose.waitForIdle()
        awaitWorkspaceLoaded(activity)
        compose.waitUntil(15_000) {
            activity?.model?.notes?.state?.value?.loaded == true &&
                activity?.model?.selectedId?.value == noteId
        }
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("note-title", useUnmergedTree = true).assertIsDisplayed()

        compose.onNodeWithTag("note-workspace-list-expand").performClick()
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        val restored = compose.onNodeWithTag("note-workspace-list").fetchSemanticsNode().boundsInRoot.width
        assertTrue("wide list width must survive activity recreation", restored > before)
    }

    @Test fun wideMaterialsRailRemainsReachableAfterCollapseAndRelaunch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        clearWorkspacePreferences()
        workspacePreferencesTouched = true
        useWideDisplay()

        var activity: NativeNotesActivity? = null
        scenario = ActivityScenario.launch(NativeNotesActivity::class.java)
        scenario!!.onActivity { activity = it }
        compose.waitUntil(15_000) { activity?.model?.notes?.state?.value?.loaded == true }
        compose.waitUntil(5_000) { activity?.model?.busy?.value == false }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("notes-create").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { activity?.model?.selectedId?.value != null }
        val noteId = checkNotNull(activity?.model?.selectedId?.value)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("note-workspace-list-collapse").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-workspace-list-collapse").performClick()
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-collapsed-materials").performClick()
        compose.onNodeWithTag("note-materials-rail").assertIsDisplayed()
        compose.onNodeWithTag("note-title", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { assertEquals(noteId, activity?.model?.selectedId?.value) }

        scenario!!.close()
        scenario = ActivityScenario.launch(
            NativeNotesActivity.intent(context, noteId, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        scenario!!.onActivity { activity = it }
        compose.waitForIdle()
        awaitWorkspaceLoaded(activity)
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-collapsed-materials").performClick()
        compose.onNodeWithTag("note-materials-rail").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-list-expand").performClick()
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-materials-tab").assertIsDisplayed()
    }

    @Test fun libraryLaunchedEditorReturnsToTheCallingScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var activity: NativeNotesActivity? = null
        scenario = ActivityScenario.launch(NativeNotesActivity::class.java)
        scenario!!.onActivity { activity = it }
        compose.waitUntil(15_000) { activity?.model?.notes?.state?.value?.loaded == true }
        compose.waitUntil(5_000) { activity?.model?.busy?.value == false }

        var created: String? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            created = activity!!.model.create()
        }
        val noteId = checkNotNull(created)
        compose.waitUntil(5_000) {
            val state = activity?.model?.notes?.state?.value
            val document = state?.documents?.get(noteId)
            document != null && state.savedRevisions[noteId] == document.revision
        }
        scenario!!.close()

        val intent = NativeNotesActivity.intent(context, noteId, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        scenario = ActivityScenario.launch(intent)
        scenario!!.onActivity { activity = it }
        compose.waitForIdle()
        compose.waitUntil(15_000) {
            activity?.model?.notes?.state?.value?.loaded == true &&
                activity?.model?.selectedId?.value == noteId
        }

        compose.onNodeWithContentDescription("返回记录列表").performClick()
        compose.waitUntil(10_000) { scenario?.state == Lifecycle.State.DESTROYED }
        assertEquals(true, scenario?.state == Lifecycle.State.DESTROYED)
    }

    private fun useWideDisplay() {
        shell("wm size 1200x1200")
        displayOverridden = true
        shell("wm density 160")
    }

    private fun clearWorkspacePreferences() {
        InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences(NoteWorkspacePreferenceStore.PREFERENCES, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun awaitWorkspaceLoaded(activity: NativeNotesActivity?) {
        compose.waitUntil(20_000) {
            activity?.model?.notes?.state?.value?.loaded == true &&
                activity?.model?.busy?.value == false &&
                (compose.onAllNodesWithTag("note-workspace-list").fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodesWithTag("note-workspace-editor").fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodesWithTag("note-workspace-collapsed").fetchSemanticsNodes().isNotEmpty())
        }
    }

    private fun shell(command: String) {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
    }
}
