package com.pim.app.notes

import com.pim.app.recording.RecordingFileStore
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.network.ApiService
import com.pim.core.network.BoundUploadSession
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.pim.app.TestPimApp::class)
class NoteRetentionTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "11111111-1111-4111-8111-111111111111"
    private val server = "https://synthetic.invalid"
    private val binding = BoundUploadSession(server, owner)

    @Test fun uploadedVersionCleansFixedCopiesAndKeepsServerReceipt() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val history = NoteEditHistoryStore(File(temp.root, "notes/.edit-history"))
        history.save(NoteEditHistory.initial(fixture.note))
        val job = uploadedJob(fixture.snapshot, jobs)
        val serverApi = FakeVersionServer(versionDto(fixture.snapshot))

        val cleaned = engine(fixture, jobs, serverApi.api).attempt(job.id)

        assertEquals(NoteRetentionState.Cleaned, cleaned.retention.state)
        assertNotNull(cleaned.serverUpload)
        assertEquals(NoteUploadPhase.Uploaded, cleaned.phase)
        assertEquals(job.inputSha256, cleaned.inputSha256)
        assertEquals(job.manifestSha256, cleaned.manifestSha256)
        assertNotNull(cleaned.retention.cloudVerifiedAtMillis)
        assertTrue(cleaned.retention.deletedPaths > 0)
        assertTrue(cleaned.retention.releasedBytes > 0)
        assertFalse("笔记正文应清理", File(temp.root, "notes/${fixture.note.id}").exists())
        assertFalse("固定版本应清理", File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").exists())
        assertFalse("录音会话应清理", File(temp.root, "recordings/${fixture.session.id}").exists())
        assertFalse("编辑历史应清理", File(temp.root, "notes/.edit-history/${fixture.note.id}.json").exists())
        fixture.snapshot.files.forEach { file ->
            assertFalse("未被其他版本引用的 Blob 应回收：${file.path}",
                File(temp.root, "note-material-versions/blobs/${file.sha256}").exists())
        }
        assertEquals(1, serverApi.reads)
        assertEquals(NoteRetentionState.Cleaned, NoteUploadStore.at(temp.root).read(job.id).retention.state)
    }

    @Test fun completeConflictKeepsEveryLocalArtifactUntilResolved() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs, phase = NoteUploadPhase.Conflict,
            conflict = true, current = "99999999-9999-4999-8999-999999999999", isCurrent = false)
        val serverApi = FakeVersionServer(versionDto(fixture.snapshot,
            phase = "Conflict", conflict = true, current = "99999999-9999-4999-8999-999999999999", isCurrent = false))

        val protected = engine(fixture, jobs, serverApi.api).attempt(job.id)

        assertEquals(NoteRetentionState.Protected, protected.retention.state)
        assertTrue(protected.retention.reason.orEmpty().contains("冲突"))
        assertTrue(protected.retention.crossDeviceResolutionBlocked)
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)
        assertTrue(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").isDirectory)
        assertTrue(File(temp.root, "recordings/${fixture.session.id}").isDirectory)
        assertEquals(0, serverApi.reads)
    }

    @Test fun anotherCurrentStaleReceiptAndChangedRevisionAllKeepOriginals() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)

        val another = versionDto(fixture.snapshot, current = "99999999-9999-4999-8999-999999999999", isCurrent = false)
        val first = engine(fixture, jobs, FakeVersionServer(another).api).attempt(job.id)
        assertEquals(NoteRetentionState.Protected, first.retention.state)
        assertTrue(first.retention.reason.orEmpty().contains("另一个 current"))
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)

        val changedDigest = NoteMaterialVersionDto(
            fixture.snapshot.inputJson + " ",
            fixture.snapshot.manifestJson,
            uploadedReceipt(fixture.snapshot),
        )
        val second = engine(fixture, jobs, FakeVersionServer(changedDigest).api).attempt(job.id)
        assertEquals(NoteRetentionState.Protected, second.retention.state)
        assertTrue(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").isDirectory)

        val files = NoteFileStore(File(temp.root, "notes"))
        files.save(fixture.note.nextRevision())
        val third = engine(fixture, jobs, FakeVersionServer(versionDto(fixture.snapshot)).api).attempt(job.id)
        assertEquals(NoteRetentionState.Protected, third.retention.state)
        assertTrue(third.retention.reason.orEmpty().contains("更新修订"))
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)
    }

    @Test fun sharedBlobAndRecordingSurviveUntilLastLocalVersionIsCleaned() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val materials = NoteMaterialStore.at(temp.root)
        val notes = NoteFileStore(File(temp.root, "notes"))
        val secondNote = fixture.note.nextRevision()
        val second = materials.create(secondNote, listOf(fixture.session))
        materials.prepare(second.id)
        val secondSnapshot = materials.uploadSnapshot(second.id)
        val sharedHashes = fixture.snapshot.files.map { it.sha256 }.toSet()
            .intersect(secondSnapshot.files.map { it.sha256 }.toSet())
        assertTrue("夹具应共享照片、手写和录音 Blob", sharedHashes.isNotEmpty())
        notes.save(secondNote)
        assertFalse("夹具准备当前笔记后应可模拟正文已先清理", !File(temp.root, "notes/${fixture.note.id}").isDirectory)
        File(temp.root, "notes/${fixture.note.id}").deleteRecursively()

        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val cleaned = engine(fixture, jobs, FakeVersionServer(versionDto(fixture.snapshot)).api).attempt(job.id)

        assertEquals(NoteRetentionState.Cleaned, cleaned.retention.state)
        assertFalse(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").exists())
        assertTrue("仍被另一版本引用的录音必须保留",
            File(temp.root, "recordings/${fixture.session.id}").isDirectory)
        assertTrue(File(temp.root, "note-material-versions/${second.id}").isDirectory)
        sharedHashes.forEach { hash ->
            assertTrue("仍被另一版本引用的 Blob 必须保留：$hash",
                File(temp.root, "note-material-versions/blobs/$hash").isFile)
        }
    }

    @Test fun activeEditorExportOrPlaybackHoldAndAccountSwitchProtect() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val usage = NoteMaterialUsage()
        val api = FakeVersionServer(versionDto(fixture.snapshot)).api

        usage.acquire("note:${fixture.note.id}").use {
            val held = engine(fixture, jobs, api, usage = usage).attempt(job.id)
            assertEquals(NoteRetentionState.Protected, held.retention.state)
            assertTrue(held.retention.reason.orEmpty().contains("编辑"))
        }
        usage.acquire("version:${fixture.snapshot.versionId}").use {
            val held = engine(fixture, jobs, api, usage = usage).attempt(job.id)
            assertEquals(NoteRetentionState.Protected, held.retention.state)
            assertTrue(held.retention.reason.orEmpty().contains("导出"))
        }
        val other = BoundUploadSession(server, "22222222-2222-4222-8222-222222222222")
        val switched = engine(fixture, jobs, api, target = other).attempt(job.id)
        assertEquals(NoteRetentionState.Protected, switched.retention.state)
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)

        val cleaned = engine(fixture, jobs, api, usage = usage).attempt(job.id)
        assertEquals(NoteRetentionState.Cleaned, cleaned.retention.state)
    }

    @Test fun cleanupFailureRetainsOriginalsAndRetryFinishesIdempotently() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val blocker = File(temp.root, "notes/.retention-staging")
        blocker.writeText("blocked")

        val failed = engine(fixture, jobs, FakeVersionServer(versionDto(fixture.snapshot)).api).attempt(job.id)

        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertTrue(failed.retention.reason.orEmpty().contains("清理失败"))
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)
        assertTrue(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").isDirectory)

        blocker.delete()
        val retried = engine(fixture, jobs, FakeVersionServer(versionDto(fixture.snapshot)).api).attempt(job.id)
        assertEquals(NoteRetentionState.Cleaned, retried.retention.state)
        assertFalse(File(temp.root, "notes/${fixture.note.id}").exists())
        assertEquals(retried, engine(fixture, jobs, FakeVersionServer(versionDto(fixture.snapshot)).api).attempt(job.id))
    }

    @Test fun uncommittedDiscardFailureRestoresEveryPendingCopy() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val api = FakeVersionServer(versionDto(fixture.snapshot)).api
        val discard: (File) -> NoteRetentionStaging.DiscardOutcome = { file ->
            if (file.name.startsWith(fixture.snapshot.versionId)) {
                NoteRetentionStaging.DiscardOutcome.NotDeleted("模拟磁盘忙，删除尚未提交")
            } else {
                NoteRetentionStaging.discard(file)
            }
        }

        val failed = engine(fixture, jobs, api, discard = discard).attempt(job.id)

        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertTrue(failed.retention.reason.orEmpty().contains("删除未提交"))
        assertFalse(failed.retention.versionCopyReleased)
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)
        assertTrue(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").isDirectory)
        assertTrue(File(temp.root, "recordings/${fixture.session.id}").isDirectory)
        assertTrue("未提交删除时 Blob 也不能回收",
            File(temp.root, "note-material-versions/blobs/${fixture.snapshot.files.first().sha256}").isFile)
    }

    @Test fun committedPartialNoteDeletionIsNeverRestoredAsCompleteCopy() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val api = FakeVersionServer(versionDto(fixture.snapshot)).api
        val notesRoot = File(temp.root, "notes")
        val discard: (File) -> NoteRetentionStaging.DiscardOutcome = { file ->
            if (file.name.startsWith(fixture.note.id)) {
                val deleting = File(file.parentFile, "${file.name.removeSuffix(".pending")}.deleting")
                check(file.renameTo(deleting)) { "测试未能提交删除状态" }
                NoteRetentionStaging.DiscardOutcome.Incomplete("模拟删到一半失败")
            } else {
                NoteRetentionStaging.discard(file)
            }
        }

        val failed = engine(fixture, jobs, api, discard = discard).attempt(job.id)

        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertTrue(failed.retention.reason.orEmpty().contains("删除已提交"))
        assertTrue(failed.retention.versionCopyReleased)
        assertFalse("部分删除的正文不能被放回正式目录", File(notesRoot, fixture.note.id).exists())
        assertTrue(File(notesRoot, ".retention-staging").listFiles().orEmpty().any {
            it.isDirectory && it.name.startsWith(fixture.note.id) && it.name.endsWith(".deleting")
        })

        val problems = NoteRetentionStaging.recoverLocked(notesRoot)
        assertTrue(problems.isEmpty())
        assertFalse(File(notesRoot, ".retention-staging").listFiles().orEmpty().any {
            it.isDirectory && it.name.startsWith(fixture.note.id)
        })
    }

    @Test fun newRevisionSavedDuringCloudVerificationIsNeverCleaned() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val notes = NoteFileStore(File(temp.root, "notes"))
        val newer = fixture.note.nextRevision()
        val serverApi = FakeVersionServer(versionDto(fixture.snapshot)) { notes.save(newer) }

        val protected = engine(fixture, jobs, serverApi.api).attempt(job.id)

        assertEquals(NoteRetentionState.Protected, protected.retention.state)
        assertTrue(protected.retention.reason.orEmpty().contains("新修订"))
        assertEquals(newer.revision, notes.read(fixture.note.id).revision)
        assertTrue(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").isDirectory)
        assertTrue(File(temp.root, "recordings/${fixture.session.id}").isDirectory)
    }

    @Test fun remoteCurrentStateWithoutExplicitResolutionReceiptIsNeverUsedToClean() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs, phase = NoteUploadPhase.Uploaded,
            conflict = false, current = fixture.snapshot.versionId, isCurrent = true)
        jobs.update(job.id) { it.copy(everConflicted = true, localResolutionEvidence = null) }
        val remotePromoted = FakeVersionServer(versionDto(fixture.snapshot))

        val blocked = engine(fixture, jobs, remotePromoted.api).attempt(job.id)

        assertEquals(NoteRetentionState.Protected, blocked.retention.state)
        assertTrue(blocked.retention.crossDeviceResolutionBlocked)
        assertTrue(blocked.retention.reason.orEmpty().contains("缺少本机明确选版"))
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)
        assertTrue(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").isDirectory)

        jobs.update(job.id) {
            it.copy(localResolutionEvidence = "local-promote:${fixture.snapshot.versionId}:${fixture.snapshot.versionId}:1")
        }
        val local = engine(fixture, jobs, remotePromoted.api).attempt(job.id)
        assertEquals(NoteRetentionState.Cleaned, local.retention.state)
    }

    private fun uploadedJob(
        snapshot: NoteUploadSnapshot,
        jobs: NoteUploadStore,
        phase: NoteUploadPhase = NoteUploadPhase.Uploaded,
        conflict: Boolean = false,
        current: String? = snapshot.versionId,
        isCurrent: Boolean = true,
    ): NoteUploadJob {
        val created = jobs.create(snapshot, server, owner, "alice")
        val receipt = uploadedReceipt(snapshot, phase = if (conflict) "Conflict" else "Uploaded",
            conflict = conflict, current = current, isCurrent = isCurrent)
        return jobs.update(created.id) {
            it.copy(
                phase = phase,
                uploadedBytes = it.totalBytes,
                currentVersionId = current,
                serverUpload = receipt,
                everConflicted = conflict,
            )
        }
    }

    private fun uploadedReceipt(
        snapshot: NoteUploadSnapshot,
        phase: String = "Uploaded",
        conflict: Boolean = false,
        current: String? = snapshot.versionId,
        isCurrent: Boolean = true,
    ): NoteMaterialUploadDto = NoteMaterialUploadDto(
        baseVersionId = null,
        createdAt = "2026-11-23T00:00:00Z",
        currentVersionId = current,
        expiresAt = "2026-11-30T00:00:00Z",
        files = snapshot.files.mapIndexed { index, file ->
            NoteMaterialUploadFileDto(index, file.kind.name, partCount(file.sizeBytes), file.path, file.sha256,
                file.sizeBytes, (0 until partCount(file.sizeBytes)).toList())
        },
        hasConflict = conflict,
        isCurrent = isCurrent,
        limits = NoteMaterialUploadLimitsDto(20_000, 8_388_608, 10, 20L * 1024 * 1024 * 1024,
            4L * 1024 * 1024 * 1024, 2_000, 1_048_576, 168),
        noteId = snapshot.noteId,
        phase = phase,
        versionId = snapshot.versionId,
    )

    private fun versionDto(
        snapshot: NoteUploadSnapshot,
        phase: String = "Uploaded",
        conflict: Boolean = false,
        current: String? = snapshot.versionId,
        isCurrent: Boolean = true,
    ) = NoteMaterialVersionDto(
        snapshot.inputJson,
        snapshot.manifestJson,
        uploadedReceipt(snapshot, phase, conflict, current, isCurrent),
    )

    private fun partCount(size: Long) = ((size + 1_048_575) / 1_048_576).toInt().coerceAtLeast(1)

    private fun engine(
        fixture: MixedMaterialFixture.Prepared,
        jobs: NoteUploadStore,
        api: ApiService,
        usage: NoteMaterialUsage = NoteMaterialUsage(),
        target: BoundUploadSession? = binding,
        discard: ((File) -> NoteRetentionStaging.DiscardOutcome)? = null,
    ) = NoteRetentionEngine(
        jobs = jobs,
        materials = NoteMaterialStore.at(fixture.root),
        notes = NoteFileStore(File(fixture.root, "notes")),
        recordings = RecordingFileStore(File(fixture.root, "recordings")),
        history = NoteEditHistoryStore(File(fixture.root, "notes/.edit-history")),
        usage = usage,
        api = api,
        boundTarget = { target },
        discardStagedCopy = discard ?: { NoteRetentionStaging.discard(it) },
    )

    private class FakeVersionServer(
        private var dto: NoteMaterialVersionDto,
        private val onRead: () -> Unit = {},
    ) {
        var reads = 0
        val api: ApiService = Proxy.newProxyInstance(
            ApiService::class.java.classLoader,
            arrayOf(ApiService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getNoteMaterialVersion" -> {
                    require(args!![0] == dto.upload.versionId)
                    reads++
                    onRead()
                    NoteMaterialVersionDtoApiResponse(0, dto, "ok", "2026-11-23T00:00:00Z")
                }
                else -> error("Unexpected operation ${method.name}")
            }
        } as ApiService
    }
}
