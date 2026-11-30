package com.pim.app.notes

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.pim.app.MainActivity
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPolicy
import dagger.hilt.android.EntryPointAccessors
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * A02-02 / A04-03 时间字段取证：在真实生产仓库与真实磁盘文件上走一遍
 * “创建 → 离线改正文保存 → 仅新增录音材料 → 稍后上传同一快照”。
 *
 * 断言只读取实际写盘内容（`note.json`、材料包 `input.json`、`manifest.json`），
 * 记录每次的字段名、`revision` 与正文是否变化；不修改产品行为，也不引入候选字段。
 */
class A02A04TimeFieldSerializationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val context get() = compose.activity.applicationContext
    private val notesRoot get() = File(context.noBackupFilesDir, "notes")
    private val recordingsRoot get() = File(context.noBackupFilesDir, "recordings")
    private val materialsRoot get() = File(context.noBackupFilesDir, "note-material-versions")
    private lateinit var notes: NoteRepository
    private val seededNotes = mutableListOf<String>()
    private val seededRecordings = mutableListOf<String>()
    private val seededMaterials = mutableListOf<String>()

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

    @Test
    fun bodyEditAndRecordingUploadKeepSeparateClocksInObservedFields() {
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        notes = deps.notes()
        compose.waitUntil(30_000) { notes.state.value.loaded }
        runBlocking { deps.materials().initialize() }

        // 1) 创建：只有 createdAtMillis 一个时间字段。
        val created = NoteDocument.create()
        NoteFileStore(notesRoot).save(created)
        seededNotes += created.id
        runBlocking { notes.reload() }
        val createdJson = readNoteJson(created.id)
        assertEquals("创建后 note.json 应只带 createdAtMillis", setOf("createdAtMillis"), noteTimeKeys(createdJson))
        assertEquals("创建版本 revision", 0L, createdJson["revision"]!!.jsonPrimitive.long)
        trace("创建", created.id, createdJson)

        // 2) 离线改正文并保存：revision 递增，正文变化，时间字段仍只有创建时间。
        compose.runOnUiThread { notes.update(created.id) { it.withBlocks(listOf(markdownBlock("离线写下的正文。"))) } }
        compose.waitUntil(20_000) {
            notes.state.value.savedRevisions[created.id] == notes.state.value.documents[created.id]?.revision
        }
        val editedJson = readNoteJson(created.id)
        assertEquals("编辑后 note.json 仍不应出现新的时间字段", setOf("createdAtMillis"), noteTimeKeys(editedJson))
        assertEquals("编辑版本 revision", 1L, editedJson["revision"]!!.jsonPrimitive.long)
        assertEquals(
            "创建时间不得被正文编辑改写",
            createdJson["createdAtMillis"]!!.jsonPrimitive.long,
            editedJson["createdAtMillis"]!!.jsonPrimitive.long,
        )
        trace("离线改正文", created.id, editedJson)

        // 3) 仅新增一段录音材料：包根是材料准备时刻，包内 note 保持编辑后的 revision。
        val engine = RecordingEngine(RecordingFileStore(recordingsRoot), RecordingPolicy(), noteId = created.id)
        repeat(30) { engine.append(ShortArray(RecordingPolicy.SAMPLE_RATE), RecordingPolicy.SAMPLE_RATE) }
        engine.finish()
        seededRecordings += engine.session.id
        val session = engine.session

        val beforeFreeze = System.currentTimeMillis()
        val versionId = runBlocking { deps.materials().freeze(notes.state.value.documents.getValue(created.id), listOf(session)) }
        seededMaterials += versionId
        compose.waitUntil(30_000) {
            deps.materials().state.value.entries.any { it.id == versionId && it.phase == NoteMaterialPhase.Ready }
        }
        val input = Json.parseToJsonElement(File(File(materialsRoot, versionId), "input.json").readText()).jsonObject
        val rootCreatedAt = input["createdAtMillis"]!!.jsonPrimitive.long
        assertTrue2("包根时间应是材料快照准备时刻（>= 冻结前时刻）", rootCreatedAt >= beforeFreeze)
        assertEquals("包根 schemaVersion", 1, input["schemaVersion"]!!.jsonPrimitive.int)
        val nested = input["note"]!!.jsonObject
        assertEquals("包内 note 的 revision 必须等于编辑后的 revision", 1L, nested["revision"]!!.jsonPrimitive.long)
        assertEquals("包内 note 时间字段仍只有 createdAtMillis", setOf("createdAtMillis"), noteTimeKeys(nested))
        assertEquals(
            "包内 note 的 createdAtMillis 必须原样沿用创建时间",
            createdJson["createdAtMillis"]!!.jsonPrimitive.long,
            nested["createdAtMillis"]!!.jsonPrimitive.long,
        )
        assertTrue2("包内正文必须是编辑后的正文", input.toString().contains("离线写下的正文。"))

        val manifest = Json.parseToJsonElement(File(File(materialsRoot, versionId), "manifest.json").readText()).jsonObject
        assertEquals("manifest revision 与 note 一致", 1L, manifest["revision"]!!.jsonPrimitive.long)
        assertNull("manifest 不应包含时间字段", manifest["createdAtMillis"])
        Log.i(
            TAG,
            "仅新增录音材料（不进正文）: noteRevision=${nested["revision"]} note.createdAtMillis=${nested["createdAtMillis"]} " +
                "包根 createdAtMillis=$rootCreatedAt note.json.createdAtMillis=${editedJson["createdAtMillis"]}",
        )

        // 4) 稍后上传同一快照：快照字节与包一致，队列自身时间不进入上送内容。
        val snapshot = NoteMaterialStore.at(context.noBackupFilesDir).uploadSnapshot(versionId)
        assertEquals("上传快照的 inputJson 必须就是冻结时的字节", input.toString(), Json.parseToJsonElement(snapshot.inputJson).toString())
        assertEquals("上传快照 revision", 1L, snapshot.revision)
        val queueKeys = NoteUploadJob::class.java.declaredFields.map { it.name }
        assertNotNull(queueKeys)
        assertTrue2("上传队列记录以自己的 createdAtMillis", queueKeys.contains("createdAtMillis"))

        // 5) 把照片插入正文（B01 L51-54 的编辑操作）：revision 递增、正文块变化，时间字段不变。
        val png = ByteArrayOutputStream().also { out ->
            val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
        }.toByteArray()
        val photoBlock = NoteFileStore(notesRoot).importPhoto(created.id, png.inputStream())
        compose.runOnUiThread {
            notes.update(created.id) { doc -> doc.withBlocks(doc.blocks + photoBlock) }
        }
        compose.waitUntil(20_000) {
            notes.state.value.savedRevisions[created.id] == notes.state.value.documents[created.id]?.revision
        }
        val photoJson = readNoteJson(created.id)
        assertEquals("插入正文照片后 revision 递增", 2L, photoJson["revision"]!!.jsonPrimitive.long)
        assertTrue2(
            "插入正文照片后正文块必须变化",
            photoJson.toString().contains("\"kind\":\"photo\""),
        )
        assertEquals("插入正文照片后仍不应出现新的时间字段", setOf("createdAtMillis"), noteTimeKeys(photoJson))
        assertEquals(
            "插入正文照片不得改写创建时间",
            createdJson["createdAtMillis"]!!.jsonPrimitive.long,
            photoJson["createdAtMillis"]!!.jsonPrimitive.long,
        )
        trace("正文插入照片", created.id, photoJson)
    }

    private fun readNoteJson(id: String): JsonObject =
        Json.parseToJsonElement(File(File(notesRoot, id), "note.json").readText()).jsonObject

    private fun noteTimeKeys(json: JsonObject): Set<String> =
        json.keys.filter { it.contains("AtMillis", ignoreCase = true) || it.contains("updatedAt", ignoreCase = true) }.toSet()

    private fun assertTrue2(message: String, condition: Boolean) {
        if (!condition) throw AssertionError(message)
    }

    /** 去凭据输出：只记合成笔记的字段名、revision、创建时间与笔记文件 mtime。 */
    private fun trace(step: String, id: String, json: JsonObject) {
        val manifest = File(File(notesRoot, id), "note.json")
        Log.i(
            TAG,
            "$step: noteId=$id revision=${json["revision"]} timeKeys=${noteTimeKeys(json)} " +
                "createdAtMillis=${json["createdAtMillis"]} noteJsonMtime=${manifest.lastModified()}",
        )
    }

    private companion object {
        const val TAG = "A02A04TimeFields"
    }
}
