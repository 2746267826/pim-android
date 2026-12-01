package com.pim.app.notes

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.pim.app.MainActivity
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingRepository
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * A02-01 / A02-02 / A04-03 的主人事項 5 答复 `e139` 业务断言（生产入口 + 真实仓库）。
 *
 * - 首次将照片或新录音保存到本篇材料列表，`最后编辑` 应为本次保存时间；正文未变、创建时间不变；
 *   随后补组包、读回同一快照、上传/转写/整理不得再推进该值。
 * - 旧笔记有可信创建时间但编辑时间不可知时显示 `编辑时间未知`；`最近编辑` 以创建时间参与比较。
 *
 * 断言只落在列表行的可见文本、行序和重开后的同一可见结果上；不假设时间字段名。
 * 装配仅用于可重复输入：合成创建时间、真实 [RecordingEngine] 写下的合成 PCM、真实材料包。
 */
class A02A04EditTimeAcceptanceRedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val context: Context get() = compose.activity.applicationContext
    private val notesRoot get() = File(context.noBackupFilesDir, "notes")
    private val recordingsRoot get() = File(context.noBackupFilesDir, "recordings")
    private val materialsRoot get() = File(context.noBackupFilesDir, "note-material-versions")
    private lateinit var notes: NoteRepository
    private lateinit var recordings: RecordingRepository
    private lateinit var materials: NoteMaterialRepository
    private val seededNotes = mutableListOf<String>()
    private val seededRecordings = mutableListOf<String>()
    private val seededMaterials = mutableListOf<String>()

    @Before
    fun openProductionNoteLibrary() {
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        notes = deps.notes()
        recordings = deps.recordings()
        materials = deps.materials()
        compose.waitForIdle()
        assertTrue(
            "底部导航应有“笔记”入口",
            compose.onAllNodes(hasTestTag("pim-nav-notes") and hasClickAction()).fetchSemanticsNodes().isNotEmpty(),
        )
        compose.onAllNodes(hasTestTag("pim-nav-notes") and hasClickAction())[0].performClick()
        compose.waitUntil(30_000) {
            notes.state.value.loaded && recordings.state.value.initialized && materials.state.value.loaded
        }
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @After
    fun cleanUp() {
        seededMaterials.forEach { File(materialsRoot, it).deleteRecursively() }
        seededMaterials.clear()
        seededRecordings.forEach { File(recordingsRoot, it).deleteRecursively() }
        seededRecordings.clear()
        seededNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(File(notesRoot, ".edit-history"), "$id.json").delete()
        }
        seededNotes.clear()
        runCatching { runBlocking { notes.reload() } }
    }

    // --- A02-02 / e139 L1：首次保存新录音材料推进“最后编辑”，创建时间不变 ---------------------

    @Test
    fun libraryMarksFirstNoteMaterialSaveAsLastEditWithoutChangingCreation() {
        val id = createNote("材料首存笔记", createdMillis = AT_2026_11_03_09_00, body = "11 月 3 日保存的正文。")
        scrollToRow(id)
        val expectedCreated = minuteOf(AT_2026_11_03_09_00)
        assertTrue(
            "列表应显示创建时刻 $expectedCreated；实际行文本：${rowTexts(id)}",
            rowTexts(id).any { it.contains(expectedCreated) },
        )
        val createdToken = creationToken(id)
        assertEquals("创建时间应显示 $expectedCreated；实际行文本：${rowTexts(id)}", expectedCreated, createdToken)

        // 真实录音引擎写一段合成 PCM，首次保存到本篇材料列表（正文未变）。
        val engine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        repeat(30) { engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE) }
        engine.finish()
        seededRecordings += engine.session.id
        val session = engine.session

        val freezeStart = System.currentTimeMillis()
        val versionId = runBlocking { materials.freeze(notes.state.value.documents.getValue(id), listOf(session)) }
        seededMaterials += versionId
        awaitReady(versionId)
        val freezeEnd = System.currentTimeMillis()

        scrollToRow(id)
        val editedToken = editToken(id)
        assertNotEquals(
            "首次保存录音材料后“最后编辑”不得仍是创建时间：创建=$createdToken 最后编辑=$editedToken",
            createdToken, editedToken,
        )
        assertTrue(
            "首次保存录音材料应把“最后编辑”推进到本次保存时间（$freezeStart..$freezeEnd）：$editedToken",
            editedToken == minuteOf(freezeStart) || editedToken == minuteOf(freezeEnd),
        )
        assertEquals("保存材料不得改写创建时间：${rowTexts(id)}", createdToken, creationToken(id))

        // 随后对同一快照补组包、读回并重开：最后编辑保持本次保存时间，不再随快照/受理时间推进。
        val frozenRevision = notes.state.value.documents.getValue(id).revision
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        assertEquals("同一快照 revision 不变", frozenRevision, snapshot.revision)
        runBlocking { notes.reload() }
        scrollToRow(id)
        assertEquals("读回同一快照后“最后编辑”不得变化", editedToken, editToken(id))

        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) {
            notes.state.value.loaded &&
                compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        scrollToRow(id)
        assertEquals("重开后“最后编辑”应持久保留为首次材料保存时间", editedToken, editToken(id))
        assertEquals("重开后创建时间保持 11 月 3 日", createdToken, creationToken(id))
    }

    // --- A02-01 / e139 L2：编辑时间未知的旧笔记显示与两种排序 ---------------------------------

    @Test
    fun libraryShowsUnknownEditTimeForLegacyNotesAndSortsByCreation() {
        // 全部以旧记录形状落盘（只有创建时间）；甲一、甲三随后经真实编辑入口得到已知编辑时间。
        val jiaYi = createNote("甲一", createdMillis = AT_2026_09_01_09_00, body = "9 月 1 日创建。")
        val jiaEr = createNote("甲二", createdMillis = AT_2026_09_14_09_00, body = "9 月 14 日创建，编辑时间不可知。")
        val jiaSan = createNote("甲三", createdMillis = AT_2026_09_05_09_00, body = "9 月 5 日创建。")

        editNote(jiaSan, "甲三", "9 月 12 日补写的正文。")
        editNote(jiaYi, "甲一", "9 月 18 日补写的正文。") // 晚于甲三，最近编辑应为甲一在前。

        // 甲三“9 月 20 日仅补传同一版本”：无新录音/照片的组包与快照读回不得推进编辑时间。
        val jiaSanBefore = editToken(jiaSan)
        val emptyVersion = runBlocking { materials.freeze(notes.state.value.documents.getValue(jiaSan), emptyList()) }
        seededMaterials += emptyVersion
        awaitReady(emptyVersion)
        NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(emptyVersion)
        scrollToRow(jiaSan)
        assertEquals(
            "仅补传同一版本不得推进“最后编辑”：前=$jiaSanBefore 后=${editToken(jiaSan)}",
            jiaSanBefore, editToken(jiaSan),
        )

        scrollToRow(jiaYi)
        scrollToRow(jiaEr)
        assertTrue(
            "编辑时间不可知的旧笔记应显示“编辑时间未知”：${rowTexts(jiaEr)}",
            rowTexts(jiaEr).any { it.contains("编辑时间未知") },
        )
        assertNotEquals("甲一有已知编辑时间，不得显示为未知：${rowTexts(jiaYi)}", "编辑时间未知", editToken(jiaYi))
        assertNotEquals("甲三有已知编辑时间，不得显示为未知：${rowTexts(jiaSan)}", "编辑时间未知", editToken(jiaSan))
        assertNotEquals("甲一编辑晚于创建，两时间必须不同", creationToken(jiaYi), editToken(jiaYi))
        assertNotEquals("甲三编辑晚于创建，两时间必须不同", creationToken(jiaSan), editToken(jiaSan))

        selectSort("最近编辑")
        assertRowAbove("最近编辑：甲一（编辑最晚）应在甲三上方", jiaYi, jiaSan)
        assertRowAbove("最近编辑：甲三应在甲二（按创建时间回落 9/14）上方", jiaSan, jiaEr)
        assertTrue("切换排序后甲二仍应标出编辑时间未知：${rowTexts(jiaEr)}", rowTexts(jiaEr).any { it.contains("编辑时间未知") })

        selectSort("最近创建")
        assertRowAbove("最近创建：甲二（9/14）应在甲三（9/5）上方", jiaEr, jiaSan)
        assertRowAbove("最近创建：甲三应在甲一（9/1）上方", jiaSan, jiaYi)

        // 持久化读回与重开：未知仍可辨认，回落后顺序不变。
        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) {
            notes.state.value.loaded &&
                compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        scrollToRow(jiaYi); scrollToRow(jiaEr); scrollToRow(jiaSan)
        assertTrue("重开后甲二仍应标出编辑时间未知：${rowTexts(jiaEr)}", rowTexts(jiaEr).any { it.contains("编辑时间未知") })
        selectSort("最近编辑")
        assertRowAbove("重开后最近编辑仍为甲一、甲三、甲二", jiaYi, jiaSan)
        assertRowAbove("重开后最近编辑仍为甲一、甲三、甲二", jiaSan, jiaEr)
    }

    // --- 装配辅助 ---------------------------------------------------------------------------

    /** 旧记录形状：只写 `createdAtMillis` 与 revision，不引入任何候选编辑时间字段。 */
    private fun createNote(title: String, createdMillis: Long, body: String): String {
        val seed = NoteDocument.create()
        val document = seed.copy(
            source = JsonObject(
                seed.source + mapOf(
                    "title" to JsonPrimitive(title),
                    "createdAtMillis" to JsonPrimitive(createdMillis),
                    "blocks" to JsonArray(listOf(markdownBlock(body))),
                ),
            ),
        )
        document.validate()
        NoteFileStore(notesRoot).save(document)
        val id = document.id
        seededNotes += id
        runBlocking { notes.reload() }
        compose.waitUntil(20_000) { notes.state.value.documents[id]?.revision == document.revision }
        return id
    }

    private fun editNote(id: String, title: String, body: String) {
        compose.runOnUiThread {
            notes.update(id) { doc ->
                doc.copy(
                    source = JsonObject(
                        doc.source + mapOf(
                            "title" to JsonPrimitive(title),
                            "blocks" to JsonArray(listOf(markdownBlock(body))),
                        ),
                    ),
                )
            }
        }
        compose.waitUntil(20_000) {
            val doc = notes.state.value.documents[id]
            doc != null && notes.state.value.savedRevisions[id] == doc.revision
        }
    }

    private fun awaitReady(versionId: String) {
        val manifest = File(File(materialsRoot, versionId), "manifest.json")
        val deadline = System.currentTimeMillis() + 60_000
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        while (!manifest.isFile && System.currentTimeMillis() < deadline) {
            runCatching { store.prepare(versionId) }
            Thread.sleep(250)
        }
        assertTrue("材料包应完成准备（manifest 存在）", manifest.isFile)
    }

    private fun scrollToRow(id: String) {
        val list = compose.onAllNodes(hasTestTag("notes-library"))
        if (list.fetchSemanticsNodes().isEmpty()) return
        runCatching { list[0].performScrollToNode(hasTestTag("note-open-$id")) }
        compose.waitForIdle()
    }

    private fun rowTexts(id: String): List<String> =
        compose.onAllNodes(hasAnyAncestor(hasTestTag("note-open-$id")), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    private fun creationToken(id: String): String = labeledToken(id, "创建")

    private fun editToken(id: String): String = labeledToken(id, "最后编辑")

    /** 取“创建/最后编辑”标签之后的时间值；标签与值可能同节点也可能分行。 */
    private fun labeledToken(id: String, label: String): String {
        val joined = rowTexts(id).joinToString("\n")
        val index = joined.indexOf(label)
        if (index < 0) throw AssertionError("行内缺少“$label”及其时间值：${rowTexts(id)}")
        val slice = joined.substring(index + label.length)
        return timeToken(slice) ?: throw AssertionError("行内“$label”后缺少时间值：${rowTexts(id)}")
    }

    private fun timeToken(text: String): String? {
        val patterns = listOf(
            Regex("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}[ T]\\d{1,2}:\\d{2}"),
            Regex("\\d{4}年\\d{1,2}月\\d{1,2}日\\s*\\d{1,2}:\\d{2}"),
            Regex("\\d{1,2}月\\d{1,2}日\\s*\\d{1,2}:\\d{2}"),
            Regex("\\d{1,2}月\\d{1,2}日"),
            Regex("\\d{1,2}:\\d{2}"),
        )
        for (pattern in patterns) {
            pattern.find(text)?.value?.let { return it.trim() }
        }
        return text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && it != "创建" && it != "最后编辑" && it != "编辑时间未知" }
            .firstOrNull()
            ?.trimStart('：', ':', '·')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun minuteOf(epochMillis: Long): String =
        SimpleDateFormat("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(epochMillis))

    private fun selectSort(label: String) {
        val direct = firstClickable(label)
        if (direct != null) {
            direct.performClick(); compose.waitForIdle(); return
        }
        val opener = firstClickable("排序")
        assertTrue("列表没有用户可见的排序选择（$label）；实际可点击文本：${clickableTexts()}", opener != null)
        opener!!.performClick(); compose.waitForIdle()
        val option = firstClickable(label)
        assertTrue("排序菜单没有用户可见的“$label”选项；实际可点击文本：${clickableTexts()}", option != null)
        option!!.performClick(); compose.waitForIdle()
    }

    private fun assertRowAbove(message: String, upper: String, lower: String) {
        val upperTop = compose.onAllNodes(hasTestTag("note-open-$upper"), useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot.top
        val lowerTop = compose.onAllNodes(hasTestTag("note-open-$lower"), useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue("$message（上=$upperTop 下=$lowerTop）", upperTop < lowerTop)
    }

    private fun firstClickable(text: String): SemanticsNodeInteraction? {
        val matcher = hasText(text, substring = true) and hasClickAction()
        return if (compose.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) null
        else compose.onAllNodes(matcher)[0]
    }

    private fun clickableTexts(limit: Int = 24): List<String> =
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }
            .distinct()
            .take(limit)

    private companion object {
        const val AT_2026_09_01_09_00 = 1_788_224_400_000L
        const val AT_2026_09_05_09_00 = 1_788_570_000_000L
        const val AT_2026_09_14_09_00 = 1_789_347_600_000L
        const val AT_2026_11_03_09_00 = 1_793_667_600_000L
    }
}
