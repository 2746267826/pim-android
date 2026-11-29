package com.pim.app.notes

import org.junit.Assert.assertEquals
import org.junit.Test

class QuickRecordingGateTest {
    @Test
    fun waitsUntilTheTargetNoteIsResumedSelectedLoadedAndSaved() {
        val ready = Params()
        assertEquals(
            QuickRecordingDecision.Wait,
            decision(ready.copy(activityResumed = false)),
        )
        assertEquals(
            QuickRecordingDecision.Wait,
            decision(ready.copy(loaded = false)),
        )
        assertEquals(
            QuickRecordingDecision.Wait,
            decision(ready.copy(savedRevision = 6L)),
        )
        assertEquals(QuickRecordingDecision.Start, decision(ready))
    }

    @Test
    fun switchingToAnotherNoteCancelsThePendingQuickRecordingRequest() {
        assertEquals(
            QuickRecordingDecision.TargetChanged,
            decision(Params(selectedId = "another-note")),
        )
    }

    @Test
    fun anExistingOrStartingRecordingIsNotInterruptedByTheQuickEntry() {
        assertEquals(
            QuickRecordingDecision.AlreadyRecording,
            decision(Params(recordingActive = true)),
        )
        assertEquals(
            QuickRecordingDecision.AlreadyRecording,
            decision(Params(recordingPreparing = true)),
        )
    }

    @Test
    fun missingOrUnsavedNotesFailInsteadOfWaitingForever() {
        assertEquals(
            QuickRecordingDecision.NoteUnavailable,
            decision(Params(noteRevision = null, savedRevision = null)),
        )
        assertEquals(
            QuickRecordingDecision.SaveFailed,
            decision(Params(saveFailed = true)),
        )
    }

    private fun decision(params: Params) = quickRecordingDecision(
        activityResumed = params.activityResumed,
        selectedId = params.selectedId,
        targetId = "note-1",
        loaded = params.loaded,
        noteRevision = params.noteRevision,
        savedRevision = params.savedRevision,
        recordingActive = params.recordingActive,
        recordingPreparing = params.recordingPreparing,
        saveFailed = params.saveFailed,
    )

    private data class Params(
        val activityResumed: Boolean = true,
        val selectedId: String? = "note-1",
        val loaded: Boolean = true,
        val noteRevision: Long? = 7L,
        val savedRevision: Long? = 7L,
        val recordingActive: Boolean = false,
        val recordingPreparing: Boolean = false,
        val saveFailed: Boolean = false,
    )

}
