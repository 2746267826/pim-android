package com.pim.app.recording

internal enum class RecordingRequestPhase {
    AwaitingPermission,
    AwaitingDocument,
}

internal data class PendingRecordingRequest(
    val noteId: String,
    val phase: RecordingRequestPhase,
    val sessionId: String? = null,
)

internal class RecordingRequestGate {
    private var pendingValue: PendingRecordingRequest? = null

    @Synchronized
    fun begin(noteId: String, sessionId: String? = null): Boolean {
        if (pendingValue != null) return false
        pendingValue = PendingRecordingRequest(noteId, RecordingRequestPhase.AwaitingPermission, sessionId)
        return true
    }

    /**
     * The activity result callback may be delivered again after recreation. Keep the same
     * note in the document-waiting phase instead of dropping it or starting a different note.
     */
    @Synchronized
    fun onPermissionResult(): PendingRecordingRequest? {
        val pending = pendingValue ?: return null
        if (pending.phase == RecordingRequestPhase.AwaitingPermission) {
            pendingValue = pending.copy(phase = RecordingRequestPhase.AwaitingDocument)
        }
        return pendingValue
    }

    /**
     * A permission dialog may not survive process death, so its activity result can be missing
     * for the recreated activity. Claim the restored wait once and move it to the document phase;
     * duplicate claims or late callbacks then keep the same request instead of starting it twice.
     */
    @Synchronized
    fun claimRestoredPermissionWait(): PendingRecordingRequest? {
        val pending = pendingValue ?: return null
        if (pending.phase != RecordingRequestPhase.AwaitingPermission) return null
        pendingValue = pending.copy(phase = RecordingRequestPhase.AwaitingDocument)
        return pendingValue
    }

    @Synchronized
    fun complete(noteId: String): Boolean {
        if (pendingValue?.noteId != noteId) return false
        pendingValue = null
        return true
    }

    @Synchronized
    fun restore(request: PendingRecordingRequest) {
        pendingValue = request
    }

    @Synchronized
    fun cancel() {
        pendingValue = null
    }

    @Synchronized
    fun pending(): PendingRecordingRequest? = pendingValue
}
