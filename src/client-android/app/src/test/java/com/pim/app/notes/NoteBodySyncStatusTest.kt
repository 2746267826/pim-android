package com.pim.app.notes

import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteBodySyncStatusTest {
    private val server = "https://notes.example.test"
    private val ownerId = "11111111-1111-4111-8111-111111111111"
    private val otherOwnerId = "22222222-2222-4222-8222-222222222222"
    private val noteId = "33333333-3333-4333-8333-333333333333"
    private val otherNoteId = "44444444-4444-4444-8444-444444444444"
    private val target = NoteUploadTarget(BoundUploadSession(server, ownerId), "Alice")

    @Test fun completeCurrentReceiptForTheCurrentRevisionIsSynced() {
        val versionId = newNoteId()
        val job = job(versionId, revision = 2, receipt = receipt(versionId))

        val status = noteBodySyncStatus(listOf(job), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.Synced, status.state)
        assertEquals("正文已同步", status.label)
        assertEquals(NoteUploadNoticeTone.Success, status.tone)
        assertEquals(job.id, status.jobId)
        assertEquals(versionId, status.versionId)
        assertEquals(2, status.revision)
        assertFalse(status.canOpenUploads)
    }

    @Test fun lateOldVersionSuccessCannotCoverNewerLocalRevision() {
        val oldVersionId = newNoteId()
        val oldReceipt = job(oldVersionId, revision = 1, createdAt = 100, receipt = receipt(oldVersionId))

        val status = noteBodySyncStatus(listOf(oldReceipt), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.PendingLocalEdit, status.state)
        assertEquals("正文待同步", status.label)
        assertNull(status.jobId)
        assertTrue(status.detail.orEmpty().contains("r2"))
        assertNotEquals("正文已同步", status.label)
    }

    @Test fun lateOldVersionFailureDoesNotBecomeTheCurrentRetry() {
        val oldFailure = job(
            newNoteId(),
            revision = 1,
            phase = NoteUploadPhase.Failed,
            problem = "旧版网络失败",
        )

        val status = noteBodySyncStatus(listOf(oldFailure), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.PendingLocalEdit, status.state)
        assertNotEquals("同步需重试", status.label)
        assertFalse(status.detail.orEmpty().contains("旧版网络失败"))
        assertNull(status.jobId)
    }

    @Test fun completeReceiptWithoutTheServerCurrentPointerIsNotSynced() {
        val versionId = newNoteId()
        val otherVersionId = newNoteId()
        val job = job(
            versionId,
            revision = 2,
            receipt = receipt(versionId, isCurrent = false, currentVersionId = otherVersionId),
        )

        val status = noteBodySyncStatus(listOf(job), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.NeedsRetry, status.state)
        assertEquals("同步需重试", status.label)
        assertTrue(status.detail.orEmpty().contains("当前指针"))
        assertEquals(job.id, status.jobId)
        assertEquals(versionId, status.versionId)
        assertTrue(status.canRetrySameVersion)
    }

    @Test fun uploadedPhaseWithoutTheSameCurrentVersionIsNotSynced() {
        val versionId = newNoteId()
        val otherVersionId = newNoteId()
        val job = job(
            versionId,
            revision = 2,
            receipt = receipt(versionId, isCurrent = true, currentVersionId = otherVersionId),
        )

        val status = noteBodySyncStatus(listOf(job), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.NeedsRetry, status.state)
        assertNotEquals("正文已同步", status.label)
    }

    @Test fun anotherAccountsReceiptCannotMarkThisBindingSynced() {
        val versionId = newNoteId()
        val foreign = job(
            versionId,
            revision = 2,
            owner = otherOwnerId,
            receipt = receipt(versionId),
        )

        val status = noteBodySyncStatus(listOf(foreign), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.BoundElsewhere, status.state)
        assertEquals("上传记录属于其他账号或服务器", status.label)
        assertNull(status.jobId)
    }

    @Test fun anotherServersReceiptCannotMarkThisBindingSynced() {
        val versionId = newNoteId()
        val foreign = job(versionId, revision = 2, receipt = receipt(versionId)).copy(
            serverIdentity = "https://other-notes.example.test",
        )

        val status = noteBodySyncStatus(listOf(foreign), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.BoundElsewhere, status.state)
        assertEquals("上传记录属于其他账号或服务器", status.label)
        assertNull(status.jobId)
    }

    @Test fun anotherNotesJobIsIgnored() {
        val versionId = newNoteId()
        val foreign = job(
            versionId,
            note = otherNoteId,
            revision = 2,
            receipt = receipt(versionId, note = otherNoteId),
        )

        val status = noteBodySyncStatus(listOf(foreign), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.LocalOnly, status.state)
        assertEquals("仅存本机", status.label)
    }

    @Test fun currentRevisionFailureKeepsTheSameJobForRetry() {
        val versionId = newNoteId()
        val failed = job(
            versionId,
            revision = 2,
            phase = NoteUploadPhase.Failed,
            problem = "服务器暂时未确认保存，将核对同一版本后继续",
        )

        val status = noteBodySyncStatus(listOf(failed), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.NeedsRetry, status.state)
        assertEquals("同步需重试", status.label)
        assertEquals(failed.problem, status.detail)
        assertEquals(failed.id, status.jobId)
        assertEquals(versionId, status.versionId)
        assertTrue(status.canRetrySameVersion)
    }

    @Test fun waitingForNetworkKeepsTheSameJobForDirectRetry() {
        val versionId = newNoteId()
        val waiting = job(
            versionId,
            revision = 2,
            phase = NoteUploadPhase.WaitingForNetwork,
            problem = "网络或结果未确认，将核对同一版本后继续",
            receipt = receipt(versionId, phase = "Uploading", currentVersionId = null),
            uploadedBytes = 0,
        )

        val failed = noteBodySyncStatus(listOf(waiting), noteId, revision = 2, target = target)
        val offline = noteBodySyncStatus(listOf(waiting), noteId, revision = 2, target = target, deviceOffline = true)

        assertEquals(NoteBodySyncState.NeedsRetry, failed.state)
        assertEquals("同步需重试", failed.label)
        assertEquals(NoteBodySyncState.OfflinePending, offline.state)
        assertEquals("离线待同步", offline.label)
        for (status in listOf(failed, offline)) {
            assertEquals(waiting.problem, status.detail)
            assertEquals(waiting.id, status.jobId)
            assertEquals(versionId, status.versionId)
            assertTrue(status.canRetrySameVersion)
        }
    }

    @Test fun newestCurrentRevisionJobWinsAndACompletedOlderAttemptDoesNotHideARetry() {
        val completedVersion = newNoteId()
        val failedVersion = newNoteId()
        val completed = job(completedVersion, revision = 2, createdAt = 10, receipt = receipt(completedVersion))
        val newerFailure = job(
            failedVersion,
            revision = 2,
            createdAt = 20,
            phase = NoteUploadPhase.Failed,
            problem = "较新的任务未完成",
        )

        val status = noteBodySyncStatus(listOf(completed, newerFailure), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.NeedsRetry, status.state)
        assertEquals(newerFailure.id, status.jobId)
        assertEquals(failedVersion, status.versionId)
    }

    @Test fun newestCurrentRevisionCompletionTurnsRetryIntoTheRealSyncedState() {
        val failedVersion = newNoteId()
        val completedVersion = newNoteId()
        val failed = job(failedVersion, revision = 2, createdAt = 10, phase = NoteUploadPhase.Failed, problem = "旧失败")
        val completed = job(completedVersion, revision = 2, createdAt = 20, receipt = receipt(completedVersion))

        val status = noteBodySyncStatus(listOf(failed, completed), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.Synced, status.state)
        assertEquals(completed.id, status.jobId)
        assertEquals(completedVersion, status.versionId)
    }

    @Test fun unsavedEditorDraftCannotBeCalledSynced() {
        val versionId = newNoteId()
        val confirmed = job(versionId, revision = 2, receipt = receipt(versionId))

        val status = noteBodySyncStatus(
            listOf(confirmed),
            noteId,
            revision = 2,
            target = target,
            localDraftPending = true,
        )

        assertEquals(NoteBodySyncState.PendingLocalEdit, status.state)
        assertEquals("正文待同步", status.label)
        assertTrue(status.detail.orEmpty().contains("尚未保存"))
        assertEquals(confirmed.id, status.jobId)
        assertFalse(status.state == NoteBodySyncState.Synced)
    }

    @Test fun noUploadTargetCannotClaimSynced() {
        val versionId = newNoteId()
        val confirmed = job(versionId, revision = 2, receipt = receipt(versionId))

        val status = noteBodySyncStatus(listOf(confirmed), noteId, revision = 2, target = null)

        assertEquals(NoteBodySyncState.Unknown, status.state)
        assertEquals("同步状态未知", status.label)
        assertNull(status.jobId)
    }

    @Test fun noteWithoutAnyUploadIsLocalOnlyNotSynced() {
        val status = noteBodySyncStatus(emptyList(), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.LocalOnly, status.state)
        assertEquals("仅存本机", status.label)
        assertNull(status.jobId)
    }

    @Test fun unloadedUploadRecordsAreUnknownRatherThanLocalOnly() {
        val status = noteBodySyncStatus(
            emptyList(),
            noteId,
            revision = 2,
            target = target,
            jobsLoaded = false,
        )

        assertEquals(NoteBodySyncState.Unknown, status.state)
        assertNotEquals("仅存本机", status.label)
        assertTrue(status.detail.orEmpty().contains("正在读取"))
    }

    @Test fun unreadableUploadRecordsCannotConfirmSynced() {
        val versionId = newNoteId()
        val confirmed = job(versionId, revision = 2, receipt = receipt(versionId))

        val status = noteBodySyncStatus(
            listOf(confirmed),
            noteId,
            revision = 2,
            target = target,
            loadFailed = true,
        )

        assertEquals(NoteBodySyncState.Unknown, status.state)
        assertNotEquals("正文已同步", status.label)
        assertTrue(status.detail.orEmpty().contains("读取失败"))
    }

    @Test fun conflictRequiresAnExplicitVersionChoice() {
        val versionId = newNoteId()
        val conflict = job(
            versionId,
            revision = 2,
            phase = NoteUploadPhase.Conflict,
            problem = "服务器保留了同标识的不同输入",
            receipt = receipt(versionId, phase = "Conflict", isCurrent = false, hasConflict = true),
        )

        val status = noteBodySyncStatus(listOf(conflict), noteId, revision = 2, target = target)

        assertEquals(NoteBodySyncState.Conflict, status.state)
        assertEquals("同步冲突 · 需核对版本", status.label)
        assertEquals(conflict.id, status.jobId)
        assertFalse(status.state == NoteBodySyncState.Synced)
    }

    private fun job(
        versionId: String,
        note: String = noteId,
        revision: Long = 1,
        phase: NoteUploadPhase = NoteUploadPhase.Uploaded,
        createdAt: Long = 1,
        owner: String = ownerId,
        problem: String? = null,
        receipt: NoteMaterialUploadDto? = null,
        uploadedBytes: Long = 1024,
    ): NoteUploadJob = NoteUploadJob(
        id = newNoteId(),
        versionId = versionId,
        noteId = note,
        revision = revision,
        serverIdentity = server,
        ownerId = owner,
        ownerName = "Alice",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = createdAt,
        phase = phase,
        uploadedBytes = uploadedBytes,
        totalBytes = 1024,
        problem = problem,
        serverUpload = receipt,
    )

    private fun receipt(
        versionId: String,
        note: String = noteId,
        phase: String = "Uploaded",
        isCurrent: Boolean = true,
        currentVersionId: String? = versionId,
        hasConflict: Boolean = false,
    ): NoteMaterialUploadDto = NoteMaterialUploadDto(
        baseVersionId = null,
        createdAt = "2026-12-01T00:00:00Z",
        currentVersionId = currentVersionId,
        expiresAt = "2026-12-02T00:00:00Z",
        files = listOf(
            NoteMaterialUploadFileDto(
                index = 0,
                kind = "Document",
                partCount = 1,
                path = "note.json",
                sha256 = "c".repeat(64),
                sizeBytes = 1024,
                uploadedParts = if (phase == "Uploading") emptyList() else listOf(0),
            ),
        ),
        hasConflict = hasConflict,
        isCurrent = isCurrent,
        limits = NoteMaterialUploadLimitsDto(
            maxFiles = 32,
            maxMetadataCharacters = 1_000_000,
            maxPendingVersions = 8,
            maxUserReservedBytes = 1_000_000_000,
            maxVersionBytes = 1_000_000_000,
            maxVersionsPerUser = 64,
            partSizeBytes = 1_048_576,
            uploadExpiryHours = 24,
        ),
        noteId = note,
        phase = phase,
        versionId = versionId,
    )
}
