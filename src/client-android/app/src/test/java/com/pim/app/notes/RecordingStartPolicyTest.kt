package com.pim.app.notes

import com.pim.app.recording.RecordingPermissions
import com.pim.app.recording.RecordingRequestGate
import com.pim.app.recording.RecordingRequestPhase
import com.pim.app.recording.PendingRecordingRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingStartPolicyTest {
    private val ready = RecordingPermissions()

    @Test fun permissionCallbackWaitsForAsyncDocumentInitializationInsteadOfSilentlyDropping() {
        assertEquals(
            RecordingStartDecision.WaitForDocument,
            decide(notesLoaded = false, documentLoaded = false),
        )
        assertEquals(
            RecordingStartDecision.WaitForDocument,
            decide(notesLoaded = false, documentLoaded = false, noteSaved = false),
        )
    }

    @Test fun permissionReturnOnlyAsksForConfirmationOnceOnTheRequestedNote() {
        val gate = RecordingRequestGate()
        gate.begin("note-a")
        gate.onPermissionResult()

        val decision = decide() as RecordingStartDecision.Confirm
        assertEquals("note-a", decision.noteId)
        assertTrue(decision.message.contains("再点「开始录音」"))
        assertTrue(gate.complete("note-a"))
        assertNull(gate.pending())
        assertNull(gate.onPermissionResult())
    }

    @Test fun returningFromSystemSettingsRechecksReadinessButCannotStartWithoutANewTap() {
        val gate = RecordingRequestGate()
        gate.restore(PendingRecordingRequest("note-a", RecordingRequestPhase.AwaitingDocument))

        val decision = decide()

        assertEquals(RecordingStartDecision.Confirm("note-a"), decision)
        assertEquals(RecordingRequestPhase.AwaitingDocument, gate.pending()?.phase)
        assertTrue("the activity must consume this confirmation only after a new recording tap", gate.complete("note-a"))
        assertNull(gate.pending())
    }

    @Test fun restoredDocumentWaitKeepsTheSameNoteUntilTheDecisionCompletes() {
        val gate = RecordingRequestGate()
        gate.restore(PendingRecordingRequest("note-a", RecordingRequestPhase.AwaitingDocument))

        assertEquals(RecordingStartDecision.WaitForDocument, decide(notesLoaded = false, documentLoaded = false))
        assertEquals("note-a", gate.pending()?.noteId)
        assertEquals(RecordingStartDecision.Confirm("note-a"), decide())
        assertTrue(gate.complete("note-a"))
    }

    @Test fun anotherSelectedNoteNeverStartsTheRestoredRequest() {
        val decision = decide(selectedNoteId = "note-b")
        assertTrue(decision is RecordingStartDecision.Stop)
        assertEquals("已切换到其他笔记，未开始此前请求的录音。", (decision as RecordingStartDecision.Stop).message)
    }

    @Test fun missingSelectionWaitsForAsyncInitializationBeforeJudgingOwnership() {
        assertEquals(
            RecordingStartDecision.WaitForDocument,
            decide(selectedNoteId = null, notesLoaded = false, documentLoaded = false),
        )
        assertTrue(
            decide(selectedNoteId = null, notesLoaded = true, documentLoaded = false)
                is RecordingStartDecision.Stop
        )
    }

    @Test fun loadedButMissingDocumentStopsWithVisibleMessage() {
        val decision = decide(documentLoaded = false)
        assertTrue(decision is RecordingStartDecision.Stop)
    }

    @Test fun failedInitializationDoesNotLeaveAnInvisiblePendingRequest() {
        val decision = decide(notesLoaded = false, notesLoadFailed = true, documentLoaded = false)
        assertTrue(decision is RecordingStartDecision.Stop)
    }

    @Test fun unsavedBusyOrStillUnauthorizedNoteDoesNotStart() {
        assertTrue(decide(noteSaved = false) is RecordingStartDecision.Stop)
        assertTrue(decide(recordingBusy = true) is RecordingStartDecision.Stop)
        assertTrue(
            decide(permissions = RecordingPermissions(microphoneGranted = false)) is RecordingStartDecision.Stop
        )
    }

    @Test fun continuationTargetSurvivesTheDocumentWaitWithoutBecomingANewRecording() {
        assertEquals(
            RecordingStartDecision.Confirm("note-a", "session-a"),
            decide(requestedSessionId = "session-a", recordingsLoaded = true),
        )
        assertEquals(
            RecordingStartDecision.WaitForDocument,
            decide(requestedSessionId = "session-a", recordingsLoaded = false),
        )
    }

    private fun decide(
        requestedNoteId: String = "note-a",
        selectedNoteId: String? = requestedNoteId,
        notesLoaded: Boolean = true,
        notesLoadFailed: Boolean = false,
        documentLoaded: Boolean = true,
        noteSaved: Boolean = true,
        recordingBusy: Boolean = false,
        permissions: RecordingPermissions = ready,
        requestedSessionId: String? = null,
        recordingsLoaded: Boolean = true,
    ) = RecordingStartPolicy.decide(
        requestedNoteId = requestedNoteId,
        selectedNoteId = selectedNoteId,
        notesLoaded = notesLoaded,
        notesLoadFailed = notesLoadFailed,
        documentLoaded = documentLoaded,
        noteSaved = noteSaved,
        recordingBusy = recordingBusy,
        permissions = permissions,
        requestedSessionId = requestedSessionId,
        recordingsLoaded = recordingsLoaded,
    )
}
