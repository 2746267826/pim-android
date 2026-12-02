package com.pim.app.notes

import com.pim.app.recording.RecordingArchive
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteRecordingRecoveryTest {
    @Test fun interruptedArchiveKeepsTheOwningNoteAndLatestSessionIdentity() {
        val note = id(1)
        val other = id(2)
        val older = interrupted(id(3), note, createdAtMillis = 10)
        val damaged = interrupted(id(4), note, createdAtMillis = 20)
            .copy(problem = RecordingProblem.Damaged)
        val latest = interrupted(id(5), note, createdAtMillis = 30)
        val otherNote = interrupted(id(6), other, createdAtMillis = 40)
        val state = RecordingState(
            initialized = true,
            archives = listOf(older, damaged, latest, otherNote).map {
                RecordingArchive(it.id, it, damaged = it.problem == RecordingProblem.Damaged)
            },
        )

        val marker = interruptedRecordingForNote(note, state)
        assertEquals(latest.id, marker?.id)
        assertEquals(note, marker?.noteId)
        assertEquals(setOf(note, other), interruptedRecordingsByNote(state).keys)
        assertEquals(otherNote.id, interruptedRecordingForNote(other, state)?.id)
    }

    @Test fun damagedOrCurrentlyActiveSessionDoesNotOfferAnInterruptedEntry() {
        val note = id(11)
        val damaged = interrupted(id(12), note).copy(problem = RecordingProblem.Damaged)
        val damagedOnly = RecordingState(
            initialized = true,
            archives = listOf(RecordingArchive(damaged.id, damaged, damaged = true)),
        )
        assertNull(interruptedRecordingForNote(note, damagedOnly))

        val live = RecordingSession(
            id = id(13),
            createdAtMillis = 2,
            phase = RecordingPhase.Recording,
            chunks = listOf(RecordingChunk(1, 1, 16_000)),
            noteId = note,
        )
        val archived = interrupted(id(14), note)
        val withLive = RecordingState(
            initialized = true,
            session = live,
            archives = listOf(RecordingArchive(archived.id, archived)),
        )
        assertNull(interruptedRecordingForNote(note, withLive))
        assertTrue(interruptedRecordingsByNote(withLive).isEmpty())
    }

    @Test fun unattributedInterruptionIsNeverGuessedOntoANote() {
        val state = RecordingState(
            initialized = true,
            archives = listOf(RecordingArchive(id(21), interrupted(id(21), noteId = null))),
        )
        assertEquals(emptyMap<String, RecordingSession>(), interruptedRecordingsByNote(state))
    }

    private fun interrupted(
        sessionId: String,
        noteId: String?,
        createdAtMillis: Long = 1,
        problem: RecordingProblem = RecordingProblem.ProcessEnded,
    ) = RecordingSession(
        id = sessionId,
        createdAtMillis = createdAtMillis,
        phase = RecordingPhase.Interrupted,
        chunks = listOf(RecordingChunk(1, 1, 16_000)),
        problem = problem,
        noteId = noteId,
    )

    private fun id(value: Int): String = "00000000-0000-4000-8000-%012d".format(value)
}
