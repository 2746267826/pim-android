package com.pim.app.ui.settings

import android.app.Application
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.pim.app.notes.NoteDocument
import com.pim.app.notes.NoteFileStore
import com.pim.app.notes.NoteMaterialCleanupRecord
import com.pim.app.notes.NoteMaterialCleanupStatus
import com.pim.app.notes.NoteMaterialCleanupStage
import com.pim.app.notes.NoteMaterialStore
import com.pim.app.notes.NoteUploadStore
import com.pim.app.notes.NoteUploadPhase
import com.pim.app.recording.RecordingFileStore
import com.pim.app.ui.theme.PimAppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class StorageCacheContentTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun storageDetailsShowUnknownReceiptActiveRecordingAndExactSafeRetry() {
        val retryCalls = mutableListOf<Triple<String, String, String>>()
        val autoCleanupChanges = mutableListOf<Boolean>()
        val versionId = "11111111-1111-4111-8111-111111111111"
        val path = "assets/photo.png"
        val sha256 = "a".repeat(64)
        compose.setContent {
            PimAppTheme {
                StorageCacheContent(
                    state = NoteStorageUiState(
                        loaded = true,
                        autoCleanupEnabled = true,
                        cleanupRecords = listOf(
                            NoteMaterialCleanupRecord(
                                noteId = "22222222-2222-4222-8222-222222222222",
                                versionId = versionId,
                                path = path,
                                sha256 = sha256,
                                sizeBytes = 37,
                                receipt = "Uploaded",
                                serverVersionId = "remote-version-12345678",
                                sharedReferenceStatus = "无其他本机版本引用",
                                status = NoteMaterialCleanupStatus.Failed,
                                stage = NoteMaterialCleanupStage.Deleting,
                                reason = "本机删除失败，原件保留，可重试",
                                error = "Permission denied",
                            ),
                            NoteMaterialCleanupRecord(
                                noteId = "66666666-6666-4666-8666-666666666666",
                                versionId = "77777777-7777-4777-8777-777777777777",
                                path = "document.md",
                                sha256 = "b".repeat(64),
                                sizeBytes = 90,
                                receipt = "Conflict",
                                serverVersionId = "remote-upload-77777777",
                                serverCurrentVersionId = "remote-current-88888888",
                                status = NoteMaterialCleanupStatus.Completed,
                                stage = NoteMaterialCleanupStage.Completed,
                                releasedBytes = 90,
                            ),
                            NoteMaterialCleanupRecord(
                                noteId = "99999999-9999-4999-8999-999999999999",
                                versionId = "99999999-9999-4999-8999-999999999998",
                                path = "recordings/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/manifest.json",
                                sha256 = "c".repeat(64),
                                sizeBytes = 120,
                                receipt = "Uploaded",
                                status = NoteMaterialCleanupStatus.Completed,
                                stage = NoteMaterialCleanupStage.Completed,
                                releasedBytes = 120,
                            ),
                        ),
                        receiptStatuses = listOf(
                            NoteStorageReceiptStatus(
                                jobId = "33333333-3333-4333-8333-333333333333",
                                versionId = "44444444-4444-4444-8444-444444444444",
                                phase = NoteUploadPhase.WaitingForNetwork,
                                receiptPhase = "Uploading",
                                bytes = 180,
                                reason = "服务器回执未确认整版材料，原件保留",
                            ),
                        ),
                        recordingProtections = listOf(
                            NoteStorageRecordingProtection(
                                id = "55555555-5555-4555-8555-555555555555",
                                title = "录音 55555555",
                                bytes = 512,
                                reason = "录音进行中，文件仍可能写入，原件保留",
                            ),
                        ),
                        storageNotices = listOf(
                            "部分上传队列记录无法读取，回执状态未知，相关本机材料保留",
                        ),
                    ),
                    onBack = {},
                    onRefresh = {},
                    onAutoCleanupChange = { enabled ->
                        autoCleanupChanges.add(enabled)
                        Unit
                    },
                    onClearCache = {},
                    onRetryCleanup = { id, materialPath, hash ->
                        retryCalls += Triple(id, materialPath, hash)
                    },
                )
            }
        }

        compose.onNodeWithTag("storage-auto-cleanup").performScrollTo().assertIsDisplayed().assertIsOn()
        compose.onNodeWithTag("storage-notice-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-receipt-row-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("服务器回执未确认整版材料，原件保留").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-recording-row-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("录音进行中，文件仍可能写入，原件保留").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-cleanup-row-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已上传服务器版本：remote-version-12345678").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("材料大小：37 字节").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("共享引用：无其他本机版本引用").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Permission denied").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-retry-0").performScrollTo().performClick()
        compose.onNodeWithTag("storage-cleanup-row-1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已清理 · 版本 77777777").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("服务器回执：Conflict").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已上传服务器版本：remote-upload-77777777").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("服务器当前版本：remote-current-88888888").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-cleanup-row-2").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已清理 · 版本 99999999").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("服务器回执：Uploaded").performScrollTo().assertIsDisplayed()

        assertEquals(listOf(Triple(versionId, path, sha256)), retryCalls)
        compose.onNodeWithTag("storage-auto-cleanup").performScrollTo().performClick()
        assertEquals(listOf(false), autoCleanupChanges)
    }

    @Test
    fun repositoryStateIncludesUnconfirmedUploadAndActiveRecordingProtectionInRenderedScreen() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val note = NoteDocument.create()
        val notes = NoteFileStore(java.io.File(app.noBackupFilesDir, "notes"))
        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val jobs = NoteUploadStore.at(app.noBackupFilesDir)
        val recordings = RecordingFileStore(java.io.File(app.noBackupFilesDir, "recordings"))
        val repository = NoteStorageRepository(app)
        val originalAutoCleanup = repository.autoCleanupEnabled()
        val createdNoteIds = mutableListOf<String>()
        val createdVersionIds = mutableListOf<String>()
        val createdJobIds = mutableListOf<String>()
        val createdRecordingIds = mutableListOf<String>()
        try {
            repository.setAutoCleanupEnabled(false)
            notes.save(note)
            createdNoteIds += note.id
            val input = materials.create(note, emptyList())
            createdVersionIds += input.id
            materials.prepare(input.id)
            val job = jobs.create(
                materials.uploadSnapshot(input.id),
                server = "https://storage-cache-test.invalid",
                owner = "88888888-8888-4888-8888-888888888888",
                name = "存储状态测试",
            )
            createdJobIds += job.id
            val activeRecording = recordings.create(System.currentTimeMillis())
            createdRecordingIds += activeRecording.id

            val state = kotlinx.coroutines.runBlocking { repository.readState() }
            assertFalse(state.autoCleanupEnabled)
            assertTrue(state.receiptStatuses.any {
                it.versionId == input.id && it.reason.contains("只有完整上传回执可以清理")
            })
            assertTrue(state.recordingProtections.any {
                it.id == activeRecording.id && it.reason.contains("录音进行中")
            })

            compose.setContent {
                PimAppTheme {
                    StorageCacheContent(
                        state = state,
                        onBack = {},
                        onRefresh = {},
                        onAutoCleanupChange = {},
                        onClearCache = {},
                        onRetryCleanup = { _, _, _ -> },
                    )
                }
            }
            compose.onNodeWithText("服务器回执未确认整版材料，原件保留", substring = true)
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("录音进行中，文件仍可能写入，原件保留")
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("storage-auto-cleanup").performScrollTo().assertIsOff()
        } finally {
            repository.setAutoCleanupEnabled(originalAutoCleanup)
            createdJobIds.forEach { id ->
                java.io.File(app.noBackupFilesDir, "note-uploads/$id.json").delete()
                java.io.File(app.noBackupFilesDir, "note-uploads/$id.json.bak").delete()
            }
            createdVersionIds.forEach { id ->
                val versionFiles = runCatching { materials.uploadSnapshot(id).files }.getOrDefault(emptyList())
                versionFiles.forEach { file ->
                    runCatching { materials.deleteBlobIfUnreferenced(id, file.sha256) }
                }
                runCatching { materials.deleteVersionMetadata(id) }
            }
            createdRecordingIds.forEach { id ->
                java.io.File(app.noBackupFilesDir, "recordings/$id").deleteRecursively()
            }
            createdNoteIds.forEach { id ->
                java.io.File(app.noBackupFilesDir, "notes/$id").deleteRecursively()
            }
        }
    }

    @Test
    fun unreadableCleanupLedgerIsShownAsUnknownAndKeepsStorageStateVisible() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedRoot = File(app.cacheDir, "storage-ledger-test-${java.util.UUID.randomUUID()}")
        val isolatedContext = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = File(isolatedRoot, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(isolatedRoot, "cache").apply { mkdirs() }
        }
        try {
            val ledgerFile = File(isolatedContext.noBackupFilesDir, "note-material-cleanup/ledger.json")
            assertTrue(ledgerFile.parentFile?.mkdirs() == true)
            ledgerFile.writeText("{ damaged ledger")

            val state = kotlinx.coroutines.runBlocking { NoteStorageRepository(isolatedContext).readState() }

            assertTrue(state.loaded)
            assertTrue(state.storageNotices.any { it.contains("清理记录无法读取") })
            assertTrue(state.storageNotices.any { it.contains("清理状态未知") })
        } finally {
            isolatedRoot.deleteRecursively()
        }
    }

    @Test
    fun activePlaybackCacheIsPreservedUntilItsFileLockIsReleased() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedRoot = File(app.cacheDir, "storage-playback-cache-test-${java.util.UUID.randomUUID()}")
        val isolatedContext = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = File(isolatedRoot, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(isolatedRoot, "cache").apply { mkdirs() }
        }
        val cacheRoot = File(isolatedContext.cacheDir, "note-asr-playback-active").apply { mkdirs() }
        val audioFile = File(cacheRoot, "recording.ogg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val marker = File(isolatedContext.cacheDir, com.pim.app.recording.ACTIVE_PLAYBACK_CACHE_LOCK_NAME)
        val channel = RandomAccessFile(marker, "rw").channel
        val activePlayback = channel.lock()
        val repository = NoteStorageRepository(isolatedContext)
        try {
            val retained = kotlinx.coroutines.runBlocking { repository.clearCache(NoteCacheCategory.Player) }
            assertTrue(retained.error.orEmpty().contains("正在使用"))
            assertTrue(audioFile.isFile)
            val state = kotlinx.coroutines.runBlocking { repository.readState() }
            assertTrue(state.caches.single { it.category == NoteCacheCategory.Player }
                .lastError.orEmpty().contains("正在使用"))

            activePlayback.release()
            channel.close()
            val cleared = kotlinx.coroutines.runBlocking { repository.clearCache(NoteCacheCategory.Player) }
            assertTrue(cleared.error == null)
            assertFalse(cacheRoot.exists())
        } finally {
            runCatching { activePlayback.release() }
            runCatching { channel.close() }
            isolatedRoot.deleteRecursively()
        }
    }
}
