package com.pim.app.ui.settings

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.pim.app.notes.NoteDocument
import com.pim.app.notes.NoteFileStore
import com.pim.app.notes.NoteMaterialCleanupRecord
import com.pim.app.notes.NoteMaterialCleanupLedger
import com.pim.app.notes.NoteMaterialCleanupStore
import com.pim.app.notes.NoteMaterialCleanupStatus
import com.pim.app.notes.NoteMaterialCleanupStage
import com.pim.app.notes.NoteMaterialUseRegistry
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
                        totalDeviceBytes = 900,
                        uploadedBytes = 247,
                        pendingBytes = 180,
                        protectedBytes = 512,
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
                                lastAttemptAtMillis = 1_700_000_000_123,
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
                            NoteMaterialCleanupRecord(
                                noteId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                                versionId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                                path = "assets/receipt-unknown.png",
                                sha256 = "d".repeat(64),
                                sizeBytes = 45,
                                status = NoteMaterialCleanupStatus.Pending,
                                stage = NoteMaterialCleanupStage.Inspection,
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

        compose.onNodeWithTag("storage-auto-cleanup").assertIsDisplayed().assertIsOn()
        compose.onNodeWithText("网页本地数据与 AI 草稿不在可清理缓存目录中，清理操作不会触碰")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已纳入统计的本机材料与缓存占用：900 字节").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已上传材料（完整回执）：247 字节").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("待上传或受保护：180 字节").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("受保护材料：512 字节").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-notice-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-receipt-row-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-receipt-reason-0").performScrollTo().assertTextContains(
            "服务器回执未确认整版材料，原件保留",
        )
        compose.onNodeWithTag("storage-recording-row-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("录音进行中，文件仍可能写入，原件保留").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-cleanup-row-0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已上传服务器版本：remote-version-12345678").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("材料大小：37 字节").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("共享引用：无其他本机版本引用").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("材料 SHA-256：$sha256").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-current-server-version-0")
            .performScrollTo().assertTextContains("服务器当前版本：未知")
        compose.onNodeWithText("清理阶段：删除本机副本").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("最近尝试（UTC）：2023-11-14T22:13:20.123Z").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-cleanup-released-bytes-0")
            .performScrollTo().assertTextContains("已释放空间：0 字节")
        compose.onNodeWithText("Permission denied", substring = true)
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-retry-0").performScrollTo().performClick()
        compose.onNodeWithTag("storage-cleanup-row-1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已清理 · 版本 77777777").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已按完整回执与固定身份安全清理").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("服务器回执：Conflict").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已上传服务器版本：remote-upload-77777777").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("服务器当前版本：remote-current-88888888").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-cleanup-row-2").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已清理 · 版本 99999999").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("服务器回执：Uploaded").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-cleanup-row-3").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("storage-cleanup-reason-3").performScrollTo().assertTextContains(
            "服务器回执未确认整版材料，原件保留",
        )
        compose.onAllNodesWithTag("storage-retry-3").assertCountEquals(0)

        assertEquals(listOf(Triple(versionId, path, sha256)), retryCalls)
        compose.onNodeWithTag("storage-auto-cleanup").performScrollTo().performClick()
        assertEquals(listOf(false), autoCleanupChanges)
    }

    @Test
    fun repositoryIncludesCompletedUploadedAndConflictRecordsInUploadedMaterialBytes() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedRoot = File(app.cacheDir, "storage-uploaded-bytes-test-${java.util.UUID.randomUUID()}")
        val isolatedContext = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = File(isolatedRoot, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(isolatedRoot, "cache").apply { mkdirs() }
        }
        val ledger = NoteMaterialCleanupStore.at(isolatedContext.noBackupFilesDir)
        try {
            ledger.upsert(
                NoteMaterialCleanupRecord(
                    noteId = "22222222-2222-4222-8222-222222222222",
                    versionId = "11111111-1111-4111-8111-111111111111",
                    path = "note.json",
                    sha256 = "a".repeat(64),
                    sizeBytes = 73,
                    receipt = "Uploaded",
                    status = NoteMaterialCleanupStatus.Completed,
                    stage = NoteMaterialCleanupStage.Completed,
                    releasedBytes = 73,
                ),
            )
            ledger.upsert(
                NoteMaterialCleanupRecord(
                    noteId = "44444444-4444-4444-8444-444444444444",
                    versionId = "33333333-3333-4333-8333-333333333333",
                    path = "document.md",
                    sha256 = "b".repeat(64),
                    sizeBytes = 29,
                    receipt = "Conflict",
                    status = NoteMaterialCleanupStatus.Completed,
                    stage = NoteMaterialCleanupStage.Completed,
                    releasedBytes = 29,
                ),
            )
            ledger.upsert(
                NoteMaterialCleanupRecord(
                    noteId = "77777777-7777-4777-8777-777777777777",
                    versionId = "55555555-5555-4555-8555-555555555555",
                    path = "assets/retained-after-delete-error.png",
                    sha256 = "c".repeat(64),
                    sizeBytes = 11,
                    receipt = "Uploaded",
                    status = NoteMaterialCleanupStatus.Failed,
                    stage = NoteMaterialCleanupStage.Deleting,
                    reason = "本机删除失败，原件保留，可重试",
                    error = "Permission denied",
                ),
            )

            val state = kotlinx.coroutines.runBlocking { NoteStorageRepository(isolatedContext).readState() }

            assertEquals(113L, state.uploadedBytes)
            assertEquals(102L, state.completedBytes)
            assertEquals(11L, state.protectedBytes)
        } finally {
            isolatedRoot.deleteRecursively()
        }
    }

    @Test
    fun repositoryDeviceUsageIncludesSharedPreferencesAndDatabaseDirectories() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedRoot = File(app.cacheDir, "storage-total-test-${java.util.UUID.randomUUID()}")
        val preferencesBytes = ByteArray(31) { 1 }
        val databaseBytes = ByteArray(47) { 2 }
        File(isolatedRoot, "shared_prefs/settings.xml").apply {
            parentFile!!.mkdirs()
            writeBytes(preferencesBytes)
        }
        File(isolatedRoot, "databases/local.db").apply {
            parentFile!!.mkdirs()
            writeBytes(databaseBytes)
        }
        val isolatedContext = object : ContextWrapper(app) {
            override fun getDataDir(): File = isolatedRoot
            override fun getNoBackupFilesDir(): File = File(isolatedRoot, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(isolatedRoot, "cache").apply { mkdirs() }
        }

        try {
            val state = kotlinx.coroutines.runBlocking { NoteStorageRepository(isolatedContext).readState() }

            assertEquals((preferencesBytes.size + databaseBytes.size).toLong(), state.totalDeviceBytes)
        } finally {
            isolatedRoot.deleteRecursively()
        }
    }

    @Test
    fun deviceUsageIncludesPersistentAppFilesAndTemporaryCache() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedRoot = File(app.cacheDir, "storage-device-bytes-test-${java.util.UUID.randomUUID()}")
        val files = File(isolatedRoot, "files").apply { mkdirs() }
        val cache = File(isolatedRoot, "cache").apply { mkdirs() }
        val persistent = File(files, "saved-note-index.json").apply { writeBytes(ByteArray(23)) }
        val temporary = File(cache, "temporary-preview.bin").apply { writeBytes(ByteArray(31)) }
        val isolatedContext = object : ContextWrapper(app) {
            override fun getFilesDir(): File = files
            override fun getNoBackupFilesDir(): File = File(isolatedRoot, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = cache
        }

        try {
            val state = kotlinx.coroutines.runBlocking { NoteStorageRepository(isolatedContext).readState() }

            assertTrue(state.totalDeviceBytes >= persistent.length() + temporary.length())
        } finally {
            isolatedRoot.deleteRecursively()
        }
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
            val protectedMaterials = state.cleanupRecords.filter { it.versionId == input.id }
            assertEquals(materials.uploadSnapshot(input.id).files.size, protectedMaterials.size)
            assertTrue(protectedMaterials.all { it.status == NoteMaterialCleanupStatus.Blocked })
            assertTrue(protectedMaterials.all { it.receipt == null })
            assertTrue(protectedMaterials.all {
                it.reason.orEmpty().contains("只有完整上传回执可以清理")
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
            val protectedRow = state.cleanupRecords.indexOfFirst { it.versionId == input.id }
            compose.onNodeWithTag("storage-cleanup-row-$protectedRow")
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("storage-cleanup-receipt-$protectedRow")
                .performScrollTo().assertTextContains("服务器回执：未知或未收到")
            compose.onNodeWithTag("storage-cleanup-reason-$protectedRow")
                .performScrollTo()
                .assertTextContains("服务器回执未确认整版材料，原件保留", substring = true)
            compose.onNodeWithText("录音进行中，文件仍可能写入，原件保留")
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("storage-auto-cleanup").performScrollTo().assertIsOff()
        } finally {
            val cleanup = NoteMaterialCleanupStore.at(app.noBackupFilesDir)
            runCatching {
                cleanup.replace(NoteMaterialCleanupLedger(
                    cleanup.load().records.filterNot { it.versionId in createdVersionIds },
                ))
            }
            app.getSharedPreferences("note-storage-settings", Context.MODE_PRIVATE)
                .edit().putBoolean("note_material_auto_cleanup", originalAutoCleanup).apply()
            createdJobIds.forEach { id ->
                java.io.File(app.noBackupFilesDir, "note-uploads/$id.json").delete()
                java.io.File(app.noBackupFilesDir, "note-uploads/$id.json.bak").delete()
            }
            createdVersionIds.forEach { id ->
                val versionFiles = runCatching { materials.uploadSnapshot(id).files }.getOrDefault(emptyList())
                versionFiles.forEach { file ->
                    runCatching { materials.deleteBlobIfUnreferenced(id, file.sha256) }
                }
                runCatching { materials.deleteVersionMetadata(id, note.id) }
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

    @Test
    fun activeNoteUsePreservesPhotoCachesUntilTheNoteIsReleased() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedRoot = File(app.cacheDir, "storage-note-cache-test-${java.util.UUID.randomUUID()}")
        val isolatedContext = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = File(isolatedRoot, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(isolatedRoot, "cache").apply { mkdirs() }
        }
        val cloudPhotos = File(isolatedContext.cacheDir, "cloud-note-materials").apply { mkdirs() }
        val bodyPhotos = File(isolatedContext.cacheDir, "pim-body-photos").apply { mkdirs() }
        val cloudPhoto = File(cloudPhotos, "cloud-photo.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val bodyPhoto = File(bodyPhotos, "body-photo.bin").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val noteId = "11111111-1111-4111-8111-111111111111"
        val versionId = "22222222-2222-4222-8222-222222222222"
        NoteMaterialCleanupStore.at(isolatedContext.noBackupFilesDir).upsert(
            NoteMaterialCleanupRecord(
                noteId = noteId,
                versionId = versionId,
                path = "assets/photo.png",
                sha256 = "a".repeat(64),
                sizeBytes = 13,
                receipt = "Uploaded",
                status = NoteMaterialCleanupStatus.Failed,
                stage = NoteMaterialCleanupStage.Deleting,
                reason = "本机删除失败，原件保留，可重试",
            ),
        )
        val use = NoteMaterialUseRegistry.pinNote(noteId)
        val repository = NoteStorageRepository(isolatedContext)
        try {
            val protectedMaterial = kotlinx.coroutines.runBlocking { repository.readState() }
                .cleanupRecords.single { it.versionId == versionId }
            assertEquals("笔记正在查看或编辑，材料清理延后", protectedMaterial.reason)

            val retained = kotlinx.coroutines.runBlocking { repository.clearCache(NoteCacheCategory.Thumbnails) }
            assertTrue(retained.error.orEmpty().contains("图片缓存清理延后"))
            assertTrue(cloudPhoto.isFile)
            assertTrue(bodyPhoto.isFile)
            assertTrue(kotlinx.coroutines.runBlocking { repository.readState() }.caches
                .single { it.category == NoteCacheCategory.Thumbnails }.lastError.orEmpty()
                .contains("图片缓存清理延后"))

            use.close()
            val cleared = kotlinx.coroutines.runBlocking { repository.clearCache(NoteCacheCategory.Thumbnails) }
            assertTrue("Thumbnail cache cleanup was blocked: ${cleared.error}", cleared.error == null)
            assertFalse(cloudPhotos.exists())
            assertFalse(bodyPhotos.exists())
        } finally {
            use.close()
            isolatedRoot.deleteRecursively()
        }
    }

    @Test
    fun temporaryCacheCleanupLeavesWebLocalStateAndDirtyAiDraftsInPersistentStorage() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val isolatedRoot = File(app.cacheDir, "storage-draft-protection-test-${java.util.UUID.randomUUID()}")
        val cache = File(isolatedRoot, "cache").apply { mkdirs() }
        val noBackup = File(isolatedRoot, "no-backup").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getDataDir(): File = isolatedRoot
            override fun getCacheDir(): File = cache
            override fun getNoBackupFilesDir(): File = noBackup
        }
        val webDirtyState = File(isolatedRoot, "app_webview/Default/Local Storage/dirty-entry").apply {
            parentFile!!.mkdirs()
            writeText("dirty page state")
        }
        val draftStore = com.pim.app.notes.NoteArtifactDraftStore.at(noBackup)
        val binding = com.pim.core.network.BoundUploadSession(
            "https://storage-cache-test.invalid",
            "11111111-1111-4111-8111-111111111111",
        )
        val draft = draftStore.getOrCreate(
            binding = binding,
            noteId = "22222222-2222-4222-8222-222222222222",
            materialVersionId = "33333333-3333-4333-8333-333333333333",
            kind = com.pim.app.notes.NoteArtifactKind.Analysis,
        )
        val dirtyDraft = draftStore.stageText(binding, draft.localDraftId, 0, "unsaved AI review")
        val cacheFile = File(cache, "note-thumbnails/preview.bin").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }

        try {
            val repository = NoteStorageRepository(context)
            val clearResults = NoteCacheCategory.entries.associateWith { category ->
                kotlinx.coroutines.runBlocking { repository.clearCache(category) }
            }

            assertTrue(
                "Thumbnail cache cleanup was blocked: ${clearResults[NoteCacheCategory.Thumbnails]?.error}",
                clearResults[NoteCacheCategory.Thumbnails]?.error == null,
            )
            assertFalse("The temporary thumbnail cache file should be removed", cacheFile.exists())
            assertTrue(webDirtyState.isFile)
            assertTrue(dirtyDraft is com.pim.app.notes.NoteArtifactDraftWriteResult.Written)
            assertEquals("unsaved AI review", draftStore.read(binding, draft.localDraftId).text)
            assertTrue(draftStore.read(binding, draft.localDraftId).dirty)
        } finally {
            isolatedRoot.deleteRecursively()
        }
    }
}
