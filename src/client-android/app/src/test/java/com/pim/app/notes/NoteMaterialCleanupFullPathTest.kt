package com.pim.app.notes

import android.content.ContextWrapper
import com.pim.app.TestPimApp
import com.pim.app.testing.WorkManagerTestRule
import com.pim.app.recording.RecordingMaterialIdentityMismatchException
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.core.contract.NoteProcessingChainDto
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import com.pim.core.contract.NoteProcessingStatusDto
import com.pim.core.contract.NoteProcessingTaskKind
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.network.BoundUploadSession
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.ListenableWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteMaterialCleanupFullPathTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val workManagerRule = WorkManagerTestRule()

    @Test
    fun authorizedCleanupRemovesBodyAssetsRecordingsManifestAndBlobsButKeepsIndexAndBindingFiles() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val editHistory = NoteEditHistoryStore(File(temp.root, "notes/.edit-history"))
        editHistory.save(NoteEditHistory.initial(fixture.note))
        val binding = BoundUploadSession(
            "https://synthetic.invalid",
            "33333333-3333-4333-8333-333333333333",
        )
        val bindings = NoteSearchBindingStore(File(temp.root, "note-search-bindings"))
        bindings.bind(fixture.note.id, binding, syncedRevision = fixture.note.revision)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            ledger,
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)

        assertTrue(
            "Unexpected cleanup records: ${run.records}",
            run.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
        assertFalse(File(temp.root, "note-material-versions/" + job.versionId).exists())
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/local-index.json").isFile)
        assertFalse(editHistory.exists(fixture.note.id))
        assertEquals(binding, bindings.read(fixture.note.id))
        assertTrue(NoteFileStore(File(temp.root, "notes")).entries().single().cloudOnly)
        assertTrue(
            File(temp.root, "notes/" + fixture.note.id + "/local-index.json")
                .readText().contains(checkNotNull(job.serverUpload).versionId),
        )
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/note.json").exists())
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/assets").exists())
        assertFalse(File(temp.root, "recordings/" + fixture.session.id).exists())
        val retainedJob = NoteUploadStore.at(temp.root).read(job.id)
        assertEquals(NoteUploadPhase.Uploaded, retainedJob.phase)
        assertEquals(job.serverUpload?.versionId, retainedJob.serverUpload?.versionId)
    }

    @Test
    fun editHistoryDeletionFailureRetainsVersionMetadataAndCanBeRetried() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val historyPath = File(temp.root, "notes/.edit-history/" + fixture.note.id + ".json")
        assertTrue(historyPath.mkdirs())
        File(historyPath, "unreadable-history-marker").writeText("keep until cleanup can safely retry")
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs, fixture.materials, ledger, recordingStates = { listOf(fixture.session) },
        )

        val failed = coordinator.run(job.versionId)

        assertTrue(failed.retryable)
        assertTrue(failed.records.all {
            it.status == NoteMaterialCleanupStatus.Failed &&
                it.reason == "已保存材料的信息删除失败，笔记身份仍保留，可重试"
        })
        assertTrue(File(temp.root, "note-material-versions/" + job.versionId).isDirectory)
        assertTrue(File(historyPath, "unreadable-history-marker").isFile)
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/local-index.json").isFile)

        assertTrue(historyPath.deleteRecursively())
        val retried = coordinator.run(job.versionId)

        assertFalse(retried.retryable)
        assertTrue(retried.records.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertFalse(File(temp.root, "note-material-versions/" + job.versionId).exists())
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/local-index.json").isFile)
    }

    @Test
    fun retryingOldMetadataCleanupPreservesHistoryForANewerLocalRevision() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val historyPath = File(temp.root, "notes/.edit-history/" + fixture.note.id + ".json")
        assertTrue(historyPath.mkdirs())
        File(historyPath, "unreadable-history-marker").writeText("keep until cleanup can safely retry")
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )
        val failed = coordinator.run(job.versionId)
        assertTrue(failed.retryable)

        assertTrue(historyPath.deleteRecursively())
        val newerNote = fixture.note.nextRevision()
        fixture.notes.save(newerNote)
        val editHistory = NoteEditHistoryStore(File(temp.root, "notes/.edit-history"))
        editHistory.save(NoteEditHistory.initial(newerNote))

        val retried = coordinator.run(job.versionId)

        assertFalse(retried.retryable)
        assertTrue(retried.records.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertFalse(File(temp.root, "note-material-versions/" + job.versionId).exists())
        assertTrue(editHistory.exists(newerNote.id))
        assertTrue(checkNotNull(editHistory.read(newerNote.id)).matches(newerNote))
        assertTrue(File(temp.root, "notes/" + newerNote.id + "/note.json").isFile)
    }

    @Test
    fun conflictReceiptAlsoCleansTheCompleteLocalVersionAndKeepsServerVersionBinding() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val uploaded = completedJob(jobs, fixture.snapshot)
        val remoteCurrentVersionId = "22222222-2222-4222-8222-222222222222"
        val conflict = jobs.update(uploaded.id) { job ->
            val receipt = checkNotNull(job.serverUpload).copy(
                phase = "Conflict",
                hasConflict = true,
                isCurrent = false,
                currentVersionId = remoteCurrentVersionId,
            )
            job.copy(phase = NoteUploadPhase.Conflict, serverUpload = receipt)
        }

        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(conflict.versionId)

        assertTrue(
            "Unexpected cleanup records: ${run.records}",
            run.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/note.json").exists())
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png").exists())
        val retainedJob = jobs.read(conflict.id)
        assertEquals(NoteUploadPhase.Conflict, retainedJob.phase)
        assertEquals("Conflict", retainedJob.serverUpload?.phase)
        assertEquals(remoteCurrentVersionId, retainedJob.serverUpload?.currentVersionId)
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/local-index.json").isFile)
    }

    @Test
    fun completeReceiptCleansMaterialsWhileServerAsrAndDerivedProcessingAreStillRunning() =
        kotlinx.coroutines.runBlocking {
            val fixture = MixedMaterialFixture.install(temp.root)
            val jobs = NoteUploadStore.at(temp.root)
            val job = completedJob(jobs, fixture.snapshot)
            val target = NoteProcessingTarget(
                binding = BoundUploadSession("https://synthetic.invalid", "44444444-4444-4444-8444-444444444444"),
                ownerName = "synthetic owner",
                generation = 1L,
            )
            val processingStatus = NoteProcessingStatusDto(
                artifacts = emptyList(),
                asr = NoteProcessingChainDto(
                    completedItems = 0,
                    errors = emptyList(),
                    failedItems = 0,
                    hasResult = false,
                    items = emptyList(),
                    kind = NoteProcessingTaskKind.ASR,
                    state = NoteProcessingChainState.RUNNING,
                    taskCreated = true,
                    taskId = "processing-asr",
                    totalItems = 1,
                ),
                autoProcessingEnabled = true,
                autoStarted = true,
                createdAt = "2027-01-01T00:00:00Z",
                derived = NoteProcessingChainDto(
                    completedItems = 0,
                    errors = emptyList(),
                    failedItems = 0,
                    hasResult = false,
                    items = emptyList(),
                    kind = NoteProcessingTaskKind.DERIVED,
                    state = NoteProcessingChainState.WAITINGFORASR,
                    taskCreated = true,
                    taskId = "processing-derived",
                    totalItems = 1,
                ),
                incrementalScopeSupported = true,
                issues = emptyList(),
                manualStartAvailable = true,
                noteId = fixture.note.id,
                processingId = "processing-id",
                scope = "incremental",
                state = NoteProcessingState.PROCESSING,
                updatedAt = "2027-01-01T00:01:00Z",
                versionId = job.versionId,
            )
            val processing = NoteProcessingRepository(
                targetProvider = { target },
                transportFactory = { NoteProcessingTransport { _, _ -> processingStatus } },
                nowMillis = { 1L },
            )
            val activeProcessing = processing.refresh(
                fixture.note.id,
                job.versionId,
                target.binding,
                target.generation,
            )
            assertEquals(NoteProcessingState.PROCESSING, activeProcessing.status?.state)
            assertEquals(NoteProcessingChainState.RUNNING, activeProcessing.status?.asr?.state)

            val run = NoteMaterialCleanupCoordinator(
                jobs,
                fixture.materials,
                NoteMaterialCleanupStore.at(temp.root),
                recordingStates = { listOf(fixture.session) },
            ).run(job.versionId)

            assertTrue(
                "A full upload receipt must authorize cleanup while ASR and derived work continue: ${run.records}",
                run.records.all { it.status == NoteMaterialCleanupStatus.Completed },
            )
            assertEquals(NoteProcessingState.PROCESSING, processing.state.value.entries.values.single().status?.state)
        }

    @Test
    fun completeReceiptWithOneMismatchedMaterialIdentityRetainsOnlyThatMaterial() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val uploaded = completedJob(jobs, fixture.snapshot)
        val mismatched = fixture.snapshot.files.single { it.kind == NoteMaterialKind.Photo }
        jobs.update(uploaded.id) { job ->
            val receipt = checkNotNull(job.serverUpload)
            job.copy(serverUpload = receipt.copy(files = receipt.files.map { file ->
                if (file.path == mismatched.path) file.copy(sha256 = "0".repeat(64)) else file
            }))
        }

        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(uploaded.versionId)

        val mismatchedRecord = run.records.single { it.path == mismatched.path }
        assertEquals(NoteMaterialCleanupStatus.Failed, mismatchedRecord.status)
        assertTrue(mismatchedRecord.reason.orEmpty().contains("完整回执"))
        assertTrue(mismatchedRecord.error.orEmpty().contains("identity mismatch"))
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/" + mismatched.path).isFile)
        assertTrue(File(temp.root, "note-material-versions/blobs/" + mismatched.sha256).isFile)
        assertTrue(run.records.filterNot { it.path == mismatched.path }.all {
            it.status == NoteMaterialCleanupStatus.Completed
        })
    }

    @Test
    fun unknownReceiptKeepsEveryLocalMaterialAndRecordsTheProtectionReason() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val uploaded = completedJob(jobs, fixture.snapshot)
        val unknown = jobs.update(uploaded.id) { job ->
            job.copy(
                phase = NoteUploadPhase.WaitingForNetwork,
                serverUpload = checkNotNull(job.serverUpload).copy(phase = "Uploading"),
            )
        }

        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(unknown.versionId)

        assertTrue(run.records.isNotEmpty())
        assertTrue(run.records.all { it.status == NoteMaterialCleanupStatus.Blocked })
        assertTrue(run.records.all { it.reason?.contains("只有完整上传回执可以清理") == true })
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/note.json").isFile)
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png").isFile)
        assertTrue(File(temp.root, "recordings/" + fixture.session.id + "/" + fixture.session.chunks.first().fileName).isFile)
    }

    @Test
    fun openNotePinRetainsMaterialsUntilTheEditorAndPreviewReleaseThem() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )
        val activeNote = NoteMaterialUseRegistry.pinNote(fixture.note.id)
        try {
            val held = coordinator.run(job.versionId)
            assertTrue(held.retryable)
            assertTrue(held.records.all {
                it.status == NoteMaterialCleanupStatus.Blocked &&
                    it.reason == "笔记正在查看或编辑，材料清理延后"
            })
            assertTrue(File(temp.root, "notes/" + fixture.note.id + "/note.json").isFile)
            assertTrue(File(temp.root, "notes/" + fixture.note.id + "/assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png").isFile)
            assertTrue(File(temp.root, "recordings/" + fixture.session.id + "/" + fixture.session.chunks.first().fileName).isFile)
        } finally {
            activeNote.close()
        }

        val retried = coordinator.run(job.versionId)
        assertTrue(
            "Unexpected cleanup records after closing the note: ${retried.records}",
            retried.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
    }

    @Test
    fun uncheckpointedMemoryDraftPinsTheFrozenMaterialsUntilItsCheckpointFinishes() = kotlinx.coroutines.runBlocking {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = temp.root
        }
        val fixture = MixedMaterialFixture.install(temp.root)
        val repository = NoteRepository(context)
        repository.initialize()
        val checkpointEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseCheckpoint = kotlinx.coroutines.CompletableDeferred<Unit>()
        repository.checkpointGateForTest = {
            checkpointEntered.complete(Unit)
            releaseCheckpoint.await()
        }
        repository.update(fixture.note.id) { it.withTitle("尚未完成检查点的草稿") }
        val draft = checkNotNull(repository.state.value.documents[fixture.note.id])
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )
        try {
            withTimeout(10_000) { checkpointEntered.await() }
            val held = coordinator.run(job.versionId)

            assertTrue(held.retryable)
            assertTrue(held.records.all {
                it.status == NoteMaterialCleanupStatus.Blocked &&
                    it.reason == "笔记正在查看或编辑，材料清理延后"
            })
            assertTrue(File(temp.root, "notes/" + fixture.note.id + "/note.json").isFile)
            assertTrue(fixture.snapshot.files.all {
                File(temp.root, "note-material-versions/blobs/" + it.sha256).isFile
            })
        } finally {
            releaseCheckpoint.complete(Unit)
        }
        withTimeout(10_000) {
            repository.state.first { it.savedRevisions[fixture.note.id] == draft.revision }
        }

        val retried = coordinator.run(job.versionId)
        assertTrue(retried.records.all { it.status == NoteMaterialCleanupStatus.Failed })
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/note.json").isFile)
        assertTrue(fixture.snapshot.files.all {
            File(temp.root, "note-material-versions/blobs/" + it.sha256).isFile
        })
    }

    @Test
    fun documentExportPinsItsPersistentMaterialsUntilTheOutputCloses() = kotlinx.coroutines.runBlocking {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = temp.root
        }
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )
        val outputEntered = java.util.concurrent.CountDownLatch(1)
        val releaseOutput = java.util.concurrent.CountDownLatch(1)
        val output = object : OutputStream() {
            private var paused = false

            override fun write(value: Int) = pauseOnFirstWrite()

            override fun write(bytes: ByteArray, offset: Int, length: Int) = pauseOnFirstWrite()

            private fun pauseOnFirstWrite() {
                if (paused) return
                paused = true
                outputEntered.countDown()
                check(releaseOutput.await(10, TimeUnit.SECONDS)) { "Export test was not released" }
            }
        }
        var export: kotlinx.coroutines.Deferred<Unit>? = null
        try {
            export = async(Dispatchers.IO) {
                NoteRepository(context).exportDocument(fixture.note) { output }
            }
            assertTrue("Document export never reached its output", outputEntered.await(10, TimeUnit.SECONDS))

            val held = coordinator.run(job.versionId)
            assertTrue(held.retryable)
            assertTrue(held.records.all {
                it.status == NoteMaterialCleanupStatus.Blocked &&
                    it.reason == "笔记正在查看或编辑，材料清理延后"
            })
            assertTrue(File(temp.root, "notes/" + fixture.note.id + "/note.json").isFile)
            assertTrue(File(temp.root, "notes/" + fixture.note.id + "/assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png").isFile)
        } finally {
            releaseOutput.countDown()
        }
        export?.await()

        val completed = coordinator.run(job.versionId)
        assertTrue(completed.records.all { it.status == NoteMaterialCleanupStatus.Completed })
    }

    @Test
    fun activeRecordingPlaybackPinRetainsOnlyItsRecordingMaterials() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )
        val playback = NoteMaterialUseRegistry.pinRecording(fixture.session.id)
        try {
            val held = coordinator.run(job.versionId)
            val recordingRows = held.records.filter { it.path.startsWith("recordings/${fixture.session.id}/") }
            val noteRows = held.records.filterNot { it.path.startsWith("recordings/") }

            assertTrue(recordingRows.isNotEmpty())
            assertTrue(recordingRows.all {
                it.status == NoteMaterialCleanupStatus.Blocked &&
                    it.reason == "材料正在导出、播放或预览，清理延后"
            })
            assertTrue(noteRows.isNotEmpty() && noteRows.all { it.status == NoteMaterialCleanupStatus.Completed })
            assertTrue(File(temp.root, "recordings/${fixture.session.id}/${fixture.session.chunks.first().fileName}").isFile)
        } finally {
            playback.close()
        }

        val retried = coordinator.run(job.versionId)
        assertTrue(retried.records.all { it.status == NoteMaterialCleanupStatus.Completed })
    }

    @Test
    fun activeRecordingBlocksEverySourceUntilASealedRetry() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        var states: List<RecordingSession> = listOf(fixture.session.copy(phase = RecordingPhase.Paused))
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { states },
        )

        val blocked = coordinator.run(job.versionId)
        assertTrue(blocked.retryable)
        assertTrue(blocked.records.filter { it.path.startsWith("recordings/") }.all {
            it.status == NoteMaterialCleanupStatus.Blocked
        })
        assertTrue(File(temp.root, "recordings/" + fixture.session.id + "/" + fixture.session.chunks.first().fileName).isFile)

        states = listOf(fixture.session)
        val retried = coordinator.run(job.versionId)
        assertTrue(
            "Unexpected cleanup records after sealing: ${retried.records}",
            retried.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
    }

    @Test
    fun oneMaterialFailureIsLoggedAndDoesNotBlockOtherMaterialsThenRetries() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        fixture.materials.deleteMaterialBlockedForTest = { file ->
            if (file.path == "document.md") throw IOException("synthetic document delete failure")
        }
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )

        val failed = coordinator.run(job.versionId)
        val document = failed.records.single { it.path == "document.md" }
        val photo = failed.records.single {
            it.path == "assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png"
        }
        assertEquals(NoteMaterialCleanupStatus.Failed, document.status)
        assertEquals("synthetic document delete failure", document.error)
        assertEquals(NoteMaterialCleanupStatus.Completed, photo.status)
        assertTrue(File(temp.root, "note-material-versions/blobs/" + document.sha256).isFile)

        fixture.materials.deleteMaterialBlockedForTest = null
        val retried = coordinator.run(job.versionId)
        assertTrue(
            "Unexpected cleanup records after retry: ${retried.records}",
            retried.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
        assertFalse(File(temp.root, "note-material-versions/" + job.versionId).exists())
    }

    @Test
    fun targetedCleanupRetryUsesExactPathAndHashAndLeavesOtherRecordsForLater() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val target = fixture.snapshot.files.single { it.kind == NoteMaterialKind.Photo }
        val targetBlob = File(temp.root, "note-material-versions/blobs/" + target.sha256)
        val other = fixture.snapshot.files.first { it.path != target.path }
        val otherBlob = File(temp.root, "note-material-versions/blobs/" + other.sha256)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            ledger,
            recordingStates = { listOf(fixture.session) },
        )
        coordinator.register(job.versionId)

        assertThrows(IllegalArgumentException::class.java) {
            coordinator.run(job.versionId, target.path, "0".repeat(64))
        }
        assertTrue(targetBlob.isFile)
        assertTrue(otherBlob.isFile)

        val run = coordinator.run(job.versionId, target.path, target.sha256)
        val records = ledger.load().records.filter { it.versionId == job.versionId }
        assertEquals(NoteMaterialCleanupStatus.Completed, records.single { it.path == target.path }.status)
        assertTrue(records.filterNot { it.path == target.path }.all { it.status == NoteMaterialCleanupStatus.Pending })
        assertFalse(targetBlob.exists())
        assertTrue(otherBlob.isFile)
        assertTrue(run.records.any { it.path == target.path && it.status == NoteMaterialCleanupStatus.Completed })
        assertTrue(File(temp.root, "note-material-versions/" + job.versionId).isDirectory)
    }

    @Test
    fun unreadableUnrelatedRecordingDoesNotStopCleanupOfNonRecordingMaterials() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val unrelatedRecordingId = "88888888-8888-4888-8888-888888888888"
        val unrelatedRecordingFolder = File(temp.root, "recordings/$unrelatedRecordingId")
        assertTrue(unrelatedRecordingFolder.mkdirs())
        File(unrelatedRecordingFolder, "manifest.json").writeText("{ damaged archive }")
        val scan = com.pim.app.recording.RecordingFileStore(File(temp.root, "recordings"))
            .archiveScan(recover = false)
        assertTrue(scan.retainIds?.contains(unrelatedRecordingId) == true)
        assertTrue(scan.archives.any { it.id == unrelatedRecordingId && it.unavailable })
        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            ledger,
            recordingStates = { scan.archives.mapNotNull { it.session } },
            recordingStateKnown = { scan.retainIds != null },
            unavailableRecordingIds = { scan.archives.filter { it.unavailable }.map { it.id }.toSet() },
        ).run(job.versionId)

        val recordingRows = run.records.filter { it.path.startsWith("recordings/") }
        val noteRows = run.records.filterNot { it.path.startsWith("recordings/") }
        assertTrue(noteRows.isNotEmpty() && noteRows.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertTrue(recordingRows.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/note.json").exists())
    }

    @Test
    fun unreadableRecordingArchiveRetainsOnlyThatRecordingMaterial() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        File(temp.root, "recordings/${fixture.session.id}/manifest.json").writeText("{ damaged archive }")
        val scan = com.pim.app.recording.RecordingFileStore(File(temp.root, "recordings"))
            .archiveScan(recover = false)
        assertTrue(scan.archives.any { it.id == fixture.session.id && it.unavailable })
        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { scan.archives.mapNotNull { it.session } },
            recordingStateKnown = { scan.retainIds != null },
            unavailableRecordingIds = { scan.archives.filter { it.unavailable }.map { it.id }.toSet() },
        ).run(job.versionId)

        val recordingRows = run.records.filter { it.path.startsWith("recordings/") }
        val noteRows = run.records.filterNot { it.path.startsWith("recordings/") }
        assertTrue(noteRows.isNotEmpty() && noteRows.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertTrue(recordingRows.all {
            it.status == NoteMaterialCleanupStatus.Blocked &&
                it.reason == "该录音清单无法读取或状态未知，录音原件保留"
        })
        assertTrue(File(temp.root, "recordings/" + fixture.session.id + "/" + fixture.session.chunks.first().fileName).isFile)
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/note.json").exists())
    }

    @Test
    fun newerLocalDraftProtectsTheFixedVersionBodyAndAssets() {
        val fixture = MixedMaterialFixture.install(temp.root)
        fixture.notes.save(fixture.note.nextRevision())
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)

        assertTrue(run.retryable)
        assertTrue(run.records.all { it.status == NoteMaterialCleanupStatus.Failed })
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/note.json").isFile)
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/assets").isDirectory)
    }

    @Test
    fun sharedMaterialsStayBlockedWhileUniqueMaterialsCleanAndRetryAfterReferenceDisappears() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val secondInput = fixture.materials.create(fixture.note.nextRevision(), listOf(fixture.session))
        fixture.materials.prepare(secondInput.id)
        val secondHashes = fixture.materials.uploadSnapshot(secondInput.id).files.map { it.sha256 }.toSet()
        val jobs = NoteUploadStore.at(temp.root)
        val first = completedJob(jobs, fixture.snapshot)
        val second = completedJob(jobs, fixture.materials.uploadSnapshot(secondInput.id))
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )

        val run = coordinator.run(first.versionId)
        assertTrue(run.retryable)
        val shared = run.records.filter { it.sha256 in secondHashes }
        val unique = run.records.filterNot { it.sha256 in secondHashes }
        assertTrue("Expected shared material records", shared.isNotEmpty())
        assertTrue("Expected unique material records", unique.isNotEmpty())
        assertTrue(shared.all { it.status == NoteMaterialCleanupStatus.Blocked })
        assertTrue(unique.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertTrue(shared.all { File(temp.root, "note-material-versions/blobs/" + it.sha256).isFile })
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/note.json").exists())
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/local-index.json").isFile)
        assertNotNull(NoteUploadStore.at(temp.root).read(second.id))

        fixture.materials.deleteVersionMetadata(
            second.versionId,
            fixture.note.id,
            second.serverUpload?.currentVersionId ?: second.serverUpload?.versionId,
        )
        val retried = coordinator.run(first.versionId)
        assertTrue(
            "Unexpected cleanup records after the other version disappears: ${retried.records}",
            retried.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
    }

    @Test
    fun unreadableRecordingArchiveBlocksOnlyItsOwnMaterials() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val recordingManifest = File(
            temp.root,
            "recordings/${fixture.session.id}/manifest.json",
        )
        recordingManifest.writeText("{ damaged archive }")

        val scan = fixture.recordings.archiveScan(recover = false)
        val unavailableRecordingIds = scan.archives.filter { it.unavailable }.map { it.id }.toSet()
        assertTrue(scan.archives.any {
            it.id == fixture.session.id && it.unavailable && !it.manifestMissing
        })
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs = jobs,
            materials = fixture.materials,
            ledger = NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { scan.archives.mapNotNull { it.session } },
            recordingStateKnown = { scan.retainIds != null },
            unavailableRecordingIds = { unavailableRecordingIds },
        )

        val run = coordinator.run(job.versionId)
        val recordingRecords = run.records.filter { it.path.startsWith("recordings/${fixture.session.id}/") }
        val independentRecords = run.records.filterNot { it in recordingRecords }
        val chunkPath = "recordings/${fixture.session.id}/${fixture.session.chunks.first().fileName}"

        assertEquals(fixture.session.chunks.size + 1, recordingRecords.size)
        assertTrue(run.retryable)
        assertTrue(recordingRecords.all {
            it.status == NoteMaterialCleanupStatus.Blocked &&
                it.reason.orEmpty().contains("录音清单")
        })
        assertTrue(independentRecords.isNotEmpty())
        assertTrue(independentRecords.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertFalse(File(temp.root, "notes/${fixture.note.id}/note.json").exists())
        assertFalse(File(temp.root, "notes/${fixture.note.id}/assets/${MixedMaterialFixture.PHOTO_ASSET_ID}.png").exists())
        assertTrue(recordingManifest.isFile)
        assertTrue(File(temp.root, chunkPath).isFile)
        assertTrue(recordingRecords.all { File(temp.root, "note-material-versions/blobs/${it.sha256}").isFile })
        assertTrue(File(temp.root, "notes/${fixture.note.id}/local-index.json").isFile)
    }

    @Test
    fun cleanupLedgerHashMustMatchThePinnedMaterialBeforeItsPathCanBeDeleted() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            ledger,
            recordingStates = { listOf(fixture.session) },
        )
        val registered = coordinator.register(job.versionId)
        val documentHash = fixture.snapshot.files.single { it.path == "document.md" }.sha256
        val photoHash = fixture.snapshot.files.single { it.path == "assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png" }.sha256
        val photoPath = "assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png"
        ledger.replace(NoteMaterialCleanupLedger(registered.map { record ->
            if (record.path == photoPath) record.copy(sha256 = documentHash) else record
        }))

        val run = coordinator.run(job.versionId)
        val photo = run.records.single { it.path == photoPath }

        assertEquals(NoteMaterialCleanupStatus.Failed, photo.status)
        assertTrue(photo.reason.orEmpty().contains("身份"))
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/assets/" + MixedMaterialFixture.PHOTO_ASSET_ID + ".png").isFile)
        assertTrue(File(temp.root, "note-material-versions/blobs/" + photoHash).isFile)
        assertTrue(File(temp.root, "note-material-versions/blobs/" + documentHash).isFile)
    }

    @Test
    fun changedRecordingManifestRetainsTheManifestAndItsPinnedAudioChunk() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val manifestPath = "recordings/${fixture.session.id}/manifest.json"
        val chunkPath = "recordings/${fixture.session.id}/${fixture.session.chunks.first().fileName}"
        val manifestFile = File(temp.root, manifestPath)
        manifestFile.writeBytes(byteArrayOf(' '.code.toByte()) + manifestFile.readBytes())
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            ledger,
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)

        val manifest = run.records.single { it.path == manifestPath }
        val chunk = run.records.single { it.path == chunkPath }
        assertEquals(NoteMaterialCleanupStatus.Failed, manifest.status)
        assertEquals(NoteMaterialCleanupStatus.Failed, chunk.status)
        assertTrue(manifest.reason.orEmpty().contains("身份"))
        assertTrue(chunk.reason.orEmpty().contains("身份"))
        assertTrue(manifestFile.isFile)
        assertTrue(File(temp.root, chunkPath).isFile)
        assertTrue(File(temp.root, "note-material-versions/blobs/${manifest.sha256}").isFile)
        assertTrue(File(temp.root, "note-material-versions/blobs/${chunk.sha256}").isFile)
    }

    @Test
    fun missingRecordingManifestAndChunkCanFinishAnInterruptedCleanup() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val manifestPath = "recordings/${fixture.session.id}/manifest.json"
        val chunkPath = "recordings/${fixture.session.id}/${fixture.session.chunks.first().fileName}"
        assertTrue(File(temp.root, manifestPath).delete())
        assertTrue(File(temp.root, chunkPath).delete())
        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)

        val manifest = run.records.single { it.path == manifestPath }
        val chunk = run.records.single { it.path == chunkPath }
        assertEquals(NoteMaterialCleanupStatus.Completed, manifest.status)
        assertEquals(NoteMaterialCleanupStatus.Completed, chunk.status)
        assertFalse(File(temp.root, "note-material-versions/blobs/${manifest.sha256}").exists())
        assertFalse(File(temp.root, "note-material-versions/blobs/${chunk.sha256}").exists())
    }

    @Test
    fun retryAfterRecordingManifestAndBlobRemovalBeforeLedgerCompletionFinishesVersion() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val manifest = fixture.snapshot.files.single {
            it.path == "recordings/${fixture.session.id}/manifest.json"
        }
        val manifestPath = File(temp.root, manifest.path)
        val manifestBlob = File(temp.root, "note-material-versions/blobs/${manifest.sha256}")
        val releasedBeforeLedgerUpdate = fixture.materials.deleteLocalMaterialIfUnreferenced(
            versionId = job.versionId,
            input = fixture.input,
            file = manifest,
            serverVersionId = job.serverUpload?.currentVersionId ?: job.serverUpload?.versionId,
        )

        assertTrue(releasedBeforeLedgerUpdate > 0L)
        assertFalse(manifestPath.exists())
        assertFalse(manifestBlob.exists())
        val recordingScan = fixture.recordings.archiveScan(recover = false)
        assertTrue(recordingScan.archives.any {
            it.id == fixture.session.id && it.unavailable && it.manifestMissing
        })

        val run = NoteMaterialCleanupCoordinator(
            jobs = jobs,
            materials = fixture.materials,
            ledger = NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { recordingScan.archives.mapNotNull { it.session } },
            recordingStateKnown = { recordingScan.retainIds != null },
            unavailableRecordingIds = { recordingScan.archives.filter { it.unavailable }.map { it.id }.toSet() },
            missingRecordingManifestIds = {
                recordingScan.archives.filter { it.manifestMissing }.map { it.id }.toSet()
            },
        ).run(job.versionId)

        assertFalse(run.retryable)
        assertTrue(
            "Unexpected cleanup records after a recording-manifest crash window: ${run.records}",
            run.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
        assertFalse(File(temp.root, "recordings/${fixture.session.id}").exists())
        assertTrue(File(temp.root, "notes/${fixture.note.id}/local-index.json").isFile)
    }

    @Test
    fun mismatchedRecordingManifestBackupRetainsBothCopiesAndBlocksChunkCleanup() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val manifestPath = "recordings/${fixture.session.id}/manifest.json"
        val manifest = fixture.snapshot.files.single { it.path == manifestPath }
        val manifestFile = File(temp.root, manifestPath)
        val backup = File(manifestFile.path + ".bak")
        val mainBytes = manifestFile.readBytes()
        val wrongBackupBytes = mainBytes + byteArrayOf(' '.code.toByte())
        backup.writeBytes(wrongBackupBytes)

        assertThrows(RecordingMaterialIdentityMismatchException::class.java) {
            fixture.recordings.deleteMaterialPath(
                id = fixture.session.id,
                relativePath = "manifest.json",
                expectedChunk = null,
                expectedSha256 = manifest.sha256,
                expectedSizeBytes = manifest.sizeBytes,
            )
        }

        val chunk = fixture.session.chunks.first()
        val chunkPath = "recordings/${fixture.session.id}/${chunk.fileName}"
        val pinnedChunk = fixture.snapshot.files.single { it.path == chunkPath }
        assertThrows(RecordingMaterialIdentityMismatchException::class.java) {
            fixture.recordings.deleteMaterialPath(
                id = fixture.session.id,
                relativePath = chunk.fileName,
                expectedChunk = chunk,
                expectedSha256 = pinnedChunk.sha256,
                expectedSizeBytes = pinnedChunk.sizeBytes,
                expectedManifestSha256 = manifest.sha256,
                expectedManifestSizeBytes = manifest.sizeBytes,
            )
        }

        assertArrayEquals(mainBytes, manifestFile.readBytes())
        assertArrayEquals(wrongBackupBytes, backup.readBytes())
        assertTrue(File(temp.root, chunkPath).isFile)
    }

    @Test
    fun unexpectedWaveRecoverySidecarRetainsThePinnedChunkAndSidecar() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val manifest = fixture.snapshot.files.single {
            it.path == "recordings/${fixture.session.id}/manifest.json"
        }
        val chunk = fixture.session.chunks.first()
        assertTrue(chunk.fileName.endsWith(".wav"))
        val pinnedChunk = fixture.snapshot.files.single {
            it.path == "recordings/${fixture.session.id}/${chunk.fileName}"
        }
        val chunkFile = fixture.recordings.audioFile(fixture.session.id, chunk)
        val sidecar = File(chunkFile.path + ".partial")
        val sidecarBytes = byteArrayOf(4, 8, 15, 16, 23, 42)
        sidecar.writeBytes(sidecarBytes)
        val chunkBytes = chunkFile.readBytes()

        val failure = assertThrows(IOException::class.java) {
            fixture.recordings.deleteMaterialPath(
                id = fixture.session.id,
                relativePath = chunk.fileName,
                expectedChunk = chunk,
                expectedSha256 = pinnedChunk.sha256,
                expectedSizeBytes = pinnedChunk.sizeBytes,
                expectedManifestSha256 = manifest.sha256,
                expectedManifestSizeBytes = manifest.sizeBytes,
            )
        }

        assertTrue(failure.message.orEmpty().contains("recovery sidecar"))
        assertArrayEquals(chunkBytes, chunkFile.readBytes())
        assertArrayEquals(sidecarBytes, sidecar.readBytes())
    }

    @Test
    fun matchingRecordingManifestBackupCanFinishInterruptedCleanupAndReportsFreedBytes() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val manifestPath = "recordings/${fixture.session.id}/manifest.json"
        val manifest = fixture.snapshot.files.single { it.path == manifestPath }
        val manifestFile = File(temp.root, manifestPath)
        val backup = File(manifestFile.path + ".bak")
        val manifestBytes = manifestFile.readBytes()
        assertTrue(manifestFile.delete())
        backup.writeBytes(manifestBytes)

        val releasedBytes = fixture.recordings.deleteMaterialPath(
            id = fixture.session.id,
            relativePath = "manifest.json",
            expectedChunk = null,
            expectedSha256 = manifest.sha256,
            expectedSizeBytes = manifest.sizeBytes,
        )

        assertEquals(manifest.sizeBytes, releasedBytes)
        assertFalse(manifestFile.exists())
        assertFalse(backup.exists())
    }

    @Test
    fun failedBlobDeleteRecordsPartialFreedBytesAndRetryAddsRemainingBytes() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val pinnedNote = fixture.snapshot.files.single { it.path == "note.json" }
        val noteFile = File(temp.root, "notes/" + fixture.note.id + "/note.json")
        val blobFile = File(temp.root, "note-material-versions/blobs/" + pinnedNote.sha256)
        val sourceBytes = noteFile.length()
        val blobBytes = blobFile.length()
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val coordinator = NoteMaterialCleanupCoordinator(jobs, fixture.materials, ledger)
        fixture.materials.deleteBlobBlockedForTest = { hash ->
            if (hash == pinnedNote.sha256) throw IllegalStateException("synthetic blob delete failure")
        }

        val failed = coordinator.run(job.versionId, pinnedNote.path, pinnedNote.sha256)
            .records.single { it.path == pinnedNote.path }

        assertEquals(NoteMaterialCleanupStatus.Failed, failed.status)
        assertEquals(NoteMaterialCleanupStage.Deleting, failed.stage)
        assertTrue(failed.error.orEmpty().contains("synthetic blob delete failure"))
        assertEquals(sourceBytes, failed.releasedBytes)
        assertFalse(noteFile.exists())
        assertTrue(blobFile.isFile)
        assertTrue(File(temp.root, "notes/" + fixture.note.id + "/local-index.json").isFile)

        fixture.materials.deleteBlobBlockedForTest = null
        val completed = coordinator.run(job.versionId, pinnedNote.path, pinnedNote.sha256)
            .records.single { it.path == pinnedNote.path }

        assertEquals(NoteMaterialCleanupStatus.Completed, completed.status)
        assertEquals(sourceBytes + blobBytes, completed.releasedBytes)
        assertFalse(blobFile.exists())
    }

    @Test
    fun cleanupRetryCompletesWhenBlobWasDeletedBeforeLedgerCompletion() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        )
        coordinator.register(job.versionId)
        val pinnedNote = fixture.snapshot.files.single { it.path == "note.json" }

        fixture.materials.deleteLocalMaterialIfUnreferenced(
            versionId = job.versionId,
            input = fixture.input,
            file = pinnedNote,
            serverVersionId = job.serverUpload?.currentVersionId,
        )

        assertFalse(File(temp.root, "note-material-versions/blobs/${pinnedNote.sha256}").exists())
        assertFalse(File(temp.root, "notes/${fixture.note.id}/note.json").exists())
        val retried = coordinator.run(job.versionId)

        assertTrue(
            "Unexpected cleanup records after interrupted deletion: ${retried.records}",
            retried.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
        assertFalse(File(temp.root, "note-material-versions/${job.versionId}").exists())
    }

    @Test
    fun noteManifestBackupMustMatchPinnedIdentityBeforeAtomicDelete() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val pinnedNote = fixture.snapshot.files.single { it.path == "note.json" }
        val noteFile = File(temp.root, "notes/${fixture.note.id}/note.json")
        val backup = File(noteFile.path + ".bak")
        val mismatchedBytes = noteFile.readBytes() + byteArrayOf(' '.code.toByte())
        assertTrue(noteFile.delete())
        backup.writeBytes(mismatchedBytes)

        assertThrows(NoteMaterialIdentityMismatchException::class.java) {
            fixture.notes.deletePersistedMaterial(
                fixture.note,
                "note.json",
                "server-version",
                pinnedNote.sha256,
                pinnedNote.sizeBytes,
            )
        }

        assertFalse(noteFile.exists())
        assertArrayEquals(mismatchedBytes, backup.readBytes())
        assertFalse(File(noteFile.parentFile, "local-index.json").exists())
    }

    @Test
    fun noteAtomicBackupMustMatchThePinnedIdentityBeforeCleanupCanRemoveIt() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val noteFile = File(temp.root, "notes/${fixture.note.id}/note.json")
        val backup = File(noteFile.path + ".bak")
        backup.writeBytes(byteArrayOf(' '.code.toByte()) + noteFile.readBytes())
        assertTrue(backup.length() > 0)
        assertTrue(noteFile.delete())

        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)
        val note = run.records.single { it.path == "note.json" }

        assertEquals(NoteMaterialCleanupStatus.Failed, note.status)
        assertTrue(note.reason.orEmpty().contains("身份"))
        assertTrue(backup.isFile || noteFile.isFile)
    }

    @Test
    fun matchingNoteAtomicBackupIsDeletedAndBothCopiesAreCounted() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val note = fixture.snapshot.files.single { it.path == "note.json" }
        val noteFile = File(temp.root, "notes/${fixture.note.id}/note.json")
        val backup = File(noteFile.path + ".bak")
        backup.writeBytes(noteFile.readBytes())
        val expectedReleasedBytes = expectedNoteRecordReleasedBytes(
            temp.root, fixture.note.id, job.versionId, note.sha256, noteFile.length() + backup.length(),
        )

        val run = NoteMaterialCleanupCoordinator(
            jobs, fixture.materials, NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)
        val deleted = run.records.single { it.path == "note.json" }

        assertEquals(NoteMaterialCleanupStatus.Completed, deleted.status)
        assertEquals(expectedReleasedBytes, deleted.releasedBytes)
        assertFalse(noteFile.exists())
        assertFalse(backup.exists())
    }

    @Test
    fun mismatchedNoteAtomicBackupKeepsBothManifestCopies() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val noteFile = File(temp.root, "notes/${fixture.note.id}/note.json")
        val backup = File(noteFile.path + ".bak")
        val mismatchedBytes = "different backup identity".toByteArray()
        backup.writeBytes(mismatchedBytes)

        val run = NoteMaterialCleanupCoordinator(
            jobs, fixture.materials, NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)
        val manifestRecord = run.records.single { it.path == "note.json" }

        assertEquals(NoteMaterialCleanupStatus.Failed, manifestRecord.status)
        assertTrue(manifestRecord.reason.orEmpty().contains("材料身份"))
        assertTrue(noteFile.isFile)
        assertArrayEquals(mismatchedBytes, backup.readBytes())
    }

    @Test
    fun matchingBackupWithoutPrimaryCanBeRemovedAndCountsItsBytes() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val noteDescriptor = fixture.snapshot.files.single { it.path == "note.json" }
        val noteFile = File(temp.root, "notes/${fixture.note.id}/note.json")
        val backup = File(noteFile.path + ".bak")
        backup.writeBytes(noteFile.readBytes())
        assertTrue(noteFile.delete())
        val expectedReleasedBytes = expectedNoteRecordReleasedBytes(
            temp.root, fixture.note.id, job.versionId, noteDescriptor.sha256, backup.length(),
        )

        val run = NoteMaterialCleanupCoordinator(
            jobs, fixture.materials, NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)
        val manifestRecord = run.records.single { it.path == "note.json" }

        assertEquals(NoteMaterialCleanupStatus.Completed, manifestRecord.status)
        assertEquals(expectedReleasedBytes, manifestRecord.releasedBytes)
        assertFalse(noteFile.exists())
        assertFalse(backup.exists())
        assertTrue(File(temp.root, "notes/${fixture.note.id}/local-index.json").isFile)
    }

    @Test
    fun settingsInspectionRegistersEachCompleteReceiptMaterialWithoutDeletingItWhenDisabled() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val root = File(temp.root, "storage-inspection").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = root
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        }
        val preferences = app.getSharedPreferences("note-storage-settings", android.content.Context.MODE_PRIVATE)
        val originalAutoCleanup = preferences.getBoolean("note_material_auto_cleanup", true)
        val fixture = MixedMaterialFixture.install(root)
        val jobs = NoteUploadStore.at(root)
        val job = completedJob(jobs, fixture.snapshot)
        val repository = com.pim.app.ui.settings.NoteStorageRepository(context)
        try {
            repository.setAutoCleanupEnabled(false)

            val state = kotlinx.coroutines.runBlocking { repository.readState() }
            val records = state.cleanupRecords.filter { it.versionId == job.versionId }

            assertEquals(fixture.snapshot.files.size, records.size)
            assertTrue(records.all { it.status == NoteMaterialCleanupStatus.Pending })
            assertEquals(fixture.snapshot.sizeBytes, state.protectedBytes)
            assertTrue(records.all { it.receipt == "Uploaded" })
            assertTrue(records.all { it.serverVersionId == job.serverUpload?.versionId })
            assertTrue(records.all { it.sharedReferenceStatus == "无其他本机版本引用" })
            assertTrue(records.all { it.reason == "自动清理已关闭，完整回执已保存，本机原件保留" })
            assertTrue(File(root, "notes/${fixture.note.id}/note.json").isFile)
            assertTrue(fixture.snapshot.files.all { File(root, "note-material-versions/blobs/${it.sha256}").isFile })
        } finally {
            preferences.edit().putBoolean("note_material_auto_cleanup", originalAutoCleanup).apply()
        }
    }

    @Test
    fun storageInspectionShowsUnreadableRecordingReasonOnOnlyItsMaterialRows() {
        val app = ApplicationProvider.getApplicationContext<TestPimApp>()
        val root = File(temp.root, "storage-recording-reason").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = root
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        }
        val preferences = app.getSharedPreferences("note-storage-settings", android.content.Context.MODE_PRIVATE)
        val originalAutoCleanup = preferences.getBoolean("note_material_auto_cleanup", true)
        val fixture = MixedMaterialFixture.install(root)
        val jobs = NoteUploadStore.at(root)
        val job = completedJob(jobs, fixture.snapshot)
        File(root, "recordings/${fixture.session.id}/manifest.json").writeText("{ damaged recording archive }")

        try {
            preferences.edit().putBoolean("note_material_auto_cleanup", true).apply()
            val state = kotlinx.coroutines.runBlocking {
                com.pim.app.ui.settings.NoteStorageRepository(context).readState()
            }
            val recordingRows = state.cleanupRecords.filter {
                it.versionId == job.versionId && it.path.startsWith("recordings/${fixture.session.id}/")
            }
            val independentRows = state.cleanupRecords.filterNot { it in recordingRows }

            assertTrue(recordingRows.isNotEmpty())
            assertTrue(recordingRows.all {
                it.reason.orEmpty().contains("录音清单损坏或无法读取") &&
                    it.status == NoteMaterialCleanupStatus.Pending
            })
            assertTrue(independentRows.isNotEmpty())
            assertTrue(independentRows.all { it.reason == null })
            assertTrue(File(root, "notes/${fixture.note.id}/note.json").isFile)
        } finally {
            preferences.edit().putBoolean("note_material_auto_cleanup", originalAutoCleanup).apply()
        }
    }

    @Test
    fun enablingAutomaticCleanupSchedulesPreviouslyCompletedReceipts() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        workManagerRule.initialize(app)
        val fixture = MixedMaterialFixture.install(app.noBackupFilesDir)
        val store = NoteUploadStore.at(app.noBackupFilesDir)
        val job = completedJob(store, fixture.snapshot)
        val repository = com.pim.app.ui.settings.NoteStorageRepository(app)
        val original = repository.autoCleanupEnabled()
        val workManager = WorkManager.getInstance(app)
        val uniqueWorkName = "note-material-cleanup-${job.versionId}"
        val staleDelayedWork = OneTimeWorkRequestBuilder<NoteMaterialCleanupWorker>()
            .setInputData(workDataOf(NoteMaterialCleanupWorker.VERSION_ID to job.versionId))
            .setInitialDelay(1, TimeUnit.DAYS)
            .build()
        try {
            repository.setAutoCleanupEnabled(false)
            workManager.enqueueUniqueWork(
                uniqueWorkName,
                ExistingWorkPolicy.KEEP,
                staleDelayedWork,
            ).result.get()
            repository.setAutoCleanupEnabled(true)

            val staleState = workManager.getWorkInfoById(staleDelayedWork.id).get()?.state
            val scheduled = workManager.getWorkInfosForUniqueWork(uniqueWorkName).get()
            assertTrue(staleState == null || staleState == WorkInfo.State.CANCELLED)
            assertTrue(
                "Re-enabling cleanup must leave a replacement work item after cancelling stale delayed work",
                scheduled.any { it.id != staleDelayedWork.id && it.state != WorkInfo.State.CANCELLED },
            )
        } finally {
            repository.setAutoCleanupEnabled(false)
            workManager.cancelUniqueWork(uniqueWorkName).result.get()
            File(app.noBackupFilesDir, "notes/${fixture.note.id}").deleteRecursively()
            File(app.noBackupFilesDir, "note-material-versions/${fixture.snapshot.versionId}").deleteRecursively()
            fixture.snapshot.files.forEach { file ->
                runCatching { NoteMaterialStore.at(app.noBackupFilesDir).deleteBlob(file.sha256) }
            }
            File(app.noBackupFilesDir, "recordings/${fixture.session.id}").deleteRecursively()
            File(app.noBackupFilesDir, "note-uploads/${job.id}.json").delete()
            File(app.noBackupFilesDir, "note-uploads/${job.id}.json.bak").delete()
            app.getSharedPreferences("note-storage-settings", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("note_material_auto_cleanup", original).apply()
        }
    }

    @Test
    fun cleanupWorkerRecordsPreflightFailureAndKeepsEveryPersistedMaterial() {
        val app = ApplicationProvider.getApplicationContext<TestPimApp>()
        val fixture = MixedMaterialFixture.install(app.noBackupFilesDir)
        val jobs = NoteUploadStore.at(app.noBackupFilesDir)
        val job = completedJob(jobs, fixture.snapshot)
        val ledger = NoteMaterialCleanupStore.at(app.noBackupFilesDir)
        NoteMaterialCleanupCoordinator(jobs, fixture.materials, ledger).register(job.versionId)
        File(app.noBackupFilesDir, "note-material-versions/${job.versionId}/input.json")
            .writeText("{ damaged fixed input")

        try {
            val worker = TestListenableWorkerBuilder<NoteMaterialCleanupWorker>(app)
                .setInputData(workDataOf(NoteMaterialCleanupWorker.VERSION_ID to job.versionId))
                .build()
            val result = kotlinx.coroutines.runBlocking { worker.doWork() }
            val records = ledger.load().records.filter { it.versionId == job.versionId }

            assertEquals(ListenableWorker.Result.retry(), result)
            assertTrue(records.isNotEmpty())
            assertTrue(records.all {
                it.status == NoteMaterialCleanupStatus.Failed &&
                    it.reason == "清理检查失败，材料原件保留，可重试" && it.error.orEmpty().isNotBlank()
            })
            assertTrue(File(app.noBackupFilesDir, "notes/${fixture.note.id}/note.json").isFile)
            assertTrue(File(app.noBackupFilesDir, "recordings/${fixture.session.id}/${fixture.session.chunks.first().fileName}").isFile)
            assertTrue(fixture.snapshot.files.all {
                File(app.noBackupFilesDir, "note-material-versions/blobs/${it.sha256}").isFile
            })
        } finally {
            runCatching {
                ledger.replace(NoteMaterialCleanupLedger(ledger.load().records.filterNot { it.versionId == job.versionId }))
            }
            runCatching { File(app.noBackupFilesDir, "notes/${fixture.note.id}").deleteRecursively() }
            runCatching { File(app.noBackupFilesDir, "note-material-versions/${job.versionId}").deleteRecursively() }
            runCatching { File(app.noBackupFilesDir, "recordings/${fixture.session.id}").deleteRecursively() }
            fixture.snapshot.files.forEach { file -> runCatching { fixture.materials.deleteBlob(file.sha256) } }
            File(app.noBackupFilesDir, "note-uploads/${job.id}.json").delete()
            File(app.noBackupFilesDir, "note-uploads/${job.id}.json.bak").delete()
        }
    }

    @Test
    fun retryAfterBlobRemovalBeforeLedgerCompletionFinishesThatMaterialIdempotently() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val input = fixture.materials.read(job.versionId)
        val photo = fixture.snapshot.files.single { it.kind == NoteMaterialKind.Photo }
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            ledger,
            recordingStates = { listOf(fixture.session) },
        )
        coordinator.register(job.versionId)

        // Simulate a process death after source and blob removal but before Completed is persisted.
        fixture.materials.deleteLocalMaterialIfUnreferenced(
            versionId = job.versionId,
            input = input,
            file = photo,
            serverVersionId = job.serverUpload?.currentVersionId ?: job.serverUpload?.versionId,
        )

        val run = coordinator.run(job.versionId)
        val photoRecord = run.records.single { it.path == photo.path }

        assertEquals(NoteMaterialCleanupStatus.Completed, photoRecord.status)
        assertTrue(run.records.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertFalse(File(temp.root, "notes/${fixture.note.id}/${photo.path}").exists())
        assertFalse(File(temp.root, "note-material-versions/blobs/${photo.sha256}").exists())
    }

    @Test
    fun retryAfterCompletedLedgerBeforeMetadataRemovalDeletesVersionMetadata() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val ledger = NoteMaterialCleanupStore.at(temp.root)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs, fixture.materials, ledger, recordingStates = { listOf(fixture.session) },
        )
        val registered = coordinator.register(job.versionId)
        val releasedBytes = fixture.snapshot.files.associate { file ->
            file.path to fixture.materials.deleteLocalMaterialIfUnreferenced(
                versionId = job.versionId,
                input = fixture.input,
                file = file,
                serverVersionId = job.serverUpload?.currentVersionId ?: job.serverUpload?.versionId,
            )
        }
        ledger.replaceVersion(job.versionId, registered.map { record ->
            record.copy(
                status = NoteMaterialCleanupStatus.Completed,
                stage = NoteMaterialCleanupStage.Completed,
                releasedBytes = releasedBytes.getValue(record.path),
            )
        })
        assertTrue(File(temp.root, "note-material-versions/${job.versionId}").isDirectory)

        val retried = coordinator.run(job.versionId)

        assertFalse(retried.retryable)
        assertTrue(retried.records.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertFalse(File(temp.root, "note-material-versions/${job.versionId}").exists())
        assertTrue(File(temp.root, "notes/${fixture.note.id}/local-index.json").isFile)
    }

    @Test
    fun cloudOnlyIndexCanBeRestoredWithValidatedAssetsAfterPersistentMaterialsAreRemoved() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val assets = fixture.snapshot.files.filter { it.path.startsWith("assets/") }.associate { it.path to fixture.pinnedBytes(it) }
        fixture.notes.deletePersistedMaterial(fixture.note, "note.json", "server-version")
        assets.keys.forEach { path -> fixture.notes.deletePersistedMaterial(fixture.note, path, "server-version") }
        assertTrue(fixture.notes.entries().single().cloudOnly)

        fixture.notes.installCloudDocument(fixture.note, assets)
        assertEquals(fixture.note, fixture.notes.read(fixture.note.id))
        assertTrue(fixture.notes.photoFile(fixture.note.id, MixedMaterialFixture.PHOTO_ASSET_ID).isFile)
    }

    @Test
    fun failedCloudInstallBindingCallbackRestoresCloudOnlyIndexAndCanBeRetried() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val assets = fixture.snapshot.files.filter { it.path.startsWith("assets/") }
            .associate { it.path to fixture.pinnedBytes(it) }
        fixture.notes.deletePersistedMaterial(fixture.note, "note.json", "server-version")
        assets.keys.forEach { path ->
            fixture.notes.deletePersistedMaterial(fixture.note, path, "server-version")
        }
        assertTrue(fixture.notes.entries().single().cloudOnly)

        val failed = runCatching {
            fixture.notes.installCloudDocument(
                fixture.note,
                assets,
                onCloudDocumentInstalled = { throw java.io.IOException("binding storage failed") },
            )
        }.exceptionOrNull()
        assertTrue(failed is java.io.IOException)
        assertTrue(fixture.notes.entries().single().cloudOnly)
        assertFalse(File(temp.root, "${fixture.note.id}/note.json").exists())

        fixture.notes.installCloudDocument(fixture.note, assets)
        assertEquals(fixture.note, fixture.notes.read(fixture.note.id))
        assertTrue(fixture.notes.photoFile(fixture.note.id, MixedMaterialFixture.PHOTO_ASSET_ID).isFile)
    }

    private fun expectedNoteRecordReleasedBytes(
        root: File,
        noteId: String,
        versionId: String,
        noteSha256: String,
        noteCopiesBytes: Long,
    ): Long {
        val blobBytes = File(root, "note-material-versions/blobs/$noteSha256").length()
        val versionMetadataBytes = fileTreeBytes(File(root, "note-material-versions/$versionId"))
        val editHistoryBytes = listOf(
            File(root, "notes/.edit-history/$noteId.json"),
            File(root, "notes/.edit-history/$noteId.json.bak"),
        ).sumOf { if (it.isFile) it.length() else 0L }
        return noteCopiesBytes + blobBytes + versionMetadataBytes + editHistoryBytes
    }

    private fun fileTreeBytes(directory: File): Long =
        if (!directory.exists()) 0L else directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun completedJob(store: NoteUploadStore, snapshot: NoteUploadSnapshot): NoteUploadJob {
        val created = store.create(
            snapshot,
            "https://pim.example.test",
            "11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222",
        )
        val limits = NoteMaterialUploadLimitsDto(
            maxFiles = 2048,
            maxMetadataCharacters = 1_000_000,
            maxPendingVersions = 32,
            maxUserReservedBytes = 1_000_000_000,
            maxVersionBytes = 1_000_000_000,
            maxVersionsPerUser = 256,
            partSizeBytes = 1_048_576,
            uploadExpiryHours = 24,
        )
        val files = snapshot.files.mapIndexed { index, file ->
            val partCount = ((file.sizeBytes + limits.partSizeBytes - 1) / limits.partSizeBytes).toInt()
            NoteMaterialUploadFileDto(
                index = index,
                kind = file.kind.name,
                partCount = partCount,
                path = file.path,
                sha256 = file.sha256,
                sizeBytes = file.sizeBytes,
                uploadedParts = (0 until partCount).toList(),
            )
        }
        val receipt = NoteMaterialUploadDto(
            baseVersionId = created.baseVersionId,
            createdAt = "2026-12-24T00:00:00Z",
            currentVersionId = snapshot.versionId,
            expiresAt = "2026-12-31T00:00:00Z",
            files = files,
            hasConflict = false,
            isCurrent = true,
            limits = limits,
            noteId = snapshot.noteId,
            phase = "Uploaded",
            versionId = snapshot.versionId,
        )
        return store.update(created.id) {
            it.copy(
                phase = NoteUploadPhase.Uploaded,
                uploadedBytes = snapshot.sizeBytes,
                serverUpload = receipt,
            )
        }
    }
}
