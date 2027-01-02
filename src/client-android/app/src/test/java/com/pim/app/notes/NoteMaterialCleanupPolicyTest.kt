package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.app.recording.RecordingArchive
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteMaterialCleanupPolicyTest {
    @get:Rule val temp = TemporaryFolder()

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

    @Test
    fun playbackPinProtectsEveryChunkOfItsRecordingUntilPlaybackEnds() {
        val pin = NoteMaterialUseRegistry.pinRecording("recording-1")
        try {
            assertNotNull(NoteMaterialUseRegistry.reason("version", "recordings/recording-1/s0001-c000001.wav"))
        } finally {
            pin.close()
        }
        assertNull(NoteMaterialUseRegistry.reason("version", "recordings/recording-1/s0001-c000001.wav"))
    }

    @Test
    fun completedCleanupLedgerIsTerminalAfterItsMaterialDirectoryWasRemoved() {
        val store = NoteMaterialCleanupStore.at(temp.root)
        val versionId = "11111111-1111-4111-8111-111111111111"
        store.upsert(
            NoteMaterialCleanupRecord(
                noteId = UUID.randomUUID().toString(),
                versionId = versionId,
                path = "document.md",
                sha256 = "a".repeat(64),
                sizeBytes = 1,
                status = NoteMaterialCleanupStatus.Completed,
                stage = NoteMaterialCleanupStage.Completed,
            ),
        )
        assertTrue(store.isCompleted(versionId))
        assertFalse(shouldScheduleNoteMaterialCleanup(job(NoteUploadPhase.Uploaded, "Uploaded").copy(versionId = versionId), store))
        assertTrue(shouldScheduleNoteMaterialCleanup(job(NoteUploadPhase.Uploaded, "Uploaded"), store))
    }

    @Test
    fun archiveScanReportsUnknownRootSeparatelyFromAnUnavailableRecording() {
        val unreadableRoot = com.pim.app.recording.RecordingFileStore.ArchiveScan(
            archives = emptyList(), retainIds = null, complete = false,
        )
        val unreadableManifest = com.pim.app.recording.RecordingFileStore.ArchiveScan(
            archives = listOf(RecordingArchive("recording-1", null, unavailable = true)),
            retainIds = setOf("recording-1"), complete = false,
        )

        assertNull(unreadableRoot.retainIds)
        assertEquals(setOf("recording-1"), unreadableManifest.retainIds)
        assertEquals(
            setOf("recording-1"),
            unreadableManifest.archives.filter { it.unavailable }.map { it.id }.toSet(),
        )
    }

    @Test
    fun interruptedProcessEndedRecordingMatchesMaterializableCleanupBoundary() {
        val session = RecordingSession(
            id = "recording-1",
            createdAtMillis = 1,
            phase = RecordingPhase.Interrupted,
            chunks = listOf(com.pim.app.recording.RecordingChunk(1, 1, 320)),
            problem = RecordingProblem.ProcessEnded,
            finalSavePending = false,
        )
        assertTrue(recordingCanBeCleaned(session))
        assertFalse(recordingCanBeCleaned(session.copy(finalSavePending = true)))
        assertFalse(recordingCanBeCleaned(session.copy(problem = RecordingProblem.Storage)))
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
