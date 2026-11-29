package com.pim.app.notes

internal enum class QuickRecordingDecision {
    Wait,
    Start,
    AlreadyRecording,
    TargetChanged,
    NoteUnavailable,
    SaveFailed,
}

/**
 * A system quick-entry may request recording before the target note is selected, loaded, or
 * durably saved. Starting early would record into the wrong note or lose the first edit, so the
 * editor waits for every gate to settle before invoking the normal record action. A note that
 * cannot be saved (or the local library cannot be read) must fail visibly instead of waiting
 * forever for a revision that will never arrive.
 */
internal fun quickRecordingDecision(
    activityResumed: Boolean,
    selectedId: String?,
    targetId: String,
    loaded: Boolean,
    noteRevision: Long?,
    savedRevision: Long?,
    recordingActive: Boolean,
    recordingPreparing: Boolean,
    saveFailed: Boolean = false,
): QuickRecordingDecision {
    if (recordingActive || recordingPreparing) {
        return QuickRecordingDecision.AlreadyRecording
    }
    if (saveFailed) {
        return QuickRecordingDecision.SaveFailed
    }
    if (selectedId != null && selectedId != targetId) {
        return QuickRecordingDecision.TargetChanged
    }
    if (loaded && noteRevision == null) {
        return QuickRecordingDecision.NoteUnavailable
    }
    if (!activityResumed ||
        selectedId != targetId ||
        !loaded ||
        savedRevision != noteRevision
    ) {
        return QuickRecordingDecision.Wait
    }
    return QuickRecordingDecision.Start
}
