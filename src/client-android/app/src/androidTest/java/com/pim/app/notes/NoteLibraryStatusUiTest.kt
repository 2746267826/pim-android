package com.pim.app.notes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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

class NoteLibraryStatusUiTest {
    @get:Rule val compose = createComposeRule()

    private val note = NoteDocument.create().withTitle("课堂笔记")
    private val versionId = "22222222-2222-4222-8222-222222222222"
    private val ownerId = "44444444-4444-4444-8444-444444444444"
    private val otherOwnerId = "55555555-5555-4555-8555-555555555555"
    private val server = "https://synthetic.invalid"
    private val binding = BoundUploadSession(server, ownerId)
    private val target = NoteUploadTarget(binding, "测试账号", generation = 7)

    @Test
    fun cardShowsTitleTimeCumulativeDurationAndPerNoteStatuses() {
        val first = session("first", 90)
        val second = session("second", 30)
        var refreshes = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(NoteEntry(note.id, note.title, updatedAtMillis = 1_700_000_000_000)),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(uploadJob())),
                    materials = NoteMaterialsState(
                        loaded = true,
                        entries = listOf(material(listOf(first, second))),
                    ),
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
        compose.onNodeWithText("累计录音 02:00", substring = true).assertExists()
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：已上传")
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：处理中")
        compose.onNodeWithTag("note-derived-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("整理：已完成")
        compose.runOnIdle { assertEquals(0, refreshes) }
    }

    @Test
    fun loadingEmptyAndReadFailureOfferRealStatesAndRetry() {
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
        compose.runOnIdle { notes = NotesState(loaded = true) }
        compose.onNodeWithTag("notes-empty").assertExists()
        compose.runOnIdle { notes = NotesState(loadFailed = true) }
        compose.onNodeWithTag("notes-load-error").assertExists()
        compose.onNodeWithTag("notes-load-retry").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun otherAccountMaterialIsExplicitlyUnavailableAndIsNotQueried() {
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
                    uploads = NoteUploadsState(
                        loaded = true,
                        jobs = listOf(uploadJob(ownerId = otherOwnerId)),
                    ),
                    materials = NoteMaterialsState(
                        loaded = true,
                        entries = listOf(material(listOf(session("other", 30)))),
                    ),
                    currentTarget = target,
                    onRefreshProcessing = { _, _, _ -> refreshes++ },
                )
            }
        }

        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：需原账号")
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：需原账号")
        compose.onNodeWithTag("note-derived-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("整理：需原账号")
        compose.onNodeWithText("该固定材料属于其他账号或服务器；逐篇服务状态不显示，本机内容仍保留。")
            .assertExists()
        compose.runOnIdle { assertEquals(0, refreshes) }
    }

    @Test
    fun offlineCardKeepsLocalUploadAndDurationWithoutInventingServerWork() {
        val recorded = session("offline", 75)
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
                    materials = NoteMaterialsState(
                        loaded = true,
                        entries = listOf(material(listOf(recorded))),
                    ),
                    currentTarget = null,
                )
            }
        }

        compose.onNodeWithText("累计录音 01:15", substring = true).assertExists()
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：已上传")
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：未发起")
        compose.onNodeWithTag("note-derived-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("整理：未发起")
        compose.onNodeWithText("离线或未登录：仅显示本机材料与已缓存状态；不会查询服务器。")
            .assertExists()
    }

    @Test
    fun offlineLegacyUploadOnlyRecordExplainsBothGapsWithoutQuerying() {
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
                    materials = NoteMaterialsState(loaded = true),
                    currentTarget = null,
                    onRefreshProcessing = { _, _, _ -> refreshes++ },
                )
            }
        }

        compose.onNodeWithText(
            "旧数据：只有上传记录，未找到本机固定材料；当前离线或未登录，仅显示本机上传状态，不会查询服务器。",
        ).assertExists()
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("上传：已上传")
        compose.runOnIdle { assertEquals(0, refreshes) }
    }

    @Test
    fun legacyUploadOnlyRecordUsesTheExactUploadedVersionInsteadOfGuessing() {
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
                    materials = NoteMaterialsState(loaded = true),
                    processing = NoteProcessingRepositoryState(
                        entries = mapOf(
                            NoteProcessingKey(binding, note.id, versionId, target.generation) to
                                NoteProcessingEntry(status = serverStatus()),
                        ),
                    ),
                    currentTarget = target,
                )
            }
        }

        compose.onNodeWithText(
            "旧数据：只有上传记录，未找到本机固定材料；处理状态按该上传版本读取。",
        ).assertExists()
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：处理中")
    }

    @Test
    fun materialLoadingDoesNotMasqueradeAsLegacyData() {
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

        compose.onNodeWithText("正在读取本机固定材料…").assertExists()
        compose.onNodeWithTag("note-library-status-pending-${note.id}", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("note-upload-status-${note.id}", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(
            "旧数据：只有上传记录，未找到本机固定材料；处理状态按该上传版本读取。",
        ).assertDoesNotExist()
    }

    @Test
    fun failedServerStatusRetriesOnceAndManualRetryUsesTheSameVersion() {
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
                    materials = NoteMaterialsState(
                        loaded = true,
                        entries = listOf(material(listOf(session("failed", 10)))),
                    ),
                    processing = NoteProcessingRepositoryState(
                        entries = mapOf(
                            NoteProcessingKey(binding, note.id, versionId, target.generation) to
                                NoteProcessingEntry(problem = "服务器处理状态暂时无法读取；上次状态保留。"),
                        ),
                    ),
                    currentTarget = target,
                    onRefreshProcessing = { noteId, versionId, _ -> retried += noteId to versionId },
                )
            }
        }

        compose.onNodeWithTag("note-processing-problem-${note.id}").assertExists()
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：未读取")
        compose.onNodeWithTag("note-processing-retry-${note.id}").performClick()
        compose.runOnIdle {
            assertEquals(2, retried.size)
            assertEquals(listOf(note.id to versionId, note.id to versionId), retried)
        }
    }

    @Test
    fun aLiveStatusStopsTheAutomaticRetryLoop() {
        var processingState by mutableStateOf(
            NoteProcessingRepositoryState(
                entries = mapOf(
                    NoteProcessingKey(binding, note.id, versionId, target.generation) to
                        NoteProcessingEntry(problem = "服务器处理状态暂时无法读取；上次状态保留。"),
                ),
            ),
        )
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
                    materials = NoteMaterialsState(
                        loaded = true,
                        entries = listOf(material(listOf(session("retry", 10)))),
                    ),
                    processing = processingState,
                    currentTarget = target,
                    onRefreshProcessing = { _, _, _ ->
                        refreshes++
                        processingState = NoteProcessingRepositoryState(
                            entries = mapOf(
                                NoteProcessingKey(binding, note.id, versionId, target.generation) to
                                    NoteProcessingEntry(status = serverStatus()),
                            ),
                        )
                    },
                )
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, refreshes) }
        compose.onNodeWithTag("note-asr-status-${note.id}", useUnmergedTree = true)
            .assertTextContains("转写：处理中")
    }

    private fun state(entry: NoteEntry) = NotesState(
        loaded = true,
        entries = listOf(entry),
        documents = mapOf(note.id to note),
    )

    private fun uploadJob(ownerId: String = this.ownerId) = NoteUploadJob(
        id = "upload-job",
        versionId = versionId,
        noteId = note.id,
        revision = 1,
        serverIdentity = server,
        ownerId = ownerId,
        ownerName = "测试账号",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = NoteUploadPhase.Uploaded,
        totalBytes = 1024,
    )

    private fun material(sessions: List<RecordingSession>) = NoteMaterialEntry(
        id = versionId,
        noteId = note.id,
        revision = 1,
        createdAtMillis = 1,
        phase = NoteMaterialPhase.Ready,
        recordingCount = sessions.size,
        segmentCount = sessions.sumOf { session -> session.chunks.map { it.segment }.distinct().size },
        recordings = sessions,
    )

    private fun session(id: String, seconds: Long) = RecordingSession(
        id = id,
        createdAtMillis = 1,
        phase = RecordingPhase.Completed,
        chunks = listOf(
            RecordingChunk(
                segment = 1,
                index = 1,
                samples = seconds * 16_000L,
            ),
        ),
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

    private fun chain(
        kind: NoteProcessingTaskKind,
        state: NoteProcessingChainState,
    ) = NoteProcessingChainView(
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
