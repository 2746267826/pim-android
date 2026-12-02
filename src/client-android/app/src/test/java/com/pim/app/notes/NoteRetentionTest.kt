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
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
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

    @Test fun partialCommittedStagingDeletionIsAccumulatedBeforeTheRetrySucceeds() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)

        NoteRetentionRecovery.apply(
            jobs,
            NoteRetentionStagingRecovery(
                notes = NoteRetentionStaging.RecoveryReport(
                    entries = listOf(
                        NoteRetentionStaging.RecoveryEntry(
                            id = fixture.note.id,
                            committed = true,
                            succeeded = false,
                            deletedFiles = 1,
                            deletedBytes = 7,
                            remainingFiles = 2,
                            remainingBytes = 11,
                            reason = "partial delete",
                        ),
                    ),
                ),
            ),
        )

        val failed = jobs.read(job.id)
        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertEquals("first round's real deletion must be kept", 1, failed.retention.deletedPaths)
        assertEquals("first round's real bytes must be kept", 7L, failed.retention.releasedBytes)
        assertTrue(failed.retention.reason.orEmpty().contains("可再次检查"))

        NoteRetentionRecovery.apply(
            jobs,
            NoteRetentionStagingRecovery(
                notes = NoteRetentionStaging.RecoveryReport(
                    entries = listOf(
                        NoteRetentionStaging.RecoveryEntry(
                            id = fixture.note.id,
                            committed = true,
                            succeeded = true,
                            deletedFiles = 2,
                            deletedBytes = 11,
                        ),
                    ),
                ),
            ),
        )

        val cleaned = jobs.read(job.id)
        assertEquals("the successful round must append only the remaining files",
            3, cleaned.retention.deletedPaths)
        assertEquals("the successful round must append only the remaining bytes",
            18L, cleaned.retention.releasedBytes)
        assertEquals(NoteRetentionState.Failed, cleaned.retention.state)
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
        assertTrue(problems.problems.isEmpty())
        assertFalse(File(notesRoot, ".retention-staging").listFiles().orEmpty().any {
            it.isDirectory && it.name.startsWith(fixture.note.id)
        })
    }

    @Test fun persistentCommittedStagingFailureStaysFailedAndResumesWithoutDoubleCounting() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val api = FakeVersionServer(versionDto(fixture.snapshot)).api
        val notesRoot = File(temp.root, "notes")
        val discard: (File) -> NoteRetentionStaging.DiscardOutcome = { file ->
            if (file.name.startsWith(fixture.note.id)) {
                val deleting = File(file.parentFile, "${file.name.removeSuffix(".pending")}.deleting")
                check(file.renameTo(deleting)) { "测试未能提交删除状态" }
                NoteRetentionStaging.DiscardOutcome.Incomplete("模拟持续删除失败")
            } else {
                NoteRetentionStaging.discard(file)
            }
        }

        val failed = engine(fixture, jobs, api, discard = discard).attempt(job.id)

        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertTrue(failed.retention.versionCopyReleased)
        assertTrue(failed.retention.reason.orEmpty().contains("删除已提交"))
        val residual = File(notesRoot, ".retention-staging").listFiles().orEmpty()
            .single { it.isDirectory && it.name.startsWith(fixture.note.id) && it.name.endsWith(".deleting") }
        val residualBytes = residual.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val residualFiles = residual.walkTopDown().count { it.isFile }
        val firstReleased = failed.retention.releasedBytes
        assertTrue(residualBytes > 0)
        assertTrue(firstReleased > 0)

        // 尚未恢复/删除残件时，任何再次清理都不能把任务写成 Cleaned。
        val guarded = engine(fixture, jobs, api).attempt(job.id)
        assertEquals(NoteRetentionState.Failed, guarded.retention.state)
        assertTrue(guarded.retention.reason.orEmpty().contains("已提交删除"))
        assertTrue(guarded.retention.reason.orEmpty().contains("无法删除"))
        assertEquals(firstReleased, guarded.retention.releasedBytes)

        val attemptReport = NoteRetentionStaging.recoverLocked(notesRoot) { false }
        NoteRetentionRecovery.apply(jobs, NoteRetentionStagingRecovery(notes = attemptReport))
        val persistedFailure = jobs.read(job.id)
        assertEquals(NoteRetentionState.Failed, persistedFailure.retention.state)
        assertTrue(persistedFailure.retention.reason.orEmpty().contains("无法删除"))
        assertTrue(persistedFailure.retention.failures.any { it.contains("暂存清理未完成") })
        assertEquals("恢复失败不能重复计量", firstReleased, persistedFailure.retention.releasedBytes)

        val resumed = NoteRetentionStaging.recoverLocked(notesRoot)
        NoteRetentionRecovery.apply(jobs, NoteRetentionStagingRecovery(notes = resumed))
        val accounted = jobs.read(job.id)
        assertEquals(NoteRetentionState.Failed, accounted.retention.state)
        assertEquals("只追加本次真正续删的字节", firstReleased + residualBytes, accounted.retention.releasedBytes)
        assertEquals("只追加本次真正续删的路径", residualFiles,
            accounted.retention.deletedPaths - failed.retention.deletedPaths)

        val cleaned = engine(fixture, jobs, api).attempt(job.id)
        assertEquals(NoteRetentionState.Cleaned, cleaned.retention.state)
        assertEquals(accounted.retention.releasedBytes, cleaned.retention.releasedBytes)
        assertFalse("续删完成后残件必须消失", residual.exists())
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

    @Test fun blobReferenceRegisteredAfterOldScanSurvivesAtomicCleanup() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val materials = NoteMaterialStore.at(temp.root)
        // 旧实现先扫描、后删除；这里保留扫描时刻的视图，随后才让第二个版本登记同一 SHA-256。
        val staleScan = materials.blobHashesReferencedElsewhere(fixture.snapshot.versionId)
        val secondNote = fixture.note.nextRevision()
        val second = materials.create(secondNote, listOf(fixture.session))
        materials.prepare(second.id)
        val secondSnapshot = materials.uploadSnapshot(second.id)
        val shared = fixture.snapshot.files.map { it.sha256 }.toSet()
            .intersect(secondSnapshot.files.map { it.sha256 }.toSet())
        assertTrue("夹具的两个固定版本应共享照片、手写或录音 Blob", shared.isNotEmpty())
        assertTrue("旧扫描必须发生在第二个版本登记引用之前", shared.none { it in staleScan })

        val cleanup = materials.deleteUnreferencedBlobsForVersion(
            fixture.snapshot.versionId,
            fixture.snapshot.files.map { it.sha256 },
        )

        assertTrue("原子复核后共享 Blob 不应报告删除失败：${cleanup.failures}", cleanup.failures.isEmpty())
        assertEquals(emptyList<String>(), cleanup.failedHashes)
        shared.forEach { hash ->
            assertTrue("并发登记引用的 Blob 必须保留：$hash",
                File(temp.root, "note-material-versions/blobs/$hash").isFile)
        }
        secondSnapshot.files.forEachIndexed { index, file ->
            if (file.sha256 in shared) {
                assertEquals("第二个版本必须仍能逐块读回共享材料：${file.path}",
                    minOf(file.sizeBytes, 1_048_576L),
                    materials.uploadPart(second.id, index, 0, 1_048_576).size.toLong())
            }
        }
    }

    @Test fun unreadableSiblingReferenceIndexFailsClosedAndKeepsSharedBlob() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val secondNote = fixture.note.nextRevision()
        val second = fixture.materials.create(secondNote, listOf(fixture.session))
        fixture.materials.prepare(second.id)
        val secondSnapshot = fixture.materials.uploadSnapshot(second.id)
        val candidates = fixture.snapshot.files.map { it.sha256 }
        val shared = candidates.toSet().intersect(secondSnapshot.files.map { it.sha256 }.toSet())
        val unique = candidates.toSet() - shared
        assertTrue("夹具必须包含共享 Blob", shared.isNotEmpty())
        assertTrue("夹具必须包含仅 A 引用的 Blob", unique.isNotEmpty())

        val versionDirectory = File(temp.root, "note-material-versions/${second.id}")
        val manifest = File(versionDirectory, "manifest.json")
        val journal = File(versionDirectory, "files.json")
        val manifestBackup = File(manifest.path + ".bak")
        val journalBackup = File(journal.path + ".bak")
        val manifestBytes = manifest.readBytes()
        val journalBytes = journal.readBytes()
        val blocked = try {
            assertTrue(manifest.setReadable(false, false))
            assertTrue(journal.setReadable(false, false))
            if (manifestBackup.exists()) assertTrue(manifestBackup.setReadable(false, false))
            if (journalBackup.exists()) assertTrue(journalBackup.setReadable(false, false))
            fixture.materials.deleteUnreferencedBlobsForVersion(fixture.snapshot.versionId, candidates)
        } finally {
            manifest.setReadable(true, false)
            journal.setReadable(true, false)
            if (manifestBackup.exists()) manifestBackup.setReadable(true, false)
            if (journalBackup.exists()) journalBackup.setReadable(true, false)
        }

        assertTrue("索引不可读必须以共享材料引用索引错误失败：${blocked.failures}",
            blocked.failures.any { it.contains("共享材料引用索引暂时不可读") })
        assertEquals("所有候选必须进入待重试集合", candidates.distinct(), blocked.failedHashes)
        assertTrue("索引不可读时不得删除任何 Blob", blocked.deletedHashes.isEmpty())
        assertArrayEquals("manifest.json 原字节不得被改写", manifestBytes, manifest.readBytes())
        assertArrayEquals("files.json 原字节不得被改写", journalBytes, journal.readBytes())
        candidates.forEach { hash ->
            assertTrue("索引不可读时必须保留候选 Blob：$hash",
                File(temp.root, "note-material-versions/blobs/$hash").isFile)
        }

        val recovered = fixture.materials.deleteUnreferencedBlobsForVersion(
            fixture.snapshot.versionId,
            candidates,
        )
        assertTrue("索引恢复后完整扫描必须成功：${recovered.failures}", recovered.failures.isEmpty())
        shared.forEach { hash ->
            assertTrue("B 仍引用的共享 Blob 必须保留：$hash",
                File(temp.root, "note-material-versions/blobs/$hash").isFile)
        }
        unique.forEach { hash ->
            assertFalse("无其他引用的候选 Blob 必须仍可删除：$hash",
                File(temp.root, "note-material-versions/blobs/$hash").exists())
        }
        secondSnapshot.files.forEachIndexed { index, file ->
            assertEquals("B 的固定版必须逐文件读回：${file.path}",
                minOf(file.sizeBytes, 1_048_576L),
                fixture.materials.uploadPart(second.id, index, 0, 1_048_576).size.toLong())
        }
    }

    @Test fun retirementGateRejectsLateAcquireUntilReleased() {
        val usage = NoteMaterialUsage()
        val held = usage.acquire("note:gate")
        assertNull("已有占用时不能开始退出", usage.beginRetirement(listOf("note:gate")))
        held.close()

        val retirement = usage.beginRetirement(listOf("note:gate"))
        assertNotNull(retirement)
        try {
            usage.acquire("note:gate")
            org.junit.Assert.fail("退出期间新的占用登记必须失败")
        } catch (_: NoteMaterialBusyException) {
            // 预期：不能拿到即将删除的原件。
        }
        retirement!!.close()
        usage.acquire("note:gate").close()
    }

    @Test fun lateHoldAtFinalGateProtectsOriginalsUntilNextAttempt() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val api = FakeVersionServer(versionDto(fixture.snapshot)).api
        val usage = NoteMaterialUsage()
        var late: java.io.Closeable? = null

        val protected = engine(
            fixture, jobs, api, usage = usage,
            beforeRetirement = { late = usage.acquire("note:${fixture.note.id}") },
        ).attempt(job.id)

        assertEquals(NoteRetentionState.Protected, protected.retention.state)
        assertNotNull("最终复核边界仍应允许登记占用", late)
        assertTrue(protected.retention.reason.orEmpty().contains("占用"))
        assertTrue(File(temp.root, "notes/${fixture.note.id}").isDirectory)
        assertTrue(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").isDirectory)

        late!!.close()
        val cleaned = engine(fixture, jobs, api, usage = usage).attempt(job.id)
        assertEquals(NoteRetentionState.Cleaned, cleaned.retention.state)
        assertFalse(File(temp.root, "notes/${fixture.note.id}").exists())
        assertFalse(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").exists())
    }

    @Test fun partialBlobDeletionStaysFailedAndManualRetryFinishes() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val api = FakeVersionServer(versionDto(fixture.snapshot)).api
        val blobBytes = fixture.snapshot.files.map { it.sha256 }.distinct().sumOf { hash ->
            File(temp.root, "note-material-versions/blobs/$hash").length()
        }

        val failed = engine(fixture, jobs, api, deleteBlobFile = { false }).attempt(job.id)

        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertTrue(failed.retention.versionCopyReleased)
        assertTrue("失败必须持久化待删 Blob", failed.retention.pendingBlobHashes.isNotEmpty())
        assertTrue(failed.retention.failures.any { it.contains("共享材料") })
        assertFalse("固定版本目录已释放", File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").exists())
        assertFalse("本机正文已删除", File(temp.root, "notes/${fixture.note.id}").exists())
        assertFalse("本机录音已删除", File(temp.root, "recordings/${fixture.session.id}").exists())
        fixture.snapshot.files.map { it.sha256 }.distinct().forEach { hash ->
            assertTrue("删除失败的 Blob 仍在：$hash", File(temp.root, "note-material-versions/blobs/$hash").isFile)
        }
        val firstReleased = failed.retention.releasedBytes
        assertTrue("已释放字节只应计实际删除项", firstReleased > 0)

        val cleaned = engine(fixture, jobs, api).attempt(job.id)

        assertEquals(NoteRetentionState.Cleaned, cleaned.retention.state)
        assertEquals("重试只追加本次实际删除的 Blob 字节", blobBytes, cleaned.retention.releasedBytes - firstReleased)
        fixture.snapshot.files.map { it.sha256 }.distinct().forEach { hash ->
            assertFalse("重试后 Blob 应回收：$hash", File(temp.root, "note-material-versions/blobs/$hash").exists())
        }
    }

    @Test fun historyDeletionFailureStaysFailedAndManualRetryFinishes() = runBlocking {
        val fixture = MixedMaterialFixture.install(temp.root)
        val jobs = NoteUploadStore.at(temp.root)
        val job = uploadedJob(fixture.snapshot, jobs)
        val api = FakeVersionServer(versionDto(fixture.snapshot)).api
        val history = NoteEditHistoryStore(File(temp.root, "notes/.edit-history"))
        history.save(NoteEditHistory.initial(fixture.note))

        val failed = engine(
            fixture, jobs, api,
            deleteHistoryFile = { throw IOException("模拟历史文件暂不可删") },
        ).attempt(job.id)

        assertEquals(NoteRetentionState.Failed, failed.retention.state)
        assertTrue(failed.retention.pendingHistoryDelete)
        assertTrue(failed.retention.failures.any { it.contains("编辑历史") })
        assertTrue(failed.retention.versionCopyReleased)
        assertFalse(File(temp.root, "note-material-versions/${fixture.snapshot.versionId}").exists())
        assertFalse(File(temp.root, "notes/${fixture.note.id}").exists())

        val cleaned = engine(fixture, jobs, api).attempt(job.id)

        assertEquals(NoteRetentionState.Cleaned, cleaned.retention.state)
        assertFalse(cleaned.retention.pendingHistoryDelete)
        assertFalse("重试后编辑历史应删除",
            File(temp.root, "notes/.edit-history/${fixture.note.id}.json").exists())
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
        deleteBlobFile: (File) -> Boolean = { it.delete() },
        deleteHistoryFile: ((String) -> Unit)? = null,
        beforeRetirement: () -> Unit = {},
    ): NoteRetentionEngine {
        val history = NoteEditHistoryStore(File(fixture.root, "notes/.edit-history"))
        return NoteRetentionEngine(
            jobs = jobs,
            materials = NoteMaterialStore.at(fixture.root),
            notes = NoteFileStore(File(fixture.root, "notes")),
            recordings = RecordingFileStore(File(fixture.root, "recordings")),
            history = history,
            usage = usage,
            api = api,
            boundTarget = { target },
            discardStagedCopy = discard ?: { NoteRetentionStaging.discard(it) },
            deleteBlobFile = deleteBlobFile,
            deleteHistoryFile = deleteHistoryFile ?: { history.delete(it) },
            beforeRetirement = beforeRetirement,
        )
    }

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
