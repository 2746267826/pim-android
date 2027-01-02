package com.pim.app.notes

import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingSession
import com.pim.core.contract.AiAsrDestinationConsent
import com.pim.core.contract.NoteAsrAttemptDto
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrSegmentResultRequest
import com.pim.core.contract.NoteAsrSegmentsDto
import com.pim.core.contract.NoteAsrSegmentsDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.contract.NoteAsrTranscriptSentenceDto
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.app.testing.UnusedNoteOperations
import com.pim.core.network.BoundUploadSession
import com.pim.core.network.ApiService
import com.pim.app.TestPimApp
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteAsrPlaybackAssetsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun remotePlaybackPlanUsesTheFixedVersionAfterLocalRecordingFilesAreRemoved() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val record = recordFor(fixture.snapshot, fixture.session)
        val version = versionFor(fixture.snapshot)
        java.io.File(temp.root, "recordings/" + fixture.session.id).deleteRecursively()

        val plan = playbackPlan(record, fixture.session.id, version)

        assertEquals(fixture.session, plan.session)
        assertEquals(fixture.session.chunks.map { it.segment to it.index }, plan.assets.map { it.chunk.segment to it.chunk.index })
        assertTrue(plan.assets.all { it.path.endsWith(".wav") })
    }

    @Test fun playbackExportChainRetainsOriginalRecordingRangeAndAdoptedEstimatedSentenceEvidence() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val record = recordFor(fixture.snapshot, fixture.session)
        val version = versionFor(fixture.snapshot)
        val fileIndex = fixture.snapshot.files.indexOfFirst { file ->
            file.kind == NoteMaterialKind.AudioChunk && file.recordingId == fixture.session.id
        }
        val audioFile = fixture.snapshot.files[fileIndex]
        val sentence = NoteAsrTranscriptSentenceDto(
            endSeconds = 2.0 / RecordingPolicy.SAMPLE_RATE,
            id = "sentence-estimated",
            ordinal = 0,
            sourceRequestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            startSeconds = 1.0 / RecordingPolicy.SAMPLE_RATE,
            text = "a",
            timestampEstimated = true,
        )
        val candidateSegment = NoteAsrSegmentDto(
            attempts = listOf(NoteAsrAttemptDto(
                requestId = checkNotNull(sentence.sourceRequestId), status = "Succeeded",
            )),
            chunkIndex = 0,
            index = 0,
            recordingId = fixture.session.id,
            recordingOffsetSamples = 0L,
            recordingSegment = 1,
            samples = fixture.session.chunks.first().samples,
            pendingSentences = listOf(sentence),
            sourceFileIndex = fileIndex,
            sourceOffsetSamples = 0L,
            sourcePath = audioFile.path,
            sourceSha256 = audioFile.sha256,
            status = "Succeeded",
            timelineOffsetSamples = 0L,
            pendingTranscript = sentence.text,
            transcript = "用户手改原文",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "pending-result-identity",
        )
        val taskStore = NoteAsrTaskStore.at(java.io.File(temp.root, "asr-task-store"))
        val task = checkNotNull(record.task)
        taskStore.importRemote(
            task,
            BoundUploadSession(record.serverIdentity, record.ownerId),
            record.ownerName,
            fixture.input,
        )
        var serverTask = task
        val otherAudioFile = fixture.snapshot.files.first { file ->
            file.kind == NoteMaterialKind.AudioChunk && file.recordingId == fixture.session.id &&
                file.path != audioFile.path
        }
        val otherChunk = fixture.session.chunks.last()
        val otherSegment = candidateSegment.copy(
            attempts = emptyList(),
            chunkIndex = 1,
            index = 1,
            recordingOffsetSamples = fixture.session.chunks.first().samples,
            samples = otherChunk.samples,
            pendingSentences = null,
            pendingTranscript = null,
            recordingSegment = otherChunk.segment,
            sourceFileIndex = fixture.snapshot.files.indexOf(otherAudioFile),
            sourceOffsetSamples = 0L,
            sourcePath = otherAudioFile.path,
            sourceSha256 = otherAudioFile.sha256,
            transcript = null,
        )
        var serverSegments = listOf(candidateSegment, otherSegment)
        val resultRequests = mutableListOf<NoteAsrSegmentResultRequest>()
        val api: ApiService = object : UnusedNoteOperations {
            override suspend fun getNoteAsrTask(taskId: String): NoteAsrTaskDtoApiResponse {
                require(taskId == task.taskId)
                return NoteAsrTaskDtoApiResponse(0, serverTask, "ok", "2026-11-10T00:00:00Z")
            }

            override suspend fun getNoteAsrSegments(
                taskId: String, offset: Int, limit: Int,
            ): NoteAsrSegmentsDtoApiResponse {
                require(taskId == task.taskId && offset == 0 && limit > 0)
                return NoteAsrSegmentsDtoApiResponse(
                    0, NoteAsrSegmentsDto(serverSegments, offset = 0, total = task.totalSegments),
                    "ok", "2026-11-10T00:00:00Z",
                )
            }

            override suspend fun resolveNoteAsrSegmentTranscript(
                taskId: String, segmentIndex: Int, request: NoteAsrSegmentResultRequest,
            ): NoteAsrTaskDtoApiResponse {
                require(taskId == task.taskId && segmentIndex == candidateSegment.index)
                resultRequests += request
                serverTask = serverTask.copy(revision = "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
                serverSegments = serverSegments.map { segment ->
                    if (segment.index != candidateSegment.index) segment else candidateSegment.copy(
                        pendingTranscript = null,
                        pendingSentences = null,
                        sentences = listOf(sentence),
                        transcript = sentence.text,
                        transcriptManuallyModified = false,
                        transcriptResultIdentity = "adopted-result-identity",
                    )
                }
                return NoteAsrTaskDtoApiResponse(0, serverTask, "ok", "2026-11-10T00:00:00Z")
            }
        }
        val client = NoteAsrClient(
            taskStore, fixture.materials, api,
            BoundUploadSession(record.serverIdentity, record.ownerId), record.ownerName,
        )
        kotlinx.coroutines.runBlocking {
            val initial = client.segments(task.taskId)
            val displayedSegment = initial.segments.single { it.index == candidateSegment.index }
            client.resolveTranscriptResult(
                task.taskId, candidateSegment.index, "new", task.revision,
                displayedSegment.transcriptCandidateIdentity(),
            )
        }
        val checkpoint = taskStore.read(task.taskId)

        val plan = playbackPlan(checkpoint, fixture.session.id, version)
        val savedSegment = checkpoint.segments.single { it.index == candidateSegment.index }
        val savedSentence = checkNotNull(savedSegment.sentences).single()
        val asset = checkNotNull(plan.assets.singleOrNull { it.fileIndex == fileIndex })

        assertEquals(fixture.session.id, plan.session.id)
        assertEquals(0, savedSegment.chunkIndex)
        assertEquals(1, savedSegment.recordingSegment)
        assertEquals(fixture.session.id, savedSegment.recordingId)
        assertEquals(0L, savedSegment.recordingOffsetSamples)
        assertEquals(fixture.session.chunks.first().samples, savedSegment.samples)
        assertEquals(savedSegment.recordingOffsetSamples + savedSegment.samples, 4L)
        assertEquals(1L, checkpoint.sentencePlaybackOffset(savedSegment, savedSentence))
        assertEquals(audioFile.path, savedSegment.sourcePath)
        assertEquals(fileIndex, savedSegment.sourceFileIndex)
        assertEquals(audioFile.sha256, savedSegment.sourceSha256)
        assertEquals(audioFile.path, asset.path)
        assertEquals(audioFile.sha256, asset.sha256)
        assertEquals("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", savedSentence.sourceRequestId)
        assertEquals(true, savedSentence.timestampEstimated)
        assertEquals("adopted-result-identity", savedSegment.transcriptResultIdentity)
        assertEquals(1, resultRequests.size)
        assertEquals("new", resultRequests.single().choice)
        assertEquals(task.revision, resultRequests.single().expectedRevision)
    }

    @Test fun mapsOpusOggAndHistoricalWavPathsByRecordingAndChunkIdentity() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val record = recordFor(fixture.snapshot, fixture.session)
        val wavPlan = playbackPlan(record, fixture.session.id, versionFor(fixture.snapshot))
        assertEquals(fixture.session.chunks.map { it.samples }, wavPlan.assets.map { it.chunk.samples })

        val manifest = NoteJson.decodeFromString<NoteMaterialManifest>(fixture.snapshot.manifestJson)
        val oggManifest = manifest.copy(files = manifest.files.map { file ->
            if (file.kind == NoteMaterialKind.AudioChunk) file.copy(path = file.path.removeSuffix(".wav") + ".ogg")
            else file
        })
        val oggManifestJson = NoteJson.encodeToString(oggManifest)
        val oggSnapshot = fixture.snapshot.copy(
            manifestJson = oggManifestJson,
            files = fixture.snapshot.files.map { file ->
                if (file.kind == NoteMaterialKind.AudioChunk) file.copy(path = file.path.removeSuffix(".wav") + ".ogg")
                else file
            },
        )
        val oggRecord = record.copy(task = checkNotNull(record.task).copy(
            manifestSha256 = materialDigest(oggManifestJson),
        ))

        val oggPlan = playbackPlan(oggRecord, fixture.session.id, versionFor(oggSnapshot))

        assertEquals(fixture.session.chunks.map { it.samples }, oggPlan.assets.map { it.chunk.samples })
        assertTrue(oggPlan.assets.all { it.path.endsWith(".ogg") })

        val opusManifest = manifest.copy(files = manifest.files.map { file ->
            if (file.kind == NoteMaterialKind.AudioChunk) file.copy(path = file.path.removeSuffix(".wav") + ".opus")
            else file
        })
        val opusManifestJson = NoteJson.encodeToString(opusManifest)
        val opusSnapshot = fixture.snapshot.copy(
            manifestJson = opusManifestJson,
            files = fixture.snapshot.files.map { file ->
                if (file.kind == NoteMaterialKind.AudioChunk) file.copy(path = file.path.removeSuffix(".wav") + ".opus")
                else file
            },
        )
        val opusRecord = record.copy(task = checkNotNull(record.task).copy(
            manifestSha256 = materialDigest(opusManifestJson),
        ))

        val opusPlan = playbackPlan(opusRecord, fixture.session.id, versionFor(opusSnapshot))

        assertEquals(fixture.session.chunks.map { it.samples }, opusPlan.assets.map { it.chunk.samples })
        assertTrue(opusPlan.assets.all { it.path.endsWith(".opus") })
    }

    @Test fun rejectsFixedIdentityManifestAndUploadedFileMetadataMismatches() {
        val fixture = MixedMaterialFixture.install(temp.root)
        val record = recordFor(fixture.snapshot, fixture.session)
        val version = versionFor(fixture.snapshot)

        assertRejected { playbackPlan(record, fixture.session.id, version.copy(upload = version.upload.copy(versionId = OTHER_ID))) }
        assertRejected { playbackPlan(record, fixture.session.id, version.copy(upload = version.upload.copy(noteId = OTHER_ID))) }
        assertRejected {
            playbackPlan(record.copy(task = checkNotNull(record.task).copy(manifestSha256 = "0".repeat(64))), fixture.session.id, version)
        }

        val manifest = NoteJson.decodeFromString<NoteMaterialManifest>(fixture.snapshot.manifestJson)
        val badInputHashJson = NoteJson.encodeToString(manifest.copy(inputSha256 = "0".repeat(64)))
        assertRejected { playbackPlan(record, fixture.session.id, version.copy(manifestJson = badInputHashJson)) }

        val firstFile = version.upload.files.first()
        assertRejected {
            playbackPlan(record, fixture.session.id, version.copy(upload = version.upload.copy(
                files = version.upload.files.mapIndexed { index, file ->
                    if (index == 0) file.copy(index = firstFile.index + 1) else file
                },
            )))
        }
        assertRejected {
            playbackPlan(record, fixture.session.id, version.copy(upload = version.upload.copy(
                files = version.upload.files.mapIndexed { index, file ->
                    if (index == 0) file.copy(path = file.path + ".other") else file
                },
            )))
        }
        assertRejected {
            playbackPlan(record, fixture.session.id, version.copy(upload = version.upload.copy(
                files = version.upload.files.mapIndexed { index, file ->
                    if (index == 0) file.copy(sizeBytes = file.sizeBytes + 1L) else file
                },
            )))
        }
        assertRejected {
            playbackPlan(record, fixture.session.id, version.copy(upload = version.upload.copy(
                files = version.upload.files.mapIndexed { index, file ->
                    if (index == 0) file.copy(sha256 = "0".repeat(64)) else file
                },
            )))
        }
    }

    private fun playbackPlan(record: NoteAsrTaskRecord, recordingId: String, version: NoteMaterialVersionDto) =
        NoteAsrPlaybackPlan.from(record, recordingId, version)

    private fun recordFor(snapshot: NoteUploadSnapshot, session: RecordingSession): NoteAsrTaskRecord {
        val inputDigest = materialDigest(snapshot.inputJson)
        val manifestDigest = materialDigest(snapshot.manifestJson)
        val destination = AiAsrDestinationConsent(
            confirmed = true,
            endpoint = "https://asr.example/v1/transcriptions",
            modelId = "33333333-3333-4333-8333-333333333333",
            modelRevision = "44444444-4444-4444-8444-444444444444",
            presetId = "mimo-asr",
            presetVersion = "v1",
        )
        val task = NoteAsrTaskDto(
            completedSamples = session.samples,
            completedSegments = session.chunks.size,
            createdAt = "2026-11-10T00:00:00Z",
            destination = destination,
            failedSegments = 0,
            inputSha256 = inputDigest,
            isCanonicalInitial = false,
            language = "auto",
            manifestSha256 = manifestDigest,
            noteId = snapshot.noteId,
            phase = "Running",
            revision = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
            route = "cloud",
            sampleRate = RecordingPolicy.SAMPLE_RATE,
            stopRequested = false,
            taskId = TASK_ID,
            totalSamples = session.samples,
            totalSegments = session.chunks.size,
            updatedAt = "2026-11-10T00:00:01Z",
            versionId = snapshot.versionId,
        )
        return NoteAsrTaskRecord(
            taskId = TASK_ID,
            versionId = snapshot.versionId,
            noteId = snapshot.noteId,
            sourceTitle = "固定笔记",
            versionRevision = snapshot.revision,
            sourceRecordings = listOf(NoteAsrRecordingSource(
                id = session.id,
                createdAtMillis = session.createdAtMillis,
                recordingSegments = session.chunks.map { it.segment }.distinct().size,
                samples = session.samples,
            )),
            sourceRecordingsComplete = true,
            totalSamples = session.samples,
            sampleRate = RecordingPolicy.SAMPLE_RATE,
            serverIdentity = "https://pim.example",
            ownerId = OWNER_ID,
            ownerName = "alice",
            expectedUserId = OWNER_ID,
            language = "auto",
            destination = destination,
            localPhase = NoteAsrIntentPhase.Accepted,
            task = task,
            createdAtMillis = 1L,
            updatedAtMillis = 1L,
        )
    }

    private fun versionFor(snapshot: NoteUploadSnapshot): NoteMaterialVersionDto {
        val limits = NoteMaterialUploadLimitsDto(
            maxFiles = 1_000,
            maxMetadataCharacters = 8_388_608,
            maxPendingVersions = 10,
            maxUserReservedBytes = 8L * 1024 * 1024 * 1024,
            maxVersionBytes = 4L * 1024 * 1024 * 1024,
            maxVersionsPerUser = 2_000,
            partSizeBytes = 1_048_576,
            uploadExpiryHours = 168,
        )
        val upload = NoteMaterialUploadDto(
            baseVersionId = null,
            createdAt = "2026-11-10T00:00:00Z",
            currentVersionId = snapshot.versionId,
            expiresAt = "2026-11-17T00:00:00Z",
            files = snapshot.files.mapIndexed { index, file ->
                NoteMaterialUploadFileDto(
                    index = index,
                    kind = file.kind.name,
                    partCount = ((file.sizeBytes + limits.partSizeBytes - 1) / limits.partSizeBytes).toInt(),
                    path = file.path,
                    sha256 = file.sha256,
                    sizeBytes = file.sizeBytes,
                    uploadedParts = emptyList(),
                )
            },
            hasConflict = false,
            isCurrent = true,
            limits = limits,
            noteId = snapshot.noteId,
            phase = "Uploaded",
            versionId = snapshot.versionId,
        )
        return NoteMaterialVersionDto(snapshot.inputJson, snapshot.manifestJson, upload)
    }

    private fun assertRejected(action: () -> Any?) {
        assertTrue(runCatching(action).isFailure)
    }

    companion object {
        private const val TASK_ID = "99999999-9999-4999-8999-999999999999"
        private const val OWNER_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        private const val OTHER_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    }
}
