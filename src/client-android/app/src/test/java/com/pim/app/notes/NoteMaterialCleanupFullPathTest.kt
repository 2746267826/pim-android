package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingMaterialIdentityMismatchException
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import java.io.File
import java.io.IOException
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteMaterialCleanupFullPathTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun authorizedCleanupRemovesBodyAssetsRecordingsManifestAndBlobsButKeepsIndexAndBindingFiles() {
        val fixture = MixedMaterialFixture.install(temp.root)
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
        assertTrue(NoteFileStore(File(temp.root, "notes")).entries().single().cloudOnly)
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/note.json").exists())
        assertFalse(File(temp.root, "notes/" + fixture.note.id + "/assets").exists())
        assertFalse(File(temp.root, "recordings/" + fixture.session.id).exists())
        assertTrue(NoteUploadStore.at(temp.root).read(job.id).phase == NoteUploadPhase.Uploaded)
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
        val target = fixture.snapshot.files.single { it.path.startsWith("assets/") }
        val targetBlob = File(temp.root, "note-material-versions/blobs/" + target.sha256)
        val other = fixture.snapshot.files.first { it.path != target.path }
        val otherBlob = File(temp.root, "note-material-versions/blobs/" + other.sha256)
        val coordinator = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            ledger,
            recordingStates = { listOf(fixture.session) },
        )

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

        fixture.materials.deleteVersionMetadata(second.versionId)
        val retried = coordinator.run(first.versionId)
        assertTrue(
            "Unexpected cleanup records after the other version disappears: ${retried.records}",
            retried.records.all { it.status == NoteMaterialCleanupStatus.Completed },
        )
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
    fun retryAfterBlobRemovalBeforeLedgerCompletionFinishesThatMaterialIdempotently() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = completedJob(jobs, fixture.snapshot)
        val input = fixture.materials.read(job.versionId)
        val photo = fixture.snapshot.files.single { it.path.startsWith("assets/") }
        fixture.materials.deleteLocalMaterialIfUnreferenced(
            versionId = job.versionId,
            input = input,
            file = photo,
            serverVersionId = job.serverUpload?.currentVersionId ?: job.serverUpload?.versionId,
        )

        val run = NoteMaterialCleanupCoordinator(
            jobs,
            fixture.materials,
            NoteMaterialCleanupStore.at(temp.root),
            recordingStates = { listOf(fixture.session) },
        ).run(job.versionId)
        val photoRecord = run.records.single { it.path == photo.path }

        assertEquals(NoteMaterialCleanupStatus.Completed, photoRecord.status)
        assertTrue(run.records.all { it.status == NoteMaterialCleanupStatus.Completed })
        assertFalse(File(temp.root, "notes/${fixture.note.id}/${photo.path}").exists())
        assertFalse(File(temp.root, "note-material-versions/blobs/${photo.sha256}").exists())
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

    private fun completedJob(store: NoteUploadStore, snapshot: NoteUploadSnapshot): NoteUploadJob {
        val created = store.create(
            snapshot,
            "https://pim.example.test",
            "11111111-1111-4111-8111-111111111111",
            "owner",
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
