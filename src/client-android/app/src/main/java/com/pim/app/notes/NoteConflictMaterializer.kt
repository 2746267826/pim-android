package com.pim.app.notes

import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 把固定材料版本中的正文/照片/手写块复制成一篇新的本机笔记。新笔记使用新的 note、
 * block、asset 和 recording 身份，不携带原上传任务、服务端版本或冲突回执；因此离线
 * 复制后恢复网络也不会串回原版本，更不会把复制稿冒充成跨设备解决。
 */
internal class NoteConflictMaterializer(
    private val notes: NoteFileStore,
    private val materials: NoteMaterialStore,
    private val recordings: RecordingFileStore,
) {
    data class Result(
        val noteId: String,
        val blockCount: Int,
        val photoCount: Int,
        val inkCount: Int,
        val recordingCount: Int,
        val droppedBlocks: Int,
        val recordingFailures: List<String>,
    )

    fun materialize(
        source: NoteUploadSnapshot,
        blocks: List<JsonObject>,
        title: String,
        remotePhotoBytes: Map<String, ByteArray> = emptyMap(),
    ): Result {
        val target = NoteDocument.create().withTitle(title.take(500))
        var photos = 0
        var inks = 0
        var dropped = 0
        val copied = try {
            val materialized = mutableListOf<JsonObject>()
            blocks.forEach { block ->
                when (block.string("kind")) {
                    "markdown" -> materialized += JsonObject(block + ("id" to JsonPrimitive(newNoteId())))
                    "photo" -> {
                        val path = NoteFileStore.photoPath(block)
                        val bytes = remotePhotoBytes[path] ?: materials.readMaterialBytes(source.versionId, path)
                        materialized += notes.importPhoto(target.id, bytes.inputStream())
                        photos++
                    }
                    "ink" -> {
                        materialized += JsonObject(block + ("id" to JsonPrimitive(newNoteId())))
                        inks++
                    }
                    else -> dropped++
                }
            }
            require(materialized.isNotEmpty()) { "没有可复制的正文或材料块" }
            val document = target.withBlocks(materialized)
            document.validate()
            notes.save(document)
            materialized
        } catch (error: Exception) {
            notes.deleteUnpublished(target.id)
            throw error
        }

        val recordingFailures = mutableListOf<String>()
        var copiedRecordings = 0
        source.recordings.forEach { session ->
            runCatching { copyRecording(session, target.id) }
                .onSuccess { copiedRecordings++ }
                .onFailure { error ->
                    recordingFailures += "录音 ${session.id.take(8)} 未复制：${error.message ?: error.javaClass.simpleName}"
                }
        }
        return Result(
            noteId = target.id,
            blockCount = copied.size,
            photoCount = photos,
            inkCount = inks,
            recordingCount = copiedRecordings,
            droppedBlocks = dropped,
            recordingFailures = recordingFailures,
        )
    }

    private fun copyRecording(source: RecordingSession, noteId: String) {
        val created = recordings.create(System.currentTimeMillis(), noteId)
        try {
            source.chunks.forEach { chunk ->
                val from = recordings.audioFile(source.id, chunk)
                require(from.isFile) { "源录音分块缺失：${chunk.fileName}" }
                val to = recordings.audioFile(created.id, chunk)
                check(to.parentFile!!.isDirectory || to.parentFile!!.mkdirs())
                from.copyTo(to, overwrite = false)
                require(to.isFile && to.length() == from.length()) { "录音分块复制不完整：${chunk.fileName}" }
            }
            recordings.save(
                source.copy(
                    id = created.id,
                    noteId = noteId,
                    phase = RecordingPhase.Completed,
                ),
            )
        } catch (error: Exception) {
            runCatching { recordings.unpublishedDirectory(created.id).deleteRecursively() }
            throw error
        }
    }
}
