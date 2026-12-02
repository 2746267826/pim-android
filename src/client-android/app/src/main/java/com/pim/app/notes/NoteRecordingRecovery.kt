package com.pim.app.notes

import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState

/**
 * C22 keeps recovery scoped to identities that already exist on this device: the recovered
 * session still names its original local note, and the library row must lead back to that note
 * instead of creating or selecting another one.
 */
internal fun interruptedRecordingsByNote(recording: RecordingState): Map<String, RecordingSession> {
    val activeNoteIds = listOfNotNull(recording.session?.takeIf { it.active }?.noteId).toSet()
    return (recording.archives.mapNotNull { it.session } + listOfNotNull(recording.session))
        .asSequence()
        .filter { session ->
            val noteId = session.noteId ?: return@filter false
            noteId !in activeNoteIds &&
                session.phase == RecordingPhase.Interrupted &&
                session.canContinue
        }
        .groupBy { checkNotNull(it.noteId) }
        .mapValues { (_, sessions) -> sessions.maxBy { it.createdAtMillis } }
}

/** The newest recoverable interruption owned by [noteId], if any. */
internal fun interruptedRecordingForNote(noteId: String, recording: RecordingState): RecordingSession? =
    interruptedRecordingsByNote(recording)[noteId]
