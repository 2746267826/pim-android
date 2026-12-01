package com.pim.app.notes

import com.pim.app.recording.RecordingMaterialPlan
import com.pim.app.recording.RecordingRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Records the first material save of a stopped recording without freezing a whole-note
 * material version. A durable recording marker makes the operation idempotent, so the later
 * whole-note finish can group the same session without advancing the edit clock again.
 */
internal suspend fun recordFirstRecordingMaterialSave(
    noteId: String,
    sessionId: String,
    notes: NoteRepository,
    recordings: RecordingRepository,
    frozenRecordingIds: suspend (String) -> Set<String>,
): Boolean = withContext(Dispatchers.IO) {
    val savedIds = frozenRecordingIds(noteId) + recordings.materialSavedSessionIds(noteId)
    val session = recordings.materialSession(noteId, sessionId)?.takeIf { it.id !in savedIds }
        ?: return@withContext false
    notes.updateMaterialSave(noteId, advanceEditClock = true) { it }
    notes.checkpoint(noteId)
    recordings.markMaterialSaved(noteId, session.id)
    true
}

/** Pure decision used by both the stop-recording entry and the whole-note finish entry. */
internal fun firstUnsavedMaterialSession(
    plan: RecordingMaterialPlan,
    savedIds: Set<String>,
) = plan.included.firstOrNull { it.id !in savedIds }
