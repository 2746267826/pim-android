package com.pim.app.notes

import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.SyncedRecordingAudioAsset
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.contract.NoteAsrTranscriptSentenceDto
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class NoteAsrExportArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    private val noteId = "11111111-1111-4111-8111-111111111111"
    private val recordingId = "22222222-2222-4222-8222-222222222222"
    private val taskId = "33333333-3333-4333-8333-333333333333"
    private val versionId = "44444444-4444-4444-8444-444444444444"
    private val audioPath = "recordings/$recordingId/s0001-c000001.wav"
    private val audioBytes = "fixed original recording bytes".toByteArray()

    @Test
    fun exportContainsOriginalAudioAndValidEstimatedTimelineWithSourceIdentity() {
        val record = completeRecord(segment("你好世界", listOf(
            NoteAsrTranscriptSentenceDto(
                id = "sentence-1",
                ordinal = 0,
                startSeconds = 0.25,
                endSeconds = 0.5,
                text = "你好",
                sourceRequestId = "asr-call-123",
                timestampEstimated = true,
            ),
            NoteAsrTranscriptSentenceDto(
                id = "sentence-2",
                ordinal = 1,
                startSeconds = 0.5,
                endSeconds = 0.75,
                text = "世界",
                sourceRequestId = "asr-call-123",
                timestampEstimated = true,
            ),
        )))

        val entries = export(record)
        assertTrue(entries.getValue(audioPath).contentEquals(audioBytes))
        val manifest = kotlinx.serialization.json.Json.parseToJsonElement(
            entries.getValue("transcription.json").toString(Charsets.UTF_8),
        ).jsonObject
        assertEquals("pim-note-asr-export-v1", manifest.getValue("format").jsonPrimitive.content)
        assertEquals(versionId, manifest.getValue("materialVersionId").jsonPrimitive.content)
        val recording = manifest.getValue("recordings").jsonArray.single().jsonObject
        assertEquals(recordingId, recording.getValue("recordingId").jsonPrimitive.content)
        val exportedAudio = recording.getValue("audioFiles").jsonArray.single().jsonObject
        assertEquals(audioPath, exportedAudio.getValue("path").jsonPrimitive.content)
        assertEquals(sha256(audioBytes), exportedAudio.getValue("sha256").jsonPrimitive.content)

        val exportedSegment = manifest.getValue("segments").jsonArray.single().jsonObject
        assertEquals(2_000L, exportedSegment.getValue("recordingOffsetSamples").jsonPrimitive.long)
        assertEquals(12_000L, exportedSegment.getValue("samples").jsonPrimitive.long)
        assertEquals("asr-model", exportedSegment.getValue("timestampSource").jsonPrimitive.content)
        assertEquals("valid", exportedSegment.getValue("sentenceTimelineStatus").jsonPrimitive.content)
        val sentence = exportedSegment.getValue("sentences").jsonArray.first().jsonObject
        assertEquals("asr-call-123", sentence.getValue("sourceRequestId").jsonPrimitive.content)
        assertTrue(sentence.getValue("timestampEstimated").jsonPrimitive.boolean)
    }

    @Test
    fun invalidTimelineExportsFullTranscriptAndKeepsSegmentRangeOnly() {
        val record = completeRecord(segment("完整转写文字", listOf(
            NoteAsrTranscriptSentenceDto(
                id = "partial-sentence",
                ordinal = 0,
                startSeconds = 0.25,
                endSeconds = 0.75,
                text = "完整转写",
                sourceRequestId = "asr-call-partial",
                timestampEstimated = true,
            ),
        )))

        val entries = export(record)
        val manifest = kotlinx.serialization.json.Json.parseToJsonElement(
            entries.getValue("transcription.json").toString(Charsets.UTF_8),
        ).jsonObject
        val exportedSegment = manifest.getValue("segments").jsonArray.single().jsonObject
        assertEquals("完整转写文字", exportedSegment.getValue("transcript").jsonPrimitive.content)
        assertEquals("segment-only", exportedSegment.getValue("sentenceTimelineStatus").jsonPrimitive.content)
        assertTrue(exportedSegment.getValue("sentences").jsonArray.isEmpty())
        assertTrue(entries.getValue(audioPath).contentEquals(audioBytes))
    }

    @Test
    fun exportRejectsSegmentWhoseSourceDigestDoesNotMatchFrozenAudio() {
        val segment = segment("完整转写", emptyList()).copy(sourceSha256 = "f".repeat(64))
        val record = completeRecord(segment)
        val root = temp.newFolder()
        val audioFile = java.io.File(root, audioPath)
        audioFile.parentFile?.mkdirs()
        audioFile.writeBytes(audioBytes)
        val chunk = RecordingChunk(segment = 1, index = 1, samples = 16_000)
        val asset = SyncedRecordingAudioAsset(
            chunk = chunk,
            fileIndex = 0,
            path = audioPath,
            sizeBytes = audioBytes.size.toLong(),
            sha256 = sha256(audioBytes),
        )
        val session = RecordingSession(
            id = recordingId,
            createdAtMillis = 1_000,
            phase = RecordingPhase.Completed,
            chunks = listOf(chunk),
            noteId = noteId,
        )

        assertThrows(IllegalArgumentException::class.java) {
            NoteAsrExportArchive.write(
                record,
                listOf(NoteAsrPlaybackPlan(session, listOf(asset))),
                root,
                ByteArrayOutputStream(),
            )
        }
    }

    private fun export(record: NoteAsrTaskRecord): Map<String, ByteArray> {
        val root = temp.newFolder()
        val audioFile = java.io.File(root, audioPath)
        audioFile.parentFile?.mkdirs()
        audioFile.writeBytes(audioBytes)
        val chunk = RecordingChunk(segment = 1, index = 1, samples = 16_000)
        val asset = SyncedRecordingAudioAsset(
            chunk = chunk,
            fileIndex = 0,
            path = audioPath,
            sizeBytes = audioBytes.size.toLong(),
            sha256 = sha256(audioBytes),
        )
        val session = RecordingSession(
            id = recordingId,
            createdAtMillis = 1_000,
            phase = RecordingPhase.Completed,
            chunks = listOf(chunk),
            noteId = noteId,
        )
        val plan = NoteAsrPlaybackPlan(session, listOf(asset))
        val archive = ByteArrayOutputStream().also {
            NoteAsrExportArchive.write(record, listOf(plan), root, it)
        }.toByteArray()
        return ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }
    }

    private fun completeRecord(segment: NoteAsrSegmentDto) = NoteAsrTaskRecord(
        taskId = taskId,
        versionId = versionId,
        noteId = noteId,
        sourceTitle = "录音导出测试",
        totalSamples = 16_000,
        sampleRate = 16_000,
        serverIdentity = "https://pim.example",
        ownerId = "55555555-5555-4555-8555-555555555555",
        ownerName = "alice",
        expectedUserId = "55555555-5555-4555-8555-555555555555",
        destination = null,
        localPhase = NoteAsrIntentPhase.Accepted,
        task = NoteAsrTaskDto(
            completedSamples = 16_000,
            completedSegments = 1,
            createdAt = "2026-12-01T00:00:00Z",
            failedSegments = 0,
            inputSha256 = "input",
            isCanonicalInitial = false,
            language = "auto",
            manifestSha256 = "manifest",
            noteId = noteId,
            phase = "Succeeded",
            revision = "1",
            sampleRate = 16_000,
            stopRequested = false,
            taskId = taskId,
            totalSamples = 16_000,
            totalSegments = 1,
            updatedAt = "2026-12-01T00:00:01Z",
            versionId = versionId,
        ),
        segments = listOf(segment),
        segmentsComplete = true,
        createdAtMillis = 1_000,
        updatedAtMillis = 1_000,
    )

    private fun segment(transcript: String, sentences: List<NoteAsrTranscriptSentenceDto>) = NoteAsrSegmentDto(
        attempts = emptyList(),
        chunkIndex = 1,
        index = 0,
        recordingId = recordingId,
        recordingOffsetSamples = 2_000,
        recordingSegment = 1,
        samples = 12_000,
        sourceFileIndex = 0,
        sourceOffsetSamples = 2_000,
        sourcePath = audioPath,
        sourceSha256 = sha256(audioBytes),
        status = "Succeeded",
        timelineOffsetSamples = 2_000,
        transcript = transcript,
        sentences = sentences,
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
