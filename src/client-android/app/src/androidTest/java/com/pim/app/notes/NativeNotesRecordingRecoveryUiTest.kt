package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

class NativeNotesRecordingRecoveryUiTest {
    private val compose = createAndroidComposeRule<NativeNotesActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(NoteWorkspacePreferenceResetRule()).around(compose)
    private val model get() = compose.activity.model
    private var syntheticSession: String? = null

    @After fun finishSyntheticRecordingOnly() {
        val id = syntheticSession ?: return
        if (model.recordings.state.value.session?.id == id && model.recordings.state.value.active) {
            compose.runOnUiThread { model.recordings.finish() }
            compose.waitUntil(5_000) { !model.recordings.state.value.active }
        }
    }

    @Test fun interruptedRecordingShowsOnNormalLibraryRowAndReopensTheSameNoteAndSession() {
        compose.waitUntil(15_000) {
            model.notes.state.value.loaded && model.materials.state.value.loaded
        }
        model.recordings.state.value.session?.takeIf { it.active }?.let {
            compose.runOnUiThread { model.recordings.finish() }
            compose.waitUntil(5_000) { !model.recordings.state.value.active }
        }

        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { model.selectedId.value != null }
        val noteId = checkNotNull(model.selectedId.value)
        compose.waitUntil(10_000) {
            val note = model.notes.state.value.documents[noteId]
            note != null && model.notes.state.value.savedRevisions[noteId] == note.revision
        }

        compose.runOnUiThread { model.recordings.start(noteId) }
        compose.waitUntil(5_000) {
            model.recordings.state.value.session?.noteId == noteId && model.recordings.state.value.active
        }
        val sessionId = checkNotNull(model.recordings.state.value.session).id
        syntheticSession = sessionId
        compose.runOnUiThread {
            model.recordings.append(ShortArray(RecordingPolicy.SAMPLE_RATE) { 1 }, RecordingPolicy.SAMPLE_RATE)
            model.recordings.finish(RecordingProblem.Input)
        }
        compose.waitUntil(5_000) {
            model.recordings.state.value.archives.any { it.session?.id == sessionId }
        }

        compose.onNodeWithContentDescription("返回记录列表").performClick()
        compose.waitUntil(5_000) { model.selectedId.value == null }
        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("note-open-$noteId"))
        compose.onNodeWithTag("note-open-$noteId")
            .assertIsDisplayed()
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithTag("note-interrupted-recording-$noteId", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextContains("录音已中断", substring = true)

        compose.onNodeWithTag("note-open-$noteId").performClick()
        compose.waitUntil(5_000) { model.selectedId.value == noteId }
        val recovered = model.recordings.state.value.archives
            .mapNotNull { it.session }
            .single { it.id == sessionId }
        assertEquals(noteId, recovered.noteId)
        assertEquals(RecordingPhase.Interrupted, recovered.phase)
        compose.onNodeWithTag("note-interrupted-recording").assertIsDisplayed()

        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithText("本篇录音").performClick()
        compose.onNodeWithTag("note-recording-status-$sessionId")
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithTag("note-continue-interrupted-recording-sheet").assertIsDisplayed()
    }
}
