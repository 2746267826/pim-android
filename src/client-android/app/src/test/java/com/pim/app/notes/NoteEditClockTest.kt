package com.pim.app.notes

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingSession
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2026-12-01 只读复核的两条边界：
 * 1. 撤销/重做写入新的 `lastEditedAtMillis` 后，历史快照与当前文档仍必须匹配，undo/redo 链不得丢失；
 * 2. 普通 `update` 的 no-op 保持旧语义（不产生修订）；材料首存只推进一次编辑时钟，且
 *    `Preparing`/`Failed` 版本的会话也算已落盘，准备失败或重启不得重复推进。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.pim.app.TestPimApp::class)
class NoteEditClockTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test fun productionCreateStampsCreationAndFirstEditAtTheSameMillis() = runBlocking {
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        val note = repository.state.value.documents.getValue(id)
        assertNotNull("生产创建应写编辑时钟", note.lastEditedAtMillis)
        assertEquals("创建与首次编辑必须同刻，不得倒置", note.createdAtMillis, note.lastEditedAtMillis)
        repository.checkpoint(id)
        seededIds += id
    }

    @Test fun ordinaryNoOpUpdateKeepsRevisionAndClock() = runBlocking {
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        seededIds += id
        val before = repository.state.value.documents.getValue(id)
        repository.update(id) { it }
        val after = repository.state.value.documents.getValue(id)
        assertEquals("no-op 不得产生新修订", before.revision, after.revision)
        assertEquals("no-op 不得推进编辑时钟", before.lastEditedAtMillis, after.lastEditedAtMillis)
    }

    @Test fun undoRedoSharesTheEditedClockWithoutBreakingTheChain() = runBlocking {
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        seededIds += id
        val createdAt = repository.state.value.documents.getValue(id).createdAtMillis

        repository.update(id) { it.withTitle("第一步") }
        repository.checkpoint(id)
        // 跨过合并窗口，确保这是一次独立的可撤销动作。
        Thread.sleep(NoteEditHistory.COALESCE_MILLIS + 100)
        repository.update(id) { it.withTitle("第二步") }
        repository.checkpoint(id)
        val secondEdit = repository.state.value.documents.getValue(id).lastEditedAtMillis

        assertTrue("撤销", repository.undo(id))
        val undone = repository.state.value.documents.getValue(id)
        assertEquals("撤销恢复上一步内容", "第一步", undone.title)
        assertTrue("撤销推进编辑时钟", undone.lastEditedAtMillis!! > secondEdit!!)
        assertTrue("撤销后仍可重做", repository.state.value.editHistory.getValue(id).canRedo)
        repository.checkpoint(id)

        assertTrue("重做", repository.redo(id))
        val redone = repository.state.value.documents.getValue(id)
        assertEquals("重做恢复第二步内容", "第二步", redone.title)
        assertTrue("重做推进编辑时钟", redone.lastEditedAtMillis!! > undone.lastEditedAtMillis!!)
        assertEquals("创建时间不变", createdAt, redone.createdAtMillis)
        assertTrue("重做后历史链仍可撤销", repository.state.value.editHistory.getValue(id).canUndo)

        // 重做后再编辑，仍应延续同一条链，而不是从当前文档重建。
        repository.update(id) { it.withTitle("第三步") }
        repository.checkpoint(id)
        assertTrue("重做后新编辑仍可撤销", repository.state.value.editHistory.getValue(id).canUndo)
        assertTrue("撤销回到第二步", repository.undo(id))
        assertEquals("第二步", repository.state.value.documents.getValue(id).title)
        repository.checkpoint(id)

        // 重开（进程内重建仓库）后历史仍匹配，撤销不丢。
        val reopened = NoteRepository(app)
        reopened.initialize()
        val beforeReopen = reopened.state.value.documents.getValue(id)
        assertTrue("重开后仍可撤销", reopened.state.value.editHistory.getValue(id).canUndo)
        assertTrue(reopened.undo(id))
        assertEquals("重开后撤销回到第一步", "第一步", reopened.state.value.documents.getValue(id).title)
        assertEquals("重开撤销不得改写创建时间", createdAt, reopened.state.value.documents.getValue(id).createdAtMillis)
        assertTrue(
            "重开撤销推进编辑时钟",
            reopened.state.value.documents.getValue(id).lastEditedAtMillis!! > beforeReopen.lastEditedAtMillis!!,
        )
    }

    @Test fun materialSaveAdvancesTheClockOnlyForSessionsThatAreNotYetOnDisk() = runBlocking {
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        seededIds += id
        val store = NoteMaterialStore.at(app.noBackupFilesDir)
        val note = repository.state.value.documents.getValue(id)
        val session = fakeSession(id)

        val version = store.create(note, listOf(session))
        seededMaterials += version.id
        // Preparing 与 Failed 也算已首次保存：input.json 已落盘。
        assertEquals(
            "Preparing 版本应算已落盘",
            setOf(session.id),
            materializedRecordingIds(store.entries(), id),
        )
        store.fail(version.id, NoteMaterialProblem.Incomplete)
        assertEquals(
            "Failed 版本应算已落盘",
            setOf(session.id),
            materializedRecordingIds(store.entries(), id),
        )

        val already = materializedRecordingIds(store.entries(), id)
        assertTrue("同一会话再次保存不应算首次", session.id in already)

        val before = repository.state.value.documents.getValue(id)
        repository.updateMaterialSave(id, advanceEditClock = false) { it }
        assertEquals("空材料结束不得推进时钟", before.lastEditedAtMillis, repository.state.value.documents.getValue(id).lastEditedAtMillis)
        assertEquals("空材料结束不得产生修订", before.revision, repository.state.value.documents.getValue(id).revision)

        // 首次真正落盘的新会话：即使正文没变，也要推进一次编辑时钟并落新修订。
        repository.updateMaterialSave(id, advanceEditClock = true) { it }
        val advanced = repository.state.value.documents.getValue(id)
        assertTrue("首次新材料应推进编辑时钟", advanced.lastEditedAtMillis!! > before.lastEditedAtMillis!!)
        assertEquals("首次新材料应产生新修订", before.revision + 1, advanced.revision)
    }

    @Test fun failedPreparationIsReportedEvenWhenTheMaterialVersionIsUnreadable() = runBlocking {
        val root = File(app.noBackupFilesDir, "note-material-versions")
        val brokenVersion = File(root, newNoteId())
        seededVersionRoots += brokenVersion
        check(brokenVersion.mkdirs())
        File(brokenVersion, "input.json").writeText("{ broken }")
        val entries = NoteMaterialStore.at(app.noBackupFilesDir).entries()
        val broken = entries.single { it.id == brokenVersion.name }
        assertNull("不可读版本没有 noteId", broken.noteId)
        assertEquals(NoteMaterialPhase.Failed, broken.phase)
        assertEquals(NoteMaterialProblem.Unreadable, broken.problem)
    }

    @Test fun frozenPackageCarriesTheEditClockAsUpdatedAtMillisAndStaysSelfConsistent() = runBlocking {
        val repository = NoteRepository(app)
        repository.initialize()
        val id = repository.create()
        seededIds += id
        repository.update(id) { it.withTitle("带编辑时钟的正文") }
        val note = repository.state.value.documents.getValue(id)
        val editedAt = note.lastEditedAtMillis!!
        val store = NoteMaterialStore.at(app.noBackupFilesDir)
        val input = store.create(note, emptyList())
        seededMaterials += input.id

        assertNull(
            "冻结稿不应带本机内部字段 lastEditedAtMillis：${input.note}",
            input.note["lastEditedAtMillis"],
        )
        assertEquals("本机编辑时钟应映射为契约字段 updatedAtMillis", editedAt, (input.note["updatedAtMillis"] as JsonPrimitive).long)
        assertEquals("创建值原样保留", note.createdAtMillis, (input.note["createdAtMillis"] as JsonPrimitive).long)

        // 包内 note.json 与 inputJson.note 必须逐字一致，清单摘要覆盖同一份字节。
        store.prepare(input.id)
        val snapshot = store.uploadSnapshot(input.id)
        val decoded = NoteJson.decodeFromString<NoteMaterialInput>(snapshot.inputJson)
        assertEquals(input.note, decoded.note)
        assertEquals(
            "清单摘要应覆盖同一份 input 字节",
            materialDigest(snapshot.inputJson),
            NoteJson.decodeFromString<NoteMaterialManifest>(snapshot.manifestJson).inputSha256,
        )
        val documentIndex = snapshot.files.indexOfFirst { it.path == "note.json" }
        assertTrue("清单应包含 note.json", documentIndex >= 0)
        val packagedNoteJson = store.uploadPart(input.id, documentIndex, partIndex = 0, partSize = 1_048_576)
            .toString(Charsets.UTF_8)
        assertEquals("材料包内 note.json 必须与 input.note 一致", decoded.note.toString(), packagedNoteJson)

        // 未知编辑时间必须省略字段，而不是写 null 或 0。
        val unknown = NoteDocument.create()
        val legacy = unknown.copy(source = JsonObject(unknown.source + ("updatedAtMillis" to JsonPrimitive(0))))
        val legacyInput = store.create(legacy, emptyList()).also { seededMaterials += it.id }
        assertNull("未知编辑时间应省略 updatedAtMillis", legacyInput.note["updatedAtMillis"])
        assertNull("未知编辑时间不得带本机字段", legacyInput.note["lastEditedAtMillis"])
    }

    @Test fun verifiedCloudPackageMapsTheClockWithoutChangingItsSource() {
        val original = NoteDocument.create()
        val editedAt = original.createdAtMillis!! + 1_000L
        val packagedAt = editedAt + 1_000L
        val packageNote = original.copy(
            source = JsonObject(original.source + ("updatedAtMillis" to JsonPrimitive(editedAt))),
        )
        val local = packageNote.toLocalCloudDocument(Instant.ofEpochMilli(editedAt).toString(), packagedAt)

        assertEquals(original.id, local.id)
        assertEquals(original.revision, local.revision)
        assertEquals(original.blocks, local.blocks)
        assertEquals(original.createdAtMillis, local.createdAtMillis)
        assertEquals(editedAt, local.lastEditedAtMillis)
        assertNull(local.source["updatedAtMillis"])
        assertNull(packageNote.lastEditedAtMillis)
        assertEquals(JsonPrimitive(editedAt), packageNote.source["updatedAtMillis"])
        assertEquals(original, original.toLocalCloudDocument(Instant.ofEpochMilli(packagedAt).toString(), packagedAt))
        assertEquals(original, packageNote.toLocalCloudDocument(null, packagedAt))

        val retainedEdit = editedAt - 500L
        val repackaged = packageNote.toLocalCloudDocument(Instant.ofEpochMilli(retainedEdit).toString(), packagedAt)
        assertEquals(retainedEdit, repackaged.lastEditedAtMillis)
    }

    private val seededIds = mutableListOf<String>()
    private val seededMaterials = mutableListOf<String>()
    private val seededVersionRoots = mutableListOf<File>()

    @After
    fun cleanUp() {
        seededVersionRoots.forEach { it.deleteRecursively() }
        seededVersionRoots.clear()
        seededMaterials.forEach { File(File(app.noBackupFilesDir, "note-material-versions"), it).deleteRecursively() }
        seededMaterials.clear()
        seededIds.forEach { id ->
            File(File(app.noBackupFilesDir, "notes"), id).deleteRecursively()
            File(File(app.noBackupFilesDir, "notes/.edit-history"), "$id.json").delete()
        }
        seededIds.clear()
    }

    private fun fakeSession(noteId: String) = RecordingSession(
        id = newNoteId(),
        noteId = noteId,
        createdAtMillis = System.currentTimeMillis(),
        phase = RecordingPhase.Completed,
        currentSegment = 1,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = RecordingPolicy.SAMPLE_RATE.toLong())),
    )
}
