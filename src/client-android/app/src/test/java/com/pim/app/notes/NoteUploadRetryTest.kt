package com.pim.app.notes

import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteUploadRetryTest {
    @Test fun waitingForNetworkOffersDirectRetryForTheSameDurableJob() {
        val job = job(NoteUploadPhase.WaitingForNetwork)
        val target = NoteUploadTarget(BoundUploadSession(job.serverIdentity, job.ownerId), "Alice")

        val visibility = job.cardVisibility(target, busy = false, showConflictActions = false)

        assertTrue(visibility.allowResume)
        assertTrue(visibility.allowPause)
        assertEquals("立即重试此版本", uploadResumeLabel(job.phase))
        assertEquals("核对此版本并继续", uploadResumeLabel(NoteUploadPhase.Failed))
    }

    @Test fun explicitRetryKeepsJobAndVersionIdentityAndOnlyClearsClientBackoff() {
        val waiting = job(NoteUploadPhase.WaitingForNetwork).copy(
            problem = "网络或结果未确认，将核对同一版本后继续；不将超时算作成功",
            retryNotBeforeMillis = 60_000,
            consecutiveFailures = 3,
            uploadedBytes = 512,
        )

        val queued = waiting.queuedForExplicitRetry()

        assertEquals(NoteUploadPhase.Queued, queued.phase)
        assertEquals(waiting.id, queued.id)
        assertEquals(waiting.versionId, queued.versionId)
        assertEquals(waiting.noteId, queued.noteId)
        assertEquals(waiting.revision, queued.revision)
        assertEquals(waiting.serverIdentity, queued.serverIdentity)
        assertEquals(waiting.ownerId, queued.ownerId)
        assertEquals(waiting.createdAtMillis, queued.createdAtMillis)
        assertEquals(waiting.uploadedBytes, queued.uploadedBytes)
        assertEquals(waiting.totalBytes, queued.totalBytes)
        assertNull(queued.problem)
        assertEquals(waiting.retryNotBeforeMillis, queued.retryNotBeforeMillis)
        assertEquals(0, queued.consecutiveFailures)
    }

    private fun job(phase: NoteUploadPhase) = NoteUploadJob(
        id = newNoteId(),
        versionId = newNoteId(),
        noteId = newNoteId(),
        revision = 2,
        serverIdentity = "https://notes.example.test",
        ownerId = "11111111-1111-4111-8111-111111111111",
        ownerName = "Alice",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = phase,
        totalBytes = 1024,
    )
}
