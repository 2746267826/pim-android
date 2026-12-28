package com.pim.app.notes

import android.content.Context
import android.text.format.Formatter
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPermissions
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPlaybackState
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingStorageNotice
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteInterruptedRecordingUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lowStorageNoticeShowsActualAvailableSpaceAndOpensStorageManagement() {
        val document = NoteDocument.create().withTitle("空间不足")
        val available = 12L * 1024 * 1024
        val required = 64L * 1024 * 1024
        var opened = false
        compose.setContent {
            PimTheme {
                NativeNotesScreen(
                    state = NotesState(
                        loaded = true,
                        entries = listOf(NoteEntry(document.id, document.title)),
                        documents = mapOf(document.id to document),
                        savedRevisions = mapOf(document.id to document.revision),
                    ),
                    selectedId = document.id,
                    recording = RecordingState(),
                    busy = false,
                    message = null,
                    playback = RecordingPlaybackState(),
                    recordingPermissions = RecordingPermissions(),
                    materials = NoteMaterialsState(loaded = true),
                    onCreate = {},
                    onOpen = {},
                    readDocument = { document },
                    onProblem = {},
                    onChange = { _, _ -> },
                    onRetry = {},
                    photoFile = { _, _ -> error("No photo") },
                    bodyPhotoLoader = testPimBodyPhotoSource(),
                    onInsertPhoto = { _, _, _ -> },
                    onRecord = {},
                    onPauseResume = {},
                    onFinish = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onExport = {},
                    onRetryMaterial = {},
                    onExportMaterial = {},
                    storageNotice = RecordingStorageNotice(available, required),
                    onOpenStorageManagement = { opened = true },
                )
            }
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        compose.onNodeWithTag("recording-storage-too-low")
            .assertTextContains(
                "本机可用空间 ${Formatter.formatShortFileSize(context, available)}",
                substring = true,
            )
            .assertTextContains(
                "录音至少需要 ${Formatter.formatShortFileSize(context, required)}",
                substring = true,
            )
        compose.onNodeWithTag("recording-manage-storage").performClick()
        assertEquals(true, opened)
    }

    @Test fun noteScreenProvidesAnExplicitContinueEntryThatKeepsTheSessionIdentity() {
        val document = NoteDocument.create().withTitle("访谈原稿")
        val session = interrupted(document.id)
        var continued: RecordingSession? = null
        compose.setContent {
            PimTheme {
                NativeNotesScreen(
                    state = NotesState(
                        loaded = true,
                        entries = listOf(NoteEntry(document.id, document.title)),
                        documents = mapOf(document.id to document),
                        savedRevisions = mapOf(document.id to document.revision),
                    ),
                    selectedId = document.id,
                    recording = RecordingState(session = session),
                    busy = false,
                    message = null,
                    playback = RecordingPlaybackState(),
                    recordingPermissions = RecordingPermissions(),
                    materials = NoteMaterialsState(loaded = true),
                    onCreate = {},
                    onOpen = {},
                    readDocument = { document },
                    onProblem = {},
                    onChange = { _, _ -> },
                    onRetry = {},
                    photoFile = { _, _ -> error("No photo") },
                    bodyPhotoLoader = testPimBodyPhotoSource(),
                    onInsertPhoto = { _, _, _ -> },
                    onRecord = {},
                    onPauseResume = {},
                    onFinish = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onExport = {},
                    onRetryMaterial = {},
                    onExportMaterial = {},
                    onContinueRecording = { continued = it },
                )
            }
        }

        compose.onNodeWithTag("note-interrupted-recording").assertIsDisplayed()
        compose.onNodeWithTag("note-continue-interrupted-recording-alert")
            .assertIsDisplayed()
            .performClick()
        compose.waitUntil(5_000) { continued != null }
        assertEquals(session.id, continued?.id)
        assertEquals(document.id, continued?.noteId)
    }

    @Test fun recordingsSheetHidesContinueForDamagedAudioAndShowsItForRecoverableInterruption() {
        val noteId = "00000000-0000-4000-8000-000000000012"
        val recoverable = interrupted(noteId, id = "00000000-0000-4000-8000-000000000013")
        val damaged = interrupted(noteId, id = "00000000-0000-4000-8000-000000000014")
            .copy(problem = RecordingProblem.Damaged)
        var continued: RecordingSession? = null
        compose.setContent {
            PimTheme {
                NoteRecordingsSheet(
                    sessions = listOf(recoverable, damaged),
                    recording = RecordingState(),
                    playback = RecordingPlaybackState(),
                    onDismiss = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onPauseResume = {},
                    onStop = {},
                    onContinueInterrupted = { continued = it },
                )
            }
        }

        compose.onNodeWithTag("note-continue-interrupted-recording-sheet")
            .assertIsDisplayed()
            .assertTextContains("内部第 2 段", substring = true)
            .performClick()
        assertEquals(recoverable.id, continued?.id)
        compose.onAllNodesWithTag("note-continue-interrupted-recording-sheet").assertCountEquals(1)
        compose.onNodeWithTag("note-continue-interrupted-recording-label", useUnmergedTree = true)
            .assertTextContains("继续本次录音", substring = true)
        compose.onNodeWithText("仍归为录音 1", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("note-recording-status-${recoverable.id}")
            .assertTextContains("录音已中断，可继续本次录音", substring = true)
        compose.onNodeWithTag("note-recordings-sheet")
            .performScrollToNode(hasTestTag("note-recording-status-${damaged.id}"))
        compose.onNodeWithTag("note-recording-status-${damaged.id}")
            .assertTextEquals("录音无法继续，原始材料仍保留在本机")
    }

    @Test fun zeroSampleManualStopIsNotShownAsInterruptedOrContinuable() {
        val document = NoteDocument.create().withTitle("零样本停止")
        val noteId = document.id
        val empty = RecordingSession(
            id = "00000000-0000-4000-8000-000000000016",
            createdAtMillis = 1,
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Empty,
            noteId = noteId,
        )
        compose.setContent {
            PimTheme {
                NativeNotesScreen(
                    state = NotesState(
                        loaded = true,
                        entries = listOf(NoteEntry(noteId, document.title)),
                        documents = mapOf(noteId to document),
                        savedRevisions = mapOf(noteId to document.revision),
                    ),
                    selectedId = noteId,
                    recording = RecordingState(
                        session = empty,
                        archives = listOf(
                            com.pim.app.recording.RecordingArchive(empty.id, empty),
                        ),
                    ),
                    busy = false,
                    message = null,
                    playback = RecordingPlaybackState(),
                    recordingPermissions = RecordingPermissions(),
                    materials = NoteMaterialsState(loaded = true),
                    onCreate = {},
                    onOpen = {},
                    readDocument = { document },
                    onProblem = {},
                    onChange = { _, _ -> },
                    onRetry = {},
                    photoFile = { _, _ -> error("No photo") },
                    bodyPhotoLoader = testPimBodyPhotoSource(),
                    onInsertPhoto = { _, _, _ -> },
                    onRecord = {},
                    onPauseResume = {},
                    onFinish = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onExport = {},
                    onRetryMaterial = {},
                    onExportMaterial = {},
                    onContinueRecording = { error("An empty stop must not continue") },
                )
            }
        }

        compose.onNodeWithTag("note-interrupted-recording").assertDoesNotExist()
        compose.onNodeWithTag("note-continue-interrupted-recording-alert").assertDoesNotExist()
        compose.onNodeWithTag("note-unrecoverable-recording").assertDoesNotExist()
    }

    @Test fun recordingsSheetShowsEmptyManualStopWithoutContinueEntry() {
        val noteId = "00000000-0000-4000-8000-000000000017"
        val empty = RecordingSession(
            id = "00000000-0000-4000-8000-000000000018",
            createdAtMillis = 1,
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Empty,
            noteId = noteId,
        )
        compose.setContent {
            PimTheme {
                NoteRecordingsSheet(
                    sessions = listOf(empty),
                    recording = RecordingState(session = empty),
                    playback = RecordingPlaybackState(),
                    onDismiss = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onPauseResume = {},
                    onStop = {},
                    onContinueInterrupted = { error("An empty stop must not continue") },
                )
            }
        }

        compose.onNodeWithTag("note-recording-status-${empty.id}")
            .assertTextEquals("没有采集到有效音频，未保存为录音")
        compose.onNodeWithTag("note-continue-interrupted-recording-sheet").assertDoesNotExist()
        compose.onNodeWithText("录音无法继续，原始材料仍保留在本机").assertDoesNotExist()
    }

    @Test fun recordingsSheetKeepsOneUserNumberWhenAutomaticResumeAddsInternalSegments() {
        val noteId = "00000000-0000-4000-8000-000000000022"
        val continued = RecordingSession(
            id = "00000000-0000-4000-8000-000000000023",
            createdAtMillis = 1,
            phase = RecordingPhase.Recording,
            currentSegment = 2,
            chunks = listOf(RecordingChunk(1, 1, 16_000), RecordingChunk(2, 1, 8_000)),
            noteId = noteId,
        )
        compose.setContent {
            PimTheme {
                NoteRecordingsSheet(
                    sessions = listOf(continued),
                    recording = RecordingState(session = continued, autoResumed = true),
                    playback = RecordingPlaybackState(),
                    onDismiss = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onPauseResume = {},
                    onStop = {},
                )
            }
        }

        compose.onNodeWithText("录音 1", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("录音 2", substring = true).assertCountEquals(0)
        compose.onNodeWithTag("note-recording-auto-resumed").assertIsDisplayed()
            .assertTextContains("已自动续接，正在录音", substring = true)
        compose.onNodeWithTag("note-recordings-sheet")
            .performScrollToNode(hasTestTag("c16-playback-player-${continued.id}"))
        compose.onNodeWithTag("c16-playback-player-${continued.id}").assertIsDisplayed()
        compose.onAllNodesWithText("内部第 1 段", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("内部第 2 段", substring = true).assertCountEquals(0)
    }

    @Test fun recordingsSheetListsStoppedRecordingsAsSeparateUserNumbersWithIndependentDurations() {
        val noteId = "00000000-0000-4000-8000-000000000042"
        val first = RecordingSession(
            id = "00000000-0000-4000-8000-000000000043",
            createdAtMillis = 1,
            phase = RecordingPhase.Completed,
            chunks = listOf(RecordingChunk(1, 1, 16_000)),
            noteId = noteId,
        )
        val second = RecordingSession(
            id = "00000000-0000-4000-8000-000000000044",
            createdAtMillis = 2,
            phase = RecordingPhase.Completed,
            chunks = listOf(RecordingChunk(1, 1, 32_000)),
            noteId = noteId,
        )
        compose.setContent {
            PimTheme {
                NoteRecordingsSheet(
                    sessions = listOf(second, first),
                    recording = RecordingState(session = second),
                    playback = RecordingPlaybackState(),
                    onDismiss = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onPauseResume = {},
                    onStop = {},
                )
            }
        }

        compose.onNodeWithText("录音 1 · 00:00:01").assertIsDisplayed()
        compose.onNodeWithTag("note-recording-status-${first.id}").assertTextEquals("已保存本机")
        compose.onNodeWithTag("note-recordings-sheet")
            .performScrollToNode(hasText("录音 2 · 00:00:02", substring = true))
        compose.onNodeWithText("录音 2 · 00:00:02").assertIsDisplayed()
        compose.onNodeWithTag("note-recording-status-${second.id}").assertTextEquals("已保存本机")
    }

    @Test fun recordingsSheetDistinguishesRecordingAndPausedStates() {
        val noteId = "00000000-0000-4000-8000-000000000032"
        val recording = RecordingSession(
            id = "00000000-0000-4000-8000-000000000033",
            createdAtMillis = 1,
            chunks = listOf(RecordingChunk(1, 1, 16_000)),
            noteId = noteId,
        )
        val paused = recording.copy(id = "00000000-0000-4000-8000-000000000034", phase = RecordingPhase.Paused)
        compose.setContent {
            PimTheme {
                NoteRecordingsSheet(
                    sessions = listOf(recording, paused),
                    recording = RecordingState(session = paused),
                    playback = RecordingPlaybackState(),
                    onDismiss = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onPauseResume = {},
                    onStop = {},
                )
            }
        }

        compose.onNodeWithTag("note-recording-status-${recording.id}").assertTextEquals("录音中")
        compose.onNodeWithTag("note-recordings-sheet")
            .performScrollToNode(hasTestTag("note-recording-status-${paused.id}"))
        compose.onNodeWithTag("note-recording-status-${paused.id}")
            .assertTextEquals("已暂停，暂停时间不计入时长")
    }

    @Test fun completionSheetReportsSkippedFailedRecordingsAndRetainedMaterials() {
        compose.setContent {
            PimTheme {
                NoteCompletionSheet(
                    version = null,
                    onDismiss = {},
                    skippedRecordings = 2,
                    unattributableArchives = 1,
                    onMaterials = {},
                    onLibrary = {},
                )
            }
        }

        compose.onNodeWithTag("note-completion-skipped-recordings")
            .assertIsDisplayed()
            .assertTextContains("2 条录音未纳入本版", substring = true)
            .assertTextContains("1 个损坏会话无法确定归属", substring = true)
        compose.onNodeWithText("原始文件、时长和失败状态仍保留在本机", substring = true)
            .assertIsDisplayed()
    }

    private fun interrupted(noteId: String, id: String = "00000000-0000-4000-8000-000000000010") = RecordingSession(
        id = id,
        createdAtMillis = 1,
        phase = RecordingPhase.Interrupted,
        chunks = listOf(RecordingChunk(1, 1, 16_000)),
        problem = RecordingProblem.Input,
        noteId = noteId,
    )
}
