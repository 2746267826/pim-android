package com.pim.app.notes

import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteReadingUpdateGuardTest {
    private val noteId = "11111111-1111-4111-8111-111111111111"
    private val binding = BoundUploadSession(
        "https://pim.example",
        "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    )
    private val syncedVersion = "22222222-2222-4222-8222-222222222222"

    @Test
    fun historicalFailuresBelowTheCleanBaselineDoNotBlockReading() {
        val oldFailure = job(revision = 2, phase = NoteUploadPhase.Failed)
        val oldConflict = job(revision = 1, phase = NoteUploadPhase.Conflict, conflict = true)

        assertFalse(
            noteHasBlockingReadingUpload(
                listOf(oldFailure, oldConflict),
                emptySet(),
                noteId,
                baseline = 5,
                binding,
                syncedVersion,
            ),
        )
    }

    @Test
    fun theExactSyncedVersionIsHistoryEvenWhenItsLastJobFailed() {
        val sameVersion = job(
            revision = 5,
            phase = NoteUploadPhase.Failed,
            versionId = syncedVersion,
        )

        assertFalse(
            noteHasBlockingReadingUpload(
                listOf(sameVersion),
                emptySet(),
                noteId,
                baseline = 5,
                binding,
                syncedVersion,
            ),
        )
    }

    @Test
    fun aSameRevisionConflictAlreadySupersededByTheCurrentVersionIsHistory() {
        val oldConflict = job(
            revision = 5,
            phase = NoteUploadPhase.Conflict,
            conflict = true,
            currentConflict = false,
        )

        assertFalse(
            noteHasBlockingReadingUpload(
                listOf(oldConflict),
                emptySet(),
                noteId,
                baseline = 5,
                binding,
                syncedVersion,
            ),
        )
    }

    @Test
    fun aCurrentConflictOrUnpublishedJobStillBlocks() {
        assertTrue(
            noteHasBlockingReadingUpload(
                listOf(job(
                    revision = 5,
                    phase = NoteUploadPhase.Conflict,
                    conflict = true,
                    currentConflict = true,
                )),
                emptySet(),
                noteId,
                baseline = 5,
                binding,
                syncedVersion,
            ),
        )
        assertTrue(
            noteHasBlockingReadingUpload(
                listOf(job(revision = 6, phase = NoteUploadPhase.Queued)),
                emptySet(),
                noteId,
                baseline = 5,
                binding,
                syncedVersion,
            ),
        )
    }

    @Test
    fun aPublishedJobAboveALowerCurrentRevisionIsNotAPendingDraft() {
        val published = job(revision = 6, phase = NoteUploadPhase.Uploaded)

        assertFalse(
            noteHasBlockingReadingUpload(
                listOf(published),
                emptySet(),
                noteId,
                baseline = 3,
                binding,
                syncedVersion,
            ),
        )
    }

    @Test
    fun anActiveOldJobAndAnotherAccountNeverDescribeThisReadingCopy() {
        val old = job(revision = 1, phase = NoteUploadPhase.Uploading)
        assertTrue(
            noteHasBlockingReadingUpload(
                listOf(old),
                setOf(old.id),
                noteId,
                baseline = 5,
                binding,
                syncedVersion,
            ),
        )

        val otherOwner = job(
            revision = 5,
            phase = NoteUploadPhase.Conflict,
            conflict = true,
            ownerId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        )
        assertFalse(
            noteHasBlockingReadingUpload(
                listOf(otherOwner),
                emptySet(),
                noteId,
                baseline = 5,
                binding,
                syncedVersion,
            ),
        )
    }

    private fun job(
        revision: Long,
        phase: NoteUploadPhase,
        versionId: String = newNoteId(),
        conflict: Boolean = false,
        currentConflict: Boolean = false,
        ownerId: String = binding.ownerId,
    ) = NoteUploadJob(
        id = newNoteId(),
        versionId = versionId,
        noteId = noteId,
        revision = revision,
        serverIdentity = binding.serverIdentity,
        ownerId = ownerId,
        ownerName = "qa",
        inputSha256 = "0".repeat(64),
        manifestSha256 = "1".repeat(64),
        baseVersionId = null,
        createdAtMillis = revision,
        phase = phase,
        totalBytes = 1,
        serverUpload = if (conflict) conflictReceipt(currentConflict) else null,
    )

    private fun conflictReceipt(isCurrent: Boolean) = com.pim.core.contract.NoteMaterialUploadDto(
        createdAt = "2026-12-01T00:00:00Z",
        expiresAt = "2099-01-01T00:00:00Z",
        files = emptyList(),
        hasConflict = true,
        isCurrent = isCurrent,
        limits = com.pim.core.contract.NoteMaterialUploadLimitsDto(
            2048, 1_000_000, 10, Long.MAX_VALUE, 64 * 1024 * 1024, 10, 5 * 1024 * 1024, 24,
        ),
        noteId = noteId,
        phase = "Conflict",
        versionId = newNoteId(),
    )
}
