package com.pim.app.notes

import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NoteMaterialCleanupPolicyTest {
    @Test
    fun onlyUploadedAndConflictReceiptsAuthorizeCleanup() {
        assertEquals(NoteMaterialCleanupAuthorization.Authorized, cleanupAuthorization(job(NoteUploadPhase.Uploaded, "Uploaded")))
        assertEquals(NoteMaterialCleanupAuthorization.Authorized, cleanupAuthorization(job(NoteUploadPhase.Conflict, "Conflict")))
        assertEquals(NoteMaterialCleanupAuthorization.Blocked, cleanupAuthorization(job(NoteUploadPhase.Uploading, "Uploading")))
        assertEquals(NoteMaterialCleanupAuthorization.Blocked, cleanupAuthorization(job(NoteUploadPhase.Uploaded, "Unknown")))
    }

    @Test
    fun sharedReferenceBlocksOnlyTheReferencedBlob() {
        assertNotNull(sharedBlobProtection("a", setOf("a")))
        assertNull(sharedBlobProtection("b", setOf("a")))
    }

    @Test
    fun deletionFailureKeepsSpecificReasonForDurableRetry() {
        assertEquals("permission denied", cleanupRetryReason(IllegalStateException("permission denied")))
        assertEquals("IOException", cleanupRetryReason(java.io.IOException()))
    }

    @Test
    fun processUsePinProtectsMaterialUntilReleased() {
        val pin = NoteMaterialUseRegistry.pin("version", "*")
        try {
            assertNotNull(NoteMaterialUseRegistry.reason("version", "recordings/audio"))
        } finally {
            pin.close()
        }
        assertNull(NoteMaterialUseRegistry.reason("version", "recordings/audio"))
    }

    private fun job(phase: NoteUploadPhase, receiptPhase: String): NoteUploadJob {
        val id = UUID.randomUUID().toString()
        return NoteUploadJob(
            id = id,
            versionId = id,
            noteId = UUID.randomUUID().toString(),
            revision = 1,
            serverIdentity = "https://pim.example.test",
            ownerId = "owner",
            ownerName = "owner",
            inputSha256 = "a".repeat(64),
            manifestSha256 = "b".repeat(64),
            baseVersionId = null,
            createdAtMillis = 1,
            phase = phase,
            totalBytes = 0,
            serverUpload = NoteMaterialUploadDto(
                createdAt = "2026-12-24T00:00:00Z",
                expiresAt = "2026-12-31T00:00:00Z",
                files = emptyList(),
                hasConflict = receiptPhase == "Conflict",
                isCurrent = receiptPhase == "Uploaded",
                limits = NoteMaterialUploadLimitsDto(1, 1, 1, 1, 1, 1, 1, 1),
                noteId = UUID.randomUUID().toString(),
                phase = receiptPhase,
                versionId = id,
            ),
        )
    }
}
