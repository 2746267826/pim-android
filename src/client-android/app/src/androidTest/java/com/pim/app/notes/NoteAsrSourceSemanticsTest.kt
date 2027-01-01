package com.pim.app.notes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrSourceDto
import com.pim.core.contract.NoteAsrTaskDto
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteAsrSourceSemanticsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun sourceCardExposesOneMergedSemanticsNode() {
        val versionId = "source-semantics-version"
        compose.setContent {
            PimTheme {
                FixedSourceCard(
                    versionId = versionId,
                    source = NoteAsrSourceDto(
                        createdAt = "2026-10-29T00:00:00Z",
                        hasConflict = false,
                        isCurrent = false,
                        noteId = "source-semantics-note",
                        phase = "Uploaded",
                        recordings = 1,
                        sampleRate = 16_000,
                        title = "固定版本语义测试",
                        totalSamples = 16_000L * 121,
                        versionId = versionId,
                    ),
                )
            }
        }

        compose.onNodeWithTag("note-asr-source-$versionId").assertExists()
    }

    @Test
    fun unavailableSourceUsesASeparateSemanticsNode() {
        val versionId = "source-unavailable-version"
        compose.setContent {
            PimTheme {
                FixedSourceCard(versionId = versionId, source = null)
            }
        }

        compose.onNodeWithTag("note-asr-source-unavailable-$versionId").assertExists()
        compose.onNodeWithTag("note-asr-source-$versionId").assertDoesNotExist()
    }

    @Test
    fun taskListKeepsOneNoticeAndSourceAcrossAsyncHeaderChanges() {
        val versionId = "source-list-transition-version"
        var state by mutableStateOf(
            NoteAsrRepositoryState(
                syncing = true,
                newTaskAvailable = true,
            )
        )
        compose.setContent {
            PimTheme {
                NoteAsrTaskList(
                    state = state,
                    currentTarget = null,
                    initialVersionId = versionId,
                    onDismiss = {},
                    onRefresh = {},
                    onOpen = {},
                    onRefreshTask = {},
                )
            }
        }
        compose.onAllNodesWithTag("note-asr-after-upload-notice").assertCountEquals(1)
        compose.onAllNodesWithTag("note-asr-source-unavailable-$versionId").assertCountEquals(1)

        compose.runOnUiThread {
            state = state.copy(sources = listOf(source(versionId)))
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("note-asr-after-upload-notice").assertCountEquals(1)
        compose.onAllNodesWithTag("note-asr-source-$versionId").assertCountEquals(1)
        compose.onAllNodesWithTag("note-asr-source-unavailable-$versionId").assertCountEquals(0)

        compose.runOnUiThread {
            state = state.copy(
                syncing = false,
                sourceProblem = "QA transient source problem",
                message = "QA transient message",
            )
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("note-asr-after-upload-notice").assertCountEquals(1)
        compose.onAllNodesWithTag("note-asr-source-$versionId").assertCountEquals(1)
    }

    @Test
    fun transcriptSearchSelectsTheBoundTaskAndShowsTheMatchingSegmentExcerpt() {
        val noteId = "11111111-1111-4111-8111-111111111111"
        val binding = BoundUploadSession("https://pim.example", "22222222-2222-4222-8222-222222222222")
        val record = NoteAsrTaskRecord(
            taskId = "33333333-3333-4333-8333-333333333333",
            versionId = "44444444-4444-4444-8444-444444444444",
            noteId = noteId,
            sourceTitle = "搜索命中转写",
            totalSamples = 16_000,
            serverIdentity = binding.serverIdentity,
            ownerId = binding.ownerId,
            ownerName = "alice",
            expectedUserId = binding.ownerId,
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
                taskId = "33333333-3333-4333-8333-333333333333",
                totalSamples = 16_000,
                totalSegments = 1,
                updatedAt = "2026-12-01T00:00:01Z",
                versionId = "44444444-4444-4444-8444-444444444444",
            ),
            segments = listOf(
                NoteAsrSegmentDto(
                    attempts = emptyList(),
                    chunkIndex = 1,
                    index = 1,
                    recordingId = "55555555-5555-4555-8555-555555555555",
                    recordingOffsetSamples = 0,
                    recordingSegment = 1,
                    samples = 16_000,
                    sourceFileIndex = 0,
                    sourceOffsetSamples = 0,
                    sourcePath = "s0001-c000001.wav",
                    sourceSha256 = "source-sha256",
                    status = "Succeeded",
                    timelineOffsetSamples = 0,
                    transcript = "这一段包含合成转写词Q3。",
                ),
            ),
            segmentsComplete = true,
            createdAtMillis = 1_000,
            updatedAtMillis = 1_000,
        )
        compose.setContent {
            PimTheme {
                NoteAsrSurface(
                    state = NoteAsrRepositoryState(tasks = listOf(record)),
                    currentTarget = NoteUploadTarget(binding, "alice"),
                    initialVersionId = null,
                    searchTarget = NativeNoteSearchTarget(noteId, "合成转写词Q3", "transcript", 2),
                    onDismiss = {},
                    actions = NoteAsrActions(),
                )
            }
        }

        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("note-asr-search-target").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-asr-search-target").assertExists()
        compose.onNodeWithTag("note-asr-search-excerpt", useUnmergedTree = true)
            .assertTextContains("合成转写词Q3", substring = true)
        compose.onNodeWithTag("note-asr-detail-${record.taskId}").assertExists()
    }

    @Test
    fun fullyLoadedTaskOffersTranscriptAndOriginalRecordingExport() {
        var exportedTaskId: String? = null
        val binding = BoundUploadSession("https://pim.example", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val taskId = "33333333-3333-4333-8333-333333333333"
        val noteId = "11111111-1111-4111-8111-111111111111"
        val versionId = "44444444-4444-4444-8444-444444444444"
        val record = NoteAsrTaskRecord(
            taskId = taskId,
            versionId = versionId,
            noteId = noteId,
            sourceTitle = "导出入口测试",
            totalSamples = 16_000,
            serverIdentity = binding.serverIdentity,
            ownerId = binding.ownerId,
            ownerName = "alice",
            expectedUserId = binding.ownerId,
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
            segments = listOf(
                NoteAsrSegmentDto(
                    attempts = emptyList(),
                    chunkIndex = 0,
                    index = 0,
                    recordingId = "55555555-5555-4555-8555-555555555555",
                    recordingOffsetSamples = 0,
                    recordingSegment = 1,
                    samples = 16_000,
                    sourceFileIndex = 0,
                    sourceOffsetSamples = 0,
                    sourcePath = "recordings/55555555-5555-4555-8555-555555555555/s0001-c000001.wav",
                    sourceSha256 = "source-sha256",
                    status = "Succeeded",
                    timelineOffsetSamples = 0,
                    transcript = "导出入口转写",
                ),
            ),
            segmentsComplete = true,
            createdAtMillis = 1_000,
            updatedAtMillis = 1_000,
        )
        compose.setContent {
            PimTheme {
                NoteAsrSurface(
                    state = NoteAsrRepositoryState(tasks = listOf(record)),
                    currentTarget = NoteUploadTarget(binding, "alice"),
                    initialVersionId = null,
                    initialTaskId = taskId,
                    onDismiss = {},
                    actions = NoteAsrActions(exportTask = { exportedTaskId = it }),
                )
            }
        }

        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("note-asr-export-task-$taskId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-asr-export-task-$taskId").assertExists().assertIsEnabled().performClick()
        assertEquals(taskId, exportedTaskId)
    }

    private fun source(versionId: String) = NoteAsrSourceDto(
        createdAt = "2026-10-29T00:00:00Z",
        hasConflict = false,
        isCurrent = false,
        noteId = "source-list-note",
        phase = "Uploaded",
        recordings = 1,
        sampleRate = 16_000,
        title = "固定版本列表过渡测试",
        totalSamples = 16_000L * 121,
        versionId = versionId,
    )
}
