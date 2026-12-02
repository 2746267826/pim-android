package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.pim.app.TestPimApp::class)
class NoteCloudReplacementTest {
    @Test fun verifiedCloudRevisionPublishesIntoTheSameReadingModel() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        repository.checkpoint(id)
        val original = repository.state.value.documents.getValue(id)
        val updated = revised(original, revision = 1L, title = "云端新版", body = "云端新版正文")

        assertTrue(repository.replaceCloudDocument(updated, emptyMap(), expectedRevision = 0L))
        assertEquals(updated, repository.state.value.documents.getValue(id))
        assertEquals(1L, repository.state.value.savedRevisions.getValue(id))
        assertFalse(repository.state.value.editHistory.getValue(id).canUndo)

        val reopened = NoteRepository(app)
        reopened.initialize()
        assertEquals(updated, reopened.state.value.documents.getValue(id))
    }

    @Test fun aLocalEditBeforePublishWinsOverTheStagedCloudRevision() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        repository.checkpoint(id)
        val original = repository.state.value.documents.getValue(id)
        repository.update(id) { it.withTitle("本机待同步标题") }
        repository.checkpoint(id)
        val local = repository.state.value.documents.getValue(id)
        val staged = revised(original, revision = 1L, title = "云端新版", body = "云端新版正文")

        assertFalse(repository.replaceCloudDocument(staged, emptyMap(), expectedRevision = 0L))
        assertEquals(local, repository.state.value.documents.getValue(id))
        assertEquals("本机待同步标题", NoteFileStore(java.io.File(app.noBackupFilesDir, "notes")).read(id).title)
    }

    @Test fun aRejectedCommitGuardKeepsTheReadableOriginal() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        repository.checkpoint(id)
        val original = repository.state.value.documents.getValue(id)
        val updated = revised(original, revision = 1L, title = "不应发布的新版", body = "不应发布的新正文")
        var guardChecked = false

        assertFalse(
            repository.replaceCloudDocument(updated, emptyMap(), expectedRevision = 0L) {
                guardChecked = true
                false
            },
        )
        assertTrue("提交点必须实际执行最终来源/输入复核", guardChecked)
        assertEquals(original, repository.state.value.documents.getValue(id))
        assertEquals(0L, repository.state.value.savedRevisions.getValue(id))
        assertEquals(original.title, NoteFileStore(java.io.File(app.noBackupFilesDir, "notes")).read(id).title)
    }

    @Test fun aCancellationAfterTheAtomicRenameLeavesAnExactCloudCommit() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        repository.checkpoint(id)
        val original = repository.state.value.documents.getValue(id)
        val updated = revised(original, revision = 1L, title = "取消后新版", body = "取消后新正文")
        val versionId = newNoteId()
        val cancellation = runCatching {
            repository.replaceCloudDocument(
                updated,
                emptyMap(),
                expectedRevision = 0L,
                cloudVersionId = versionId,
                onPublished = { throw CancellationException("prompt cancellation after rename") },
            )
        }.exceptionOrNull()

        assertTrue("测试必须命中磁盘发布后的取消", cancellation is CancellationException)
        val store = NoteFileStore(File(app.noBackupFilesDir, "notes"))
        assertEquals("取消不能撤回首尾完整的原子发布", updated, store.read(id))
        assertTrue(
            "原版本摘要不能单独证明这次云端发布",
            store.cloudCommitMatches(id, versionId, sha256(updated.source.toString())),
        )
        assertFalse(
            "相同正文的另一版本不得复用这条提交证据",
            store.cloudCommitMatches(id, newNoteId(), sha256(updated.source.toString())),
        )
    }

    private fun sha256(value: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun revised(original: NoteDocument, revision: Long, title: String, body: String): NoteDocument =
        NoteDocument(
            JsonObject(
                original.source + mapOf(
                    "revision" to JsonPrimitive(revision),
                    "title" to JsonPrimitive(title),
                    "blocks" to JsonArray(listOf(markdownBlock(body))),
                ),
            ),
        )
}
