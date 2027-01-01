package com.pim.app.notes

import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPlaybackSource
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.SyncedRecordingAudioAsset
import com.pim.app.recording.SyncedRecordingPlaybackSource
import com.pim.core.contract.NoteMaterialVersionDto
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal data class NoteAsrSyncedPlayback(
    val session: RecordingSession,
    val source: RecordingPlaybackSource,
)

internal data class NoteAsrPlaybackPlan(
    val session: RecordingSession,
    val assets: List<SyncedRecordingAudioAsset>,
) {
    companion object {
        fun all(record: NoteAsrTaskRecord, version: NoteMaterialVersionDto): List<NoteAsrPlaybackPlan> {
            val json = Json { ignoreUnknownKeys = true; isLenient = false }
            val input = json.decodeFromString<NoteMaterialInput>(version.inputJson).also { it.document.validate() }
            require(input.recordings.isNotEmpty()) { "已保存材料中没有可导出的录音" }
            require(input.recordings.map { it.id }.distinct().size == input.recordings.size)
            return input.recordings.map { recording -> from(record, recording.id, version) }
        }

        fun from(record: NoteAsrTaskRecord, recordingId: String, version: NoteMaterialVersionDto): NoteAsrPlaybackPlan {
            require(record.effectiveSampleRate == RecordingPolicy.SAMPLE_RATE)
            require(version.upload.versionId == record.versionId && version.upload.noteId == record.noteId)
            require(version.upload.phase.equals("Uploaded", ignoreCase = true) ||
                version.upload.phase.equals("Conflict", ignoreCase = true))

            val json = Json { ignoreUnknownKeys = true; isLenient = false }
            val input = json.decodeFromString<NoteMaterialInput>(version.inputJson).also { it.document.validate() }
            val manifest = json.decodeFromString<NoteMaterialManifest>(version.manifestJson)
            require(input.id == record.versionId && input.document.id == record.noteId)
            require(record.versionRevision == null || input.document.revision == record.versionRevision)
            val inputDigest = materialDigest(version.inputJson)
            val manifestDigest = materialDigest(version.manifestJson)
            require(manifest.versionId == record.versionId && manifest.noteId == record.noteId &&
                manifest.revision == input.document.revision && manifest.inputSha256.equals(inputDigest, ignoreCase = true))
            record.task?.let { task ->
                require(task.noteId == record.noteId && task.versionId == record.versionId &&
                    task.totalSamples == record.effectiveTotalSamples && task.sampleRate == record.effectiveSampleRate)
                require(task.inputSha256.equals(inputDigest, ignoreCase = true) &&
                    task.manifestSha256.equals(manifestDigest, ignoreCase = true))
            }
            require(input.recordings.map { it.id }.distinct().size == input.recordings.size)
            require(input.recordings.sumOf { it.samples } == record.effectiveTotalSamples)
            if (record.sourceRecordingsComplete) {
                require(input.recordings.size == record.sourceRecordings.size)
                require(record.sourceRecordings.all { source ->
                    val matching = input.recordings.singleOrNull { it.id == source.id } ?: return@all false
                    source.createdAtMillis == matching.createdAtMillis && source.samples == matching.samples &&
                        source.recordingSegments == matching.chunks.map { it.segment }.distinct().size.coerceAtLeast(1)
                })
            }

            val sessionMatches = input.recordings.filter { it.id == recordingId }
            val session = sessionMatches.singleOrNull()
            ?: throw IllegalArgumentException("已保存材料中没有对应的录音")
            require(session.noteId == record.noteId && session.samples > 0L && session.materializable)
            require(session.chunks.isNotEmpty() && session.chunks.all {
                it.segment > 0 && it.index > 0 && it.samples >= 0L
            })
            require(session.chunks.map { it.segment to it.index }.distinct().size == session.chunks.size)
            require(session.chunks.fold(0L) { total, chunk -> Math.addExact(total, chunk.samples) } == session.samples)

            val source = record.sourceRecordings.singleOrNull { it.id == recordingId }
            if (source != null) {
                require(record.sourceRecordings.count { it.id == recordingId } == 1)
                require(source.createdAtMillis == session.createdAtMillis && source.samples == session.samples &&
                    source.recordingSegments == session.chunks.map { it.segment }.distinct().size.coerceAtLeast(1))
            }

            val files = manifest.files
            val uploadFiles = version.upload.files.sortedBy { it.index }
            require(files.isNotEmpty() && files.size <= version.upload.limits.maxFiles &&
                files.map { it.path }.distinct().size == files.size && uploadFiles.size == files.size)
            require(files.indices.all { index ->
                val manifestFile = files[index]
                val uploadedFile = uploadFiles[index]
                uploadedFile.index == index && uploadedFile.path == manifestFile.path &&
                    uploadedFile.kind == manifestFile.kind.name && uploadedFile.sha256 == manifestFile.sha256 &&
                    uploadedFile.sizeBytes == manifestFile.sizeBytes
            })
            val totalBytes = files.fold(0L) { total, file ->
                require(safeMaterialPath(file.path) && validMaterialDigest(file.sha256.lowercase()) &&
                    file.sizeBytes in 0L..version.upload.limits.maxVersionBytes)
                Math.addExact(total, file.sizeBytes)
            }
            require(totalBytes <= version.upload.limits.maxVersionBytes)

            val audioFiles = files.withIndex().filter { (_, file) ->
                file.kind == NoteMaterialKind.AudioChunk && file.recordingId == recordingId
            }
            val assets = session.chunks.map { chunk ->
                val matching = audioFiles.filter { (_, file) ->
                    val identity = audioChunkIdentity(file.path, recordingId) ?: return@filter false
                    identity == (chunk.segment to chunk.index) &&
                        (file.segment == null || file.segment == chunk.segment) &&
                        (file.chunkIndex == null || file.chunkIndex == chunk.index) &&
                        (file.samples == null || file.samples == chunk.samples)
                }
                val (fileIndex, file) = matching.singleOrNull()
                    ?: throw IllegalArgumentException("已保存材料中的录音分块信息不完整")
                SyncedRecordingAudioAsset(
                    chunk = chunk,
                    fileIndex = fileIndex,
                    path = file.path,
                    sizeBytes = file.sizeBytes,
                    sha256 = file.sha256.lowercase(),
                )
            }
            require(audioFiles.size == assets.size)
            return NoteAsrPlaybackPlan(session, assets)
        }
    }
}

internal fun NoteAsrPlaybackPlan.source(
    cacheRoot: File,
    scope: CoroutineScope,
    download: suspend (SyncedRecordingAudioAsset, File) -> Unit,
): NoteAsrSyncedPlayback = NoteAsrSyncedPlayback(
    session = session,
    source = SyncedRecordingPlaybackSource(cacheRoot, assets, scope, download),
)

private fun audioChunkIdentity(path: String, recordingId: String): Pair<Int, Int>? {
    val pattern = "recordings/" + Regex.escape(recordingId) + "/s([0-9]{4,})-c([0-9]{6,})\\.(?:wav|ogg|opus)"
    val match = Regex(pattern, RegexOption.IGNORE_CASE).matchEntire(path) ?: return null
    return match.groupValues[1].toIntOrNull()?.let { segment ->
        match.groupValues[2].toIntOrNull()?.let { index -> segment to index }
    }
}

private fun safeMaterialPath(path: String): Boolean =
    path.isNotBlank() && !path.startsWith('/') && !path.contains('\\') &&
        path.split('/').all { it.isNotBlank() && it != "." && it != ".." }
