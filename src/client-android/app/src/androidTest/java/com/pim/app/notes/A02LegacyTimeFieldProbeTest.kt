package com.pim.app.notes

import android.util.Log
import dagger.hilt.android.EntryPointAccessors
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.test.platform.app.InstrumentationRegistry

/**
 * A02-02 / A04-03 旧正式版（属于 `android-v26.11.1304` / `dea4aaba`）的写入路径探针。
 *
 * 走的是该标签自带的生产仓库（NoteRepository / NoteMaterialRepository），只读它们写下的
 * `note.json`、材料包 `input.json` 与 `manifest.json`，记录字段名、revision、创建时间与
 * 文件 mtime，不引入任何候选字段。不依赖 UI，也不发网络请求。
 */
class A02LegacyTimeFieldProbeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val notesRoot = File(context.noBackupFilesDir, "notes")
    private val materialsRoot = File(context.noBackupFilesDir, "note-material-versions")
    private lateinit var notes: NoteRepository
    private lateinit var materials: NoteMaterialRepository
    private val seededNotes = mutableListOf<String>()
    private val seededMaterials = mutableListOf<String>()

    @After
    fun cleanUp() {
        seededMaterials.forEach { File(materialsRoot, it).deleteRecursively() }
        seededMaterials.clear()
        seededNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(File(notesRoot, ".edit-history"), "$id.json").delete()
        }
        seededNotes.clear()
    }

    @Test
    fun legacyReleaseWritesOnlyTheCreationClockAroundBodyEditsAndUploads() {
        val deps = EntryPointAccessors.fromApplication(context, A02LegacyTimeProbeEntryPoint::class.java)
        notes = deps.notes()
        materials = deps.materials()
        runBlocking { notes.initialize() }
        runBlocking { materials.initialize() }
        assertTrue("旧发行版仓库应完成首读", notes.state.value.loaded)

        // 1) 创建。
        val created = NoteDocument.create()
        NoteFileStore(notesRoot).save(created)
        seededNotes += created.id
        runBlocking { notes.reload() }
        val createdJson = readNote(created.id)
        assertEquals("创建后时间字段只有 createdAtMillis", setOf("createdAtMillis"), timeKeys(createdJson))
        assertEquals("创建 revision", 0L, createdJson["revision"]!!.jsonPrimitive.long)
        trace("1304 创建", created.id, createdJson)

        // 2) 离线改正文并保存（真实 update 入口）。
        notes.update(created.id) { it.withBlocks(listOf(markdownBlock("离线写下的正文。"))) }
        awaitSaved(created.id)
        val editedJson = readNote(created.id)
        assertEquals("改正文后仍只有 createdAtMillis", setOf("createdAtMillis"), timeKeys(editedJson))
        assertEquals("改正文 revision", 1L, editedJson["revision"]!!.jsonPrimitive.long)
        assertEquals(
            "改正文不改创建时间",
            createdJson["createdAtMillis"]!!.jsonPrimitive.long,
            editedJson["createdAtMillis"]!!.jsonPrimitive.long,
        )
        trace("1304 离线改正文", created.id, editedJson)

        // 3) 仅生成材料快照（无录音、正文不变），稍后读同一快照。
        val versionId = runBlocking {
            materials.freeze(notes.state.value.documents.getValue(created.id), emptyList())
        }
        seededMaterials += versionId
        val store = NoteMaterialStore.at(context.noBackupFilesDir)
        val manifestFile = File(File(materialsRoot, versionId), "manifest.json")
        val deadline = System.currentTimeMillis() + 60_000
        while (!manifestFile.isFile && System.currentTimeMillis() < deadline) {
            runCatching { store.prepare(versionId) }
            Thread.sleep(250)
        }
        assertTrue("材料快照应完成准备（manifest 存在）", manifestFile.isFile)
        val input = readInput(versionId)
        val nested = input["note"]!!.jsonObject
        assertEquals("包内 revision 沿用编辑后的值", 1L, nested["revision"]!!.jsonPrimitive.long)
        assertEquals("包内时间字段只有 createdAtMillis", setOf("createdAtMillis"), timeKeys(nested))
        assertEquals(
            "包内创建时间沿用本机值",
            editedJson["createdAtMillis"]!!.jsonPrimitive.long,
            nested["createdAtMillis"]!!.jsonPrimitive.long,
        )
        val manifest = readManifest(versionId)
        assertEquals("manifest revision", 1L, manifest["revision"]!!.jsonPrimitive.long)
        assertNull("manifest 无 createdAtMillis", manifest["createdAtMillis"])
        trace("1304 仅材料快照", created.id, editedJson)

        // 4) 同一快照再次读回：内容一致、revision 不变。
        val snapshot = store.uploadSnapshot(versionId)
        assertEquals("同一快照 revision 不变", 1L, snapshot.revision)
        assertEquals(
            "同一快照内容一致",
            Json.parseToJsonElement(snapshot.inputJson).toString(),
            Json.parseToJsonElement(input.toString()).toString(),
        )
        Log.i(
            TAG,
            "1304 包根 createdAtMillis=${input["createdAtMillis"]!!.jsonPrimitive.long} " +
                "包内 createdAtMillis=${nested["createdAtMillis"]!!.jsonPrimitive.long} " +
                "note.json mtime=${noteFile(created.id).lastModified()}",
        )
    }

    private fun awaitSaved(id: String) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            if (notes.state.value.savedRevisions[id] == notes.state.value.documents[id]?.revision) return
            Thread.sleep(50)
        }
        throw AssertionError("旧发行版仓库未确认保存：${notes.state.value.savedRevisions[id]}")
    }

    private fun noteFile(id: String) = File(File(notesRoot, id), "note.json")
    private fun readNote(id: String): JsonObject = Json.parseToJsonElement(noteFile(id).readText()).jsonObject
    private fun readInput(versionId: String): JsonObject =
        Json.parseToJsonElement(File(File(materialsRoot, versionId), "input.json").readText()).jsonObject
    private fun readManifest(versionId: String): JsonObject =
        Json.parseToJsonElement(File(File(materialsRoot, versionId), "manifest.json").readText()).jsonObject
    private fun timeKeys(json: JsonObject): Set<String> =
        json.keys.filter { it.contains("AtMillis", ignoreCase = true) || it.contains("updatedAt", ignoreCase = true) }.toSet()

    private fun trace(step: String, id: String, json: JsonObject) {
        Log.i(
            TAG,
            "$step: revision=${json["revision"]} timeKeys=${timeKeys(json)} " +
                "createdAtMillis=${json["createdAtMillis"]} noteJsonMtime=${noteFile(id).lastModified()}",
        )
    }

    private companion object {
        const val TAG = "A02LegacyTimeFields"
    }
}
