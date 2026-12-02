package com.pim.app.notes

import android.content.Context
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.pim.app.MainActivity
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingRepository
import com.pim.app.testutil.ReadyRootSession
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        ReadyRootSession.seed(context)
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        notes = deps.notes()
        recordings = deps.recordings()
        materials = deps.materials()
        compose.waitForIdle()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("pim-nav-notes") and hasClickAction())
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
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

        // 真实录音引擎写一段合成 PCM；随后从生产编辑页“结束并保存”，由正式入口
        // finishLocal 依次经过 notes.checkpoint、本篇录音计划和 materials.freeze。
        val engine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        repeat(30) { engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE) }
        engine.finish()
        seededRecordings += engine.session.id
        // 第一时刻：本篇录音首次真正落盘（归档可见，材料计划可纳入）。
        val firstRecordingSavedAt = System.currentTimeMillis()
        // 本篇录音已落盘并纳入材料计划（"已保存本机"），此时才走结束组包。
        assertEquals(
            "本篇录音应已保存并可纳入材料",
            listOf(engine.session.id),
            recordings.materialPlan(id).included.map { it.id },
        )
        val bodyBefore = notes.state.value.documents.getValue(id).blocks
        val finished = finishThroughProductionEntry(id)
        val versionId = finished.versionId
        seededMaterials += versionId
        val firstNote = NoteFileStore(notesRoot).read(id)
        val firstEditedAt = requireNotNull(firstNote.lastEditedAtMillis)

        // 读本篇冻结输入，核对正文、创建值和录音会话身份，并从包根读组包时刻。
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val early = store.read(versionId)
        assertEquals("固定输入应对应本篇", id, early.document.id)
        assertEquals(
            "首次冻结只应包含本篇这次录音会话",
            listOf(engine.session.id),
            early.recordings.map { it.id },
        )
        assertEquals("冻结正文应等于首次保存前的正文", bodyBefore, early.document.blocks)
        assertEquals(
            "固定输入应保留创建值 $expectedCreated",
            AT_2026_11_03_09_00,
            (early.note["createdAtMillis"] as JsonPrimitive).long,
        )
        val earlyInputJson = NoteJson.encodeToString(early)
        val firstReadyObservedAt = awaitReady(versionId)
        assertTrue(
            "正式保存从确认开始，先写编辑值再创建包根",
            firstEditedAt in finished.confirmedAt..early.createdAtMillis,
        )
        assertTrue("录音归档应先于用户确认", firstRecordingSavedAt <= finished.confirmedAt)
        assertTrue("观察到就绪的时刻应晚于或等于包根", firstReadyObservedAt >= early.createdAtMillis)
        assertEquals("本机保存修订应绑定首次冻结稿", firstNote.revision, early.document.revision)
        assertEquals("包内编辑时刻应等于本机保存值", firstEditedAt, (early.note["updatedAtMillis"] as JsonPrimitive).long)
        Log.i(TAG, "first-save note=$id version=$versionId revision=${firstNote.revision} archive=$firstRecordingSavedAt " +
            "confirm=${finished.confirmedAt} edit=$firstEditedAt package=${early.createdAtMillis} readyObserved=$firstReadyObservedAt")

        scrollToRow(id)
        val editedToken = editToken(id)
        assertEquals(
            "首次保存录音材料后应显示磁盘读回的编辑时间",
            minuteOf(firstEditedAt),
            editedToken,
        )
        assertTrue(
            "保存材料不得改写创建时间 $expectedCreated：${rowTexts(id)}",
            rowTexts(id).any { it.contains(expectedCreated) },
        )
        assertEquals("首次保存录音材料不得改写本机正文", bodyBefore, notes.state.value.documents.getValue(id).blocks)

        // 同一冻结版本在 prepare 之后字节一致，身份与保存时刻都不随准备推进。
        val snapshot = store.uploadSnapshot(versionId)
        assertEquals("材料身份应对应本篇", id, snapshot.noteId)
        assertEquals("同一版本 prepare 前后 input 不变", earlyInputJson, snapshot.inputJson)
        scrollToRow(id)
        assertEquals("材料 prepare 不得推进“最后编辑”", editedToken, editToken(id))

        // 已有结束标记后，从正式入口再保存一段新录音：仍应推进到这次保存时刻。
        val secondEngine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        repeat(10) { secondEngine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE) }
        secondEngine.finish()
        seededRecordings += secondEngine.session.id
        val secondFinished = finishThroughProductionEntry(id)
        seededMaterials += secondFinished.versionId
        awaitReady(secondFinished.versionId)
        val secondNote = NoteFileStore(notesRoot).read(id)
        val secondEditedAt = requireNotNull(secondNote.lastEditedAtMillis)
        val secondInput = store.read(secondFinished.versionId)
        val secondSnapshot = store.uploadSnapshot(secondFinished.versionId)
        assertEquals("R2 冻结稿应对应本篇", id, secondSnapshot.noteId)
        assertEquals(
            "R2 冻结稿应包含本篇两次录音",
            setOf(engine.session.id, secondEngine.session.id),
            secondInput.recordings.map { it.id }.toSet(),
        )
        assertEquals("R2 冻结正文应保留原正文", bodyBefore, secondInput.document.blocks)
        assertEquals(
            "R2 冻结稿修订应与本次材料保存后的现稿一致",
            secondNote.revision,
            secondSnapshot.revision,
        )
        assertTrue("第二次保存应推进编辑时刻", secondEditedAt > firstEditedAt)
        assertTrue("第二次编辑值应来自本次正式保存", secondEditedAt in secondFinished.confirmedAt..secondInput.createdAtMillis)
        assertEquals("R2 现稿应推进一次材料保存修订", snapshot.revision + 1, secondNote.revision)
        scrollToRow(id)
        val afterSecondSave = editToken(id)
        assertEquals(
            "再次保存新录音后应显示本次编辑时间",
            minuteOf(secondEditedAt),
            afterSecondSave,
        )

        // 跨显示分钟后另组空录音包，检验组包时钟不会替换第二次保存时钟。
        awaitNextMinute(secondEditedAt)
        val repackVersion = runBlocking { materials.freeze(notes.state.value.documents.getValue(id), emptyList()) }
        seededMaterials += repackVersion
        awaitReady(repackVersion)
        val repacked = store.read(repackVersion)
        assertTrue("空录音包应有独立版本", repackVersion != versionId && repackVersion != secondFinished.versionId)
        assertEquals("空录音包沿用第二次保存修订", secondNote.revision, repacked.document.revision)
        assertTrue("空录音包应为空", repacked.recordings.isEmpty())
        assertEquals("组包后的本机编辑值保持第二次保存值", secondEditedAt, persistedClockKeys(id).lastEditedAtMillis)
        scrollToRow(id)
        assertEquals("稍后组包不得推进“最后编辑”", afterSecondSave, editToken(id))

        // 同一冻结版本后续读回：input 与 manifest 保持首次冻结内容。
        val reread = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        assertEquals("同一版本后续读回 input 不变", earlyInputJson, reread.inputJson)
        assertEquals("同一版本后续读回 manifest 不变", snapshot.manifestJson, reread.manifestJson)
        assertEquals("R1 冻结版本读回仍绑定首次冻结修订", snapshot.revision, reread.revision)

        runBlocking { notes.reload() }
        assertEquals("磁盘重读保持 R2 修订", secondNote.revision, notes.state.value.documents.getValue(id).revision)
        scrollToRow(id)
        assertEquals("读回同一快照后“最后编辑”不得变化", afterSecondSave, editToken(id))

        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) {
            notes.state.value.loaded &&
                compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        scrollToRow(id)
        assertEquals("重开后“最后编辑”应持久保留为最后一次内容保存时间", afterSecondSave, editToken(id))
        assertTrue(
            "重开后创建时间保持 $expectedCreated：${rowTexts(id)}",
            rowTexts(id).any { it.contains(expectedCreated) },
        )
    }

    // --- A02-01 / e139 L2：编辑时间未知的旧笔记显示与两种排序 ---------------------------------

    @Test
    fun libraryShowsUnknownEditTimeForLegacyNotesAndSortsByCreation() {
        // 三篇均以旧记录形状落盘（只有创建时间）。甲二在甲三、甲一两次真实保存之间创建，
        // 因此其创建值天然落在两个编辑时刻之间，可据实际身份验证回落混排。
        val jiaYi = createNote("甲一", createdMillis = AT_2026_09_01_09_00, body = "9 月 1 日创建。")
        val jiaSan = createNote("甲三", createdMillis = AT_2026_09_05_09_00, body = "9 月 5 日创建。")

        val sanEditStart = System.currentTimeMillis()
        editNote(jiaSan, "甲三", "9 月 12 日补写的正文。")
        val sanEditDone = System.currentTimeMillis()
        // 甲二落在两次真实保存之间：编辑时间未知时按创建值参与比较，三个排序键严格交错。
        val jiaErCreated = sanEditDone + 2
        val jiaEr = createNote("甲二", createdMillis = jiaErCreated, body = "编辑时间不可知的旧笔记。")
        compose.waitUntil(5_000) { System.currentTimeMillis() > jiaErCreated }
        val yiEditStart = System.currentTimeMillis()
        editNote(jiaYi, "甲一", "9 月 18 日补写的正文。") // 晚于甲二创建，最近编辑应为甲一在前。
        assertTrue(
            "三个排序键应严格交错：甲三编辑 <= 甲二创建 <= 甲一编辑" +
                "（$sanEditStart..$sanEditDone / $jiaErCreated / $yiEditStart）",
            sanEditDone <= jiaErCreated && jiaErCreated <= yiEditStart,
        )

        // 先记录三篇实际落盘的键与产品实际比较键，任何排序断言失败都带着这三组值。
        runBlocking { notes.reload() }
        val persisted = listOf(jiaYi, jiaEr, jiaSan).associateWith { id -> persistedClockKeys(id) }
        val compared = listOf(jiaYi, jiaEr, jiaSan).associateWith { id -> sortKeyOf(id) }
        assertNull("甲二由旧形状夹具落盘，编辑时间应为未知：${persisted[jiaEr]}", persisted[jiaEr]!!.lastEditedAtMillis)
        assertEquals(
            "甲二未知时列表比较键应回落创建值：持久=${persisted[jiaEr]} 比较=${compared[jiaEr]}",
            jiaErCreated,
            compared[jiaEr],
        )
        // 甲三、甲一由真实正文保存落盘：编辑键必须是本次保存时刻，而不是创建值。
        listOf(
            Triple(jiaSan, sanEditStart, AT_2026_09_05_09_00),
            Triple(jiaYi, yiEditStart, AT_2026_09_01_09_00),
        ).forEach { (id, editStartAt, createdMillis) ->
            val keys = persisted.getValue(id)
            assertTrue("$id 应有可信编辑时刻：$keys", keys.lastEditedAtMillis != null)
            assertEquals("$id 列表比较键应取编辑时刻：持久=$keys 比较=${compared[id]}", keys.lastEditedAtMillis, compared[id])
            assertTrue("$id 编辑键应落在真实保存期间：$keys", keys.lastEditedAtMillis!! >= editStartAt)
            assertEquals("$id 创建值不得被正文保存改写：$keys", createdMillis, keys.createdAtMillis)
        }
        assertTrue(
            "甲三编辑($sanEditDone) < 甲二创建($jiaErCreated) < 甲一编辑($yiEditStart) 的实际键：" +
                "甲三=${compared[jiaSan]} 甲二=${compared[jiaEr]} 甲一=${compared[jiaYi]}",
            compared.getValue(jiaSan) < compared.getValue(jiaEr) &&
                compared.getValue(jiaEr) < compared.getValue(jiaYi),
        )

        // 甲三组包和本机快照读回后的编辑键应保持不变。
        scrollToRow(jiaSan)
        val jiaSanBefore = editToken(jiaSan)
        val emptyVersion = runBlocking { materials.freeze(notes.state.value.documents.getValue(jiaSan), emptyList()) }
        seededMaterials += emptyVersion
        awaitReady(emptyVersion)
        NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(emptyVersion)
        scrollToRow(jiaSan)
        assertEquals(
            "本机组包和读回后应保留“最后编辑”",
            jiaSanBefore, editToken(jiaSan),
        )
        assertEquals(persisted.getValue(jiaSan), persistedClockKeys(jiaSan))

        fun verifyOrders() {
            assertSortOrder("notes-sort-edited", "最近编辑", listOf(jiaYi, jiaEr, jiaSan), compared)
            assertEditVisibility(jiaEr, unknown = true)
            assertSortOrder("notes-sort-created", "最近创建", listOf(jiaEr, jiaSan, jiaYi), compared)
            assertEditVisibility(jiaEr, unknown = true)
            assertEditVisibility(jiaYi, unknown = false)
            assertEditVisibility(jiaSan, unknown = false)
        }
        verifyOrders()

        // 持久化读回与重开：未知仍可辨认，回落后顺序不变。
        runBlocking { notes.reload() }
        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) {
            notes.state.value.loaded &&
                compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(persisted, persisted.keys.associateWith(::persistedClockKeys))
        verifyOrders()
    }

    // --- 装配辅助 ---------------------------------------------------------------------------

    private data class PersistedClockKeys(val createdAtMillis: Long?, val lastEditedAtMillis: Long?)

    /** 直接读 `note.json`，不经过内存状态。 */
    private fun persistedClockKeys(id: String): PersistedClockKeys {
        val json = NoteJson.parseToJsonElement(File(File(notesRoot, id), "note.json").readText()).jsonObject
        return PersistedClockKeys(
            (json["createdAtMillis"] as? JsonPrimitive)?.longOrNull,
            (json["lastEditedAtMillis"] as? JsonPrimitive)?.longOrNull,
        )
    }

    /** 产品列表“最近编辑”实际使用的比较键：有编辑时刻取编辑，未知回落创建。 */
    private fun sortKeyOf(id: String): Long {
        val note = notes.state.value.documents[id]
            ?: throw AssertionError("列表最近编辑应能读到 $id 的文档；entries=${notes.state.value.entries.map { it.id }}")
        return note.lastEditedAtMillis ?: note.createdAtMillis ?: 0L
    }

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
        val store = NoteFileStore(notesRoot)
        store.save(document)
        store.writeOwner(document.id, ReadyRootSession.noteOwner())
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

    private fun awaitReady(versionId: String): Long {
        compose.waitUntil(60_000) {
            materials.state.value.entries.any { it.id == versionId && it.phase == NoteMaterialPhase.Ready }
        }
        return System.currentTimeMillis()
    }

    private class FinishedMaterial(val versionId: String, val confirmedAt: Long)

    /** 从生产列表打开本篇，等待本次“结束并保存”创建的新版本。 */
    private fun finishThroughProductionEntry(id: String): FinishedMaterial {
        scrollToRow(id)
        val previousVersions = materials.state.value.entries.filter { it.noteId == id }.map { it.id }.toSet()
        compose.onAllNodes(hasTestTag("note-open-$id") and hasClickAction())[0].performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-finish") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1 }
        val confirmedAt = System.currentTimeMillis()
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(30_000) {
            materials.state.value.entries.any { it.noteId == id && it.id !in previousVersions }
        }
        val versionId = materials.state.value.entries.single { it.noteId == id && it.id !in previousVersions }.id
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("note-completion").fetchSemanticsNodes().size == 1 }
        compose.onAllNodesWithText("返回笔记列表")[0].performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        return FinishedMaterial(versionId, confirmedAt)
    }

    private fun awaitNextMinute(savedAt: Long) {
        val savedMinute = minuteOf(savedAt)
        compose.waitUntil(65_000) { minuteOf(System.currentTimeMillis()) != savedMinute }
    }

    private fun scrollToRow(id: String) {
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-$id"))
        compose.waitForIdle()
    }

    private fun rowTexts(id: String): List<String> =
        compose.onAllNodes(hasAnyAncestor(hasTestTag("note-open-$id")), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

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

    private fun assertSortOrder(tag: String, label: String, expected: List<String>, compared: Map<String, Long>) {
        compose.onNode(hasTestTag(tag) and hasText(label) and hasClickAction()).performClick()
        val list = compose.onNodeWithTag("notes-library").fetchSemanticsNode()
        val indexForKey = list.config[SemanticsProperties.IndexForKey]
        val indexes = expected.associateWith { indexForKey(it) }
        assertTrue(
            "$label 的三篇笔记应各有一个列表位置 $indexes",
            indexes.values.all { it >= 0 } && indexes.values.toSet().size == expected.size,
        )
        val actual = expected.sortedBy(indexes::getValue)
        assertEquals("$label 的实际位置 $indexes，编辑比较键 $compared", expected, actual)
        Log.i(TAG, "$label noteOrder=$actual positions=$indexes editedKeys=$compared")
    }

    private fun assertEditVisibility(id: String, unknown: Boolean) {
        scrollToRow(id)
        val visible = rowTexts(id)
        assertTrue("本篇列表行应已挂载 $id", visible.isNotEmpty())
        assertEquals("本篇的未知编辑标识 $id $visible", unknown, visible.any { it.contains("编辑时间未知") })
    }

    private companion object {
        const val TAG = "A02A04EditTime"
        const val AT_2026_09_01_09_00 = 1_788_224_400_000L
        const val AT_2026_09_05_09_00 = 1_788_570_000_000L
        const val AT_2026_11_03_09_00 = 1_793_667_600_000L
    }
}
