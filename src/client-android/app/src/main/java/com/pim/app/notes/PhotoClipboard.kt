package com.pim.app.notes

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal enum class PhotoClipboardMode { Copy, Cut }

/**
 * B07 photo clipboard entry. A paste always allocates a fresh body-block identity while
 * reusing the original photo material identity and bytes.
 */
internal data class PhotoClipboardEntry(
    val mode: PhotoClipboardMode,
    val noteId: String,
    val sourceBlockId: String,
    val block: JsonObject,
) {
    init {
        require(validNoteId(noteId)) { "Invalid photo clipboard note identity" }
        require(block.string("kind") == "photo") { "Photo clipboard only accepts photo blocks" }
        require(block.string("id") == sourceBlockId) { "Photo clipboard block identity changed" }
    }

    fun encode(): String = buildJsonObject {
        put("schemaVersion", SCHEMA_VERSION)
        put("mode", mode.name)
        put("noteId", noteId)
        put("block", block)
    }.toString()

    fun paste(note: NoteDocument, anchor: NoteInsertion): NoteDocument {
        require(note.id == noteId) { "跨笔记粘贴图片暂不支持；原图仍保留在原笔记" }
        val sourcePresent = note.blocks.any { it.string("id") == sourceBlockId && it.string("kind") == "photo" }
        require(mode == PhotoClipboardMode.Copy || sourcePresent) {
            "剪切来源已不在正文中，未粘贴；原图仍保留"
        }
        val cloned = JsonObject(block + ("id" to JsonPrimitive(newNoteId())))
        val base = if (mode == PhotoClipboardMode.Cut) note.removeBlock(sourceBlockId) else note
        return base.insert(anchor, cloned)
    }

    companion object {
        private const val SCHEMA_VERSION = 1

        fun decode(text: String): PhotoClipboardEntry? = runCatching {
            val root = NoteJson.parseToJsonElement(text).jsonObject
            require(root.getValue("schemaVersion").jsonPrimitive.int == SCHEMA_VERSION)
            val mode = PhotoClipboardMode.valueOf(root.string("mode"))
            val noteId = root.string("noteId")
            val block = root.getValue("block") as? JsonObject ?: error("Missing photo clipboard block")
            PhotoClipboardEntry(mode, noteId, block.string("id"), block)
        }.getOrNull()
    }
}
