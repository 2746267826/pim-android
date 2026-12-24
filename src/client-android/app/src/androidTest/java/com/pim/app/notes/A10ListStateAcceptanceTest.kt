package com.pim.app.notes

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.pim.app.MainActivity
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * A10 正式列表状态验收：首读、空库新建、失败原因/日志、二次刷新失败保留长列表顺序与位置、
 * 搜索空命中保留条件。读取与刷新都走生产 [NoteRepository] 和 [NotesViewModel]，
 * 故障输入真实落在 `noBackupFilesDir/notes`。
 */
class A10ListStateAcceptanceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val context: Context get() = compose.activity.applicationContext
    private val notesRoot get() = File(context.noBackupFilesDir, "notes")
    private val backupRoot get() = File(context.noBackupFilesDir, "notes-a10-backup")
    private lateinit var notes: NoteRepository
    private val seededNotes = mutableListOf<String>()
    private var movedRoot = false

    @Before
    fun openProductionNoteLibrary() {
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        notes = deps.notes()
        compose.waitForIdle()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("pim-nav-notes")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(hasTestTag("pim-nav-notes") and hasClickAction())[0].performClick()
        compose.waitUntil(30_000) { notes.state.value.loaded }
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @After
    fun cleanUp() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .filterIsInstance<NativeNotesActivity>()
                .forEach { it.finish() }
        }
        restoreNotesRoot()
        seededNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(File(notesRoot, ".edit-history"), "$id.json").delete()
        }
        seededNotes.clear()
        runCatching { runBlocking { notes.reload() } }
    }

    @Test
    fun emptyLibraryShowsStartingPointAndCreatesThroughTheProductionEntry() {
        // 把整个本机库暂时移走，得到与真实空库等价的状态；测试结束再恢复，不删除其他用例数据。
        backupNotesRootForEmptyLibrary()
        notes.resetInMemoryStateForTest()
        runBlocking { notes.initialize() }
        compose.waitUntil(30_000) { notes.state.value.loaded && notes.state.value.entries.isEmpty() }
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-empty")).fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithTag("notes-empty").assertExists()
        compose.onNodeWithText("从一页空白开始").assertExists()
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(30_000) {
            nativeNotesActivity() != null && notes.state.value.entries.isNotEmpty()
        }
        val created = nativeNotesActivity()
        assertTrue("空库新建应进入正式编辑页", created != null)
        val id = notes.state.value.entries.single().id
        assertTrue(notes.state.value.documents.containsKey(id))
        seededNotes += id
        runBlocking { notes.reload() }
        assertEquals("空库新建只产生一篇笔记", 1, notes.state.value.entries.count { it.id == id })
    }

    @Test
    fun secondRefreshFailureKeepsLongListOrderAndVisibleAnchor() {
        val ids = (1..12).map { index ->
            seedOnDisk("二次刷新$index", AT_2026_11_20_08_00 + index * 60_000L, "第 $index 篇正文")
        }
        runBlocking { notes.reload() }
        compose.waitUntil(30_000) {
            notes.state.value.entries.count { it.id in ids } == 12
        }
        compose.waitForIdle()
        compose.onNodeWithTag("note-open-${ids.last()}").assertExists()
        val orderBefore = notes.state.value.entries.map { it.id }.filter { it in ids }
        assertEquals("长列表应完整读回", 12, orderBefore.size)
        val documentsBefore = notes.state.value.documents
        clearLogcat()

        scrollToRow(orderBefore.last())
        val anchor = composedRowIds().first()
        assertFalse("应先离开列表顶部再制造刷新失败", anchor == orderBefore.first())

        // 刷新入口“更多 → 刷新本机记录”由既有 A02-09 用例单独覆盖；这里调用同一
        // NotesViewModel 刷新入口，避免为了点菜单先滚回顶部而破坏待验证的浏览位置。
        breakNotesRoot()
        val model = ViewModelProvider(compose.activity)[NotesViewModel::class.java]
        compose.runOnUiThread { model.refreshLibrary() }
        compose.waitUntil(30_000) {
            notes.state.value.readFailures.count { it.scope == NoteLibraryReadScope.Refresh } == 1
        }
        val firstFailure = checkNotNull(notes.state.value.refreshFailure)
        assertEquals(NoteLibraryReadScope.Refresh, firstFailure.scope)
        assertNull("刷新失败不得同时成为首读失败", notes.state.value.loadFailure)
        compose.waitUntil(30_000) {
            model.message.value?.contains(firstFailure.reason) == true
        }
        val globalFailureMessage = checkNotNull(model.message.value)
        assertTrue(globalFailureMessage.startsWith("更新本机记录失败："))
        assertTrue(globalFailureMessage.contains(firstFailure.reason))
        compose.waitForIdle()
        compose.onNodeWithTag("notes-refresh-error").assertExists()
        compose.onNode(
            hasText(firstFailure.reason, substring = true) and
                hasAnyAncestor(hasTestTag("notes-refresh-error")),
        ).assertIsDisplayed()
        assertEquals(orderBefore, notes.state.value.entries.map { it.id }.filter { it in ids })
        assertEquals(documentsBefore, notes.state.value.documents)
        assertEquals("第一次失败后不得改变首个可见行", anchor, composedRowIds().first())
        val firstFailureLog = readLogcat("PimNoteRead")
        assertTrue(
            "第一次刷新失败原因应写入可回查日志，实际：$firstFailureLog",
            firstFailureLog.contains("note-read-failure scope=Refresh") && firstFailureLog.contains("attempt=1"),
        )

        // 第二次刷新失败：从失败条上的原位“重试更新”进入，不恢复磁盘。
        compose.onNodeWithTag("notes-refresh-retry").performClick()
        compose.waitUntil(30_000) {
            notes.state.value.readFailures.count { it.scope == NoteLibraryReadScope.Refresh } == 2
        }
        compose.waitForIdle()
        assertEquals(2, notes.state.value.refreshFailure?.attempt)
        assertTrue(
            "刷新失败必须保留可核对的失败原因，实际：${notes.state.value.refreshFailure?.reason}",
            !notes.state.value.refreshFailure?.reason.isNullOrBlank(),
        )
        val reason = checkNotNull(notes.state.value.refreshFailure?.reason)
        compose.onNode(
            hasText(reason, substring = true) and hasAnyAncestor(hasTestTag("notes-refresh-error")),
        ).assertExists()
        val failureLog = readLogcat("PimNoteRead")
        assertTrue(
            "刷新失败原因应写入可回查日志，实际：$failureLog",
            failureLog.contains("note-read-failure scope=Refresh") && failureLog.contains("attempt=2"),
        )
        assertEquals("第二次失败不得改变行序", orderBefore, notes.state.value.entries.map { it.id }.filter { it in ids })
        assertEquals("第二次失败不得丢失已显示正文", documentsBefore, notes.state.value.documents)
        assertEquals("第二次失败后首个可见行必须仍是原浏览位置", anchor, composedRowIds().first())
        assertNull("刷新失败不是首读失败", notes.state.value.loadFailure)
        assertTrue(
            "刷新失败不得显示成功空库文案",
            compose.onAllNodes(hasText("从一页空白开始")).fetchSemanticsNodes().isEmpty(),
        )

        // 恢复磁盘并写入一篇新笔记，原位重试后完整读回且每篇只出现一次。
        restoreNotesRoot()
        val fresh = seedOnDisk("二次刷新新篇", AT_2026_11_21_08_00, "重试后读回的新正文")
        compose.onNodeWithTag("notes-refresh-retry").performClick()
        compose.waitUntil(30_000) {
            notes.state.value.refreshFailure == null && notes.state.value.entries.any { it.id == fresh }
        }
        val recovered = notes.state.value.entries.map { it.id }.filter { it in ids || it == fresh }
        assertTrue(recovered.containsAll(ids + fresh))
        assertEquals(idGapMessage(recovered), ids.size + 1, recovered.distinct().size)
        assertEquals("重试后实际读回新正文", "重试后读回的新正文", notes.state.value.documents.getValue(fresh).blocks.single().string("text"))
        assertEquals(
            "成功重试不得清除原失败记录",
            listOf(1, 2),
            notes.state.value.readFailures.filter { it.scope == NoteLibraryReadScope.Refresh }.map { it.attempt },
        )
    }

    @Test
    fun searchMissKeepsTheTypedConditionAndRestoresOnClear() {
        val first = seedOnDisk("搜索甲", AT_2026_11_20_08_00, "甲正文")
        val second = seedOnDisk("搜索乙", AT_2026_11_21_08_00, "乙正文")
        runBlocking { notes.reload() }
        compose.waitUntil(30_000) {
            notes.state.value.entries.count { it.id == first || it.id == second } == 2
        }
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$first"))

        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-search"))
        compose.onNodeWithTag("notes-search").performTextInput("不存在的标题")
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-no-results")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-no-results").assertExists()
        compose.onNodeWithTag("notes-search").assertTextContains("不存在的标题")
        assertTrue(
            "页面上不得再出现旧的“本机”空命中文案",
            compose.onAllNodes(hasText("没有匹配的本机笔记")).fetchSemanticsNodes().isEmpty(),
        )
        val indexForKey = compose.onNodeWithTag("notes-library").fetchSemanticsNode()
            .config[SemanticsProperties.IndexForKey]
        compose.waitUntil(30_000) { indexForKey(first) == -1 && indexForKey(second) == -1 }
        assertEquals("空命中不得保留第一篇的列表键", -1, indexForKey(first))
        assertEquals("空命中不得保留第二篇的列表键", -1, indexForKey(second))

        compose.onNodeWithTag("notes-search").performTextReplacement("")
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$first"))
        compose.onNodeWithTag("note-open-$first").assertExists()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$second"))
        compose.onNodeWithTag("note-open-$second").assertExists()
        compose.onNodeWithTag("notes-no-results").assertDoesNotExist()
    }

    private fun nativeNotesActivity(): NativeNotesActivity? {
        var found: NativeNotesActivity? = null
        val registry = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = registry.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .filterIsInstance<NativeNotesActivity>().firstOrNull()
        }
        return found
    }

    private fun readLogcat(tag: String): String {
        val descriptor = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .uiAutomation.executeShellCommand("logcat -d -s $tag")
        return try {
            FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
        } finally {
            descriptor.close()
        }
    }

    private fun clearLogcat() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .uiAutomation.executeShellCommand("logcat -c").close()
    }

    private fun seedOnDisk(title: String, folderMillis: Long, body: String): String {
        val seed = NoteDocument.create()
        val document = seed.copy(source = JsonObject(seed.source + noteFields(title, body)))
        document.validate()
        NoteFileStore(notesRoot).save(document)
        File(notesRoot, document.id).setLastModified(folderMillis)
        seededNotes += document.id
        return document.id
    }

    private fun noteFields(title: String, body: String) = mapOf(
        "title" to JsonPrimitive(title),
        "createdAtMillis" to JsonPrimitive(1_792_000_000_000L),
        "blocks" to JsonArray(listOf(markdownBlock(body))),
    )

    private fun scrollToRow(id: String) {
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$id"))
        compose.waitForIdle()
    }

    private fun composedRowIds(): List<String> =
        compose.onAllNodes(SemanticsMatcher("笔记行") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("note-open-") == true
        }).fetchSemanticsNodes().mapNotNull {
            it.config.getOrNull(SemanticsProperties.TestTag)?.removePrefix("note-open-")
        }

    private fun breakNotesRoot() {
        val backup = File(context.noBackupFilesDir, "notes-a10-read-fault")
        backup.deleteRecursively()
        check(notesRoot.renameTo(backup)) { "无法移走笔记目录以注入读取故障" }
        check(notesRoot.createNewFile()) { "无法在笔记目录位置创建故障文件" }
        movedRoot = true
    }

    private fun restoreNotesRoot() {
        val backup = File(context.noBackupFilesDir, "notes-a10-read-fault")
        if (movedRoot) {
            if (notesRoot.isFile) notesRoot.delete()
            check(backup.renameTo(notesRoot)) { "无法恢复笔记目录" }
            movedRoot = false
        }
        restoreEmptyLibraryBackup()
    }

    private fun backupNotesRootForEmptyLibrary() {
        backupRoot.deleteRecursively()
        if (notesRoot.exists()) check(notesRoot.renameTo(backupRoot)) { "无法暂存原笔记目录" }
    }

    private fun restoreEmptyLibraryBackup() {
        if (!backupRoot.exists()) return
        notesRoot.deleteRecursively()
        check(backupRoot.renameTo(notesRoot)) { "无法恢复空库测试前的笔记目录" }
    }

    private fun idGapMessage(order: List<String>) =
        "恢复后的 noteId 行序不得缺篇或重复：$order"

    private companion object {
        const val AT_2026_11_20_08_00 = 1_795_132_800_000L
        const val AT_2026_11_21_08_00 = 1_795_219_200_000L
    }
}
