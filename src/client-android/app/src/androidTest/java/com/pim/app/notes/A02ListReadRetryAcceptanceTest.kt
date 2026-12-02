package com.pim.app.notes

import android.content.Context
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import com.pim.app.MainActivity
import com.pim.app.testutil.ReadyRootSession
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * A02-09 三条恢复路径（生产入口 + 真实仓库 + 真实磁盘故障）：
 * 单篇损坏、整份列表首读失败、已显示列表刷新失败。
 *
 * 故障输入：把 `noBackupFilesDir/notes` 目录整体移走并在原位置放一个普通文件，
 * `NoteFileStore.readableFolders()` 因而抛出“不是目录”，读取与重试仍走生产代码。
 * 每次失败后都在真实列表页观察保留的行与浏览位置，再用页面上出现的重试入口恢复。
 */
class A02ListReadRetryAcceptanceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val context: Context get() = compose.activity.applicationContext
    private val notesRoot get() = File(context.noBackupFilesDir, "notes")
    private val movedRoot get() = File(context.noBackupFilesDir, "notes-a02-read-fault")
    private lateinit var notes: NoteRepository
    private val seededNotes = mutableListOf<String>()

    @Before
    fun openProductionNoteLibrary() {
        ReadyRootSession.seed(context)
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
        restoreNotesRoot()
        seededNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(File(notesRoot, ".edit-history"), "$id.json").delete()
        }
        seededNotes.clear()
        runCatching { runBlocking { notes.reload() } }
    }

    // --- 已有单篇读取失败：行内重试，行身份与位置不变、无重复 ------------------------------

    @Test
    fun singleDamagedRowRetriesInPlaceKeepingIdentityAndOrder() {
        val titles = listOf("单篇原位甲", "单篇原位乙", "单篇原位丙")
        val ids = titles.mapIndexed { index, title ->
            seedOnDisk(title, AT_2026_11_10_08_00 + index * 60_000L, "第 ${index + 1} 篇正文")
        }
        runBlocking { notes.reload() }
        val orderBefore = notes.state.value.entries.map { it.id }
        val target = ids[1]
        val indexBefore = orderBefore.indexOf(target)
        assertTrue("目标笔记应在列表中：$orderBefore", indexBefore >= 0)

        // 只损坏中间一篇：列表仍能读出，失败落在该行而不是整份列表。
        File(File(notesRoot, target), "note.json").writeText("{ 这不是合法笔记 }")
        runBlocking { notes.reload() }
        assertEquals("单篇损坏不得改变行序", orderBefore, notes.state.value.entries.map { it.id })
        assertNull("单篇损坏不是整份列表读取失败", notes.state.value.loadFailure)
        assertNull("单篇损坏不是列表更新失败", notes.state.value.refreshFailure)
        scrollToRow(target)
        val damagedRow = rowTexts(target)
        assertTrue("损坏行应写明原因：$damagedRow", damagedRow.any { it.contains("记录内容损坏") })
        assertTrue(
            "单篇失败只在行内提示，不得出现整页读取失败条：${visibleTexts()}",
            compose.onAllNodes(hasTestTag("notes-load-error")).fetchSemanticsNodes().isEmpty(),
        )

        // 文件仍损坏时就地重试：仍是同一行、同一位置，失败留痕且不新增行。
        compose.onAllNodes(hasTestTag("note-read-retry-$target"))[0].performClick()
        compose.waitUntil(30_000) {
            notes.state.value.readFailures.any { it.scope == NoteLibraryReadScope.Note && it.noteId == target }
        }
        assertEquals(orderBefore, notes.state.value.entries.map { it.id })
        assertTrue(notes.state.value.entries[indexBefore].damaged)

        // 修复磁盘后从同一行重试：身份和位置不变，正文读回。
        repairOnDisk(target, titles[1], AT_2026_11_11_08_00, "修复后的乙正文")
        compose.onAllNodes(hasTestTag("note-read-retry-$target"))[0].performClick()
        compose.waitUntil(30_000) { rowTexts(target).any { it.contains(titles[1]) } }
        assertEquals(orderBefore, notes.state.value.entries.map { it.id })
        assertFalse(notes.state.value.entries[indexBefore].damaged)
        assertEquals(1, notes.state.value.entries.count { it.id == target })
        assertNotNull(notes.state.value.documents[target])
        Log.i(
            TAG,
            "A02-09 single-damaged recovered target=$target indexBefore=$indexBefore " +
                "orderBefore=$orderBefore recoveredOrder=${notes.state.value.entries.map { it.id }} " +
                "documents=${notes.state.value.documents.keys}",
        )
    }

    // --- 整份列表首读失败：本页重试后恢复，且不与成功空列表混淆 -----------------------------

    @Test
    fun firstListReadFailureIsNotAnEmptyLibraryAndRetryRecoversTheListInPlace() {
        val seeded = listOf(
            "首读恢复甲" to seedOnDisk("首读恢复甲", AT_2026_11_10_08_00, "甲正文"),
            "首读恢复乙" to seedOnDisk("首读恢复乙", AT_2026_11_11_08_00, "乙正文"),
            "首读恢复丙" to seedOnDisk("首读恢复丙", AT_2026_11_12_08_00, "丙正文"),
        )
        val seededIds = seeded.map { it.second }
        // 冷启动等价：只清空内存快照，磁盘读取保持真实；随后按启动同一入口做第一次读取。
        notes.resetInMemoryStateForTest()
        compose.waitForIdle()
        breakNotesRoot()

        runBlocking { notes.initialize() }
        compose.waitUntil(30_000) { notes.state.value.loadFailure != null }
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText("本机记录读取失败", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }

        val failure = notes.state.value.loadFailure
        assertNotNull(failure)
        assertEquals(NoteLibraryReadScope.FirstRead, failure!!.scope)
        assertFalse("首读失败不得显示成已加载的列表", notes.state.value.loaded)
        assertTrue(notes.state.value.entries.isEmpty())
        assertTrue(
            "首读失败必须留痕，实际记录：${notes.state.value.readFailures}",
            notes.state.value.readFailures.any { it.scope == NoteLibraryReadScope.FirstRead },
        )
        assertTrue(
            "首读失败不得显示成功空列表的“从一页空白开始”，实际可见：${visibleTexts()}",
            compose.onAllNodes(hasText("从一页空白开始")).fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(
            "首读失败的重试入口必须是本页重试，而不是行内重试",
            1,
            compose.onAllNodes(hasTestTag("notes-load-retry")).fetchSemanticsNodes().size,
        )
        assertTrue(
            "首读失败应在当前页提供“重试读取”；实际可点击：${clickableTexts()}",
            clickableTexts().any { it.trim() == "重试读取" },
        )

        restoreNotesRoot()
        compose.onAllNodes(hasTestTag("notes-load-retry"))[0].performClick()
        compose.waitUntil(30_000) {
            notes.state.value.loaded && seededIds.all { id -> notes.state.value.entries.any { it.id == id } }
        }

        assertNull("恢复后不得残留首读失败状态", notes.state.value.loadFailure)
        assertFalse(notes.state.value.loadFailed)
        assertTrue(
            "首读失败记录保留以便追溯",
            notes.state.value.readFailures.any { it.scope == NoteLibraryReadScope.FirstRead },
        )
        val recoveredIds = notes.state.value.entries.map { it.id }
        assertTrue("恢复后应包含全部已写入笔记", recoveredIds.containsAll(seededIds))
        seededIds.forEach { id -> assertEquals("每篇只出现一次：$id", 1, recoveredIds.count { it == id }) }
        seeded.forEach { (title, id) ->
            scrollToRow(id)
            assertTrue("恢复后应显示 $title，实际：${rowTexts(id)}", rowTexts(id).any { it.contains(title) })
        }
        Log.i(
            TAG,
            "A02-09 first-read recovered order=$recoveredIds seeded=$seededIds " +
                "loadFailure=${notes.state.value.loadFailure} " +
                "readFailures=${notes.state.value.readFailures}",
        )
    }

    // --- 已显示列表刷新失败：保留内容、可见笔记与浏览位置；重试后按 noteId 恢复完整行序 --------

    @Test
    fun refreshFailureKeepsVisibleRowsAndPositionThenRetryRestoresCompleteOrderOnce() {
        val titles = (1..9).map { index -> "刷新保留$index" }
        val ids = titles.mapIndexed { index, title ->
            seedOnDisk(title, AT_2026_11_10_08_00 + index * 60_000L, "第 ${index + 1} 篇正文")
        }
        runBlocking { notes.reload() }
        val entriesBefore = notes.state.value.entries.map { it.id }
        val documentsBefore = notes.state.value.documents
        val orderBefore = entriesBefore.filter { it in ids }
        assertEquals("9 篇都应在列表中", 9, orderBefore.size)
        assertEquals("每篇只出现一次", 9, orderBefore.distinct().size)

        // 用户入口存在：列表顶部“更多”里确实有“刷新本机记录”。
        compose.onAllNodes(hasTestTag("notes-top-more"))[0].performClick()
        compose.waitForIdle()
        assertTrue(
            "列表应提供“刷新本机记录”入口，实际可点击：${clickableTexts()}",
            compose.onAllNodes(hasTestTag("notes-refresh")).fetchSemanticsNodes().isNotEmpty(),
        )
        compose.onAllNodes(hasTestTag("notes-refresh"))[0].performClick()
        compose.waitForIdle()

        // 先滚到列表底部，再取滚动后的首个可见行作为浏览位置锚点（不是列表第一行）。
        scrollToRow(orderBefore.last())
        val visibleBefore = composedRowIds()
        assertTrue("滚动后应有可见笔记，实际：$visibleBefore", visibleBefore.isNotEmpty())
        assertFalse("应先离开列表顶部再制造刷新失败", visibleBefore.first() == orderBefore.first())
        val anchor = visibleBefore.first()

        // 刷新入口位于列表头，滚动后无法再次点开；这里调用它绑定的同一实现
        // （NotesHomeScreen 的 onRefreshNotes = model::refreshLibrary），失败状态仍由生产仓库产生。
        val model = ViewModelProvider(compose.activity)[NotesViewModel::class.java]
        breakNotesRoot()
        compose.runOnUiThread { model.refreshLibrary() }
        compose.waitUntil(30_000) { notes.state.value.refreshFailure != null }
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText("更新失败", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }

        assertEquals("刷新失败必须保留既有行序", entriesBefore, notes.state.value.entries.map { it.id })
        assertEquals("刷新失败必须保留已显示的正文", documentsBefore, notes.state.value.documents)
        assertNull(notes.state.value.loadFailure)
        assertFalse(notes.state.value.loadFailed)
        assertTrue(
            "刷新失败必须留痕，实际记录：${notes.state.value.readFailures}",
            notes.state.value.readFailures.any { it.scope == NoteLibraryReadScope.Refresh },
        )
        val visibleAfter = composedRowIds()
        assertEquals("刷新失败后首个可见行必须还是原来的浏览位置", anchor, visibleAfter.first())
        val secondBefore = visibleBefore.getOrNull(1)
        assertTrue(
            "已显示的笔记仍须可见：before=$visibleBefore after=$visibleAfter",
            secondBefore == null || visibleAfter.contains(secondBefore),
        )
        assertTrue(
            "刷新失败不得显示成功空列表的“从一页空白开始”",
            compose.onAllNodes(hasText("从一页空白开始")).fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(
            "刷新失败的重试入口必须是本页重试",
            1,
            compose.onAllNodes(hasTestTag("notes-refresh-retry")).fetchSemanticsNodes().size,
        )
        assertTrue(
            "刷新失败应在当前页提供“重试更新”；实际可点击：${clickableTexts()}",
            clickableTexts().any { it.trim() == "重试更新" },
        )

        // 恢复存储并新增一篇：重试后它必须出现，证明重试真的重新读取了磁盘。
        restoreNotesRoot()
        val freshTitle = "恢复后新写入的笔记"
        val freshId = seedOnDisk(freshTitle, AT_2026_11_12_08_00, "重试后才应出现的正文")
        compose.onAllNodes(hasTestTag("notes-refresh-retry"))[0].performClick()
        compose.waitUntil(30_000) {
            notes.state.value.refreshFailure == null && notes.state.value.entries.any { it.id == freshId }
        }

        val orderAfter = notes.state.value.entries.map { it.id }
        val independentlyRead = NoteFileStore(notesRoot).entries().map { it.id }
        val ours = orderBefore + freshId
        assertTrue("旧记录必须全部保留", orderAfter.containsAll(orderBefore))
        assertTrue("重试后新写入的笔记必须出现", orderAfter.contains(freshId))
        ours.forEach { id -> assertEquals("每篇只应出现一次：$id", 1, orderAfter.count { it == id }) }
        assertEquals(
            "重试成功后应按磁盘完整行序恢复我写入的笔记",
            independentlyRead.filter { it in ours },
            orderAfter.filter { it in ours },
        )
        assertTrue(
            "刷新失败记录保留以便追溯",
            notes.state.value.readFailures.any { it.scope == NoteLibraryReadScope.Refresh },
        )

        ours.forEach { id ->
            scrollToRow(id)
            assertEquals(
                "每篇在列表中只应有一行：$id，实际可见：${composedRowIds()}",
                1,
                compose.onAllNodes(hasTestTag("note-open-$id"), useUnmergedTree = true).fetchSemanticsNodes().size,
            )
        }
        scrollToRow(freshId)
        assertTrue("重试后新写入的笔记应可见", rowTexts(freshId).any { it.contains(freshTitle) })
        Log.i(
            TAG,
            "A02-09 refresh recovered anchor=$anchor visibleBefore=$visibleBefore visibleAfter=$visibleAfter " +
                "orderBefore=$orderBefore orderAfter=$orderAfter diskOrder=${independentlyRead.filter { it in ours }} " +
                "freshId=$freshId",
        )
    }

    // --- 装配辅助 ---------------------------------------------------------------------------

    private fun seedOnDisk(title: String, folderMillis: Long, body: String): String {
        val document = noteDocument(title, body)
        val store = NoteFileStore(notesRoot)
        store.save(document)
        store.writeOwner(document.id, ReadyRootSession.noteOwner())
        // 列表按目录 lastModified 倒序；固定值让行序与断言不依赖毫秒抖动。
        File(notesRoot, document.id).setLastModified(folderMillis)
        seededNotes += document.id
        return document.id
    }

    private fun repairOnDisk(id: String, title: String, folderMillis: Long, body: String) {
        val document = noteDocument(title, body, id)
        File(File(notesRoot, id), "note.json").delete()
        NoteFileStore(notesRoot).save(document)
        File(notesRoot, id).setLastModified(folderMillis)
    }

    private fun noteDocument(title: String, body: String, id: String? = null): NoteDocument {
        val seed = NoteDocument.create()
        val fields = buildMap<String, JsonElement> {
            put("title", JsonPrimitive(title))
            put("createdAtMillis", JsonPrimitive(AT_2026_11_01_08_00))
            put("blocks", JsonArray(listOf(markdownBlock(body))))
            if (id != null) put("id", JsonPrimitive(id))
        }
        return seed.copy(source = JsonObject(seed.source + fields)).also { it.validate() }
    }

    private fun breakNotesRoot() {
        movedRoot.deleteRecursively()
        check(notesRoot.renameTo(movedRoot)) { "无法移走笔记目录以注入读取故障" }
        check(notesRoot.createNewFile()) { "无法在笔记目录位置创建故障文件" }
    }

    private fun restoreNotesRoot() {
        if (movedRoot.exists()) {
            if (notesRoot.isFile) notesRoot.delete()
            check(movedRoot.renameTo(notesRoot)) { "无法恢复笔记目录" }
        }
    }

    private fun scrollToRow(id: String) {
        val list = compose.onAllNodes(hasTestTag("notes-library"))
        if (list.fetchSemanticsNodes().isEmpty()) return
        runCatching { list[0].performScrollToNode(hasTestTag("note-open-$id")) }
        compose.waitForIdle()
    }

    private fun rowTexts(id: String): List<String> {
        val nodes = compose.onAllNodes(hasAnyAncestor(hasTestTag("note-open-$id")), useUnmergedTree = true)
            .fetchSemanticsNodes()
        return nodes.flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }
    }

    /** 当前已组合（可见）的笔记行，按语义树顺序取 noteId。 */
    private fun composedRowIds(): List<String> =
        compose.onAllNodes(SemanticsMatcher("any semantics node") { _ -> true }, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .mapNotNull { node -> node.config.getOrNull(SemanticsProperties.TestTag) }
            .filter { it.startsWith("note-open-") }
            .map { it.removePrefix("note-open-") }
            .distinct()

    /** 合并树：Material 按钮的文本挂在被合并的子节点上，未合并树里按钮本身没有 Text。 */
    private fun clickableTexts(limit: Int = 24): List<String> =
        compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }
            .distinct()
            .take(limit)

    private fun visibleTexts(limit: Int = 32): List<String> =
        compose.onAllNodes(SemanticsMatcher("has text") { it.config.getOrNull(SemanticsProperties.Text) != null },
            useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            .distinct()
            .take(limit)

    private companion object {
        const val TAG = "A02-09"
        const val AT_2026_11_01_08_00 = 1_793_491_200_000L
        const val AT_2026_11_10_08_00 = 1_794_268_800_000L
        const val AT_2026_11_11_08_00 = 1_794_355_200_000L
        const val AT_2026_11_12_08_00 = 1_794_441_600_000L
    }
}
