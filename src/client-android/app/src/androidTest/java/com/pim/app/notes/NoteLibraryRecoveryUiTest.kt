package com.pim.app.notes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import com.pim.core.contract.NoteProcessingTaskKind
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteLibraryRecoveryUiTest {
    @get:Rule val compose = createComposeRule()

    private val note = NoteDocument.create().withTitle("课堂笔记")
    private val versionId = "22222222-2222-4222-8222-222222222222"
    private val ownerId = "44444444-4444-4444-8444-444444444444"
    private val otherOwnerId = "55555555-5555-4555-8555-555555555555"
    private val server = "https://synthetic.invalid"
    private val binding = BoundUploadSession(server, ownerId)
    private val target = NoteUploadTarget(binding, "测试账号", generation = 7)

    @Test
    fun normalCardShowsTitleLocalTimeDurationAndPerNoteStatuses() {
        var refreshes = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, createdAtMillis = 1_700_000_000_000,
                        updatedAtMillis = 1_700_000_100_000)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(uploadJob())),
                    materials = NoteMaterialsState(loaded = true, entries = listOf(material(60))),
                    processing = NoteProcessingRepositoryState(
                        entries = mapOf(
                            NoteProcessingKey(binding, note.id, versionId, target.generation) to
                                NoteProcessingEntry(status = serverStatus()),
                        ),
                    ),
                    currentTarget = target,
                    onRefreshProcessing = { _, _, _ -> refreshes++ },
                )
            }
        }

        compose.onNodeWithText("课堂笔记").assertExists()
        compose.onNodeWithText("更新于", substring = true).assertExists()
        compose.onNodeWithText("累计录音 01:00 · 1 次 · 1 段", substring = true).assertExists()
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：已上传")
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：处理中")
        compose.onNodeWithTag("note-derived-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("整理：已完成")
        compose.runOnIdle { assertEquals(0, refreshes) }
    }

    @Test
    fun loadingEmptyNoResultAndReadFailureAreDistinctAndRetryable() {
        var notes by mutableStateOf(NotesState())
        var retries = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = notes,
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    onRetryLoad = { retries++ },
                )
            }
        }

        compose.onNodeWithTag("notes-loading").assertExists()
        compose.onNodeWithTag("notes-empty").assertDoesNotExist()
        compose.runOnIdle { notes = NotesState(loaded = true) }
        compose.onNodeWithTag("notes-empty").assertExists()
        compose.onNodeWithTag("notes-load-error").assertDoesNotExist()
        compose.runOnIdle {
            notes = NotesState(loaded = true, entries = listOf(NoteEntry(note.id, note.title)),
                documents = mapOf(note.id to note))
        }
        compose.onNodeWithTag("notes-search").performTextInput("不存在")
        compose.onNodeWithTag("notes-no-results").assertExists()
        compose.onNodeWithTag("notes-empty").assertDoesNotExist()
        compose.runOnIdle { notes = notes.copy(loadFailed = true) }
        compose.onNodeWithTag("notes-load-error").assertExists()
        compose.onNodeWithTag("notes-load-retry").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun offlineKeepsLocalDurationAndUploadButDoesNotQueryServer() {
        var refreshes = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, updatedAtMillis = 1)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(uploadJob())),
                    materials = NoteMaterialsState(loaded = true, entries = listOf(material(75))),
                    currentTarget = null,
                    onRefreshProcessing = { _, _, _ -> refreshes++ },
                )
            }
        }

        compose.onNodeWithText("累计录音 01:15 · 1 次 · 1 段", substring = true).assertExists()
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：已上传")
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：需登录")
        compose.onNodeWithTag("note-library-explanation-${note.id}", useUnmergedTree = true)
            .assertTextContains("不会发起服务器查询", substring = true)
        compose.runOnIdle { assertEquals(0, refreshes) }
    }

    @Test
    fun otherOwnerCardIsExplicitAndNeverQueriesTheTargetAccount() {
        var refreshes = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, updatedAtMillis = 1)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(uploadJob(owner = otherOwnerId))),
                    materials = NoteMaterialsState(loaded = true, entries = listOf(material(30))),
                    currentTarget = target,
                    onRefreshProcessing = { _, _, _ -> refreshes++ },
                )
            }
        }

        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：需原账号")
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：需原账号")
        compose.onNodeWithText("该固定版本属于其他账号或服务器", substring = true).assertExists()
        compose.runOnIdle { assertEquals(0, refreshes) }
    }

    @Test
    fun failedServerStatusOffersInPlaceRetryForTheExactVersion() {
        var retried = mutableListOf<Pair<String, String>>()
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, updatedAtMillis = 1)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(uploadJob())),
                    materials = NoteMaterialsState(loaded = true, entries = listOf(material(10))),
                    processing = NoteProcessingRepositoryState(
                        entries = mapOf(
                            NoteProcessingKey(binding, note.id, versionId, target.generation) to
                                NoteProcessingEntry(problem = "服务器处理状态暂时无法读取；上次状态保留。"),
                        ),
                    ),
                    currentTarget = target,
                    onRefreshProcessing = { noteId, version, _ -> retried += noteId to version },
                )
            }
        }

        compose.onNodeWithTag("note-processing-problem-${note.id}", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：未读取")
        compose.onNodeWithTag("note-processing-retry-${note.id}", useUnmergedTree = true).performClick()
        compose.runOnIdle {
            assertEquals(listOf(note.id to versionId), retried)
        }
    }

    @Test
    fun conflictOffersReviewButNotCancelWhileFailedOffersRetryAndCancel() {
        var noteEntry by mutableStateOf(NoteEntry(note.id, note.title, updatedAtMillis = 1))
        var phase by mutableStateOf(NoteUploadPhase.Conflict)
        var cancelled = mutableListOf<String>()
        var resumed = mutableListOf<String>()
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(noteEntry),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(uploadJob(phase = phase))),
                    materials = NoteMaterialsState(loaded = true, entries = listOf(material(10))),
                    currentTarget = target,
                    onCancelUpload = { cancelled += it },
                    onResumeUpload = { resumed += it },
                )
            }
        }

        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：有冲突")
        compose.onNodeWithTag("note-upload-cancel-${note.id}", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("note-upload-issue-${note.id}", useUnmergedTree = true)
            .assertTextContains("核对冲突版本")

        compose.runOnIdle { phase = NoteUploadPhase.Failed }
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：上传失败")
        compose.onNodeWithTag("note-upload-retry-${note.id}", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("note-upload-cancel-${note.id}", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("note-upload-cancel-confirm").performClick()
        compose.runOnIdle {
            assertEquals(listOf("job"), resumed)
            assertEquals(listOf("job"), cancelled)
        }
    }

    @Test
    fun cancelledCardCanRetryAndShowsLocalMaterialKept() {
        var resumed = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, updatedAtMillis = 1)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(
                        loaded = true,
                        jobs = listOf(uploadJob(phase = NoteUploadPhase.Cancelled)),
                    ),
                    materials = NoteMaterialsState(loaded = true, entries = listOf(material(10))),
                    currentTarget = target,
                    onResumeUpload = { resumed++ },
                )
            }
        }

        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：已取消")
        compose.onNodeWithText("上传已取消 · 本机材料保留").assertExists()
        compose.onNodeWithTag("note-upload-retry-${note.id}", useUnmergedTree = true).performClick()
        compose.runOnIdle { assertEquals(1, resumed) }
    }

    @Test
    fun pendingStatusInputsAreLoadingNotLegacyOrNotStarted() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, updatedAtMillis = 1)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(uploadJob())),
                    materials = NoteMaterialsState(loaded = false),
                    currentTarget = target,
                )
            }
        }

        compose.onNodeWithTag("note-library-status-pending-${note.id}", useUnmergedTree = true)
            .assertTextContains("正在读取本机固定材料…")
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("旧数据：只有上传记录", substring = true).assertDoesNotExist()
    }

    @Test
    fun failedStatusMetadataReadOffersRetryWithoutHidingLocalRows() {
        var retries = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, updatedAtMillis = 1)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = false, loadFailed = true),
                    materials = NoteMaterialsState(loaded = true),
                    currentTarget = target,
                    onRetryLoad = { retries++ },
                )
            }
        }

        compose.onNodeWithText("课堂笔记").assertExists()
        compose.onNodeWithTag("notes-status-load-error").assertExists()
        compose.onNodeWithTag("note-library-status-pending-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传记录读取失败")
        compose.onNodeWithTag("notes-status-retry").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    private fun state(entry: NoteEntry) = NotesState(
        loaded = true,
        entries = listOf(entry),
        documents = mapOf(note.id to note),
    )

    private fun uploadJob(
        owner: String = ownerId,
        phase: NoteUploadPhase = NoteUploadPhase.Uploaded,
    ) = NoteUploadJob(
        id = "job",
        versionId = versionId,
        noteId = note.id,
        revision = 1,
        serverIdentity = server,
        ownerId = owner,
        ownerName = "测试账号",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = phase,
        totalBytes = 1024,
    )

    private fun material(seconds: Long) = NoteMaterialEntry(
        id = versionId,
        noteId = note.id,
        revision = 1,
        createdAtMillis = 1,
        phase = NoteMaterialPhase.Ready,
        recordingCount = 1,
        segmentCount = 1,
        recordings = listOf(session(seconds)),
    )

    private fun session(seconds: Long) = RecordingSession(
        id = "recording",
        createdAtMillis = 1,
        phase = RecordingPhase.Completed,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = seconds * 16_000L)),
        noteId = note.id,
    )

    private fun serverStatus() = NoteProcessingStatusView(
        noteId = note.id,
        versionId = versionId,
        processingId = "66666666-6666-4666-8666-666666666666",
        state = NoteProcessingState.PROCESSING,
        scope = "FullVersion",
        pendingReason = null,
        autoProcessingEnabled = true,
        autoStarted = false,
        manualStartAvailable = false,
        incrementalScopeSupported = true,
        asr = chain(NoteProcessingTaskKind.ASR, NoteProcessingChainState.RUNNING),
        derived = chain(NoteProcessingTaskKind.DERIVED, NoteProcessingChainState.SUCCEEDED),
        issues = emptyList(),
        createdAt = "2026-11-29T00:00:00Z",
        updatedAt = "2026-11-29T00:01:00Z",
    )

    private fun chain(kind: NoteProcessingTaskKind, state: NoteProcessingChainState) = NoteProcessingChainView(
        kind = kind,
        state = state,
        phase = null,
        completedItems = 0,
        failedItems = 0,
        totalItems = 0,
        hasResult = false,
        taskCreated = false,
        taskId = null,
        waitingReason = null,
        errors = emptyList(),
    )
}
