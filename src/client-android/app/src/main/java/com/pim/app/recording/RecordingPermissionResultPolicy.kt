package com.pim.app.recording

/**
 * C18: a permission dialog result is only a gate transition. It never starts or resumes capture.
 * An empty result represents a cancelled or otherwise incomplete request.
 */
internal enum class RecordingPermissionResultDecision {
    Ignore,
    Reject,
    ContinueToDocument,
}

internal object RecordingPermissionResultPolicy {
    fun decide(
        result: Map<String, Boolean>,
        hasPendingRequest: Boolean,
        permissions: RecordingPermissions,
    ): RecordingPermissionResultDecision = when {
        !hasPendingRequest -> RecordingPermissionResultDecision.Ignore
        result.isEmpty() || result.values.any { !it } -> RecordingPermissionResultDecision.Reject
        !permissions.canStart -> RecordingPermissionResultDecision.Reject
        else -> RecordingPermissionResultDecision.ContinueToDocument
    }
}
