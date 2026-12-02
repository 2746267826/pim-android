package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A02-09 列表读取失败的三种来源：单篇解码失败、整份列表首读失败、已显示列表的刷新失败。
 *
 * 故障输入真实落在磁盘上（把 `notes` 根目录换成普通文件），读取仍走生产
 * [NoteRepository]；重试也走生产 [NoteRepository.retryLoad] / [NoteRepository.retryReadNote]。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.pim.app.TestPimApp::class)
class NoteLibraryReadRecoveryTest {
    private lateinit var app: Application
    private lateinit var root: File
    private lateinit var repository: NoteRepository
    private var movedRoot: File? = null

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        root = File(app.noBackupFilesDir, "notes")
        root.deleteRecursively()
        repository = NoteRepository(app)
    }

    @After
    fun tearDown() {
        restoreRoot()
        root.deleteRecursively()
    }

    @Test
    fun missingRootIsAnEmptyLibraryNotAReadFailure() = runBlocking {
        assertFalse(root.exists())
        repository.initialize()
        assertTrue(repository.state.value.loaded)
        assertTrue(repository.state.value.entries.isEmpty())
        assertNull(repository.state.value.loadFailure)
        assertTrue(repository.state.value.readFailures.isEmpty())
    }

    @Test
    fun firstReadFailureIsNotAnEmptyLibraryAndRetryRecoversEveryNoteOnce() = runBlocking {
        val older = seed("首读甲", 1_000L, "甲正文")
        val newer = seed("首读乙", 2_000L, "乙正文")
        breakRoot()

        repository.initialize()
        val failed = repository.state.value
        assertFalse("首读失败不得伪装成已加载", failed.loaded)
        assertTrue(failed.loadFailed)
        assertEquals(NoteLibraryReadScope.FirstRead, failed.loadFailure?.scope)
        assertTrue("首读失败时不得凭空产生列表行", failed.entries.isEmpty())
        assertEquals(1, failed.readFailures.count { it.scope == NoteLibraryReadScope.FirstRead })

        restoreRoot()
        repository.retryLoad()
        val recovered = repository.state.value
        assertTrue(recovered.loaded)
        assertNull(recovered.loadFailure)
        assertFalse(recovered.loadFailed)
        assertEquals("恢复后的完整行序", listOf(newer, older), recovered.entries.map { it.id })
        assertEquals("每篇只出现一次", 2, recovered.entries.map { it.id }.distinct().size)
        assertEquals("首读失败记录保留以便追溯", 1, recovered.readFailures.count { it.scope == NoteLibraryReadScope.FirstRead })
        assertEquals("乙正文", recovered.documents.getValue(newer).blocks.single().string("text"))
        assertEquals("甲正文", recovered.documents.getValue(older).blocks.single().string("text"))
    }

    @Test
    fun refreshFailureKeepsRowsAndRetryRereadsTheCompleteListOnce() = runBlocking {
        val older = seed("刷新甲", 1_000L, "甲正文")
        val newer = seed("刷新乙", 2_000L, "乙正文")
        repository.initialize()
        val before = repository.state.value
        assertEquals(listOf(newer, older), before.entries.map { it.id })
        val beforeDocuments = before.documents

        breakRoot()
        assertTrue("刷新失败必须向调用方报告", runCatching { repository.reload() }.isFailure)
        val failed = repository.state.value
        assertEquals("刷新失败必须保留既有行序", listOf(newer, older), failed.entries.map { it.id })
        assertEquals("刷新失败必须保留已显示正文", beforeDocuments, failed.documents)
        assertEquals(NoteLibraryReadScope.Refresh, failed.refreshFailure?.scope)
        assertNull("刷新失败不是首读失败", failed.loadFailure)
        assertTrue(failed.loaded)

        restoreRoot()
        val fresh = seed("刷新丙", 3_000L, "丙正文")
        repository.retryLoad()
        val recovered = repository.state.value
        assertNull(recovered.refreshFailure)
        assertEquals("重试成功后按磁盘完整行序恢复", listOf(fresh, newer, older), recovered.entries.map { it.id })
        assertEquals("每篇只出现一次", 3, recovered.entries.map { it.id }.distinct().size)
        assertEquals("刷新失败记录保留以便追溯", 1, recovered.readFailures.count { it.scope == NoteLibraryReadScope.Refresh })
        assertEquals("重试后实际读回新写入的正文", "丙正文", recovered.documents.getValue(fresh).blocks.single().string("text"))
    }

    @Test
    fun damagedRowRetryKeepsItsIndexOfIdentityAndNeverDuplicates() = runBlocking {
        val first = seed("单篇甲", 1_000L, "甲正文")
        val target = seed("单篇乙", 2_000L, "乙正文")
        val last = seed("单篇丙", 3_000L, "丙正文")
        repository.initialize()
        val orderBefore = repository.state.value.entries.map { it.id }
        val indexBefore = orderBefore.indexOf(target)

        damage(target)
        repository.reload()
        val damaged = repository.state.value
        assertEquals("单篇损坏不得改变行序", orderBefore, damaged.entries.map { it.id })
        assertTrue(damaged.entries[indexBefore].damaged)
        assertNull("单篇损坏不是整份列表失败", damaged.loadFailure)
        assertNull("单篇损坏不是列表更新失败", damaged.refreshFailure)

        repository.retryReadNote(target)
        val failedRetry = repository.state.value
        assertEquals(orderBefore, failedRetry.entries.map { it.id })
        assertTrue(failedRetry.entries[indexBefore].damaged)
        assertEquals(1, failedRetry.readFailures.count { it.scope == NoteLibraryReadScope.Note && it.noteId == target })

        repair(target, "单篇乙", 2_000L, "修复后的乙正文")
        repository.retryReadNote(target)
        val repaired = repository.state.value
        assertEquals(orderBefore, repaired.entries.map { it.id })
        assertFalse(repaired.entries[indexBefore].damaged)
        assertEquals("单篇乙", repaired.entries[indexBefore].title)
        assertEquals("修复后的乙正文", repaired.documents.getValue(target).blocks.single().string("text"))
        assertEquals(3, repaired.entries.map { it.id }.distinct().size)
        assertNotNull(repaired.documents[first])
        assertNotNull(repaired.documents[last])
    }

    private fun seed(title: String, folderMillis: Long, body: String): String {
        val seed = NoteDocument.create()
        val document = seed.copy(source = JsonObject(seed.source + noteFields(title, body)))
        document.validate()
        NoteFileStore(root).save(document)
        // 行序由目录 lastModified 决定；显式写入固定值，避免毫秒抖动影响断言。
        File(root, document.id).setLastModified(folderMillis)
        return document.id
    }

    private fun repair(id: String, title: String, folderMillis: Long, body: String) {
        val seed = NoteDocument.create()
        val document = seed.copy(source = JsonObject(seed.source + noteFields(title, body) + ("id" to JsonPrimitive(id))))
        document.validate()
        File(File(root, id), "note.json").delete()
        NoteFileStore(root).save(document)
        File(root, id).setLastModified(folderMillis)
    }

    private fun noteFields(title: String, body: String) = mapOf(
        "title" to JsonPrimitive(title),
        "createdAtMillis" to JsonPrimitive(1_792_000_000_000L),
        "blocks" to JsonArray(listOf(markdownBlock(body))),
    )

    private fun damage(id: String) {
        File(File(root, id), "note.json").writeText("{ 这不是合法笔记 }")
    }

    private fun breakRoot() {
        val backup = File(app.noBackupFilesDir, "notes-a02-read-fault")
        backup.deleteRecursively()
        check(root.renameTo(backup)) { "无法移走笔记目录以注入读取故障" }
        check(root.createNewFile()) { "无法在笔记目录位置创建故障文件" }
        movedRoot = backup
    }

    private fun restoreRoot() {
        val backup = movedRoot ?: return
        if (root.isFile) root.delete()
        check(backup.renameTo(root)) { "无法恢复笔记目录" }
        movedRoot = null
    }
}
