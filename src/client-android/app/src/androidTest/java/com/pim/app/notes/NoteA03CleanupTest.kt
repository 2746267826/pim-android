package com.pim.app.notes

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteA03CleanupTest {
    @get:Rule val compose = createComposeRule()

    @Test fun ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList() {
        val note = document("机器学习课堂")
        val job = uploadJob(note.id, NoteUploadPhase.Failed)
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(note),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(job)),
                    currentTarget = NoteUploadTarget(BoundUploadSession(job.serverIdentity, job.ownerId), job.ownerName),
                )
            }
        }

        compose.onNodeWithText("本机 · 离线记录").assertDoesNotExist()
        compose.onNodeWithText("笔记").assertDoesNotExist()
        compose.onNodeWithText("1 篇记录，保存在这台设备").assertDoesNotExist()
        compose.onNodeWithText(
            "笔记和原始材料保存在本机。上传只保存固定材料；录音转写需单独核对 ASR 目标并明确同意。",
        ).assertDoesNotExist()
        compose.onNodeWithTag("note-upload-${job.id}").assertDoesNotExist()

        compose.onNodeWithTag("notes-library").performScrollToNode(hasText("云端笔记"))
        compose.onNode(hasText("点选后才下载并校验到本机", substring = true)).assertDoesNotExist()
        compose.onNode(hasText("点选后校验并下载", substring = true)).assertExists()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-more-toggle"))
        compose.onNodeWithTag("notes-more-toggle").performClick()
        compose.onNodeWithText("迁移旧快速记录到本机笔记").assertDoesNotExist()
        compose.onNodeWithText("迁移旧快速记录").assertExists()
        compose.onNode(hasText("离线文档包仅用于文件交换", substring = true)).assertDoesNotExist()
        compose.onNode(hasText("离线文档包用于备份或恢复旧包", substring = true)).assertExists()

        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("notes-top-more"))
        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()

        compose.onNodeWithTag("note-upload-history").assertIsDisplayed()
        compose.onNodeWithText("上传记录").assertExists()
        compose.onNodeWithTag("note-upload-${job.id}").assertExists()
    }

    @Test fun loadingLibraryShowsExplicitProgressAndKeepsCreationDisabled() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-loading").assertIsDisplayed()
        compose.onNodeWithText("正在读取记录…").assertIsDisplayed()
        compose.onNodeWithTag("notes-create").assertIsNotEnabled()
    }

    @Test fun emptyLibraryOffersTheStartingPointAndCreates() {
        var creates = 0
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = { creates++ },
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-empty").assertIsDisplayed()
        compose.onNodeWithText("从一页空白开始").assertIsDisplayed()
        compose.onNode(hasText("全程可以离线", substring = true)).assertDoesNotExist()
        compose.onNodeWithTag("notes-create").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, creates) }
    }

    @Test fun searchMissKeepsTheTypedConditionAndUsesPlainCopy() {
        val note = document("课堂笔记")
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(note),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-search").performTextInput("不存在的标题")
        compose.onNodeWithText("搜索本机笔记").assertDoesNotExist()
        compose.onNodeWithTag("notes-no-results").assertIsDisplayed()
        compose.onNodeWithText("没有匹配的笔记").assertIsDisplayed()
        compose.onNode(hasText("没有匹配的本机笔记")).assertDoesNotExist()
        compose.onNodeWithTag("notes-search").assertTextContains("不存在的标题")
        compose.waitUntil(10_000) {
            val indexForKey = compose.onNodeWithTag("notes-library").fetchSemanticsNode()
                .config[SemanticsProperties.IndexForKey]
            indexForKey(note.id) == -1
        }
        val indexForKey = compose.onNodeWithTag("notes-library").fetchSemanticsNode()
            .config[SemanticsProperties.IndexForKey]
        assertEquals("搜索空命中不得保留笔记行键", -1, indexForKey(note.id))

        compose.onNodeWithTag("notes-search").performTextReplacement("")
        compose.onNodeWithTag("note-open-${note.id}").assertExists()
    }

    @Test fun syncDetailOpensOnlyTheAssociatedUploadAndRetriesTheSameJob() {
        val first = document("项目周会")
        val second = document("阅读随记")
        val failed = uploadJob(first.id, NoteUploadPhase.Failed).copy(revision = first.revision)
        val uploaded = uploadJob(second.id, NoteUploadPhase.Uploaded).copy(revision = second.revision)
        val target = NoteUploadTarget(
            com.pim.core.network.BoundUploadSession(failed.serverIdentity, failed.ownerId),
            failed.ownerName,
        )
        val recording = RecordingState(
            initialized = true,
            session = RecordingSession(
                id = newNoteId(),
                createdAtMillis = 1,
                phase = RecordingPhase.Recording,
                currentSegment = 1,
                chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 16_000)),
                noteId = first.id,
            ),
        )
        var resumed: String? = null
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(first, second),
                    selectedId = null,
                    recording = recording,
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(failed, uploaded)),
                    currentTarget = target,
                    onResumeUpload = { resumed = it },
                )
            }
        }

        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-list-status-toggle-${first.id}"))
        compose.onNodeWithTag("note-list-status-toggle-${first.id}", useUnmergedTree = true)
            .performClick()
        compose.onNodeWithTag("note-list-status-details-${first.id}", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("上传：上传未完成，请核对后重试").assertExists()
        compose.onNodeWithText("测试网络错误").assertExists()
        compose.onNodeWithTag("note-duration-${first.id}", useUnmergedTree = true)
            .assertTextContains("正在录音", substring = true)

        compose.onNodeWithTag("note-list-status-upload-history-${first.id}")
            .performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-history-note-${first.id}").assertIsDisplayed()
        compose.onNodeWithText("仅显示《项目周会》关联的上传任务").assertExists()
        compose.onNodeWithTag("note-upload-${failed.id}").assertExists()
        compose.onNodeWithTag("note-upload-${uploaded.id}").assertDoesNotExist()
        compose.onNodeWithTag("note-upload-resume-${failed.id}")
            .performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(failed.noteId, first.id)
            assertEquals(failed.id, resumed)
        }

        compose.onNodeWithTag("note-upload-history-close").performClick()
        compose.onNodeWithTag("note-duration-${first.id}", useUnmergedTree = true)
            .assertTextContains("正在录音", substring = true)
        compose.onNodeWithText("测试网络错误").assertExists()
    }

    @Test fun loadingUploadHistoryShowsProgressInsteadOfAnEmptyClaim() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(),
                )
            }
        }

        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
        compose.onNodeWithTag("note-upload-loading").assertIsDisplayed()
        compose.onNodeWithText("正在读取上传记录…").assertIsDisplayed()
        compose.onNodeWithText("暂无上传记录").assertDoesNotExist()
    }

    @Test fun singleNoteFailureOpensOnlyItsAssociatedUploadRecord() {
        val first = document("项目周会")
        val second = document("阅读随记")
        val failed = uploadJob(first.id, NoteUploadPhase.Failed).copy(revision = first.revision)
        val uploaded = uploadJob(second.id, NoteUploadPhase.Uploaded).copy(revision = second.revision)
        val target = NoteUploadTarget(
            com.pim.core.network.BoundUploadSession(failed.serverIdentity, failed.ownerId),
            failed.ownerName,
        )
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(first, second),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = listOf(failed, uploaded)),
                    currentTarget = target,
                )
            }
        }

        compose.onNodeWithTag("note-organization-panel").assertExists()
        compose.onNodeWithTag("note-organization-toggle").assertTextContains("展开")
        compose.onNodeWithTag("note-folder-create").assertDoesNotExist()
        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("note-open-${first.id}"))
        compose.onNodeWithTag("note-upload-notice-${first.id}", useUnmergedTree = true)
            .assertTextContains("上传未完成", substring = true)
        compose.onNodeWithTag("note-upload-issue-${first.id}", useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed().performClick()

        compose.onNodeWithText("仅显示《项目周会》关联的上传任务").assertExists()
        compose.onNodeWithTag("note-upload-${failed.id}").assertExists()
        compose.onNodeWithTag("note-upload-${uploaded.id}").assertDoesNotExist()

        compose.onNodeWithTag("note-upload-history-all").performClick()
        compose.onNodeWithTag("note-upload-${uploaded.id}").assertExists()
    }

    @Test fun organizationPanelLoadsItsDirectoryOnFirstExpand() {
        var refreshes = 0
        compose.setContent {
            PimTheme {
                NoteOrganizationPanel(
                    state = NoteOrganizationState(),
                    busy = false,
                    actions = NoteOrganizationActions(refresh = { refreshes++ }),
                )
            }
        }

        compose.onNodeWithTag("note-organization-toggle").assertTextContains("展开")
        compose.onNodeWithTag("note-folder-create").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, refreshes) }

        compose.onNodeWithTag("note-organization-toggle").performClick()
        compose.onNodeWithTag("note-folder-create").assertExists()
        compose.runOnIdle { assertEquals(1, refreshes) }
    }

    @Test fun historyCountRowsAndActionsFollowTheBindingWhileTheDialogIsOpen() {
        val note = document("归属回归")
        fun pending() = uploadJob(note.id, NoteUploadPhase.WaitingForNetwork).copy(revision = note.revision)
        val original = pending()
        val otherAccount = pending().copy(ownerId = "00000000-0000-0000-0000-0000000000bb")
        val otherServer = pending().copy(serverIdentity = "https://other.example.test")
        val jobs = listOf(original, otherAccount, otherServer)
        fun target(job: NoteUploadJob) = NoteUploadTarget(BoundUploadSession(job.serverIdentity, job.ownerId), job.ownerName)
        var current by mutableStateOf<NoteUploadTarget?>(target(original))
        var readFailed by mutableStateOf(false)
        var resumed: String? = null
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = state(note), selectedId = null, recording = RecordingState(), busy = false,
                    onCreate = {}, onOpen = {}, onExit = null,
                    uploads = NoteUploadsState(loaded = true, jobs = jobs, loadFailed = readFailed),
                    currentTarget = current, onResumeUpload = { resumed = it },
                    onReloadUploads = { readFailed = false },
                )
            }
        }

        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").assertTextContains("上传记录 · 1 个").performClick()
        fun assertOnly(expected: NoteUploadJob?) {
            for (job in jobs) {
                val row = compose.onNodeWithTag("note-upload-${job.id}")
                val resume = compose.onNodeWithTag("note-upload-resume-${job.id}")
                if (job == expected) {
                    row.performScrollTo().assertIsDisplayed()
                    resume.performScrollTo().assertIsEnabled().performClick()
                    compose.runOnIdle { assertEquals(job.id, resumed) }
                } else {
                    row.assertDoesNotExist()
                    resume.assertDoesNotExist()
                    compose.onNodeWithTag("note-upload-pause-${job.id}").assertDoesNotExist()
                }
            }
        }
        assertOnly(original)
        compose.runOnIdle { readFailed = true }
        assertOnly(original)
        compose.onNodeWithTag("note-upload-reload").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-reload").assertDoesNotExist()
        assertOnly(original)
        compose.runOnIdle { current = target(otherAccount) }
        assertOnly(otherAccount)
        compose.runOnIdle { current = target(otherServer) }
        assertOnly(otherServer)
        compose.runOnIdle { current = null }
        assertOnly(null)
        compose.onNodeWithText("暂无上传记录").assertIsDisplayed()
        compose.runOnIdle { current = target(original) }
        assertOnly(original)
    }

    @Test fun materialVersionQueueHintRowsAndCountUseOnlyTheVersionAndActiveBinding() {
        val note = document("材料版本归属").nextRevision()
        val original = uploadJob(note.id, NoteUploadPhase.Paused).copy(revision = note.revision)
        val otherAccount = original.copy(id = newNoteId(), ownerId = newNoteId())
        val otherServer = original.copy(id = newNoteId(), serverIdentity = "https://other.example.test")
        val otherAccountAndServer = otherAccount.copy(id = newNoteId(), serverIdentity = otherServer.serverIdentity)
        val older = original.copy(id = newNoteId(), versionId = newNoteId(), revision = note.revision - 1)
        val uploads = listOf(otherAccount, otherServer, otherAccountAndServer, original, older)
        val versions = listOf(original, older).map {
            NoteMaterialEntry(it.versionId, note.id, it.revision, it.createdAtMillis, NoteMaterialPhase.Ready)
        }
        var current by mutableStateOf<NoteUploadTarget?>(
            NoteUploadTarget(BoundUploadSession(original.serverIdentity, original.ownerId), original.ownerName),
        )
        compose.setContent {
            PimTheme {
                NoteMaterialsSheet(
                    note, emptyList(), NoteMaterialsState(loaded = true, entries = versions), busy = false,
                    onDismiss = {}, onRetry = {}, onExport = {},
                    uploads = NoteUploadsState(loaded = true, jobs = uploads), target = current,
                )
            }
        }

        val sheet = compose.onNodeWithTag("material-version-sheet")
        val version = hasTestTag("material-version-${original.versionId}")
        val withinVersion = hasAnyAncestor(version)
        sheet.performScrollToNode(version)
        // Four bindings have a job for this version. The expand count must not include foreign jobs.
        compose.onNode(hasText("个上传任务", substring = true) and withinVersion, useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(hasTestTag("note-upload-${original.id}") and withinVersion).assertExists()
        for (hidden in listOf(otherAccount, otherServer, otherAccountAndServer, older)) {
            compose.onNode(hasTestTag("note-upload-${hidden.id}") and withinVersion).assertDoesNotExist()
            compose.onNode(hasTestTag("note-upload-resume-${hidden.id}") and withinVersion).assertDoesNotExist()
        }
        val unqueued = hasText("本机材料已齐备 · 尚未加入服务器上传队列") and withinVersion
        compose.onNode(unqueued, useUnmergedTree = true).assertDoesNotExist()
        val oldVersion = hasTestTag("material-version-${older.versionId}")
        sheet.performScrollToNode(oldVersion)
        compose.onNode(hasTestTag("note-upload-${older.id}") and hasAnyAncestor(oldVersion)).assertExists()
        compose.onNode(hasTestTag("note-upload-${original.id}") and hasAnyAncestor(oldVersion)).assertDoesNotExist()

        compose.runOnIdle { current = null }
        sheet.performScrollToNode(version)
        compose.onNode(unqueued, useUnmergedTree = true).assertExists()
        compose.onNode(hasText("材料上传") and withinVersion, useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(hasText("个上传任务", substring = true) and withinVersion, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun saveFailureThenReviewThenLocalSavedIsTheOnlyTopStatusPriority() {
        var saved by mutableStateOf(true)
        var saveFailed by mutableStateOf(true)
        var needsReview by mutableStateOf(false)
        var openedDetails = 0
        compose.setContent {
            PimTheme {
                NoteEditorTopBar(
                    saved = saved,
                    saveFailed = saveFailed,
                    busy = false,
                    preview = false,
                    onBack = {},
                    onSaveStatus = { openedDetails++ },
                    onPreview = {},
                    onFinish = {},
                    onMaterials = {},
                    onRecordings = {},
                    onExport = {},
                    onImport = {},
                    onAbout = {},
                    needsReview = needsReview,
                )
            }
        }

        compose.onNodeWithTag("note-save-status", useUnmergedTree = true).assertTextEquals("保存失败")
        compose.onNodeWithTag("note-save-status-open").performClick()
        compose.runOnIdle { assertEquals(1, openedDetails) }
        compose.runOnIdle {
            saveFailed = false
            needsReview = true
        }
        compose.onNodeWithTag("note-save-status", useUnmergedTree = true).assertTextEquals("待核对正文")
        compose.runOnIdle { needsReview = false }
        compose.onNodeWithTag("note-save-status", useUnmergedTree = true).assertTextEquals("已保存本机")
        compose.runOnIdle { saved = false }
        compose.onNodeWithTag("note-save-status", useUnmergedTree = true).assertTextEquals("保存中")
    }

    @Test fun saveFailureDetailsShowLocalReasonAndRetryWithoutClaimingCloudSync() {
        var retries = 0
        compose.setContent {
            PimTheme {
                NoteSaveStatusDialog(
                    state = NoteSaveState.SaveFailed,
                    saveProblem = "本机存储空间不足",
                    latestUpload = uploadJob(newNoteId(), NoteUploadPhase.Failed),
                    onRetrySave = { retries++ },
                    onReview = {},
                    onOpenMaterials = {},
                    onDismiss = {},
                )
            }
        }

        compose.onNodeWithTag("note-save-status-local").assertTextContains("保存失败", substring = true)
        compose.onNodeWithText("本机存储空间不足").assertExists()
        compose.onNodeWithText("材料上传：上传未完成，请核对后重试").assertExists()
        compose.onNode(hasText("正文已同步", substring = true)).assertDoesNotExist()
        compose.onNodeWithTag("note-save-status-retry").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test fun editorCleanupRemovesLocalDraftAndStaleCloudCopy() {
        val note = document("研究方法")
        compose.setContent {
            PimTheme {
                Column {
                    NoteDocumentHeading(
                        note = note,
                        enabled = true,
                        preview = false,
                        latest = null,
                        changed = false,
                        recordingCount = 0,
                        onTitle = {},
                        onMaterials = {},
                        onRecordings = {},
                    )
                    NoteMaterialsRail(note, emptyList(), {}, {}, {})
                    NoteDocumentEnd(preview = false)
                }
            }
        }

        compose.onNode(hasText("本机原稿", substring = true)).assertDoesNotExist()
        compose.onNode(hasText("正文支持 Markdown", substring = true)).assertDoesNotExist()
        compose.onNode(hasText("云端处理尚未接入", substring = true)).assertDoesNotExist()
        compose.onNodeWithTag("note-document-end").assertExists()
    }

    @Test fun recordingControlStaysOutOfTheIndependentInsertionDock() {
        compose.setContent {
            PimTheme {
                Column {
                    NoteEditorTopBar(
                        saved = true,
                        saveFailed = false,
                        busy = false,
                        preview = false,
                        onBack = {},
                        onSaveStatus = {},
                        onPreview = {},
                        onFinish = {},
                        onMaterials = {},
                        onRecordings = {},
                        onExport = {},
                        onImport = {},
                        onAbout = {},
                    )
                    NoteEditorDock(
                        canInsert = true,
                        onPhoto = {},
                        onInk = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("note-save-status", useUnmergedTree = true).assertTextEquals("已保存本机")
        compose.onNodeWithTag("note-dock").assertExists()
        compose.onNodeWithTag("note-insert-menu").assertExists()
        compose.onNodeWithTag("recording-pill").assertDoesNotExist()
        compose.onNodeWithTag("recording-entry").assertDoesNotExist()
        compose.onNode(
            hasTestTag("note-dock") and hasAnyDescendant(hasText("开始录音", substring = true)),
        ).assertDoesNotExist()
        compose.onNode(
            hasTestTag("note-top-bar") and hasAnyDescendant(hasText("录音中", substring = true)),
        ).assertDoesNotExist()
    }

    private fun document(title: String): NoteDocument = NoteDocument.create().withTitle(title)

    private fun state(vararg documents: NoteDocument) = NotesState(
        loaded = true,
        entries = documents.map { NoteEntry(it.id, it.title) },
        documents = documents.associateBy { it.id },
    )

    private fun uploadJob(noteId: String, phase: NoteUploadPhase): NoteUploadJob = NoteUploadJob(
        id = newNoteId(),
        versionId = newNoteId(),
        noteId = noteId,
        revision = 1,
        serverIdentity = "https://pim.example.test",
        ownerId = "00000000-0000-0000-0000-0000000000aa",
        ownerName = "测试账号",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = phase,
        totalBytes = 1024,
        problem = "测试网络错误",
    )
}
