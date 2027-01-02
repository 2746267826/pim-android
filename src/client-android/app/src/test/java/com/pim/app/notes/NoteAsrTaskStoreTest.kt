package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.core.contract.AiAsrDestinationConsent
import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NoteAsrAttemptDto
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrSourceDto
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.contract.NoteAsrRouteConsent
import com.pim.core.contract.NoteAsrRouteConfigDto
import com.pim.core.contract.NoteAsrTranscriptSentenceDto
import com.pim.core.network.BoundUploadSession
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteAsrTaskStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val owner = "11111111-1111-4111-8111-111111111111"
    private val otherOwner = "22222222-2222-4222-8222-222222222222"
    private val binding = BoundUploadSession("https://pim.example", owner)
    private val source = NoteAsrSourceDto(
        createdAt = "2026-10-29T00:00:00Z",
        hasConflict = true,
        isCurrent = false,
        noteId = "33333333-3333-4333-8333-333333333333",
        phase = "Conflict",
        recordings = 2,
        sampleRate = 16_000,
        title = "固定课堂 A",
        totalSamples = 192_000,
        versionId = "44444444-4444-4444-8444-444444444444",
    )
    private val destination = AiAsrDestinationConsent(
        confirmed = true,
        endpoint = "https://asr.example/v1/transcriptions",
        modelId = "55555555-5555-4555-8555-555555555555",
        modelRevision = "66666666-6666-4666-8666-666666666666",
        presetId = "mimo-v2",
        presetVersion = "2026-10-01",
    )

    private fun store() = NoteAsrTaskStore.at(temp.root)

    @Test fun intentPersistsTaskOwnerServerFixedVersionAndTargetWithoutTokensAndCannotBeRebound() {
        val record = store().createIntent(source, null, binding, "alice", destination, "zh", nowMillis = 1_000)
        val reloaded = store().read(record.taskId)
        assertEquals(record.taskId, reloaded.taskId)
        assertEquals(source.versionId, reloaded.versionId)
        assertEquals(binding, reloaded.binding)
        assertEquals(destination, reloaded.destination)
        val raw = File(temp.root, "note-asr-tasks/${record.taskId}.json").readText()
        assertFalse(raw.contains("accessToken"))
        assertFalse(raw.contains("refreshToken"))
        assertFalse(raw.contains("Bearer"))
        try {
            store().update(record.taskId) { it.copy(versionId = "77777777-7777-4777-8777-777777777777") }
            fail("TaskId must not be rebound to a new fixed version")
        } catch (_: IllegalArgumentException) { }
        assertEquals(source.versionId, store().read(record.taskId).versionId)
    }

    @Test fun selectedDestinationDisplayFactsArePinnedWithTheIntentButNeverContainSecrets() {
        val info = NoteAsrDestinationDto(
            backgroundProcessingAvailable = true,
            displayName = "合成 ASR",
            endpoint = destination.endpoint,
            languages = listOf("auto", "zh"),
            model = "mimo-asr",
            modelId = destination.modelId,
            modelRevision = destination.modelRevision,
            presetId = destination.presetId,
            presetVersion = destination.presetVersion,
        )
        val record = store().createIntent(
            source = source,
            material = null,
            binding = binding,
            ownerName = "alice",
            destination = info.asAsrConsent(),
            language = "auto",
            destinationInfo = info,
        )
        val loaded = store().read(record.taskId)
        assertEquals("合成 ASR", loaded.destinationDisplayName)
        assertEquals("mimo-asr", loaded.destinationModel)
        assertEquals(listOf("auto", "zh"), loaded.destinationLanguages)
        assertEquals(true, loaded.destinationBackgroundAvailable)
        val raw = File(temp.root, "note-asr-tasks/${record.taskId}.json").readText()
        assertFalse(raw.contains("apiKeySecret"))
        assertFalse(raw.contains("api_key"))
    }

    @Test fun segmentsRemainIncompleteUntilEveryIndexArrivesAndEmptyTextNeverClaimsWholeSuccess() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        val task = task(
            intent.taskId,
            phase = "Succeeded",
            completedSegments = 2,
            completedSamples = 192_000,
            totalSegments = 2,
        )
        store.importRemote(task, binding, "alice", null)
        store.mergeSegments(intent.taskId, listOf(segment(0, "record-a", "Succeeded", "第一片")), expectedTotal = 2)
        assertFalse(store.read(intent.taskId).segmentsComplete)
        store.mergeSegments(intent.taskId, listOf(segment(1, "record-a", "Succeeded", "")), expectedTotal = 2)
        val loaded = store.read(intent.taskId)
        assertTrue(loaded.segmentsComplete)
        assertFalse(loaded.canClaimWholeComplete())
        assertTrue(loaded.statusView(target()).detail.contains("空文字"))
    }

    @Test fun revisionChangeInvalidatesPreviouslyCompleteSegmentPages() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        val revision1 = "88888888-8888-4888-8888-888888888888"
        val revision2 = "99999999-9999-4999-8999-999999999999"
        store.importRemote(
            task(
                intent.taskId,
                phase = "Succeeded",
                completedSegments = 2,
                completedSamples = 192_000,
                totalSegments = 2,
                revision = revision1,
            ),
            binding,
            "alice",
            null,
        )
        store.mergeSegments(
            intent.taskId,
            listOf(
                segment(0, "record-a", "Succeeded", "第一修订片 0"),
                segment(1, "record-a", "Succeeded", "第一修订片 1"),
            ),
            expectedTotal = 2,
        )
        assertTrue(store.read(intent.taskId).canClaimWholeComplete())

        store.importRemote(
            task(
                intent.taskId,
                phase = "Succeeded",
                completedSegments = 2,
                completedSamples = 192_000,
                totalSegments = 2,
                revision = revision2,
            ),
            binding,
            "alice",
            null,
        )
        val after = store.read(intent.taskId)
        assertEquals(revision2, after.task?.revision)
        assertTrue(after.segments.isEmpty())
        assertFalse(after.segmentsComplete)
        assertFalse(after.canClaimWholeComplete())
    }

    @Test fun mergeRejectsSegmentPageFromTaskRevisionThatChangedDuringRead() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        val firstRevision = "88888888-8888-4888-8888-888888888888"
        val nextRevision = "99999999-9999-4999-9999-999999999999"
        store.importRemote(
            task(
                intent.taskId,
                phase = "Succeeded",
                completedSegments = 1,
                completedSamples = 192_000,
                totalSegments = 1,
                revision = firstRevision,
            ),
            binding,
            "alice",
            null,
        )
        store.importRemote(
            task(
                intent.taskId,
                phase = "Succeeded",
                completedSegments = 1,
                completedSamples = 192_000,
                totalSegments = 1,
                revision = nextRevision,
            ),
            binding,
            "alice",
            null,
        )

        try {
            store.mergeSegments(
                intent.taskId,
                listOf(segment(0, "record-a", "Succeeded", "旧修订片段")),
                expectedTotal = 1,
                expectedTaskRevision = firstRevision,
            )
            fail("A segment page from an older revision must be rejected")
        } catch (_: IllegalArgumentException) { }

        val current = store.read(intent.taskId)
        assertEquals(nextRevision, current.task?.revision)
        assertTrue(current.segments.isEmpty())
        assertFalse(current.segmentsComplete)
    }

    @Test fun noContentDispositionPreservesCachedTranscriptAndCountsAsProcessed() {
        val store = store()
        val intent = store.createIntent(source.copy(recordings = 1), null, binding, "alice", destination, "auto")
        store.importRemote(
            task(intent.taskId, phase = "Succeeded", completedSegments = 1, completedSamples = 192_000, totalSegments = 1),
            binding, "alice", null,
        )
        store.mergeSegments(
            intent.taskId,
            listOf(segment(0, "record-a", "Succeeded", "保留的人工文字").copy(
                samples = 192_000,
                transcriptManuallyModified = true,
            )),
            expectedTotal = 1,
        )
        store.mergeSegments(
            intent.taskId,
            listOf(segment(0, "record-a", "NoContent", null).copy(
                samples = 192_000,
                noContentMarked = true,
                hasPreviousTranscript = true,
                transcriptManuallyModified = false,
            )),
            expectedTotal = 1,
        )

        val loaded = store.read(intent.taskId)
        assertTrue(loaded.segments.single().isNoContentMarked())
        assertEquals("保留的人工文字", loaded.segments.single().transcript)
        assertEquals(true, loaded.segments.single().transcriptManuallyModified)
        assertTrue(loaded.canClaimWholeComplete())
        assertTrue(loaded.statusView(target()).detail.contains("标记为无内容"))
    }

    @Test fun lateRetranscriptionCandidateCannotReplaceExplicitNoContentDispositionOrManualText() {
        val store = store()
        val record = store.createIntent(source.copy(recordings = 1), null, binding, "alice", destination, "auto")
        store.importRemote(
            task(record.taskId, phase = "Succeeded", completedSegments = 1, completedSamples = 192_000, totalSegments = 1),
            binding, "alice", null,
        )
        val originalText = segment(0, "record-a", "Succeeded", "人工保留文字").copy(
            samples = 192_000,
            transcriptManuallyModified = true,
        )
        store.mergeSegments(record.taskId, listOf(originalText), expectedTotal = 1)
        val pending = NoteAsrRetranscriptionIntent(
            taskId = record.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = checkNotNull(store.read(record.taskId).task).revision,
            destination = destination,
            route = NoteAsrRouteConsent(
                batchScopeConfirmed = false,
                configRevision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                confirmed = true,
                consentVersion = "consent-v1",
                executionMode = "realtime",
                route = "cloud-asr",
            ),
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        store.update(record.taskId) { it.withPendingRetranscription(pending) }
        store.mergeSegments(
            record.taskId,
            listOf(originalText.copy(status = "NoContent", noContentMarked = true)),
            expectedTotal = 1,
        )
        val lateCandidate = originalText.copy(
            status = "Succeeded",
            noContentMarked = false,
            transcript = "迟到的新候选",
            pendingTranscript = "迟到的新候选",
            transcriptManuallyModified = false,
        )

        val merged = store.mergeSegments(record.taskId, listOf(lateCandidate), expectedTotal = 1)
        val segment = merged.segments.single()

        assertTrue(segment.isNoContentMarked())
        assertEquals("NoContent", segment.status)
        assertEquals("人工保留文字", segment.transcript)
        assertEquals(true, segment.transcriptManuallyModified)
        assertEquals("迟到的新候选", segment.pendingTranscript)
        assertEquals(pending.retryId, merged.pendingRetranscriptionFor(0)?.retryId)

        val restored = store.mergeSegments(
            record.taskId,
            listOf(lateCandidate.copy(status = "Succeeded", noContentMarked = false)),
            expectedTotal = 1,
            explicitDispositionChangeIndexes = setOf(0),
        )
        assertFalse(restored.segments.single().isNoContentMarked())
    }

    @Test fun noContentDispositionSurvivesRepeatedTaskRevisionsAndLateCandidate() {
        val store = store()
        val record = store.createIntent(source.copy(recordings = 1), null, binding, "alice", destination, "auto")
        val revision1 = "88888888-8888-4888-8888-888888888888"
        val revision2 = "99999999-9999-4999-9999-999999999999"
        val revision3 = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        store.importRemote(
            task(record.taskId, "Succeeded", completedSegments = 1, completedSamples = 192_000, totalSegments = 1, revision = revision1)
                .copy(noContentSegments = 0),
            binding, "alice", null,
        )
        val edited = segment(0, "record-a", "Succeeded", "修订后仍需保留的手改文字").copy(
            samples = 192_000,
            transcriptManuallyModified = true,
        )
        store.mergeSegments(record.taskId, listOf(edited), expectedTotal = 1)
        store.mergeSegments(
            record.taskId,
            listOf(edited.copy(status = "NoContent", noContentMarked = true)),
            expectedTotal = 1,
        )
        val markedTask = task(
            record.taskId, "Succeeded", completedSegments = 1, completedSamples = 192_000, totalSegments = 1, revision = revision2,
        ).copy(noContentSegments = 1)
        store.importRemote(markedTask, binding, "alice", null)
        store.importRemote(markedTask.copy(revision = revision3), binding, "alice", null)

        val afterRevision = store.read(record.taskId)
        val lateCandidate = edited.copy(
            transcript = "迟到候选不能覆盖人工处置",
            pendingTranscript = "迟到候选不能覆盖人工处置",
            transcriptManuallyModified = false,
        )
        val merged = store.mergeSegments(record.taskId, listOf(lateCandidate), expectedTotal = 1)
        val segment = merged.segments.single()

        assertEquals(revision3, afterRevision.task?.revision)
        assertTrue(afterRevision.segments.single().isNoContentMarked())
        assertEquals("修订后仍需保留的手改文字", afterRevision.segments.single().transcript)
        assertEquals(true, afterRevision.segments.single().transcriptManuallyModified)
        assertTrue(segment.isNoContentMarked())
        assertEquals("NoContent", segment.status)
        assertEquals("修订后仍需保留的手改文字", segment.transcript)
        assertEquals(true, segment.transcriptManuallyModified)
        assertEquals("迟到候选不能覆盖人工处置", segment.pendingTranscript)
    }

    @Test fun invalidSentenceTimelineFallsBackAndValidTimelineProvidesSentencePlaybackOffset() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.importRemote(task(intent.taskId, "Succeeded", completedSegments = 1, completedSamples = 192_000), binding, "alice", null)
        val sentences = listOf(
            NoteAsrTranscriptSentenceDto(
                id = "sentence-a",
                ordinal = 0,
                startSeconds = 1.5,
                endSeconds = 2.5,
                text = "你好",
                modelSpeaker = "A",
            ),
            NoteAsrTranscriptSentenceDto(
                id = "sentence-b",
                ordinal = 1,
                startSeconds = 2.5,
                endSeconds = 3.5,
                text = "世界",
                speakerName = "小明",
            ),
        )
        val valid = segment(0, "record-a", "Succeeded", "你好世界").copy(
            samples = 3 * 16_000L,
            recordingOffsetSamples = 16_000L,
            sentences = sentences,
        )
        store.mergeSegments(intent.taskId, listOf(valid), expectedTotal = 3)
        val record = store.read(intent.taskId)
        assertEquals(sentences, record.validSentenceTimeline(valid))
        assertEquals(24_000L, record.sentencePlaybackOffset(valid, sentences[0]))
        assertEquals("小明", sentences[1].speakerLabel())
        val overlap = valid.copy(
            sentences = sentences.map { it.copy(endSeconds = 4.0) },
            sentenceTimelineHasOverlaps = true,
        )
        assertNull(record.validSentenceTimeline(overlap))
    }

    @Test fun sentenceTimelineGapsRemainValidWhileOverlapsAndOutOfBoundsFallBack() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.importRemote(task(intent.taskId, "Succeeded", completedSegments = 1, completedSamples = 192_000),
            binding, "alice", null)
        val sentences = listOf(
            NoteAsrTranscriptSentenceDto(
                id = "sentence-a",
                ordinal = 0,
                startSeconds = 1.5,
                endSeconds = 2.0,
                text = "你好",
            ),
            NoteAsrTranscriptSentenceDto(
                id = "sentence-b",
                ordinal = 1,
                startSeconds = 2.5,
                endSeconds = 3.5,
                text = "世界",
            ),
        )
        val segment = segment(0, "record-a", "Succeeded", "你好世界").copy(
            samples = 3 * 16_000L,
            recordingOffsetSamples = 16_000L,
            sentences = sentences,
            sentenceTimelineHasGaps = true,
            sentenceTimelineHasOverlaps = false,
        )
        store.mergeSegments(intent.taskId, listOf(segment), expectedTotal = 3)
        val record = store.read(intent.taskId)

        assertEquals(sentences, record.validSentenceTimeline(segment))
        assertEquals("句级时间存在间隙", segment.sentenceTimelineDiagnostics().single())
        assertEquals(40_000L, record.sentencePlaybackOffset(segment, sentences[1]))

        val overlap = segment.copy(sentences = listOf(
            sentences[0].copy(endSeconds = 2.8),
            sentences[1],
        ), sentenceTimelineHasOverlaps = false)
        assertNull(record.validSentenceTimeline(overlap))
        assertNull(record.validSentenceTimeline(overlap.copy(sentenceTimelineHasOverlaps = true)))

        assertNull(record.validSentenceTimeline(segment.copy(sentences = listOf(
            sentences[0].copy(startSeconds = 0.5, endSeconds = 1.0),
            sentences[1],
        ))))
        assertNull(record.validSentenceTimeline(segment.copy(sentences = listOf(
            sentences[0],
            sentences[1].copy(endSeconds = 4.5),
        ))))
        assertNull(record.validSentenceTimeline(segment.copy(sentences = listOf(
            sentences[1].copy(ordinal = 0, startSeconds = 2.5),
            sentences[0].copy(ordinal = 1, startSeconds = 1.5),
        ))))
    }

    @Test fun retranscriptionDefaultsToTheSegmentAdoptedConfiguredTargetAndExecutionMode() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.importRemote(task(intent.taskId, "Succeeded", completedSegments = 1, completedSamples = 192_000),
            binding, "alice", null)
        val config = NoteAsrRouteConfigDto(
            cloudConfigured = true,
            cloudModelId = null,
            consentVersion = "consent-v2",
            defaultRoute = "cloud-asr",
            effectiveCloudRoute = "cloud-asr",
            localModelId = "local-model",
            localModelRevision = "local-revision",
            revision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            updatedAt = "2026-12-30T00:00:00Z",
        )
        val multimodal = NoteAsrDestinationDto(
            backgroundProcessingAvailable = true,
            displayName = "MiMo 多模态",
            endpoint = "https://asr.example/v1/transcriptions",
            languages = listOf("auto"),
            model = "mimo-v2.6-flash",
            modelId = "77777777-7777-4777-8777-777777777777",
            modelRevision = "88888888-8888-4888-8888-888888888888",
            presetId = "mimo-multimodal",
            presetVersion = "1",
        )
        val unsupported = multimodal.copy(
            backgroundProcessingAvailable = false,
            modelId = "99999999-9999-4999-8999-999999999999",
            displayName = "未启用后台处理",
        )
        val targets = configuredRetranscriptionTargets(config, listOf(multimodal, unsupported))
        val record = store.read(intent.taskId)
        val segment = segment(0, "record-a", "Succeeded", "你好").copy(
            adoptedDestination = multimodal.asAsrConsent(),
            adoptedExecutionMode = "batch",
            adoptedRoute = "cloud-multimodal",
        )

        assertEquals("local", targets.first().route)
        assertEquals(2, targets.size)
        assertFalse(targets.any { it.destination?.modelId == unsupported.modelId })
        assertEquals("cloud-multimodal", record.defaultRetranscriptionTarget(segment, targets)?.route)
        assertEquals(multimodal.asAsrConsent(), record.defaultRetranscriptionTarget(segment, targets)?.destination)
        assertEquals("batch", segment.defaultRetranscriptionExecutionMode(checkNotNull(
            record.defaultRetranscriptionTarget(segment, targets))))
    }

    @Test fun legacySingleRetranscriptionCheckpointCoexistsWithAnotherSegmentIntent() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.importRemote(task(intent.taskId, "Succeeded", completedSegments = 2), binding, "alice", null)
        val first = NoteAsrRetranscriptionIntent(
            taskId = intent.taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = "88888888-8888-4888-8888-888888888888",
            destination = destination,
            route = NoteAsrRouteConsent(
                batchScopeConfirmed = false,
                configRevision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                confirmed = true,
                consentVersion = "consent-v1",
                executionMode = "realtime",
                route = "cloud-asr",
            ),
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1_001L,
        )
        store.update(intent.taskId) {
            it.copy(
                segments = listOf(
                    segment(0, "record-a", "Succeeded", "第一段文字"),
                    segment(1, "record-a", "Succeeded", "第二段文字"),
                ),
                pendingRetranscription = first,
            )
        }
        val withLegacy = store.read(intent.taskId)
        assertFalse(withLegacy.canRetranscribeSegment(withLegacy.segments[0]))
        assertTrue(withLegacy.canRetranscribeSegment(withLegacy.segments[1]))

        val second = first.copy(
            segmentIndex = 1,
            retryId = "99999999-9999-4999-8999-999999999999",
            phase = NoteAsrIntentPhase.Submitting,
        )
        val updated = store.update(intent.taskId) { it.withPendingRetranscription(second) }

        assertEquals(first.retryId, updated.pendingRetranscriptionFor(0)?.retryId)
        assertEquals(second.retryId, updated.pendingRetranscriptionFor(1)?.retryId)
        assertEquals(2, updated.allPendingRetranscriptions().size)
    }

    @Test fun pendingTranscriptMustBeResolvedBeforeAnotherSegmentRetranscription() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.importRemote(task(intent.taskId, "Succeeded", completedSegments = 1), binding, "alice", null)
        val segment = segment(0, "record-a", "Succeeded", "人工校订文字").copy(
            pendingTranscript = "新的模型结果",
            transcriptManuallyModified = true,
        )
        store.update(intent.taskId) { it.copy(segments = listOf(segment)) }

        assertFalse(store.read(intent.taskId).canRetranscribeSegment(segment))
    }

    @Test fun needsAttentionUsesChineseFailureLabelWithoutClaimingSuccess() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.importRemote(
            task(intent.taskId, phase = "NeedsAttention", completedSegments = 1),
            binding,
            "alice",
            null,
        )
        val status = store.read(intent.taskId).statusView(target())
        assertEquals(NoteAsrStatus.NeedsAttention, status.status)
        assertEquals("有转写内容需要核对", status.label)
        assertTrue(status.detail.contains("失败"))
        assertFalse(store.read(intent.taskId).canClaimWholeComplete())
    }

    @Test fun destinationConsentIdentityChangesForEndpointPresetAndVersionWithSameModelRevision() {
        val base = NoteAsrDestinationDto(
            backgroundProcessingAvailable = true,
            displayName = "合成 ASR",
            endpoint = destination.endpoint,
            languages = listOf("auto", "zh"),
            model = "mimo-asr",
            modelId = destination.modelId,
            modelRevision = destination.modelRevision,
            presetId = destination.presetId,
            presetVersion = destination.presetVersion,
        )
        val endpointChanged = base.copy(endpoint = "https://asr-alt.example/v1/transcriptions")
        val presetChanged = base.copy(presetId = "mimo-v3")
        val versionChanged = base.copy(presetVersion = "2026-10-02")
        assertNotEquals(base.consentIdentity(), endpointChanged.consentIdentity())
        assertNotEquals(base.consentIdentity(), presetChanged.consentIdentity())
        assertNotEquals(base.consentIdentity(), versionChanged.consentIdentity())
        assertEquals(base.modelId, endpointChanged.modelId)
        assertEquals(base.modelRevision, endpointChanged.modelRevision)
    }

    @Test fun userRecordingGroupsFollowTheFixedSourceOrderWhenTimelineDiffers() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.update(intent.taskId) {
            it.copy(sourceRecordingsComplete = true, sourceRecordings = listOf(NoteAsrRecordingSource(
                id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                createdAtMillis = 1,
                recordingSegments = 1,
                samples = 120 * 16_000L,
            ), NoteAsrRecordingSource(
                id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                createdAtMillis = 2,
                recordingSegments = 1,
                samples = 60 * 16_000L,
            )))
        }
        store.importRemote(task(intent.taskId, "Running", completedSegments = 2, completedSamples = 96_000), binding, "alice", null)
        store.mergeSegments(
            intent.taskId,
            listOf(
                segment(0, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Succeeded", "A0", timeline = 120 * 16_000L),
                segment(1, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Succeeded", "A1", timeline = 180 * 16_000L),
                segment(2, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "Failed", null, timeline = 0).copy(
                    chunkIndex = 0,
                    recordingOffsetSamples = 0L,
                    sourceOffsetSamples = 0L,
                    sourcePath = "recordings/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/s0001-c000001.wav",
                ),
            ),
            expectedTotal = 3,
        )
        val groups = store.read(intent.taskId).recordingGroups()
        assertEquals(2, groups.size)
        assertEquals("录音 1", groups[0].label)
        assertEquals("录音 2", groups[1].label)
        assertEquals("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", groups[0].recordingId)
        assertEquals(listOf(0, 1), groups[0].items.map { it.index })
        assertEquals("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", groups[1].recordingId)
        assertEquals(180 * 16_000L, groups[0].items[1].timelineOffsetSamples)
        assertEquals(60 * 16_000L, groups[0].items[1].recordingOffsetSamples)
    }

    @Test fun legacyTasksWithMissingOrPartialSourceMappingsUseRecordingIdFallbacks() {
        val task = store().createIntent(source, null, binding, "alice", destination, "auto")
        val firstId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val secondId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val segments = listOf(
            segment(0, firstId, "Succeeded", "first", timeline = 0L),
            segment(1, secondId, "Succeeded", "second", timeline = 60 * 16_000L),
        )

        val missing = task.copy(segments = segments).recordingGroups()
        assertEquals(listOf("录音 aaaaaaaa", "录音 bbbbbbbb"), missing.map { it.label })

        val completeLegacy = task.copy(
            sourceRecordings = listOf(
                NoteAsrRecordingSource(firstId, 1L, 1, 96_000L),
                NoteAsrRecordingSource(secondId, 2L, 1, 96_000L),
            ),
            segments = segments,
        ).recordingGroups()
        assertEquals(listOf("录音 1", "录音 2"), completeLegacy.map { it.label })

        val partial = task.copy(
            sourceRecordings = listOf(NoteAsrRecordingSource(secondId, 2L, 1, 60 * 16_000L)),
            segments = segments,
        ).recordingGroups()
        assertEquals(listOf("录音 aaaaaaaa", "录音 bbbbbbbb"), partial.map { it.label })

        val partialRecord = task.copy(
            sourceRecordings = listOf(NoteAsrRecordingSource(secondId, 2L, 1, 60 * 16_000L)),
            segments = segments,
        )
        assertTrue(partialRecord.canPlaySegment(segments.first().copy(
            recordingOffsetSamples = 100_000L,
            samples = 1_000L,
        )))
    }

    @Test fun c17PlaybackRequiresTheExactLocalRecordingIdentityAndAValidSampleRange() {
        val store = store()
        val recordingId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val totalSamples = 120 * 16_000L
        val intent = store.createIntent(
            source.copy(recordings = 1, totalSamples = totalSamples),
            null,
            binding,
            "alice",
            destination,
            "auto",
        )
        store.update(intent.taskId) { record ->
            record.copy(sourceRecordingsComplete = true, sourceRecordings = listOf(NoteAsrRecordingSource(
                id = recordingId,
                createdAtMillis = 1_000L,
                recordingSegments = 2,
                samples = totalSamples,
            )))
        }
        val record = store.read(intent.taskId)
        val session = RecordingSession(
            id = recordingId,
            createdAtMillis = 1_000L,
            phase = RecordingPhase.Completed,
            chunks = listOf(
                RecordingChunk(segment = 1, index = 1, samples = 60 * 16_000L),
                RecordingChunk(segment = 2, index = 1, samples = 60 * 16_000L),
            ),
            noteId = record.noteId,
        )
        val validSegment = segment(0, recordingId, "Succeeded", "text").copy(
            recordingOffsetSamples = 60 * 16_000L,
            samples = 30 * 16_000L,
        )

        assertEquals(session, record.playbackSessionFor(recordingId, listOf(session)))
        assertTrue(record.canPlaySegment(validSegment))
        assertNull(record.playbackSessionFor(recordingId, listOf(session.copy(noteId = otherOwner))))
        assertNull(record.playbackSessionFor(recordingId, listOf(session.copy(
            chunks = listOf(
                RecordingChunk(segment = 1, index = 1, samples = totalSamples - 1),
                RecordingChunk(segment = 2, index = 1, samples = 0),
            ),
        ))))
        assertNull(record.playbackSessionFor(recordingId, listOf(session.copy(
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = totalSamples)),
        ))))
        assertNull(record.playbackSessionFor(recordingId, listOf(session.copy(createdAtMillis = 999L))))
        assertNull(record.playbackSessionFor(recordingId, listOf(session.copy(
            id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        ))))
        assertNull(record.playbackSessionFor(recordingId, listOf(session.copy(problem = RecordingProblem.Damaged))))
        assertNull(record.copy(sampleRate = 8_000).playbackSessionFor(recordingId, listOf(session)))
        assertFalse(record.canPlaySegment(validSegment.copy(recordingOffsetSamples = totalSamples)))
        assertFalse(record.canPlaySegment(validSegment.copy(recordingOffsetSamples = -1L)))
        assertFalse(record.canPlaySegment(validSegment.copy(samples = totalSamples + 1)))
    }

    @Test fun retrySelectionExcludesSucceededQueuedAndRunningChunks() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        store.importRemote(
            task(intent.taskId, "NeedsAttention", completedSegments = 1, completedSamples = 64_000, totalSegments = 5),
            binding, "alice", null,
        )
        val segments = listOf(
            segment(0, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Succeeded", "done"),
            segment(1, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Running", null),
            segment(2, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Queued", null),
            segment(3, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Failed", null),
            segment(4, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Unknown", null),
        )
        store.mergeSegments(intent.taskId, segments, expectedTotal = 5)
        val record = store.read(intent.taskId)
        assertFalse(record.isRetryEligible(segments[0]))
        assertFalse(record.isRetryEligible(segments[1]))
        assertFalse(record.isRetryEligible(segments[2]))
        assertTrue(record.isRetryEligible(segments[3]))
        assertTrue(record.isRetryEligible(segments[4]))
    }

    @Test fun retainedTaskFromAnotherOwnerServerIsVisibleWithoutUsingCurrentAccess() {
        val store = store()
        val record = store.createIntent(source.copy(title = "Alice private material"), null, binding, "alice", destination, "auto")
        store.importRemote(task(record.taskId, "Succeeded", completedSegments = 1), binding, "alice", null)
        store.mergeSegments(
            record.taskId,
            listOf(segment(0, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "Succeeded", "Alice private transcript")),
            expectedTotal = 3,
        )
        val wrong = NoteUploadTarget(BoundUploadSession("https://other.example", otherOwner), "bob")
        val retained = store.read(record.taskId)
        val status = retained.statusView(wrong)
        assertEquals(NoteAsrStatus.BindingUnavailable, status.status)
        val presentation = retained.listPresentation(wrong)
        assertEquals("原账号转写任务", presentation.title)
        assertFalse(presentation.showProgress)
        assertNull(retained.detailSourceTitle(wrong))
        val inaccessibleText = listOf(status.label, status.detail, presentation.title, presentation.subtitle).joinToString(" ")
        assertFalse(inaccessibleText.contains("Alice private material"))
        assertFalse(inaccessibleText.contains("Alice private transcript"))
        assertFalse(inaccessibleText.contains("https://pim.example"))
        assertFalse(inaccessibleText.contains("alice"))
        assertFalse(inaccessibleText.contains(destination.endpoint))
        assertTrue(status.detail.contains("本机"))
    }

    @Test fun damagedCheckpointIsNotSilentlyOverwrittenByRemoteImport() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        val file = File(temp.root, "note-asr-tasks/${intent.taskId}.json")
        file.writeText("broken")
        assertTrue(store.load().loadFailed)
        try {
            store.importRemote(task(intent.taskId, "Queued"), binding, "alice", null)
            fail("A damaged local task must not be replaced")
        } catch (_: Exception) { }
        assertEquals("broken", file.readText())
    }

    @Test fun aDifferentPendingTargetCreatesADifferentTaskInsteadOfRebindingConsent() {
        val store = store()
        val first = store.createIntent(source, null, binding, "alice", destination, "auto")
        val second = store.createIntent(
            source, null, binding, "alice", destination.copy(presetVersion = "2026-10-02"), "auto",
        )
        assertNotEquals(first.taskId, second.taskId)
        assertEquals("2026-10-01", store.read(first.taskId).destination?.presetVersion)
        assertEquals("2026-10-02", store.read(second.taskId).destination?.presetVersion)
    }

    @Test fun localRouteMayPersistNullDestinationButCloudRouteMayNotLoseConsent() {
        val store = store()
        val localTask = task(newNoteId(), "Queued").copy(
            destination = null,
            route = "local",
            executionMode = "realtime",
        )
        val imported = store.importRemote(localTask, binding, "alice", null)
        assertNull(imported.destination)
        assertEquals("local", imported.task?.route)
        store.update(localTask.taskId) { it.copy(localPhase = NoteAsrIntentPhase.Accepted) }
        assertEquals("local", store.read(localTask.taskId).task?.route)

        val cloudWithoutConsent = task(newNoteId(), "Queued").copy(
            destination = null,
            route = "cloud-asr",
            executionMode = "realtime",
        )
        try {
            store.importRemote(cloudWithoutConsent, binding, "alice", null)
            fail("Cloud tasks must not be imported without a frozen consent")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun preparedAndSubmittingIntentsAttachOneAuthoritativeRouteSnapshot() {
        listOf(NoteAsrIntentPhase.Prepared, NoteAsrIntentPhase.Submitting).forEach { phase ->
            val isolated = NoteAsrTaskStore.at(temp.newFolder(phase.name))
            val intent = isolated.createIntent(source, null, binding, "alice", destination, "auto")
            if (phase == NoteAsrIntentPhase.Submitting) {
                isolated.update(intent.taskId) { it.copy(localPhase = phase) }
            }
            val routeSnapshot = task(intent.taskId, "Queued").copy(
                route = "cloud-asr",
                executionMode = "realtime",
                routeConfigRevision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                routeConsentVersion = "consent-2026-11-01",
            )

            val attached = isolated.importRemote(routeSnapshot, binding, "alice", null)

            assertEquals(NoteAsrIntentPhase.Accepted, attached.localPhase)
            assertEquals("cloud-asr", attached.task?.route)
            assertEquals("realtime", attached.task?.executionMode)
            assertEquals(routeSnapshot.routeConfigRevision, attached.task?.routeConfigRevision)
            assertEquals(routeSnapshot.routeConsentVersion, attached.task?.routeConsentVersion)
        }
    }

    @Test fun authoritativeTaskLocksRouteAndAllowsOnlyOneLegacySnapshotBackfill() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        val legacy = task(intent.taskId, "Queued").copy(
            route = "cloud-asr",
            executionMode = "realtime",
        )
        store.importRemote(legacy, binding, "alice", null)

        val backfilled = legacy.copy(
            routeConfigRevision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            routeConsentVersion = "consent-2026-11-01",
        )
        store.importRemote(backfilled, binding, "alice", null)
        assertEquals(backfilled.routeConfigRevision, store.read(intent.taskId).task?.routeConfigRevision)

        try {
            store.importRemote(
                backfilled.copy(routeConfigRevision = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
                binding,
                "alice",
                null,
            )
            fail("An authoritative route config revision must not be rebound")
        } catch (_: IllegalArgumentException) { }
        try {
            store.importRemote(backfilled.copy(route = "cloud-multimodal"), binding, "alice", null)
            fail("An authoritative route must not be rebound")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun updateMayAttachTheFirstRouteSnapshotButThenLocksIt() {
        val store = store()
        val intent = store.createIntent(source, null, binding, "alice", destination, "auto")
        val routeSnapshot = task(intent.taskId, "Queued").copy(
            route = "cloud-asr",
            executionMode = "realtime",
            routeConfigRevision = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            routeConsentVersion = "consent-2026-11-01",
        )

        val attached = store.update(intent.taskId) { it.copy(task = routeSnapshot) }
        assertEquals(routeSnapshot.route, attached.task?.route)
        try {
            store.update(intent.taskId) {
                it.copy(task = routeSnapshot.copy(routeConsentVersion = "consent-2026-12-01"))
            }
            fail("An attached route consent snapshot must not be rebound")
        } catch (_: IllegalArgumentException) { }
    }

    private fun target() = NoteUploadTarget(binding, "alice")

    private fun task(
        id: String,
        phase: String,
        completedSegments: Int = 0,
        completedSamples: Long = 0,
        totalSegments: Int = 3,
        revision: String = "88888888-8888-4888-8888-888888888888",
    ) = NoteAsrTaskDto(
        backgroundProcessingAvailable = true,
        completedSamples = completedSamples,
        completedSegments = completedSegments,
        createdAt = "2026-10-29T00:00:00Z",
        destination = destination,
        failedSegments = if (phase == "NeedsAttention") 1 else 0,
        inputSha256 = "a".repeat(64),
        isCanonicalInitial = false,
        language = "auto",
        manifestSha256 = "b".repeat(64),
        noteId = source.noteId,
        phase = phase,
        revision = revision,
        sampleRate = 16_000,
        stopRequested = phase == "Stopped",
        taskId = id,
        totalSamples = 192_000,
        totalSegments = totalSegments,
        updatedAt = "2026-10-29T00:01:00Z",
        versionId = source.versionId,
    )

    private fun segment(
        index: Int,
        recordingId: String,
        status: String,
        transcript: String?,
        timeline: Long = index * 60 * 16_000L,
    ) = NoteAsrSegmentDto(
        attempts = listOf(NoteAsrAttemptDto(requestId = "99999999-9999-4999-8999-999999999999", status = status)),
        chunkIndex = index,
        index = index,
        recordingId = recordingId,
        recordingOffsetSamples = index * 60 * 16_000L,
        recordingSegment = 1,
        samples = 60 * 16_000L,
        sourceFileIndex = 0,
        sourceOffsetSamples = index * 60 * 16_000L,
        sourcePath = "recordings/$recordingId/s0001-c${index.toString().padStart(6, '0')}.wav",
        sourceSha256 = "c".repeat(64),
        status = status,
        timelineOffsetSamples = timeline,
        transcript = transcript,
    )
}
