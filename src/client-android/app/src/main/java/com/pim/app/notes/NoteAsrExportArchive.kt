package com.pim.app.notes

import com.pim.app.recording.SyncedRecordingAudioAsset
import com.pim.core.contract.NoteAsrTranscriptSentenceDto
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class NoteAsrExportManifest(
    val format: String,
    val taskId: String,
    val noteId: String,
    val sourceTitle: String,
    val materialVersionId: String,
    val taskRevision: String?,
    val language: String,
    val sampleRate: Int,
    val totalSamples: Long,
    val recordings: List<NoteAsrExportRecording>,
    val segments: List<NoteAsrExportSegment>,
)

@Serializable
internal data class NoteAsrExportRecording(
    val recordingId: String,
    val sampleRate: Int,
    val totalSamples: Long,
    val audioFiles: List<NoteAsrExportAudioFile>,
)

@Serializable
internal data class NoteAsrExportAudioFile(
    val path: String,
    val segment: Int,
    val chunkIndex: Int,
    val samples: Long,
    val sizeBytes: Long,
    val sha256: String,
)

@Serializable
internal data class NoteAsrExportSegment(
    val segmentIndex: Int,
    val recordingId: String,
    val recordingOffsetSamples: Long,
    val samples: Long,
    val sourcePath: String,
    val sourceFileIndex: Int,
    val sourceOffsetSamples: Long,
    val sourceSha256: String,
    val transcript: String?,
    val noContentMarked: Boolean,
    val sentenceTimelineStatus: String,
    val sentenceTimelineIssue: String? = null,
    val timestampSource: String? = null,
    val sourceRequestIds: List<String> = emptyList(),
    val sentences: List<NoteAsrTranscriptSentenceDto> = emptyList(),
)

internal object NoteAsrExportArchive {
    private val json = Json { prettyPrint = true }

    fun write(
        record: NoteAsrTaskRecord,
        plans: List<NoteAsrPlaybackPlan>,
        cacheRoot: File,
        output: OutputStream,
        checkActive: () -> Unit = {},
    ) {
        require(record.canClaimWholeComplete()) { "录音转写尚未完整加载或仍有片段待处理" }
        require(plans.isNotEmpty()) { "没有可导出的原录音" }
        val recordings = plans.map { plan ->
            NoteAsrExportRecording(
                recordingId = plan.session.id,
                sampleRate = record.effectiveSampleRate,
                totalSamples = plan.session.samples,
                audioFiles = plan.assets.map { it.toExportFile() },
            )
        }
        require(recordings.map { it.recordingId }.distinct().size == recordings.size)
        val allAssets = plans.flatMap { it.assets }
        require(allAssets.map { it.path }.distinct().size == allAssets.size) { "录音材料路径重复，无法安全导出" }
        require(allAssets.map { it.fileIndex }.distinct().size == allAssets.size) { "录音材料文件索引重复，无法安全导出" }
        val plansByRecordingId = plans.associateBy { it.session.id }
        val segments = record.segments.sortedBy { it.index }.map { segment ->
            val plan = plansByRecordingId[segment.recordingId]
                ?: throw IllegalArgumentException("转写片段引用了固定材料中不存在的录音")
            val asset = plan.assets.singleOrNull { it.fileIndex == segment.sourceFileIndex }
                ?: throw IllegalArgumentException("转写片段引用了固定材料中不存在的音频文件")
            require(asset.path == segment.sourcePath && asset.sha256.equals(segment.sourceSha256, ignoreCase = true)) {
                "转写片段的音频来源与固定材料不一致"
            }
            require(segment.recordingOffsetSamples >= 0L && segment.samples > 0L &&
                segment.recordingOffsetSamples <= plan.session.samples &&
                segment.samples <= plan.session.samples - segment.recordingOffsetSamples) {
                "转写片段范围超出原录音"
            }
            require(segment.sourceOffsetSamples >= 0L && segment.sourceOffsetSamples <= asset.chunk.samples &&
                segment.samples <= asset.chunk.samples - segment.sourceOffsetSamples) {
                "转写片段范围超出来源音频文件"
            }
            val sentences = record.validSentenceTimeline(segment).orEmpty()
            NoteAsrExportSegment(
                segmentIndex = segment.index,
                recordingId = segment.recordingId,
                recordingOffsetSamples = segment.recordingOffsetSamples,
                samples = segment.samples,
                sourcePath = segment.sourcePath,
                sourceFileIndex = segment.sourceFileIndex,
                sourceOffsetSamples = segment.sourceOffsetSamples,
                sourceSha256 = segment.sourceSha256,
                transcript = segment.transcript,
                noContentMarked = segment.isNoContentMarked(),
                sentenceTimelineStatus = if (sentences.isNotEmpty()) "valid" else "segment-only",
                sentenceTimelineIssue = segment.sentenceTimelineFallbackReason(),
                timestampSource = "asr-model".takeIf { sentences.isNotEmpty() },
                sourceRequestIds = sentences.mapNotNull { it.sourceRequestId }.distinct(),
                sentences = sentences,
            )
        }
        val manifest = NoteAsrExportManifest(
            format = "pim-note-asr-export-v1",
            taskId = record.taskId,
            noteId = record.noteId,
            sourceTitle = record.sourceTitle,
            materialVersionId = record.versionId,
            taskRevision = record.task?.revision,
            language = record.language,
            sampleRate = record.effectiveSampleRate,
            totalSamples = record.effectiveTotalSamples,
            recordings = recordings,
            segments = segments,
        )
        val serializedManifest = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("transcription.json"))
            zip.write(serializedManifest)
            zip.closeEntry()
            allAssets.forEach { asset ->
                checkActive()
                val file = cachedFile(cacheRoot, asset)
                zip.putNextEntry(ZipEntry(asset.path))
                copyVerified(file, asset, zip, checkActive)
                zip.closeEntry()
            }
        }
    }

    private fun SyncedRecordingAudioAsset.toExportFile() = NoteAsrExportAudioFile(
        path = path,
        segment = chunk.segment,
        chunkIndex = chunk.index,
        samples = chunk.samples,
        sizeBytes = sizeBytes,
        sha256 = sha256,
    )

    private fun cachedFile(root: File, asset: SyncedRecordingAudioAsset): File {
        require(safeMaterialPath(asset.path)) { "录音材料路径无效" }
        val rootPath = root.canonicalFile.toPath()
        val file = File(root, asset.path).canonicalFile
        require(file.toPath().startsWith(rootPath)) { "录音材料路径超出缓存范围" }
        return file
    }

    private fun copyVerified(
        source: File,
        asset: SyncedRecordingAudioAsset,
        output: OutputStream,
        checkActive: () -> Unit,
    ) {
        require(source.isFile) { "原录音缓存缺失" }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        source.inputStream().buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                total = Math.addExact(total, count.toLong())
                require(total <= asset.sizeBytes) { "原录音缓存超过材料清单长度" }
                digest.update(buffer, 0, count)
                output.write(buffer, 0, count)
            }
        }
        val actualDigest = digest.digest().joinToString("") { "%02x".format(it) }
        require(total == asset.sizeBytes && actualDigest == asset.sha256) { "原录音缓存身份校验失败" }
    }

    private fun safeMaterialPath(path: String): Boolean =
        path.isNotBlank() && !path.startsWith('/') && !path.contains('\\') &&
            path.split('/').all { it.isNotBlank() && it != "." && it != ".." }
}
