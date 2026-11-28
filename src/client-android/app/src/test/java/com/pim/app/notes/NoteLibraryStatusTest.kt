package com.pim.app.notes

import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingArchive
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
    private val ownerId = "33333333-3333-4333-8333-333333333333"
    private val server = "https://synthetic.invalid"
    private val binding = BoundUploadSession(server, ownerId)

    @Test
    fun listShowsUploadAndBothServerChainsForTheCurrentOwner() {
        val status = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Uploaded),
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = NoteProcessingEntry(
                status = serverStatus(
                    asr = chain(NoteProcessingTaskKind.ASR, NoteProcessingChainState.RUNNING),
                    derived = chain(NoteProcessingTaskKind.DERIVED, NoteProcessingChainState.SUCCEEDED),
                ),
            ),
        )

        assertEquals("已上传", status.upload)
        assertEquals("处理中", status.transcription)
        assertEquals("已完成", status.organization)
        assertEquals("上传已上传 · 转写处理中 · 整理已完成", status.summaryLine())
    }

    @Test
    fun uploadedVersionWithoutTaskReceiptDoesNotClaimCompletion() {
        val status = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Uploaded),
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = null,
        )

        assertEquals("已上传", status.upload)
        assertEquals("未发起", status.transcription)
        assertEquals("未发起", status.organization)
    }

    @Test
    fun anotherAccountsJobIsSummarizedButNotAsTheCurrentAccount() {
        val otherOwner = "44444444-4444-4444-8444-444444444444"
        val status = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Uploaded).copy(ownerId = otherOwner),
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = null,
        )

        assertEquals("需原账号", status.upload)
        assertEquals("需原账号", status.transcription)
        assertEquals("需原账号", status.organization)
        val otherJob = uploadJob(NoteUploadPhase.Uploaded).copy(ownerId = otherOwner)
        assertTrue(noteLibraryJobBoundElsewhere(otherJob, binding))
        assertTrue(!noteLibraryJobMatchesTarget(otherJob, NoteUploadTarget(binding, "alice")))
        assertTrue(noteLibraryJobMatchesTarget(uploadJob(NoteUploadPhase.Uploaded), NoteUploadTarget(binding, "alice")))
        assertTrue(noteLibraryJobHasServerVersion(uploadJob(NoteUploadPhase.Uploaded)))
        assertFalse(noteLibraryJobHasServerVersion(uploadJob(NoteUploadPhase.Queued)))
    }

    @Test
    fun materialWithoutAnUploadIsExplicitlyWaitingAndOfflineNeverInventsServerWork() {
        val waiting = noteLibraryStatus(
            job = null,
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = null,
        )
        assertEquals("待上传", waiting.upload)
        assertEquals("未发起", waiting.transcription)
        assertEquals("未发起", waiting.organization)

        val offline = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Uploaded),
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = null,
            server = null,
        )
        assertEquals("已上传", offline.upload)
        assertEquals("未发起", offline.transcription)
        assertEquals("未发起", offline.organization)
    }

    @Test
    fun oldMaterialWithoutUploadRecordsKeepsAnExplicitZeroDuration() {
        assertEquals(0L, noteRecordingDurationMillis(emptyList()))
        assertEquals("00:00", libraryDuration(0L))
    }

    @Test
    fun materialAndArchiveCopiesOfTheSameRecordingAreCountedOnce() {
        val session = session(samples = 16_000L * 45)
        val material = material().copy(recordings = listOf(session))
        val state = RecordingState(
            session = session.copy(phase = RecordingPhase.Completed),
            archives = listOf(RecordingArchive(session.id, session)),
        )

        val sessions = recordingSessions(material, state, noteId)

        assertEquals(listOf(session.id), sessions.map { it.id })
        assertEquals(45_000L, noteRecordingDurationMillis(sessions))
    }

    @Test
    fun recordingDurationSumsEverySession() {
        val first = session(samples = 16_000L * 90)
        val second = session(samples = 16_000L * 30)

        assertEquals(120_000L, noteRecordingDurationMillis(listOf(first, second)))
        assertEquals("02:00", libraryDuration(120_000L))
        assertEquals("1:02:03", libraryDuration(3_723_000L))
    }

    @Test
    fun newestMaterialWinsAndOldDataWithOnlyAJobStaysExplicit() {
        val older = material(createdAtMillis = 10, versionId = "55555555-5555-4555-8555-555555555555")
        val newer = material(createdAtMillis = 20, versionId = versionId)
        assertEquals(newer, latestLibraryMaterial(listOf(older, newer), noteId))

        val status = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Failed),
            material = null,
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = null,
        )
        assertEquals("上传失败", status.upload)
        assertEquals("未发起", status.transcription)
        assertEquals("未发起", status.organization)
    }

    @Test
    fun entryDateFallsBackToCreationMetadataWithoutOverwritingTheSource() {
        val note = NoteDocument.create()
        assertEquals(noteDate(note), noteLibraryDate(NoteEntry(note.id, note.title), note))
        assertTrue(noteLibraryDate(NoteEntry(note.id, note.title, updatedAtMillis = 1_700_000_000_000), note).isNotBlank())
    }

    @Test
    fun serverProblemIsKeptAsAnExplicitUnreadState() {
        val status = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Uploaded),
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = NoteProcessingEntry(problem = "服务器处理状态暂时无法读取"),
        )
        assertEquals("未读取", status.transcription)
        assertEquals("未读取", status.organization)
    }

    @Test
    fun anUploadedVersionIsReadingUntilTheServerStatusArrives() {
        val status = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Uploaded),
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = NoteProcessingEntry(syncing = true),
        )
        assertEquals("已上传", status.upload)
        assertEquals("读取中", status.transcription)
        assertEquals("读取中", status.organization)
    }

    @Test
    fun perNoteStatusWaitsForBothLocalInputsAndNamesTheMissingOne() {
        val uploadsLoading = NoteUploadsState(loaded = false)
        val uploadsReady = NoteUploadsState(loaded = true)
        val materialsLoading = NoteMaterialsState(loaded = false)
        val materialsReady = NoteMaterialsState(loaded = true)

        assertEquals(
            "正在读取上传记录与本机固定材料…",
            noteLibraryStatusInputReadiness(uploadsLoading, materialsLoading).message,
        )
        assertEquals(
            "正在读取上传记录…",
            noteLibraryStatusInputReadiness(uploadsLoading, materialsReady).message,
        )
        assertEquals(
            "正在读取本机固定材料…",
            noteLibraryStatusInputReadiness(uploadsReady, materialsLoading).message,
        )
        assertTrue(noteLibraryStatusInputReadiness(uploadsReady, materialsReady).ready)
        assertEquals(
            "上传记录读取失败，逐篇处理状态暂不可用。",
            noteLibraryStatusInputReadiness(
                NoteUploadsState(loaded = true, loadFailed = true),
                materialsReady,
            ).message,
        )
        assertEquals(
            "本机固定材料读取失败，逐篇处理状态暂不可用。",
            noteLibraryStatusInputReadiness(
                uploadsReady,
                NoteMaterialsState(loaded = true, loadFailed = true),
            ).message,
        )
        assertEquals(
            "上传记录与本机固定材料读取失败，逐篇处理状态暂不可用。",
            noteLibraryStatusInputReadiness(
                NoteUploadsState(loaded = true, loadFailed = true),
                NoteMaterialsState(loaded = true, loadFailed = true),
            ).message,
        )
    }

    @Test
    fun unknownServerChainDoesNotBecomeSuccess() {
        val status = noteLibraryStatus(
            job = uploadJob(NoteUploadPhase.Uploaded),
            material = material(),
            asr = null,
            artifact = null,
            targetBinding = binding,
            server = NoteProcessingEntry(
                status = serverStatus(
                    asr = chain(NoteProcessingTaskKind.ASR, NoteProcessingChainState.NOTAPPLICABLE),
                    derived = chain(NoteProcessingTaskKind.DERIVED, NoteProcessingChainState.WAITINGFORASR),
                ),
            ),
        )
        assertEquals("未发起", status.transcription)
        assertEquals("等待转写", status.organization)
        assertNull(status.transcription.takeIf { it == "已完成" })
    }

    private fun uploadJob(phase: NoteUploadPhase) = NoteUploadJob(
        id = "upload-job",
        versionId = versionId,
        noteId = noteId,
        revision = 1,
        serverIdentity = server,
        ownerId = ownerId,
        ownerName = "测试账号",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = phase,
        totalBytes = 1024,
    )

    private fun material(
        createdAtMillis: Long = 1,
        versionId: String = this.versionId,
    ) = NoteMaterialEntry(
        id = versionId,
        noteId = noteId,
        revision = 1,
        createdAtMillis = createdAtMillis,
        phase = NoteMaterialPhase.Ready,
        recordingCount = 1,
        segmentCount = 1,
        recordings = listOf(session(samples = 16_000L * 30)),
    )

    private fun session(samples: Long) = RecordingSession(
        id = "recording-$samples",
        createdAtMillis = 1,
        phase = RecordingPhase.Completed,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = samples)),
        noteId = noteId,
    )

    private fun serverStatus(
        asr: NoteProcessingChainView,
        derived: NoteProcessingChainView,
    ) = NoteProcessingStatusView(
        noteId = noteId,
        versionId = versionId,
        processingId = "processing",
        state = NoteProcessingState.PROCESSING,
        scope = "Full",
        pendingReason = null,
        autoProcessingEnabled = false,
        autoStarted = false,
        manualStartAvailable = true,
        incrementalScopeSupported = false,
        asr = asr,
        derived = derived,
        issues = emptyList(),
        createdAt = "2026-11-29T00:00:00Z",
        updatedAt = "2026-11-29T00:01:00Z",
    )

    private fun chain(
        kind: NoteProcessingTaskKind,
        state: NoteProcessingChainState,
    ) = NoteProcessingChainView(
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
