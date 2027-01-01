package com.pim.app.notes

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.NoteAsrAttemptDto
import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.contract.NoteAsrRouteConsent
import com.pim.core.contract.NoteAsrRouteConfigDto
import com.pim.core.contract.NoteAsrTranscriptSentenceDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteAsrTranscriptUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val noteId = "11111111-1111-4111-8111-111111111111"
    private val recordingId = "22222222-2222-4222-8222-222222222222"
    private val taskId = "33333333-3333-4333-8333-333333333333"

    @Test
    fun clickingTranscriptRequestsPlaybackAtTheSegmentRecordingOffset() {
        var playedSession: RecordingSession? = null
        var playedOffset: Long? = null
        val session = session()

        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record(),
                    segment = segment("课堂文字"),
                    session = session,
                    canPlayFromSegment = true,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { selected, offset ->
                        playedSession = selected
                        playedOffset = offset
                    },
                )
            }
        }

        compose.onNodeWithTag("note-asr-segment-transcript-$taskId-0")
            .assertExists().assertHasClickAction().performClick()
        assertEquals(session.id, playedSession?.id)
        assertEquals(16_000L, playedOffset)
    }

    @Test
    fun emptyTranscriptKeepsBothTimesAndOffersOriginalAudioPreview() {
        var previewed = false
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record(),
                    segment = segment(null),
                    session = session(),
                    canPlayFromSegment = true,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, _ -> previewed = true },
                )
            }
        }

        compose.onNodeWithText("未识别到文字").assertExists()
        compose.onNodeWithText("录音内 00:00:01 · 全篇 00:00:05").assertExists()
        compose.onNodeWithTag("note-asr-audio-preview-$taskId-0")
            .assertExists().assertIsEnabled().performClick()
        assertEquals(true, previewed)
    }

    @Test
    fun failedSegmentOffersItsOwnRecoveryAction() {
        var retrySelected = false
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record().copy(task = task()),
                    segment = segment(null).copy(status = "Failed"),
                    session = null,
                    canPlayFromSegment = false,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = { retrySelected = true },
                    onPlayFromSegment = { _, _ -> },
                )
            }
        }

        compose.onNodeWithTag("note-asr-retry-segment-$taskId-0")
            .assertExists().assertIsEnabled().performClick()
        assertEquals(true, retrySelected)
    }

    @Test
    fun pendingTranscriptShowsBothCandidatesAndExplicitAdoptionChoices() {
        val choices = mutableListOf<Triple<String, String, String>>()
        val displayedRecord = record().copy(task = task())
        val displayedSegment = segment("当前手改文字").copy(
            pendingTranscript = "服务器的新转写",
            transcriptManuallyModified = true,
            transcriptResultIdentity = "receipt-identity",
        )
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = displayedRecord,
                    segment = displayedSegment,
                    session = null,
                    canPlayFromSegment = false,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, _ -> },
                    onResolveTranscriptResult = { choice, revision, resultIdentity ->
                        choices += Triple(choice, revision, resultIdentity)
                    },
                )
            }
        }

        compose.onNodeWithTag("note-asr-pending-transcript-$taskId-0").assertExists()
        compose.onNode(
            hasText("当前手改文字") and
                hasAnyAncestor(hasTestTag("note-asr-pending-transcript-$taskId-0")),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNode(
            hasText("服务器的新转写") and
                hasAnyAncestor(hasTestTag("note-asr-pending-transcript-$taskId-0")),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNodeWithTag("note-asr-keep-current-transcript-$taskId-0").performClick()
        compose.onNodeWithTag("note-asr-adopt-new-transcript-$taskId-0").performClick()

        val displayedRevision = checkNotNull(displayedRecord.task).revision
        val displayedIdentity = displayedSegment.transcriptCandidateIdentity()
        assertEquals(
            listOf(
                Triple("current", displayedRevision, displayedIdentity),
                Triple("new", displayedRevision, displayedIdentity),
            ),
            choices,
        )
    }

    @Test
    fun unknownTranscriptChoiceOffersRefreshAndSameChoiceReplayOnly() {
        val record = record().copy(pendingTranscriptResult = NoteAsrTranscriptResultIntent(
            segmentIndex = 0,
            operationId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = "88888888-8888-4888-8888-888888888888",
            resultIdentity = "a".repeat(64),
            choice = "new",
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1_001L,
        ))
        var refreshed = false
        var replayed = false
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record,
                    segment = segment("当前文字").copy(pendingTranscript = "新文字"),
                    session = null,
                    canPlayFromSegment = false,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, _ -> },
                    onResolveTranscriptResult = { _, _, _ ->
                        error("unknown choice must not permit another choice")
                    },
                    onRefreshTask = { refreshed = true },
                    onReplayTranscriptResult = { replayed = true },
                )
            }
        }

        compose.onNodeWithTag("note-asr-replay-result-choice-$taskId-0").performClick()
        compose.onNodeWithTag("note-asr-refresh-result-choice-$taskId-0").performClick()

        assertEquals(true, replayed)
        assertEquals(true, refreshed)
        compose.onNodeWithTag("note-asr-keep-current-transcript-$taskId-0").assertDoesNotExist()
        compose.onNodeWithTag("note-asr-adopt-new-transcript-$taskId-0").assertDoesNotExist()
    }

    @Test
    fun unresolvedRetranscriptionStillAllowsNoContentDispositionAndRetryIdReplay() {
        val pending = NoteAsrRetranscriptionIntent(
            taskId = taskId,
            segmentIndex = 0,
            retryId = "77777777-7777-4777-8777-777777777777",
            expectedRevision = "88888888-8888-4888-8888-888888888888",
            destination = null,
            route = NoteAsrRouteConsent(
                batchScopeConfirmed = false,
                configRevision = "99999999-9999-4999-8999-999999999999",
                confirmed = true,
                consentVersion = "consent-v1",
                executionMode = "realtime",
                route = "local",
            ),
            phase = NoteAsrIntentPhase.VerificationPending,
            createdAtMillis = 1L,
        )
        var markedNoContent = false
        var replayed = false
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record().copy(task = task(), pendingRetranscriptions = listOf(pending)),
                    segment = segment("当前人工文字").copy(status = "Retranscribing"),
                    session = null,
                    canPlayFromSegment = false,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, _ -> },
                    onMarkNoContent = { markedNoContent = true },
                    onReplayRetranscription = { replayed = true },
                )
            }
        }

        compose.onNodeWithTag("note-asr-replay-retranscription-$taskId-0")
            .assertExists().assertIsEnabled().performClick()
        compose.onNodeWithTag("note-asr-segment-actions-$taskId-0").performClick()
        compose.onNodeWithTag("note-asr-no-content-segment-$taskId-0")
            .assertIsEnabled().performClick()
        compose.onNodeWithText("确认标记").performClick()

        assertEquals(true, replayed)
        assertEquals(true, markedNoContent)
    }

    @Test
    fun noContentDispositionKeepsLateCandidateVisibleWithoutAllowingAdoption() {
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record().copy(task = task()),
                    segment = segment("用户手改文字").copy(
                        status = "NoContent",
                        noContentMarked = true,
                        pendingTranscript = "迟到的候选文字",
                        transcriptManuallyModified = true,
                    ),
                    session = null,
                    canPlayFromSegment = false,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, _ -> },
                    onResolveTranscriptResult = { _, _, _ -> error("no-content segments cannot adopt a late candidate") },
                )
            }
        }

        compose.onNodeWithTag("note-asr-segment-no-content-$taskId-0").assertExists()
        compose.onNodeWithTag("note-asr-pending-transcript-$taskId-0").assertExists()
        compose.onNode(
            hasText("迟到的候选文字") and
                hasAnyAncestor(hasTestTag("note-asr-pending-transcript-$taskId-0")),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNodeWithTag("note-asr-keep-current-transcript-$taskId-0").assertDoesNotExist()
        compose.onNodeWithTag("note-asr-adopt-new-transcript-$taskId-0").assertDoesNotExist()
    }

    @Test
    fun unknownRetranscriptionShowsChildTaskIdRefreshAndNoDuplicateAction() {
        val retryId = "77777777-7777-4777-8777-777777777777"
        var refreshed = false
        val routeConfig = NoteAsrRouteConfigDto(
            cloudConfigured = false,
            consentVersion = "consent-v1",
            defaultRoute = "local",
            localModelId = "local-asr",
            localModelRevision = "local-revision",
            revision = "99999999-9999-4999-8999-999999999999",
            updatedAt = "2026-12-30T00:00:00Z",
        )
        val record = record().copy(
            task = task(),
            pendingRetranscriptions = listOf(NoteAsrRetranscriptionIntent(
                taskId = taskId,
                segmentIndex = 0,
                retryId = retryId,
                expectedRevision = "88888888-8888-4888-8888-888888888888",
                destination = null,
                route = NoteAsrRouteConsent(
                    batchScopeConfirmed = false,
                    configRevision = "99999999-9999-4999-8999-999999999999",
                    confirmed = true,
                    consentVersion = "consent-v1",
                    executionMode = "realtime",
                    route = "local",
                ),
                phase = NoteAsrIntentPhase.VerificationPending,
                createdAtMillis = 1_001L,
            )),
        )
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record,
                    segment = segment("保留的原文").copy(
                        status = "Succeeded",
                        retranscriptionTaskId = retryId,
                    ),
                    session = null,
                    canPlayFromSegment = false,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, _ -> },
                    retranscriptionTargets = listOf(NoteAsrRetranscriptionTarget(
                        key = "local:local-asr:local-revision",
                        label = "本机模型",
                        model = "local-asr",
                        route = "local",
                        destination = null,
                    )),
                    routeConfig = routeConfig,
                    onRefreshTask = { refreshed = true },
                )
            }
        }

        compose.onNodeWithTag("note-asr-retranscription-task-id-$taskId-0").assertExists()
        compose.onNodeWithTag("note-asr-refresh-retranscription-$taskId-0").performClick()
        compose.onNodeWithTag("note-asr-segment-actions-$taskId-0").performClick()
        compose.onNodeWithTag("note-asr-retranscribe-segment-$taskId-0").assertDoesNotExist()

        assertEquals(true, refreshed)
    }

    @Test
    fun retranscriptionDialogDefaultsToTheSegmentAdoptedTargetAndExecutionMode() {
        val destination = NoteAsrDestinationDto(
            backgroundProcessingAvailable = true,
            displayName = "已采用的多模态服务",
            endpoint = "https://asr.example/v1/transcriptions",
            languages = listOf("auto"),
            model = "mimo-v2.6-flash",
            modelId = "77777777-7777-4777-8777-777777777777",
            modelRevision = "88888888-8888-4888-8888-888888888888",
            presetId = "mimo-multimodal",
            presetVersion = "1",
        )
        val routeConfig = NoteAsrRouteConfigDto(
            cloudConfigured = true,
            consentVersion = "consent-v2",
            defaultRoute = "cloud-asr",
            effectiveCloudRoute = "cloud-asr",
            localModelId = "local-model",
            localModelRevision = "local-revision",
            revision = "99999999-9999-4999-8999-999999999999",
            updatedAt = "2026-12-30T00:00:00Z",
        )
        val segment = segment("保留的原文").copy(
            status = "Succeeded",
            adoptedDestination = destination.asAsrConsent(),
            adoptedExecutionMode = "batch",
            adoptedRoute = "cloud-multimodal",
        )
        val cloudTargetKey = destination.modelId + ":" + destination.modelRevision + ":" + destination.presetVersion
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record().copy(task = task()),
                    segment = segment,
                    session = null,
                    canPlayFromSegment = false,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, _ -> },
                    retranscriptionTargets = configuredRetranscriptionTargets(routeConfig, listOf(destination)),
                    routeConfig = routeConfig,
                )
            }
        }

        compose.onNodeWithTag("note-asr-segment-actions-$taskId-0").performClick()
        compose.onNodeWithTag("note-asr-retranscribe-segment-$taskId-0").performClick()
        compose.onNodeWithTag("note-asr-retranscription-target-$taskId-0-$cloudTargetKey")
            .assertIsSelected()
        compose.onNodeWithTag("note-asr-retranscription-mode-$taskId-0-batch").assertIsSelected()
    }

    @Test
    fun legalSentenceGapsKeepSentencePlaybackAndOverlapsFallBackToFullText() {
        var playedOffset: Long? = null
        val gapSentences = listOf(
            NoteAsrTranscriptSentenceDto(
                id = "sentence-a", ordinal = 0, startSeconds = 1.5, endSeconds = 2.0, text = "你好",
                sourceRequestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", timestampEstimated = true,
            ),
            NoteAsrTranscriptSentenceDto(
                id = "sentence-b", ordinal = 1, startSeconds = 2.5, endSeconds = 3.5, text = "世界",
            ),
        )
        val gapSegment = segment("你好世界").copy(
            recordingOffsetSamples = 0L,
            samples = 4 * 16_000L,
            sourceOffsetSamples = 0L,
            timelineOffsetSamples = 0L,
            sentences = gapSentences,
            sentenceTimelineHasGaps = true,
        )
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record().copy(task = task()),
                    segment = gapSegment,
                    session = session(),
                    canPlayFromSegment = true,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, offset -> playedOffset = offset },
                )
            }
        }
        compose.onNodeWithTag("note-asr-sentence-$taskId-0-0").assertExists()
        val estimatedTiming = compose.onNodeWithTag("note-asr-sentence-timing-$taskId-0-0")
            .assertExists().fetchSemanticsNode().config[SemanticsProperties.Text]
            .joinToString(separator = "") { it.text }
        assertTrue("Estimated sentence time should display the approximation marker",
            estimatedTiming.contains("≈"))
        val nonEstimatedTimingTag = "note-asr-sentence-timing-$taskId-0-1"
        compose.onNodeWithTag(nonEstimatedTimingTag).assertExists()
            .assertTextContains("录音内", substring = true)
        compose.onNode(
            hasTestTag(nonEstimatedTimingTag) and hasText("≈", substring = true),
            useUnmergedTree = true,
        ).assertDoesNotExist()
        compose.onNodeWithTag("note-asr-sentence-$taskId-0-1").assertExists().performClick()
        compose.onNodeWithTag("note-asr-segment-timeline-fallback-$taskId-0").assertDoesNotExist()
        assertEquals(40_000L, playedOffset)
    }

    @Test
    fun overlappingSentenceIntervalsShowFullSegmentTextAndPlayFromSegmentStart() {
        var playedOffset: Long? = null
        val sentences = listOf(
            NoteAsrTranscriptSentenceDto(
                id = "sentence-a", ordinal = 0, startSeconds = 1.5, endSeconds = 2.8, text = "你好",
            ),
            NoteAsrTranscriptSentenceDto(
                id = "sentence-b", ordinal = 1, startSeconds = 2.5, endSeconds = 3.5, text = "世界",
            ),
        )
        val overlappingSegment = segment("你好世界").copy(
            samples = 3 * 16_000L,
            sentences = sentences,
            sentenceTimelineHasOverlaps = false,
        )
        compose.setContent {
            PimTheme {
                TranscriptSegmentRow(
                    record = record().copy(task = task()),
                    segment = overlappingSegment,
                    session = session(),
                    canPlayFromSegment = true,
                    selecting = false,
                    selected = false,
                    enabled = true,
                    onSelection = {},
                    onRetryThisSegment = {},
                    onPlayFromSegment = { _, offset -> playedOffset = offset },
                )
            }
        }

        compose.onNodeWithTag("note-asr-segment-timeline-fallback-$taskId-0").assertExists()
        compose.onNodeWithTag("note-asr-sentence-$taskId-0-0").assertDoesNotExist()
        compose.onNodeWithTag("note-asr-segment-transcript-$taskId-0")
            .assertHasClickAction().performClick()
        compose.onNodeWithText("你好世界").assertExists()
        assertEquals(16_000L, playedOffset)
    }

    private fun record() = NoteAsrTaskRecord(
        taskId = taskId,
        versionId = "44444444-4444-4444-8444-444444444444",
        noteId = noteId,
        sourceTitle = "课堂记录",
        sourceRecordings = listOf(
            NoteAsrRecordingSource(
                id = recordingId,
                createdAtMillis = 1_000L,
                recordingSegments = 1,
                samples = 64_000L,
            ),
        ),
        totalSamples = 64_000L,
        serverIdentity = "https://pim.example",
        ownerId = "55555555-5555-4555-8555-555555555555",
        ownerName = "alice",
        expectedUserId = "55555555-5555-4555-8555-555555555555",
        destination = null,
        localPhase = NoteAsrIntentPhase.Accepted,
        createdAtMillis = 1_000L,
        updatedAtMillis = 1_000L,
    )

    private fun session() = RecordingSession(
        id = recordingId,
        createdAtMillis = 1_000L,
        phase = RecordingPhase.Completed,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 64_000L)),
        noteId = noteId,
    )

    private fun segment(transcript: String?) = NoteAsrSegmentDto(
        attempts = listOf(NoteAsrAttemptDto(requestId = "66666666-6666-4666-8666-666666666666", status = "Succeeded")),
        chunkIndex = 0,
        index = 0,
        recordingId = recordingId,
        recordingOffsetSamples = 16_000L,
        recordingSegment = 1,
        samples = 16_000L,
        sourceFileIndex = 0,
        sourceOffsetSamples = 16_000L,
        sourcePath = "recordings/$recordingId/s0001-c000001.wav",
        sourceSha256 = "c".repeat(64),
        status = "Succeeded",
        timelineOffsetSamples = 80_000L,
        transcript = transcript,
    )

    private fun task() = NoteAsrTaskDto(
        completedSamples = 0,
        completedSegments = 0,
        createdAt = "2026-12-20T00:00:00Z",
        failedSegments = 1,
        inputSha256 = "a".repeat(64),
        isCanonicalInitial = false,
        language = "auto",
        manifestSha256 = "b".repeat(64),
        noteId = noteId,
        phase = "NeedsAttention",
        revision = "revision-1",
        sampleRate = 16_000,
        stopRequested = false,
        taskId = taskId,
        totalSamples = 64_000,
        totalSegments = 1,
        updatedAt = "2026-12-20T00:00:00Z",
        versionId = "44444444-4444-4444-8444-444444444444",
    )
}
