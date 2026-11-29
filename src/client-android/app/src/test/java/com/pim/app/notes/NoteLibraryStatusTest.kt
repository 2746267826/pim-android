package com.pim.app.notes

import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import com.pim.core.contract.NoteProcessingTaskKind
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteLibraryStatusTest {
    private val noteId = "11111111-1111-4111-8111-111111111111"
    private val versionId = "22222222-2222-4222-8222-222222222222"
    private val olderVersionId = "33333333-3333-4333-8333-333333333333"
    private val ownerId = "44444444-4444-4444-8444-444444444444"
    private val otherOwnerId = "55555555-5555-4555-8555-555555555555"
    private val server = "https://synthetic.invalid"
    private val binding = BoundUploadSession(server, ownerId)
    private val target = NoteUploadTarget(binding, "alice", generation = 7)

    @Test
    fun newestVersionAndItsUploadDriveTheCardNotAnOlderFailedRevision() {
        val older = job(phase = NoteUploadPhase.Failed, version = olderVersionId, created = 10)
        val current = job(phase = NoteUploadPhase.Uploaded, version = versionId, created = 20)
        val material = material(versionId, created = 20)

        assertEquals(current, latestLibraryUpload(listOf(older, current), noteId, material.id))
        assertEquals(NoteLibraryUploadState.Uploaded, noteLibraryUploadState(current, material, binding))
    }

    @Test
    fun equalTimestampsPreferAttentionStateAndThenStableId() {
        val uploaded = job(phase = NoteUploadPhase.Uploaded, version = versionId, created = 20, id = "a")
        val failed = job(phase = NoteUploadPhase.Failed, version = versionId, created = 20, id = "b")
        assertEquals(failed, latestLibraryUpload(listOf(uploaded, failed), noteId, versionId))
    }

    @Test
    fun processingIsPinnedToTheUploadedVersionAndOriginalBinding() {
        val uploaded = job(phase = NoteUploadPhase.Uploaded, version = versionId)
        val server = NoteProcessingEntry(status = serverStatus())

        val (asr, derived) = noteLibraryProcessingStates(uploaded, material(versionId), binding, server)
        assertEquals(NoteLibraryProcessingState.Running, asr)
        assertEquals(NoteLibraryProcessingState.Succeeded, derived)

        val queued = job(phase = NoteUploadPhase.Uploading, version = versionId)
        assertEquals(
            NoteLibraryProcessingState.WaitingMaterial to NoteLibraryProcessingState.WaitingMaterial,
            noteLibraryProcessingStates(queued, material(versionId), binding, server),
        )
        assertEquals(
            NoteLibraryProcessingState.NeedsOriginalOwner to NoteLibraryProcessingState.NeedsOriginalOwner,
            noteLibraryProcessingStates(
                job(phase = NoteUploadPhase.Uploaded, version = versionId, owner = otherOwnerId),
                material(versionId),
                binding,
                server,
            ),
        )
        assertEquals(
            NoteLibraryProcessingState.NeedsLogin to NoteLibraryProcessingState.NeedsLogin,
            noteLibraryProcessingStates(uploaded, material(versionId), null, server),
        )
    }

    @Test
    fun unreadServerStatusIsExplicitAndNeverBecomesNotStarted() {
        val uploaded = job(phase = NoteUploadPhase.Uploaded, version = versionId)
        assertEquals(
            NoteLibraryProcessingState.Unread to NoteLibraryProcessingState.Unread,
            noteLibraryProcessingStates(uploaded, material(versionId), binding, NoteProcessingEntry(problem = "读取失败")),
        )
        assertEquals(
            NoteLibraryProcessingState.Loading to NoteLibraryProcessingState.Loading,
            noteLibraryProcessingStates(uploaded, material(versionId), binding, null),
        )
    }

    @Test
    fun cancelledUploadIsTerminalAndDistinctFromFailure() {
        val cancelled = job(phase = NoteUploadPhase.Cancelled, version = versionId)
        val status = buildNoteLibraryStatus(cancelled, material(versionId), binding, null)
        assertEquals(NoteLibraryUploadState.Cancelled, status.upload)
        assertTrue(status.upload.canRetry)
        assertFalse(status.upload.canCancel)
        assertEquals(NoteLibraryProcessingState.WaitingMaterial, status.transcription)
    }

    @Test
    fun offlineKeepsLocalUploadFailureInsteadOfPretendingTheAccountIsWrong() {
        val failed = job(phase = NoteUploadPhase.Failed, version = versionId)
        val status = buildNoteLibraryStatus(failed, material(versionId), null, null)

        assertEquals(NoteLibraryUploadState.Failed, status.upload)
        assertEquals(NoteLibraryProcessingState.WaitingMaterial, status.transcription)
        assertTrue(status.upload.canRetry)
        assertTrue(status.upload.canCancel)
    }

    @Test
    fun offlineCancelledUploadStaysCancelled() {
        val cancelled = job(phase = NoteUploadPhase.Cancelled, version = versionId)
        val status = buildNoteLibraryStatus(cancelled, material(versionId), null, null)

        assertEquals(NoteLibraryUploadState.Cancelled, status.upload)
        assertTrue(status.upload.canRetry)
    }

    @Test
    fun everyUnfinishedPhaseCanBeCancelledButUploadedAndConflictCannot() {
        listOf(
            NoteUploadPhase.Queued,
            NoteUploadPhase.Uploading,
            NoteUploadPhase.WaitingForNetwork,
            NoteUploadPhase.Paused,
            NoteUploadPhase.NeedsLogin,
            NoteUploadPhase.Failed,
        ).forEach { phase ->
            assertTrue(noteUploadCancellablePhases.contains(phase))
            assertTrue(buildNoteLibraryStatus(job(phase = phase), material(versionId), binding, null).upload.canCancel)
        }
        listOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict, NoteUploadPhase.Cancelled).forEach { phase ->
            assertFalse(noteUploadCancellablePhases.contains(phase))
            assertFalse(buildNoteLibraryStatus(job(phase = phase), material(versionId), binding, null).upload.canCancel)
        }
    }

    @Test
    fun recordingStatsIncludeActiveAndArchivedSessionsForThisNoteOnly() {
        val archived = session("archived", 30)
        val active = session("active", 90).copy(phase = RecordingPhase.Recording)
        val other = session("other", 600).copy(noteId = "99999999-9999-4999-8999-999999999999")
        val state = RecordingState(
            session = active,
            archives = listOf(
                com.pim.app.recording.RecordingArchive("archive", archived),
                com.pim.app.recording.RecordingArchive("other", other),
            ),
        )

        val stats = noteLibraryRecordingStats(material(versionId), state, noteId)
        assertEquals(180_000L, stats.durationMillis)
        assertEquals(3, stats.recordingCount)
        assertEquals(3, stats.segmentCount)
        assertEquals("累计录音 03:00 · 3 次 · 3 段", stats.summaryLabel())
    }

    @Test
    fun damagedSessionIsNotReportedAsZeroDuration() {
        val damaged = session("damaged", 90).copy(problem = com.pim.app.recording.RecordingProblem.Damaged)
        val stats = noteLibraryRecordingStats(null, RecordingState(session = damaged), noteId)
        assertEquals(0L, stats.durationMillis)
        assertEquals(0, stats.recordingCount)
    }

    @Test
    fun durationLabelHandlesHoursAndClampsNegative() {
        assertEquals("00:00", noteLibraryDurationLabel(-5))
        assertEquals("02:03", noteLibraryDurationLabel(123_000))
        assertEquals("1:02:03", noteLibraryDurationLabel(3_723_000))
    }

    @Test
    fun inputReadinessSeparatesLoadingFromFailure() {
        val loading = noteLibraryInputState(NoteUploadsState(loaded = false), NoteMaterialsState())
        assertFalse(loading.ready)
        assertEquals("正在读取上传记录与本机固定材料…", loading.message)

        val failed = noteLibraryInputState(
            NoteUploadsState(loaded = true, loadFailed = true),
            NoteMaterialsState(loaded = true),
        )
        assertFalse(failed.ready)
        assertEquals("上传记录读取失败，逐篇处理状态暂不可用。", failed.message)

        val ready = noteLibraryInputState(NoteUploadsState(loaded = true), NoteMaterialsState(loaded = true))
        assertTrue(ready.ready)
        assertNull(ready.message)
    }

    private fun job(
        phase: NoteUploadPhase,
        version: String = versionId,
        owner: String = ownerId,
        created: Long = 1,
        id: String = "job-$version-${phase.name}",
    ) = NoteUploadJob(
        id = id,
        versionId = version,
        noteId = noteId,
        revision = 1,
        serverIdentity = server,
        ownerId = owner,
        ownerName = "alice",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = created,
        phase = phase,
        totalBytes = 1024,
    )

    private fun material(id: String, created: Long? = 1) = NoteMaterialEntry(
        id = id,
        noteId = noteId,
        revision = 1,
        createdAtMillis = created,
        phase = NoteMaterialPhase.Ready,
        recordingCount = 1,
        segmentCount = 1,
        recordings = listOf(session("material", 60)),
    )

    private fun session(id: String, seconds: Long) = RecordingSession(
        id = id,
        createdAtMillis = 1,
        phase = RecordingPhase.Completed,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = seconds * 16_000L)),
        noteId = noteId,
    )

    private fun serverStatus() = NoteProcessingStatusView(
        noteId = noteId,
        versionId = versionId,
        processingId = "66666666-6666-4666-8666-666666666666",
        state = NoteProcessingState.PROCESSING,
        scope = "FullVersion",
        pendingReason = null,
        autoProcessingEnabled = true,
        autoStarted = false,
        manualStartAvailable = false,
        incrementalScopeSupported = true,
        asr = chain(NoteProcessingTaskKind.ASR, NoteProcessingChainState.RUNNING),
        derived = chain(NoteProcessingTaskKind.DERIVED, NoteProcessingChainState.SUCCEEDED),
        issues = emptyList(),
        createdAt = "2026-11-29T00:00:00Z",
        updatedAt = "2026-11-29T00:01:00Z",
    )

    private fun chain(kind: NoteProcessingTaskKind, state: NoteProcessingChainState) = NoteProcessingChainView(
        kind = kind,
        state = state,
        phase = null,
        completedItems = 0,
        failedItems = 0,
        totalItems = 0,
        hasResult = false,
        taskCreated = false,
        taskId = null,
        waitingReason = null,
        errors = emptyList(),
    )
}
