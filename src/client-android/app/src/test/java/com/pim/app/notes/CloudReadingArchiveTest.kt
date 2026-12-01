package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class CloudReadingArchiveTest {
    @Test
    fun emptyManifestRemovesThePreviousReadOnlyArchiveOnlyAfterItsBodyPublishes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val old = note(id, revision = 5, body = "旧版正文")
        val repository = repository(context)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        val oldUpdate = update(old, emptyMap())
        store.installCloudDocument(old, emptyMap(), oldUpdate.versionId)
        val oldRecording = "recordings/${newNoteId()}/manifest.json"
        val oldArchive = checkNotNull(
            repository.stageReadingArchive(
                oldUpdate.copy(recordings = mapOf(oldRecording to "old".toByteArray())),
            ),
        )
        repository.commitReadingArchive(oldArchive)
        assertTrue(repository.hasReadOnlyRecordingArchive(id))

        val new = note(id, revision = 3, body = "较低修订的新版正文")
        val newUpdate = update(new, emptyMap())
        val removal = checkNotNull(repository.stageReadingArchive(newUpdate))
        assertTrue("正文未发布时不得撤下旧归档", repository.hasReadOnlyRecordingArchive(id))

        val staging = store.stageCloudDocument(new, emptyMap(), newUpdate.versionId)
        store.publishStagedCloudDocument(staging, id)
        repository.commitReadingArchive(removal)
        assertFalse("新正文没有录音时必须撤掉旧只读归档", repository.hasReadOnlyRecordingArchive(id))
        assertFalse(File(context.noBackupFilesDir, "cloud-recording-archives/$id").exists())
    }

    @Test
    fun aStagedLowerRevisionDoesNotDropTheOldArchiveBeforeItsExactBodyExists() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val old = note(id, revision = 5, body = "较高修订旧正文")
        val repository = repository(context)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        val oldUpdate = update(old, emptyMap())
        store.installCloudDocument(old, emptyMap(), oldUpdate.versionId)
        val oldRecording = "recordings/${newNoteId()}/manifest.json"
        repository.commitReadingArchive(
            checkNotNull(
                repository.stageReadingArchive(
                    oldUpdate.copy(recordings = mapOf(oldRecording to "old".toByteArray())),
                ),
            ),
        )

        val new = note(id, revision = 2, body = "较低修订新正文")
        val newUpdate = update(new, emptyMap())
        checkNotNull(repository.stageReadingArchive(newUpdate))

        repository.recoverReadingArchives()
        assertTrue("仅 revision 更高不能证明新正文已经发布，旧归档必须保留",
            repository.hasReadOnlyRecordingArchive(id))

        val restarted = repository(context)
        checkNotNull(restarted.stageReadingArchive(newUpdate))
        val staging = store.stageCloudDocument(new, emptyMap(), newUpdate.versionId)
        store.publishStagedCloudDocument(staging, id)
        repository(context).recoverReadingArchives()
        assertFalse("启动恢复必须在精确新正文读回后撤下旧归档",
            repository.hasReadOnlyRecordingArchive(id))
    }

    @Test
    fun aNewRecordingManifestReplacesTheArchiveOnlyAtTheBodyCommit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val old = note(id, revision = 1, body = "旧版正文")
        val repository = repository(context)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        val oldUpdate = update(old, emptyMap())
        store.installCloudDocument(old, emptyMap(), oldUpdate.versionId)
        val oldRecording = "recordings/${newNoteId()}/manifest.json"
        repository.commitReadingArchive(
            checkNotNull(
                repository.stageReadingArchive(
                    oldUpdate.copy(recordings = mapOf(oldRecording to "old".toByteArray())),
                ),
            ),
        )

        val new = note(id, revision = 2, body = "新版正文")
        val newRecording = "recordings/${newNoteId()}/manifest.json"
        val newUpdate = update(new, mapOf(newRecording to "new".toByteArray()))
        val replacement = checkNotNull(
            repository.stageReadingArchive(newUpdate),
        )
        assertArrayEquals("提交前必须保留旧归档",
            "old".toByteArray(),
            File(context.noBackupFilesDir, "cloud-recording-archives/$id/$oldRecording").readBytes())

        val staging = store.stageCloudDocument(new, emptyMap(), newUpdate.versionId)
        store.publishStagedCloudDocument(staging, id)
        repository.commitReadingArchive(replacement)
        assertArrayEquals("正文提交后归档必须对应新版",
            "new".toByteArray(),
            File(context.noBackupFilesDir, "cloud-recording-archives/$id/$newRecording").readBytes())
        assertFalse(File(context.noBackupFilesDir, "cloud-recording-archives/$id/$oldRecording").exists())
    }

    @Test
    fun startupRecoveryCannotStealAnActiveSameNoteTransaction() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val old = note(id, revision = 1, body = "活动事务旧正文")
        val repository = repository(context)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        store.installCloudDocument(old, emptyMap())

        val new = note(id, revision = 2, body = "活动事务新正文")
        val newRecording = "recordings/${newNoteId()}/manifest.json"
        val newUpdate = update(new, mapOf(newRecording to "active".toByteArray()))
        val transaction = checkNotNull(
            repository.stageReadingArchive(newUpdate),
        )
        val stagingName = checkNotNull(transaction.staging)
        repository.recoverReadingArchives()
        assertTrue(
            "全量恢复不得删除仍在等待正文提交的同篇暂存",
            File(context.noBackupFilesDir, "cloud-recording-archives/.transactions/$stagingName").isDirectory,
        )

        val staging = store.stageCloudDocument(new, emptyMap(), newUpdate.versionId)
        store.publishStagedCloudDocument(staging, id)
        repository.commitReadingArchive(transaction)
        assertArrayEquals(
            "活动事务应在正文提交后正常发布",
            "active".toByteArray(),
            File(context.noBackupFilesDir, "cloud-recording-archives/$id/$newRecording").readBytes(),
        )
    }

    @Test
    fun startupRecoveryRebindsOnlyAfterTheExactNewBodyIsPublished() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val old = note(id, revision = 1, body = "绑定旧正文")
        val bindings = NoteSearchBindingStore(
            File(context.noBackupFilesDir, "reading-bindings-${System.nanoTime()}"),
        )
        val oldVersion = newNoteId()
        val binding = BoundUploadSession("https://pim.example", newNoteId())
        bindings.bind(id, binding, old.revision, oldVersion)
        val repository = repository(context, bindings)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        store.installCloudDocument(old, emptyMap(), oldVersion)

        val new = note(id, revision = 2, body = "绑定新正文")
        val update = update(new, emptyMap(), binding)
        checkNotNull(repository.stageReadingArchive(update))
        repository(context, bindings).recoverReadingArchives()
        val beforePublish = checkNotNull(bindings.readRecord(id))
        assertTrue("正文尚未发布时启动恢复不得改绑", beforePublish.syncedRevision == old.revision)
        assertTrue(beforePublish.syncedVersionId == oldVersion)

        checkNotNull(repository(context, bindings).stageReadingArchive(update))
        val staging = store.stageCloudDocument(new, emptyMap(), update.versionId)
        store.publishStagedCloudDocument(staging, id)
        repository(context, bindings).recoverReadingArchives()
        val afterPublish = checkNotNull(bindings.readRecord(id))
        assertTrue("正文落盘后启动恢复必须绑定同一新版", afterPublish.syncedRevision == new.revision)
        assertTrue(afterPublish.syncedVersionId == update.versionId)
    }

    @Test
    fun aPromptCancellationAfterTheBodyRenameSettlesTheExactArchiveAndBinding() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val old = note(id, revision = 1, body = "取消窗口旧正文")
        val new = note(id, revision = 2, body = "取消窗口新正文")
        val binding = BoundUploadSession("https://pim.example", newNoteId())
        val bindings = NoteSearchBindingStore(
            File(context.noBackupFilesDir, "reading-bindings-${System.nanoTime()}"),
        )
        val oldVersion = newNoteId()
        bindings.bind(id, binding, old.revision, oldVersion)
        val repository = repository(context, bindings)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        store.installCloudDocument(old, emptyMap(), oldVersion)
        val oldRecording = "recordings/${newNoteId()}/manifest.json"
        repository.commitReadingArchive(
            checkNotNull(
                repository.stageReadingArchive(
                    update(old, mapOf(oldRecording to "old".toByteArray()), binding, oldVersion),
                ),
            ),
        )
        val notes = NoteRepository(context)
        notes.initialize()

        val newRecording = "recordings/${newNoteId()}/manifest.json"
        val newUpdate = update(new, mapOf(newRecording to "new".toByteArray()), binding)
        val transaction = checkNotNull(repository.stageReadingArchive(newUpdate))
        val cancellation = runCatching {
            notes.replaceCloudDocument(
                new,
                newUpdate.files,
                expectedRevision = old.revision,
                cloudVersionId = newUpdate.versionId,
                onPublished = { throw CancellationException("prompt cancellation after rename") },
            )
        }.exceptionOrNull()

        assertTrue("测试必须命中发布后的取消窗口", cancellation is CancellationException)
        assertTrue("取消不能撤回已经落盘的正文", repository.readingCommitMatches(newUpdate))
        val settlement = settleReadingUpdate(newUpdate, transaction, bindings, repository)
        assertTrue("取消清理必须识别已提交正文", settlement.bodyCommitted)
        assertTrue("取消清理必须完成精确归档", settlement.archiveSettled)
        assertFalse("精确提交后必须撤下旧录音归档", File(context.noBackupFilesDir,
            "cloud-recording-archives/$id/$oldRecording").exists())
        assertArrayEquals("新归档必须对应新版本", "new".toByteArray(),
            File(context.noBackupFilesDir, "cloud-recording-archives/$id/$newRecording").readBytes())
        assertTrue("正文提交恢复也必须更新搜索绑定",
            bindings.readRecord(id)?.syncedVersionId == newUpdate.versionId)
        assertFalse("恢复后不得留下活动事务标记", repository.hasPendingReadingArchive(id))
        assertFalse("恢复后不应再有暂存事务", transaction.staging?.let {
            File(context.noBackupFilesDir, "cloud-recording-archives/.transactions/$it").exists()
        } ?: false)
    }

    @Test
    fun aCancellationBeforeTheBodyRenameDiscardsOnlyTheNewArchiveStage() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val old = note(id, revision = 1, body = "未发布旧正文")
        val binding = BoundUploadSession("https://pim.example", newNoteId())
        val bindings = NoteSearchBindingStore(
            File(context.noBackupFilesDir, "reading-bindings-${System.nanoTime()}"),
        )
        val oldVersion = newNoteId()
        bindings.bind(id, binding, old.revision, oldVersion)
        val repository = repository(context, bindings)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        store.installCloudDocument(old, emptyMap(), oldVersion)
        val oldRecording = "recordings/${newNoteId()}/manifest.json"
        repository.commitReadingArchive(
            checkNotNull(
                repository.stageReadingArchive(
                    update(old, mapOf(oldRecording to "old".toByteArray()), binding, oldVersion),
                ),
            ),
        )

        val newRecording = "recordings/${newNoteId()}/manifest.json"
        val newUpdate = update(
            note(id, revision = 2, body = "尚未发布的新正文"),
            mapOf(newRecording to "new".toByteArray()),
            binding,
        )
        val transaction = checkNotNull(repository.stageReadingArchive(newUpdate))
        val settlement = settleReadingUpdate(newUpdate, transaction, bindings, repository)

        assertFalse("正文未发布时不得报告已提交", settlement.bodyCommitted)
        assertFalse("未提交事务不得留下标记", repository.hasPendingReadingArchive(id))
        assertFalse("未提交事务不得留下暂存",
            File(context.noBackupFilesDir, "cloud-recording-archives/.transactions/${transaction.staging}").exists())
        assertArrayEquals("旧归档必须原样保留", "old".toByteArray(),
            File(context.noBackupFilesDir, "cloud-recording-archives/$id/$oldRecording").readBytes())
        assertFalse(File(context.noBackupFilesDir, "cloud-recording-archives/$id/$newRecording").exists())
        assertTrue(bindings.readRecord(id)?.syncedVersionId == oldVersion)
    }

    @Test
    fun theSameBodyFromAnotherCloudVersionCannotPublishThisArchive() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val body = note(id, revision = 7, body = "两个版本字节完全相同的正文")
        val binding = BoundUploadSession("https://pim.example", newNoteId())
        val bindings = NoteSearchBindingStore(
            File(context.noBackupFilesDir, "reading-bindings-${System.nanoTime()}"),
        )
        val oldVersion = newNoteId()
        bindings.bind(id, binding, body.revision, oldVersion)
        val repository = repository(context, bindings)
        val store = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        store.installCloudDocument(body, emptyMap(), oldVersion)
        val oldRecording = "recordings/${newNoteId()}/manifest.json"
        repository.commitReadingArchive(
            checkNotNull(
                repository.stageReadingArchive(
                    update(body, mapOf(oldRecording to "old".toByteArray()), binding, oldVersion),
                ),
            ),
        )

        val newVersion = newNoteId()
        val newRecording = "recordings/${newNoteId()}/manifest.json"
        val newUpdate = update(body, mapOf(newRecording to "new".toByteArray()), binding, newVersion)
        checkNotNull(repository.stageReadingArchive(newUpdate))
        repository.recoverReadingArchives()
        assertFalse("只有相同正文摘要不能证明新版本事务已提交",
            store.cloudCommitMatches(id, newVersion, sha256(body.source.toString())))
        assertArrayEquals("旧归档必须保持原样", "old".toByteArray(),
            File(context.noBackupFilesDir, "cloud-recording-archives/$id/$oldRecording").readBytes())

        val staging = store.stageCloudDocument(body, emptyMap(), newVersion)
        store.publishStagedCloudDocument(staging, id)
        repository.recoverReadingArchives()
        assertTrue("精确新版本提交后同一正文才能切换归档",
            store.cloudCommitMatches(id, newVersion, sha256(body.source.toString())))
        assertArrayEquals("新归档必须对应新版本", "new".toByteArray(),
            File(context.noBackupFilesDir, "cloud-recording-archives/$id/$newRecording").readBytes())
        assertTrue(bindings.readRecord(id)?.syncedVersionId == newVersion)
    }

    private fun repository(
        context: Context,
        bindings: NoteSearchBindingStore? = null,
    ): CloudNoteRepository {
        val auth = TokenManager(object : SecurePreferencesFactory {
            override fun open() = context.getSharedPreferences(
                "cloud-archive-${System.nanoTime()}",
                Context.MODE_PRIVATE,
            )
        }, nowMillis = { 1_000L })
        val settings = ServerSettingsStore(context, auth)
        return CloudNoteRepository(
            context,
            ApiClientProvider(OkHttpClient(), Json { ignoreUnknownKeys = true }, settings),
            auth,
            settings,
            bindings,
        )
    }

    private fun update(
        note: NoteDocument,
        recordings: Map<String, ByteArray>,
        binding: BoundUploadSession = BoundUploadSession("https://pim.example", newNoteId()),
        versionId: String = newNoteId(),
    ) = CloudReadingUpdate(
        target = CloudNoteTarget(binding, 1),
        expectedRevision = note.revision,
        versionId = versionId,
        note = note,
        files = emptyMap(),
        recordings = recordings,
    )

    private fun note(id: String, revision: Long, body: String) = NoteDocument(
        JsonObject(
            NoteDocument.create().source + mapOf(
                "id" to JsonPrimitive(id),
                "revision" to JsonPrimitive(revision),
                "title" to JsonPrimitive("阅读归档 $revision"),
                "blocks" to JsonArray(listOf(markdownBlock(body))),
            ),
        ),
    )

    private fun clean(context: Context, id: String) {
        File(context.noBackupFilesDir, "notes/$id").deleteRecursively()
        File(context.noBackupFilesDir, "cloud-recording-archives/$id").deleteRecursively()
        File(context.noBackupFilesDir, "cloud-recording-archives/.transactions/$id.txn.json").delete()
    }

    private fun sha256(value: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
