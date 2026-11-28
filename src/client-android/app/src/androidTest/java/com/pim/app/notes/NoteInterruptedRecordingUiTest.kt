package com.pim.app.notes

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPermissions
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteInterruptedRecordingUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun noteScreenProvidesAnExplicitContinueEntryThatKeepsTheSessionIdentity() {
        val document = NoteDocument.create().withTitle("访谈原稿")
        val session = interrupted(document.id)
        var continued: RecordingSession? = null
        compose.setContent {
            PimTheme {
                NativeNotesScreen(
                    state = NotesState(
                        loaded = true,
                        entries = listOf(NoteEntry(document.id, document.title)),
                        documents = mapOf(document.id to document),
                        savedRevisions = mapOf(document.id to document.revision),
                    ),
                    selectedId = document.id,
                    recording = RecordingState(session = session),
                    busy = false,
                    message = null,
                    playing = null,
                    recordingPermissions = RecordingPermissions(),
                    materials = NoteMaterialsState(loaded = true),
                    onCreate = {},
                    onOpen = {},
                    readDocument = { document },
                    onProblem = {},
                    onChange = { _, _ -> },
                    onRetry = {},
                    photoFile = { _, _ -> error("No photo") },
                    onInsertPhoto = { _, _, _ -> },
                    onRecord = {},
                    onPauseResume = {},
                    onFinish = {},
                    onPlay = { _, _ -> },
                    onExport = {},
                    onRetryMaterial = {},
                    onExportMaterial = {},
                    onContinueRecording = { continued = it },
                )
            }
        }

        compose.onNodeWithTag("note-interrupted-recording").assertIsDisplayed()
        compose.onNodeWithTag("note-continue-interrupted-recording-alert")
            .assertIsDisplayed()
            .performClick()
        compose.waitUntil(5_000) { continued != null }
        assertEquals(session.id, continued?.id)
        assertEquals(document.id, continued?.noteId)
    }

    @Test fun recordingsSheetHidesContinueForDamagedAudioAndShowsItForRecoverableInterruption() {
        val noteId = "00000000-0000-4000-8000-000000000012"
        val recoverable = interrupted(noteId, id = "00000000-0000-4000-8000-000000000013")
        val damaged = interrupted(noteId, id = "00000000-0000-4000-8000-000000000014")
            .copy(problem = RecordingProblem.Damaged)
        var continued: RecordingSession? = null
        compose.setContent {
            PimTheme {
                NoteRecordingsSheet(
                    sessions = listOf(recoverable, damaged),
                    recording = RecordingState(),
                    playing = null,
                    onDismiss = {},
                    onPlay = { _, _ -> },
                    onPauseResume = {},
                    onStop = {},
                    onContinueInterrupted = { continued = it },
                )
            }
        }

        compose.onNodeWithTag("note-continue-interrupted-recording-sheet")
            .assertIsDisplayed()
            .assertTextContains("内部第 2 段", substring = true)
            .performClick()
        assertEquals(recoverable.id, continued?.id)
        compose.onAllNodesWithTag("note-continue-interrupted-recording-sheet").assertCountEquals(1)
        compose.onNodeWithText("仍归为录音 1", substring = true).assertIsDisplayed()
    }

    private fun interrupted(noteId: String, id: String = "00000000-0000-4000-8000-000000000010") = RecordingSession(
        id = id,
        createdAtMillis = 1,
        phase = RecordingPhase.Interrupted,
        chunks = listOf(RecordingChunk(1, 1, 16_000)),
        problem = RecordingProblem.Input,
        noteId = noteId,
    )
}
