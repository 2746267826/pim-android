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
import org.junit.Assert.assertNotNull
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
    /** 第一次观察到某个材料版本进入 Ready 的墙钟时刻（首个 Worker 完成）。 */
    private val readyAtMillis = java.util.concurrent.atomic.AtomicLong(0L)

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
        awaitStableMinute()
        val finished = finishThroughProductionEntry(id)
        val versionId = finished.versionId
        seededMaterials += versionId

        // 首次保存后的固定输入在 prepare 之前即可读：核本篇身份、正文、创建值与这次录音会话身份，
        // 并记录包根时间作为“首次组包”的独立观察值。
        val early = NoteMaterialStore.at(context.noBackupFilesDir).read(versionId)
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

        // 等到下一分钟后才 prepare/再次组包：若列表误用组包或准备时刻，显示值会落在错误分钟。
        awaitNextMinute()
        val repackObservedAt = System.currentTimeMillis()
        assertTrue(
            "首次保存与稍后组包应可区分（保存 ${minuteOf(finished.savedAt)}，稍后 ${minuteOf(repackObservedAt)}）",
            minuteOf(finished.savedAt) != minuteOf(repackObservedAt),
        )
        awaitReady(versionId)

        scrollToRow(id)
        val editedToken = editToken(id)
        assertEquals(
            "首次保存录音材料应把“最后编辑”固定在正式保存入口本次保存时间 ${minuteOf(finished.savedAt)}：$editedToken",
            minuteOf(finished.savedAt),
            editedToken,
        )
        assertTrue(
            "保存材料不得改写创建时间 $expectedCreated：${rowTexts(id)}",
            rowTexts(id).any { it.contains(expectedCreated) },
        )
        assertEquals("首次保存录音材料不得改写本机正文", bodyBefore, notes.state.value.documents.getValue(id).blocks)

        // 同一冻结版本在 prepare 之后字节一致，身份与保存时刻都不随准备推进。
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        assertEquals("材料身份应对应本篇", id, snapshot.noteId)
        assertEquals("同一版本 prepare 前后 input 不变", earlyInputJson, snapshot.inputJson)
        scrollToRow(id)
        assertEquals("材料 prepare 不得推进“最后编辑”", editedToken, editToken(id))

        // 记录四个可区分时刻，并核“最后编辑”取的是整篇确认（本机用户保存）而不是首次落盘或包根。
        // awaitReady 只记录首次就绪（首个 Worker 完成），刷新不会把它改写。
        val firstWorkerReadyAt = readyAtMillis.get().takeIf { it > 0L }
        assertNotNull("首个 Worker 完成时刻应可观察", firstWorkerReadyAt)
        assertTrue(
            "首次录音落盘应早于整篇确认（落盘 $firstRecordingSavedAt，确认 ${finished.savedAt}）",
            firstRecordingSavedAt <= finished.savedAt,
        )
        // 首次包根：冻结输入落盘的实际时刻。
        val firstPackageRootAt = early.createdAtMillis
        assertTrue(
            "首次包根应不早于整篇确认（确认 ${finished.savedAt}，包根 $firstPackageRootAt）",
            firstPackageRootAt >= finished.savedAt,
        )
        assertTrue(
            "首个 Worker 应不早于包根（包根 $firstPackageRootAt，Worker $firstWorkerReadyAt）",
            firstWorkerReadyAt!! >= firstPackageRootAt,
        )
        assertTrue(
            "“最后编辑”应等于整篇确认分钟而不是首包/Worker 分钟：确认 ${minuteOf(finished.savedAt)}，" +
                "包根 ${minuteOf(firstPackageRootAt)}，Worker ${minuteOf(firstWorkerReadyAt)}，显示 $editedToken",
            editedToken == minuteOf(finished.savedAt),
        )

        // 已有结束标记后，从正式入口再保存一段新录音：仍应推进到这次保存时刻。
        val secondEngine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = id)
        repeat(10) { secondEngine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE) }
        secondEngine.finish()
        seededRecordings += secondEngine.session.id
        awaitNextMinute()
        val secondFinished = finishThroughProductionEntry(id)
        seededMaterials += secondFinished.versionId
        awaitReady(secondFinished.versionId)
        scrollToRow(id)
        val afterSecondSave = editToken(id)
        assertEquals(
            "已有 endedAtMillis 后再保存新录音，仍应推进到最后一次内容保存 ${minuteOf(secondFinished.savedAt)}：$afterSecondSave",
            minuteOf(secondFinished.savedAt),
            afterSecondSave,
        )

        // 稍后以空录音再组包同一篇：仍是另一个输入，编辑时间保持首次保存时刻、不随再次组包推进。
        val repackVersion = runBlocking { materials.freeze(notes.state.value.documents.getValue(id), emptyList()) }
        seededMaterials += repackVersion
        awaitReady(repackVersion)
        scrollToRow(id)
        assertEquals("稍后组包不得推进“最后编辑”", afterSecondSave, editToken(id))

        // 同一冻结版本后续读回：input 与 manifest 保持首次冻结内容。
        val reread = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        assertEquals("同一版本后续读回 input 不变", earlyInputJson, reread.inputJson)
        assertEquals("同一版本后续读回 manifest 不变", snapshot.manifestJson, reread.manifestJson)

        // 读回磁盘并重开：最后编辑保持最后一次内容保存时刻。
        val frozenRevision = notes.state.value.documents.getValue(id).revision
        assertEquals("同一快照 revision 不变", frozenRevision, snapshot.revision)
        runBlocking { notes.reload() }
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
            compared.getValue(jiaSan) <= compared.getValue(jiaEr) &&
                compared.getValue(jiaEr) <= compared.getValue(jiaYi),
        )

        // 甲三“稍后仅补传同一版本”：无新录音/照片的本机组包与快照读回不得推进编辑时间（不含 HTTP）。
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
        assertTrue("甲一有已知编辑时间，不得显示为未知：${rowTexts(jiaYi)}", rowTexts(jiaYi).none { it.contains("编辑时间未知") })
        assertTrue("甲三有已知编辑时间，不得显示为未知：${rowTexts(jiaSan)}", rowTexts(jiaSan).none { it.contains("编辑时间未知") })

        selectSort("最近编辑")
        assertEquals(
            "最近编辑的完整行序应为 甲一、甲二、甲三",
            listOf(jiaYi, jiaEr, jiaSan),
            rowOrder(jiaYi, jiaEr, jiaSan),
        )
        assertRowAbove("最近编辑：甲一（编辑最晚）应在甲二上方", jiaYi, jiaEr)
        assertRowAbove("最近编辑：甲二（按创建时间回落）应在甲三上方", jiaEr, jiaSan)
        assertTrue("切换排序后甲二仍应标出编辑时间未知：${rowTexts(jiaEr)}", rowTexts(jiaEr).any { it.contains("编辑时间未知") })

        selectSort("最近创建")
        assertEquals(
            "最近创建的完整行序应为 甲二、甲三、甲一",
            listOf(jiaEr, jiaSan, jiaYi),
            rowOrder(jiaYi, jiaEr, jiaSan),
        )
        assertRowAbove("最近创建：甲二（9/14）应在甲三（9/5）上方", jiaEr, jiaSan)
        assertRowAbove("最近创建：甲三应在甲一（9/1）上方", jiaSan, jiaYi)

        // 持久化读回与重开：未知仍可辨认，回落后顺序不变。
        runBlocking { notes.reload() }
        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) {
            notes.state.value.loaded &&
                compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        scrollToRow(jiaYi); scrollToRow(jiaEr); scrollToRow(jiaSan)
        assertTrue("重开后甲二仍应标出编辑时间未知：${rowTexts(jiaEr)}", rowTexts(jiaEr).any { it.contains("编辑时间未知") })
        selectSort("最近编辑")
        assertEquals("重开后最近编辑仍为甲一、甲二、甲三", listOf(jiaYi, jiaEr, jiaSan), rowOrder(jiaYi, jiaEr, jiaSan))
        assertRowAbove("重开后最近编辑仍为甲一、甲二、甲三", jiaYi, jiaEr)
        assertRowAbove("重开后最近编辑仍为甲一、甲二、甲三", jiaEr, jiaSan)
        selectSort("最近创建")
        assertEquals("重开后最近创建仍为甲二、甲三、甲一", listOf(jiaEr, jiaSan, jiaYi), rowOrder(jiaYi, jiaEr, jiaSan))
        assertRowAbove("重开后最近创建仍为甲二、甲三、甲一", jiaEr, jiaSan)
        assertRowAbove("重开后最近创建仍为甲二、甲三、甲一", jiaSan, jiaYi)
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
        readyAtMillis.compareAndSet(0L, System.currentTimeMillis())
    }

    private class FinishedMaterial(val versionId: String, val savedAt: Long)

    /** 从生产列表打开本篇，按“结束 → 结束并保存”走正式 finishLocal 入口；prepare 留给调用方驱动。 */
    private fun finishThroughProductionEntry(id: String): FinishedMaterial {
        compose.onAllNodes(hasTestTag("note-open-$id") and hasClickAction())[0].performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-finish") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1 }
        val savedAt = System.currentTimeMillis()
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(30_000) { materials.state.value.entries.any { it.noteId == id } }
        val versionId = materials.state.value.entries.filter { it.noteId == id }
            .maxByOrNull { it.createdAtMillis ?: 0L }!!.id
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("note-completion").fetchSemanticsNodes().size == 1 }
        compose.onAllNodesWithText("返回笔记列表")[0].performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        return FinishedMaterial(versionId, savedAt)
    }

    /** 等到本显示分钟已过半，保证随后一次真实保存与下一次组包落在不同分钟。 */
    private fun awaitStableMinute() {
        val deadline = System.currentTimeMillis() + 65_000
        while (minuteOf(System.currentTimeMillis()) == minuteOf(System.currentTimeMillis() + 20_000) &&
            System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
        }
    }

    /** 等待设备时钟跨过下一个显示分钟，使后续组包与首次保存可区分。 */
    private fun awaitNextMinute() {
        val deadline = System.currentTimeMillis() + 65_000
        val startMinute = minuteOf(System.currentTimeMillis())
        while (minuteOf(System.currentTimeMillis()) == startMinute && System.currentTimeMillis() < deadline) {
            Thread.sleep(500)
        }
        assertTrue("等待跨分钟失败", minuteOf(System.currentTimeMillis()) != startMinute)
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

    /** 按真实布局位置返回给定行 id 的完整顺序；任一行未挂载就失败，而不是静默跳过。 */
    private fun rowOrder(vararg ids: String): List<String> = ids.sortedBy { id ->
        compose.onAllNodes(hasTestTag("note-open-$id"), useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot.top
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
