package com.pim.app.notes

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.border
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.pim.app.notifications.hasHiddenManualAttentionJobs
import com.pim.app.recording.*
import com.pim.app.ui.components.PimRecordingEntry
import com.pim.app.ui.components.PimRecordingPill
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun NativeNotesScreen(
    state: NotesState, selectedId: String?, recording: RecordingState, playback: RecordingPlaybackState,
    busy: Boolean, message: String?,
    recordingPermissions: RecordingPermissions,
    materials: NoteMaterialsState,
    onCreate: () -> Unit, onOpen: (String?) -> Unit,
    readDocument: (String) -> NoteDocument?, onProblem: (String) -> Unit,
    onChange: (String, (NoteDocument) -> NoteDocument) -> Unit, onRetry: (String) -> Unit,
    photoFile: (String, String) -> File,
    onInsertPhoto: (String, NoteInsertion, Boolean) -> Unit, onRecord: (String) -> Unit,
    onPauseResume: () -> Unit, onFinish: (String) -> Unit,
    onPlaybackToggle: (RecordingSession) -> Unit, onPlaybackSeek: (RecordingSession, Long) -> Unit,
    onPlaybackRate: (Float) -> Unit, onExport: (NoteDocument) -> Unit,
    onExportInk: (NoteDocument, String) -> Unit = { _, _ -> },
    onRetryMaterial: (String) -> Unit, onExportMaterial: (String) -> Unit,
    onImport: () -> Unit = {},
    onUndo: (String) -> Unit = {}, onRedo: (String) -> Unit = {},
    onExit: () -> Unit = {}, onStopRecording: () -> Unit = {},
    completion: NoteCompletion? = null, onDismissCompletion: () -> Unit = {}, onDismissMessage: (String) -> Unit = {},
    uploads: NoteUploadsState = NoteUploadsState(), uploadTarget: NoteUploadTarget? = null,
    autoSubmitAuthorization: NoteAutoSubmitAuthorization? = null,
    onAuthorizeAutoSubmit: (NoteUploadTarget) -> Unit = {}, onRevokeAutoSubmit: () -> Unit = {},
    onEnableAutoSubmit: (String, NoteUploadTarget) -> Unit = { _, _ -> },
    onUpload: (String, NoteUploadTarget) -> Unit = { _, _ -> }, onResumeUpload: (String) -> Unit = {}, onPauseUpload: (String) -> Unit = {},
    onRefreshUploadReceipt: (String) -> Unit = {}, onPromoteUploadConflict: (String, String) -> Unit = { _, _ -> },
    asr: NoteAsrRepositoryState = NoteAsrRepositoryState(), asrActions: NoteAsrActions = NoteAsrActions(),
    artifacts: NoteArtifactRepositoryState = NoteArtifactRepositoryState(),
    processing: NoteProcessingRepositoryState = NoteProcessingRepositoryState(),
    onRefreshProcessing: (String, String, NoteUploadTarget) -> Unit = { _, _, _ -> },
    legacyMigration: LegacyQuickNoteMigrationState = LegacyQuickNoteMigrationState(),
    legacyMigrationActions: LegacyQuickNoteMigrationActions = LegacyQuickNoteMigrationActions(),
    initialAsr: Boolean = false,
    initialAsrTaskId: String? = null,
    searchTarget: NativeNoteSearchTarget? = null,
    onRequestRecordingPermissions: () -> Unit = {},
    onOpenRecordingSettings: (RecordingPermissionSetting) -> Unit = {},
    artifactOverlay: @Composable () -> Unit = {},
    onContinueRecording: (RecordingSession) -> Unit = {},
    onReloadUploads: () -> Unit = {},
    onRetryLibraryLoad: () -> Unit = {}, onRetryReadNote: (String) -> Unit = {},
    onRefreshLibrary: () -> Unit = {},
    deviceOffline: Boolean = false,
    recordingAudioFiles: (RecordingSession) -> List<File> = { emptyList() },
    onPlaybackPlayFrom: (RecordingSession, Long) -> Unit = { _, _ -> },
    onSyncedRecordingPlayFrom: (NoteAsrTaskRecord, String, Long) -> Unit = { _, _, _ -> },
    uploadHistoryRequestCount: Int = 0,
    organization: NoteOrganizationState = NoteOrganizationState(),
    organizationActions: NoteOrganizationActions = NoteOrganizationActions(),
    onOpenSearchTarget: (NativeNoteSearchTarget) -> Unit = {},
    wideLibraryContent: (@Composable (Modifier, (String?) -> Unit, () -> Unit, (NativeNoteSearchTarget) -> Unit) -> Unit)? = null,
) {
    val d = PimTheme.dimensions
    val context = LocalContext.current
    val workspacePreferences = remember(context) { NativeNoteWorkspacePreferences(context) }
    val noteEditorStateHolder = rememberSaveableStateHolder()
    val workspaceLibraryStateHolder = rememberSaveableStateHolder()
    val workspaceIdentity = uploadTarget?.binding
    var workspaceSidebarExpanded by rememberSaveable(workspaceIdentity) {
        mutableStateOf(workspacePreferences.isSidebarExpanded(workspaceIdentity))
    }
    var workspaceSidebarFraction by rememberSaveable(workspaceIdentity) {
        mutableFloatStateOf(workspacePreferences.sidebarFraction(workspaceIdentity))
    }
    var workspaceSidebarSection by rememberSaveable(workspaceIdentity) {
        mutableStateOf(workspacePreferences.sidebarSection(workspaceIdentity))
    }
    var workspaceMaterialOpenedFromFocus by rememberSaveable(workspaceIdentity) { mutableStateOf(false) }
    val setWorkspaceSidebarSection: (NoteWorkspaceSection) -> Unit = { section ->
        workspaceSidebarSection = section
        workspacePreferences.setSidebarSection(workspaceIdentity, section)
        if (section == NoteWorkspaceSection.Notes && workspaceMaterialOpenedFromFocus) {
            workspaceSidebarExpanded = false
            workspacePreferences.setSidebarExpanded(workspaceIdentity, false)
            workspaceMaterialOpenedFromFocus = false
        }
    }
    val note = state.documents[selectedId]
    val uploadHistoryJobs = rememberUploadJobsForTarget(uploads, uploadTarget)
    val hasHiddenUploadJobs = hasHiddenManualAttentionJobs(uploads.jobs, uploadTarget?.binding) ||
        (uploads.jobs.isNotEmpty() && uploadHistoryJobs.isEmpty())
    val allRecordingSessions = remember(recording.session, recording.archives) {
        (listOfNotNull(recording.session) + recording.archives.mapNotNull { it.session })
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.createdAtMillis }, { it.id }))
    }
    val noteRecordingSessions = remember(allRecordingSessions, selectedId) {
        allRecordingSessions.filter { it.noteId == selectedId }
    }
    var uploadVersionId by rememberSaveable { mutableStateOf<String?>(null) }
    var asrVersionId by rememberSaveable { mutableStateOf<String?>(null) }
    var showAsr by rememberSaveable { mutableStateOf(initialAsr) }
    BackHandler(busy && note == null) { onProblem("正在处理本地材料，请稍候") }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it, withDismissAction = true, duration = if (it.length > 60) SnackbarDuration.Long else SnackbarDuration.Short)
            onDismissMessage(it)
        }
    }
    Surface(
        Modifier.fillMaxSize().testTag("notes-root"),
        color = if (note == null) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
            val wideWorkspace = maxWidth >= d.noteWideBreakpoint
            if (note == null) {
                if (wideWorkspace && wideLibraryContent != null) {
                    NoteWorkspaceSplitLayout(
                        sidebarVisible = workspaceSidebarExpanded,
                        sidebarWidthDp = noteWorkspaceSidebarWidth(maxWidth.value, workspaceSidebarFraction),
                        onFractionChange = { workspaceSidebarFraction = it },
                        onResizeFinished = { fraction ->
                            workspaceSidebarFraction = fraction
                            workspacePreferences.setSidebarFraction(workspaceIdentity, fraction)
                        },
                        workspaceWidthDp = maxWidth.value,
                        fraction = workspaceSidebarFraction,
                        sidebar = {
                            if (workspaceSidebarExpanded) {
                                NoteWorkspaceSidebar(
                                    modifier = Modifier.width(noteWorkspaceSidebarWidth(maxWidth.value, workspaceSidebarFraction).dp),
                                    section = NoteWorkspaceSection.Notes,
                                    onSectionChange = setWorkspaceSidebarSection,
                                    materialsEnabled = false,
                                    notesContent = { panelModifier ->
                                        workspaceLibraryStateHolder.SaveableStateProvider("native-note-library") {
                                            wideLibraryContent(panelModifier, onOpen, { showAsr = true }, onOpenSearchTarget)
                                        }
                                    },
                                    materialsContent = { panelModifier -> Spacer(panelModifier) },
                                )
                            } else {
                                Spacer(Modifier)
                            }
                        },
                        editor = {
                            NoteWorkspaceEmptySelection(
                                sidebarExpanded = workspaceSidebarExpanded,
                                onToggleSidebar = {
                                    workspaceSidebarExpanded = !workspaceSidebarExpanded
                                    workspacePreferences.setSidebarExpanded(workspaceIdentity, workspaceSidebarExpanded)
                                },
                                onCreate = onCreate,
                            )
                        },
                    )
                } else {
                    workspaceLibraryStateHolder.SaveableStateProvider("native-note-library") {
                        NoteLibraryScreen(state, selectedId, recording, busy, onCreate, onOpen, onExit,
                            uploads = uploads, currentTarget = uploadTarget, autoSubmitAuthorization = autoSubmitAuthorization,
                            uploadHistoryRequestCount = uploadHistoryRequestCount,
                            hasHiddenUploadJobs = hasHiddenUploadJobs,
                            onEnableAutoSubmit = onAuthorizeAutoSubmit, onRevokeAutoSubmit = onRevokeAutoSubmit,
                            onResumeUpload = onResumeUpload, onPauseUpload = onPauseUpload,
                            asr = asr, artifacts = artifacts, processing = processing,
                            onRefreshProcessing = onRefreshProcessing,
                            asrTaskCount = asr.tasks.size, onAsr = { showAsr = true }, onImport = onImport,
                            onLegacyQuickNotes = legacyMigrationActions.open,
                            onReloadUploads = onReloadUploads,
                            onRetryLoad = onRetryLibraryLoad, onRetryReadNote = onRetryReadNote,
                            onRefreshNotes = onRefreshLibrary, deviceOffline = deviceOffline,
                            organization = organization, organizationActions = organizationActions,
                            activeRecordingNoteId = recording.session?.takeIf { it.active }?.noteId)
                    }
                }
            } else noteEditorStateHolder.SaveableStateProvider(note.id) {
              key(note.id) {
                val hasWorkspaceSidebar = wideWorkspace && wideLibraryContent != null
                val showWorkspaceSidebar = hasWorkspaceSidebar && workspaceSidebarExpanded
                var preview by rememberSaveable { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                val editor = rememberSaveable(saver = remember(scope) { NoteEditorCoordinator.saver(scope) }) { NoteEditorCoordinator(scope) }
                var committing by remember { mutableStateOf(false) }
                var showMaterials by rememberSaveable { mutableStateOf(false) }
                var showRecordings by rememberSaveable { mutableStateOf(false) }
                var showWorkspaceMaterials by rememberSaveable(note.id) { mutableStateOf(false) }
                var confirmFinish by rememberSaveable { mutableStateOf(false) }
                var showAbout by rememberSaveable { mutableStateOf(false) }
                var showSaveStatus by rememberSaveable { mutableStateOf(false) }
                var showRecordingConflict by remember(note.id) { mutableStateOf(false) }
                val focus = LocalFocusManager.current
                val keyboard = LocalSoftwareKeyboardController.current
                val list = rememberLazyListState()
                val landing = rememberNoteSearchLanding(note, searchTarget)
                val bodyLanding = landing?.takeIf {
                    it.field == "body" && it.blockId != null && it.status != NoteSearchLandingStatus.Missing
                }
                var viewportBounds by remember { mutableStateOf<Rect?>(null) }
                val saved = state.savedRevisions[note.id] == note.revision && !editor.pending && !committing
                val ownSession = recording.session?.takeIf { it.noteId == note.id }
                val ownActive = ownSession?.active == true
                val activeOtherSession = recording.session?.takeIf { it.active && it.noteId != note.id }
                val activeOtherNoteId = activeOtherSession?.noteId
                val activeOtherTitle = activeOtherSession?.let { session ->
                    session.noteId?.let { noteDisplayTitle(state, it) } ?: "另一篇笔记"
                }
                LaunchedEffect(activeOtherSession?.id) {
                    showRecordingConflict = false
                }
                val sessions = noteRecordingSessions
                val ownInterrupted = sessions.lastOrNull { it.canContinue }
                val displayedInterrupted = ownSession?.takeIf { it.canContinue }
                // A displayed session owns the page's continue action; only the entry state falls
                // back to the latest recoverable session.
                val bodyInterrupted = displayedInterrupted ?: ownInterrupted?.takeIf { ownSession == null }
                val latest = materials.entries.firstOrNull { it.noteId == note.id }
                val bodySync = noteBodySyncStatus(
                    uploads.jobs,
                    note.id,
                    note.revision,
                    uploadTarget,
                    localDraftPending = !saved,
                    jobsLoaded = uploads.loaded,
                    loadFailed = uploads.loadFailed,
                    deviceOffline = deviceOffline,
                )
                val bodyUpload = bodySync.jobId?.let { id -> uploads.jobs.firstOrNull { it.id == id } }
                val saveProblem = state.saveProblems[note.id]
                val lastMarkdown = note.blocks.lastOrNull { it.string("kind") == "markdown" }
                val showTextTools = editor.activeRichBlock != null && !preview && !busy && !committing
                LaunchedEffect(note.id, searchTarget) {
                    val current = landing ?: return@LaunchedEffect
                    if (bodyLanding != null) {
                        val index = note.blocks.indexOfFirst { it.string("id") == current.blockId }
                        if (index >= 0) list.scrollToItem(index + 2)
                    } else {
                        list.scrollToItem(0)
                    }
                }
                LaunchedEffect(searchTarget?.noteId, searchTarget?.field, note.id) {
                    val target = searchTarget ?: return@LaunchedEffect
                    if (target.noteId == note.id && target.field == "transcript") showAsr = true
                }
                fun leaveInput() { keyboard?.hide(); focus.clearFocus() }
                fun openWorkspaceMaterials() {
                    if (wideLibraryContent == null) {
                        leaveInput()
                        showMaterials = true
                        return
                    }
                    if (wideWorkspace && !workspaceSidebarExpanded && !workspaceMaterialOpenedFromFocus) {
                        workspaceMaterialOpenedFromFocus = true
                    }
                    if (wideWorkspace) {
                        workspaceSidebarExpanded = true
                        workspacePreferences.setSidebarExpanded(workspaceIdentity, true)
                    }
                    setWorkspaceSidebarSection(NoteWorkspaceSection.Materials)
                    showWorkspaceMaterials = !wideWorkspace
                }
                fun afterInput(action: (NoteDocument) -> Unit) {
                    if (busy || committing) return
                    committing = true
                    scope.launch {
                        try { editor.withCommitted(before = ::leaveInput) { action(checkNotNull(readDocument(note.id))) } }
                        catch (_: Exception) { onProblem("尚未确认正文输入或操作完成，原材料保留；请核对内容后重试。") }
                        finally { committing = false }
                    }
                }
                val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
                DisposableEffect(lifecycle, editor) {
                    val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                        if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) scope.launch {
                            try { editor.withCommitted {} }
                            catch (_: Exception) { onProblem("切换应用时未能确认正文输入完成，请返回核对；已收到的原文保留。") }
                        }
                    }
                    lifecycle.addObserver(observer)
                    onDispose { lifecycle.removeObserver(observer) }
                }
                BackHandler {
                    if (busy || committing) onProblem("正在保存正文或处理本地材料，请稍候")
                    else afterInput { onOpen(null) }
                }

                LaunchedEffect(wideWorkspace, workspaceSidebarSection, wideLibraryContent != null) {
                    showWorkspaceMaterials = wideLibraryContent != null &&
                        !wideWorkspace && workspaceSidebarSection == NoteWorkspaceSection.Materials
                }

                val editorTopBar: @Composable () -> Unit = {
                    NoteEditorTopBar(saved, note.id in state.errors, busy || committing, preview,
                        onBack = { afterInput { onOpen(null) } },
                        onSaveStatus = {
                            leaveInput()
                            showSaveStatus = true
                        },
                        onPreview = { afterInput { preview = !preview } }, onFinish = { afterInput { confirmFinish = true } },
                        onMaterials = ::openWorkspaceMaterials,
                        onRecordings = { leaveInput(); showRecordings = true },
                        onExport = { afterInput(onExport) }, onImport = onImport, onAbout = { leaveInput(); showAbout = true },
                        needsReview = editor.reviewIds.isNotEmpty(),
                        canUndo = state.editHistory[note.id]?.canUndo == true,
                        canRedo = state.editHistory[note.id]?.canRedo == true,
                        onUndo = { afterInput { onUndo(note.id) } },
                        onRedo = { afterInput { onRedo(note.id) } },
                        bodySync = if (uploadTarget != null) bodySync else null,
                        onToggleLibrary = if (hasWorkspaceSidebar) {
                            {
                                workspaceSidebarExpanded = !workspaceSidebarExpanded
                                workspacePreferences.setSidebarExpanded(workspaceIdentity, workspaceSidebarExpanded)
                                if (!workspaceSidebarExpanded) workspaceMaterialOpenedFromFocus = false
                            }
                        } else null,
                        libraryExpanded = workspaceSidebarExpanded,
                        onResetSidebarWidth = if (hasWorkspaceSidebar) {
                            {
                                workspaceSidebarFraction = NativeNoteWorkspacePreferences.DEFAULT_SIDEBAR_FRACTION
                                workspacePreferences.setSidebarFraction(
                                    workspaceIdentity,
                                    NativeNoteWorkspacePreferences.DEFAULT_SIDEBAR_FRACTION,
                                )
                            }
                        } else null,
                    )
                }

                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val wide = wideWorkspace
                    val narrowRecordingMaxWidth = (maxWidth - d.spaceLarge * 2 -
                        d.minimumTouchTarget - d.spaceSmall).coerceAtLeast(d.minimumTouchTarget)
                    val recordingControlModifier = if (wide) {
                        Modifier
                    } else {
                        Modifier.widthIn(max = narrowRecordingMaxWidth.coerceAtMost(264.dp))
                    }
                    val editorArea: @Composable () -> Unit = {
                    Box(Modifier.fillMaxSize()) {
                        editorTopBar()
                        Box(Modifier.fillMaxSize().padding(top = d.noteHeaderClearance)) {
                        Layout(
                            content = {
                        Row(Modifier.fillMaxSize()) {
                            if (wide && !hasWorkspaceSidebar) NoteMaterialsRail(note, sessions, { leaveInput(); showRecordings = true }, { leaveInput(); showMaterials = true }) { id ->
                                val index = note.blocks.indexOfFirst { it.string("id") == id }
                                if (index >= 0) scope.launch { list.animateScrollToItem(index + 2) }
                            }
                            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                                LazyColumn(
                                    Modifier.widthIn(max = d.noteDocumentMaxWidth).fillMaxSize().onGloballyPositioned { viewportBounds = it.boundsInRoot() }.testTag("note-document"), state = list,
                                    contentPadding = PaddingValues(
                                        start = d.spaceLarge,
                                        end = d.spaceLarge,
                                        top = if (wide) d.spaceSmall else 0.dp,
                                        bottom = d.spaceLarge,
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(d.spaceMedium)
                                ) {
                                item(key = "heading") {
                                    Column(verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                                        val current = landing
                                        if (current != null) {
                                            val derivedHit = current.status == NoteSearchLandingStatus.Found &&
                                                current.field in setOf("summary", "overview", "tags")
                                            if (derivedHit) NoteSearchDerivedCard(current)
                                            else if (bodyLanding == null) NoteSearchLandingNotice(current)
                                        }
                                        NoteDocumentHeading(note, !busy && !committing, preview, latest,
                                            latest?.matches(note, sessions) == false, sessions.size,
                                            onTitle = { title -> onChange(note.id) { it.withTitle(title) } },
                                            onMaterials = ::openWorkspaceMaterials,
                                            onRecordings = { leaveInput(); showRecordings = true },
                                            searchHit = current?.status == NoteSearchLandingStatus.Found && current.field == "title")
                                    }
                                }
                                item(key = "alerts") {
                                    Column(verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                                        if (note.id in state.errors) {
                                            PimStatusBanner(
                                                "保存失败：${saveProblem ?: "本机文件写入失败"}。" +
                                                    "当前更改尚未可靠落盘；上次成功保存的内容仍保留。",
                                                PimStatusTone.Error,
                                            )
                                            TextButton(onClick = { onRetry(note.id) }) { Text("重试本地保存") }
                                        }
                                        when (state.historyUnavailable[note.id]) {
                                            NoteHistoryUnavailableReason.SnapshotTooLarge -> PimStatusBanner(
                                                "本篇超过整篇撤销存储预算（源快照最多 ${NoteEditHistory.MAX_SNAPSHOT_BYTES / (1024 * 1024)} MiB、journal 最多 ${NoteEditHistory.MAX_ENCODED_BYTES / (1024 * 1024)} MiB），仍会正常保存；为避免内存和磁盘无界，本篇不提供整篇撤销记录。",
                                                PimStatusTone.Warning,
                                            )
                                            NoteHistoryUnavailableReason.DamagedJournal -> PimStatusBanner(
                                                "本篇的撤销记录无法通过完整性校验，已暂停使用且保留原文件；笔记正文正常读写。",
                                                PimStatusTone.Warning,
                                            )
                                            null -> Unit
                                        }
                                        recording.problem?.takeIf { ownSession != null }?.let {
                                            PimStatusBanner(it.message, PimStatusTone.Error)
                                        }
                                        bodyInterrupted?.takeIf { !ownActive }?.let { interrupted ->
                                            val interruptedDuration = recordingDuration(interrupted.durationMillis)
                                            PimStatusBanner(
                                                "这条录音已中断（累计 $interruptedDuration），已保存的材料保留。" +
                                                    "继续会沿用原录音编号并追加内部段；也可以开始新录音。",
                                                PimStatusTone.Warning,
                                                Modifier.testTag("note-interrupted-recording"),
                                            )
                                            TextButton(
                                                onClick = { afterInput { onContinueRecording(interrupted) } },
                                                enabled = saved && !busy && !committing && !recording.preparing,
                                                modifier = Modifier.testTag("note-continue-interrupted-recording-alert"),
                                            ) {
                                                Text(
                                                    "继续本次录音（$interruptedDuration）",
                                                    modifier = Modifier.testTag("note-continue-interrupted-recording-label"),
                                                )
                                            }
                                        }
                                        sessions.filter {
                                            !it.canContinue && it.phase == RecordingPhase.Interrupted &&
                                                it.problem != RecordingProblem.Empty
                                        }
                                            .maxByOrNull { it.createdAtMillis }?.let { unavailable ->
                                                PimStatusBanner(
                                                    "最近一条录音无法继续，原始文件和失败状态仍保留在本机；它不会阻塞正常补录或结束本篇。",
                                                    PimStatusTone.Warning,
                                                    Modifier.testTag("note-unrecoverable-recording"),
                                                )
                                                TextButton(
                                                    onClick = { leaveInput(); showRecordings = true },
                                                    enabled = saved && !busy && !committing,
                                                    modifier = Modifier.testTag("note-view-unrecoverable-recording"),
                                                ) { Text("查看这条录音的诊断") }
                                            }
                                        if (!showRecordings && recording.archives.any { it.session == null }) {
                                            PimStatusBanner(
                                                "有录音会话的清单无法读取，无法确定归属；原始音频仍保留在本机，不会阻塞正常补录或结束本篇。结束时会明确报告未纳入数量。",
                                                PimStatusTone.Warning,
                                                Modifier.testTag("note-unreadable-recording-archive"),
                                            )
                                        }
                                        if (ownActive && !recordingPermissions.notificationsReady) {
                                            PimStatusBanner("系统通知权限、总开关或录音渠道已关闭，后台录音状态可能不可见。", PimStatusTone.Warning)
                                        }
                                        if (activeOtherSession != null) {
                                            PimStatusBanner("《${activeOtherTitle ?: "另一篇笔记"}》正在录音。本页编辑不会改变录音归属，也不会开始第二段录音。", PimStatusTone.Info)
                                        }
                                        if (!ownActive && !recording.active && !recordingPermissions.canStart) {
                                            RecordingPermissionNotice(
                                                permissions = recordingPermissions,
                                                requestEnabled = saved,
                                                onRequest = { afterInput { onRequestRecordingPermissions() } },
                                                onOpenSettings = onOpenRecordingSettings,
                                            )
                                        }
                                        if (materials.loadFailed) PimStatusBanner("材料版本暂时无法读取，原文件保留；请重新打开页面。", PimStatusTone.Warning)
                                         if (editor.reviewIds.isNotEmpty()) {
                                             PimStatusBanner("有正文需要核对，确认后才能结束、导出或离开本篇。录音仍独立进行。", PimStatusTone.Warning)
                                             TextButton(modifier = Modifier.testTag("note-review-pending"), onClick = {
                                                 val index = note.blocks.indexOfFirst { it.string("id") in editor.reviewIds }
                                                 if (index >= 0) scope.launch { list.scrollToItem(index + 2) }
                                             }) { Text("查看待核对正文") }
                                         }
                                    }
                                }
                                items(note.blocks, key = { it.string("id") }) { block ->
                                    val blockId = block.string("id")
                                    val blockLanding = bodyLanding?.takeIf { it.blockId == blockId }
                                    val bodyHit = blockLanding?.takeIf { it.status == NoteSearchLandingStatus.Found }
                                    val changeNotice = blockLanding?.status?.bodyChangeNotice
                                    Column(
                                        Modifier.fillMaxWidth().then(
                                            when {
                                                bodyHit != null -> Modifier.testTag("note-search-hit-block-$blockId")
                                                    .border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium)
                                                    .padding(d.spaceSmall)
                                                changeNotice != null -> Modifier.testTag("note-search-context-$blockId")
                                                else -> Modifier
                                            },
                                        ),
                                    ) {
                                        if (bodyHit != null) NoteSearchBlockHit(bodyHit)
                                        changeNotice?.let { PimStatusBanner(it, PimStatusTone.Info) }
                                        when (block.string("kind")) {
                                        "markdown" -> MarkdownBlockView(block, preview, !busy && !committing, editor,
                                            readCurrentText = { readDocument(note.id)?.blocks?.firstOrNull { it.string("id") == block.string("id") }?.string("text") },
                                            onText = { text -> onChange(note.id) { doc -> doc.replaceBlock(block.string("id")) { JsonObject(it + ("text" to JsonPrimitive(text))) } } },
                                            onProblem = onProblem,
                                            minimumHeight = if (note.blocks.size == 1) d.noteEditorMinHeight else d.minimumTouchTarget,
                                            viewportBounds = viewportBounds,
                                            onRevealCaret = { caret -> viewportBounds?.let { viewport ->
                                                val distance = when {
                                                     caret.height >= viewport.height -> (caret.bottom - viewport.bottom).coerceAtLeast(0f)
                                                    caret.bottom > viewport.bottom -> caret.bottom - viewport.bottom
                                                    caret.top < viewport.top -> caret.top - viewport.top
                                                    else -> 0f
                                                }
                                                if (kotlin.math.abs(distance) > 1f) list.scrollBy(distance)
                                            } })
                                        "photo" -> PhotoBlockView(
                                            photoFile(note.id, block.string("assetId")),
                                            testTag = "note-photo-$blockId",
                                        )
                                        "ink" -> InkCard(
                                            blockId,
                                            inkOf(block),
                                            preview || busy || committing,
                                            onExport = if (busy || committing) null else {
                                                { afterInput { current -> onExportInk(current, blockId) } }
                                            },
                                        ) { ink ->
                                            onChange(note.id) { doc -> doc.replaceBlock(block.string("id")) { withInk(it, ink) } }
                                        }
                                        "legacyQuickNote" -> LegacyQuickNoteSourceBlock(block)
                                        else -> PimStatusBanner("未知扩展块已保留，当前版本不能编辑它。", PimStatusTone.Warning)
                                        }
                                    }
                                }
                                item(key = "document-end") {
                                    NoteDocumentEnd(preview)
                                }
                                }
                            }
                        }
                        val canRecordNow = saved && !busy && !committing && !recording.preparing
                        val canInsertNow = !busy && !committing && !preview && lastMarkdown != null
                        val startRecording = {
                            if (activeOtherSession != null) showRecordingConflict = true
                            else afterInput { onRecord(it.id) }
                        }
                        if (ownSession != null) {
                            PimRecordingPill(
                                state = recording,
                                noteTitle = note.title,
                                onPauseOrResume = onPauseResume,
                                onDetails = { leaveInput(); showRecordings = true },
                                onContinueInterrupted = displayedInterrupted?.let { interrupted ->
                                    { afterInput { onContinueRecording(interrupted) } }
                                },
                                onStartNew = startRecording,
                                canStartNew = canRecordNow,
                                compact = !wide,
                                modifier = recordingControlModifier,
                            )
                        } else {
                            PimRecordingEntry(
                                recording = recording,
                                activeOtherTitle = activeOtherTitle,
                                canRecord = canRecordNow,
                                onRecord = startRecording,
                                onContinueInterrupted = {
                                    ownInterrupted?.let { interrupted -> afterInput { onContinueRecording(interrupted) } }
                                },
                                interruptedSession = ownInterrupted,
                                modifier = recordingControlModifier,
                            )
                        }
                        NoteEditorDock(
                            canInsert = canInsertNow,
                            onPhoto = { capture -> afterInput { current -> onInsertPhoto(current.id, editor.insertion(current), capture) } },
                            onInk = { afterInput { current -> onChange(current.id) { it.insert(editor.insertion(current), inkBlock(d.noteDefaultInkWidth.value)) } } },
                            modifier = Modifier.padding(d.spaceLarge),
                        )
                        if (showTextTools) NoteTextToolbar(editor)
                            },
                            modifier = Modifier.fillMaxSize().testTag("note-editor-area"),
                        ) { measurables, constraints ->
                            val width = constraints.maxWidth
                            val height = constraints.maxHeight
                            val spaceLarge = d.spaceLarge.roundToPx()
                            val spaceSmall = d.spaceSmall.roundToPx()
                            val minimumTouchTarget = d.minimumTouchTarget.roundToPx()
                            val noteDockClearance = d.noteDockClearance.roundToPx()

                            // Measure every floating control before the document so the viewport
                            // below is already reduced on the first frame, without a second pass.
                            // Child order: 0 = document, 1 = recording control, 2 = insert dock,
                            // 3 = format toolbar (present only while showTextTools).
                            val recording = measurables[1].measure(
                                Constraints(maxWidth = width, maxHeight = height),
                            )
                            val toolbar = if (showTextTools) {
                                measurables[3].measure(
                                    Constraints(
                                        maxWidth = (width - spaceLarge * 2).coerceAtLeast(0),
                                        maxHeight = height,
                                    ),
                                )
                            } else null
                            val dock = measurables[2].measure(
                                Constraints(maxWidth = width, maxHeight = height),
                            )
                            val documentTop = if (wide) maxOf(
                                spaceLarge + minimumTouchTarget + spaceSmall * 2 + spaceSmall,
                                recording.height + spaceLarge + spaceSmall,
                            ) else 0
                            val baseBottom = if (wide) noteDockClearance else maxOf(
                                noteDockClearance,
                                recording.height + spaceLarge + spaceSmall,
                            )
                            val documentBottom = baseBottom + (toolbar?.let { it.height + spaceSmall } ?: 0)
                            val documentHeight = (height - documentTop - documentBottom).coerceAtLeast(0)
                            val document = measurables[0].measure(Constraints.fixed(width, documentHeight))

                            layout(width, height) {
                                document.place(0, documentTop)
                                val recordingX = if (wide) {
                                    (width - spaceLarge - recording.width).coerceAtLeast(0)
                                } else spaceLarge
                                val recordingY = if (wide) spaceLarge else {
                                    (height - spaceLarge - recording.height).coerceAtLeast(0)
                                }
                                recording.place(recordingX, recordingY)
                                dock.place(0, (height - dock.height).coerceAtLeast(0))
                                toolbar?.place(
                                    (width - toolbar.width) / 2,
                                    (height - baseBottom - toolbar.height).coerceAtLeast(0),
                                )
                            }
                        }
                        }
                    }
                    }
                    if (wideLibraryContent != null) {
                        NoteWorkspaceSplitLayout(
                            sidebarVisible = showWorkspaceSidebar,
                            sidebarWidthDp = noteWorkspaceSidebarWidth(maxWidth.value, workspaceSidebarFraction),
                            onFractionChange = { workspaceSidebarFraction = it },
                            onResizeFinished = { fraction ->
                                workspaceSidebarFraction = fraction
                                workspacePreferences.setSidebarFraction(workspaceIdentity, fraction)
                            },
                            workspaceWidthDp = maxWidth.value,
                            fraction = workspaceSidebarFraction,
                            sidebar = {
                                if (showWorkspaceSidebar) {
                                    NoteWorkspaceSidebar(
                                        modifier = Modifier.width(noteWorkspaceSidebarWidth(maxWidth.value, workspaceSidebarFraction).dp),
                                        section = workspaceSidebarSection,
                                        onSectionChange = setWorkspaceSidebarSection,
                                        notesContent = { panelModifier ->
                                            workspaceLibraryStateHolder.SaveableStateProvider("native-note-library") {
                                                wideLibraryContent(
                                                    panelModifier,
                                                    { requestedId ->
                                                        if (requestedId == null || requestedId == selectedId) {
                                                            onOpen(requestedId)
                                                        } else {
                                                            afterInput { onOpen(requestedId) }
                                                        }
                                                    },
                                                    { showAsr = true },
                                                    { target -> afterInput { onOpenSearchTarget(target) } },
                                                )
                                            }
                                        },
                                        materialsContent = { panelModifier ->
                                            NoteMaterialsRail(
                                                note,
                                                sessions,
                                                onRecordings = { afterInput { showRecordings = true } },
                                                onMaterials = { afterInput { showMaterials = true } },
                                                onBlock = { id ->
                                                    val index = note.blocks.indexOfFirst { it.string("id") == id }
                                                    if (index >= 0) scope.launch { list.animateScrollToItem(index + 2) }
                                                },
                                                modifier = panelModifier,
                                            )
                                        },
                                    )
                                } else {
                                    Spacer(Modifier)
                                }
                            },
                            editor = editorArea,
                        )
                    } else {
                        editorArea()
                    }
                    if (showSaveStatus) NoteSaveStatusDialog(
                        state = noteSaveState(
                            saved = saved,
                            saveFailed = note.id in state.errors,
                            needsReview = editor.reviewIds.isNotEmpty(),
                        ),
                        saveProblem = saveProblem,
                        latestUpload = bodyUpload,
                        bodySync = bodySync,
                        onRetrySave = {
                            showSaveStatus = false
                            onRetry(note.id)
                        },
                        onReview = {
                            showSaveStatus = false
                            val index = note.blocks.indexOfFirst { it.string("id") in editor.reviewIds }
                            if (index >= 0) scope.launch { list.scrollToItem(index + 2) }
                        },
                        onOpenMaterials = {
                            showSaveStatus = false
                            openWorkspaceMaterials()
                        },
                        onDismiss = { showSaveStatus = false },
                    )
                }
                if (showRecordingConflict && activeOtherSession != null) ActiveRecordingConflictDialog(
                    title = activeOtherTitle ?: "另一篇笔记",
                    canOpenRecording = activeOtherNoteId != null,
                    onOpenRecording = {
                        showRecordingConflict = false
                        activeOtherNoteId?.let { id -> afterInput { onOpen(id) } }
                    },
                    onContinueEditing = { showRecordingConflict = false },
                )
                if (confirmFinish) AlertDialog(onDismissRequest = { confirmFinish = false },
                    title = { Text("结束这次记录？") },
                    text = { Text("本篇录音会停止，笔记与全部录音会固定为一个本机版本。之后仍可继续编辑和补录。\n\n如已对当前账号和服务器开启持续授权，完整材料会自动上传；否则只保存在本机。不会自动发起付费转写或 AI 分析。") },
                    confirmButton = { TextButton(onClick = { confirmFinish = false; afterInput { onFinish(it.id) } }, modifier = Modifier.testTag("note-confirm-finish")) { Text("结束并保存") } },
                    dismissButton = { TextButton(onClick = { confirmFinish = false }) { Text("继续记录") } })
                if (showAbout) AlertDialog(onDismissRequest = { showAbout = false }, title = { Text("笔记与原始材料") },
                    text = { Text("支持离线编辑 Markdown、拍照、手写和后台录音。材料上传状态单独显示；本机保存成功不等于已上传。\n\n笔记库可开启或撤销持续上传授权。上传只发送完整原始材料；录音转写、整理和 AI 分析仍分别需要你确认。") },
                    confirmButton = { TextButton(onClick = { showAbout = false }) { Text("知道了") } })
                if (showMaterials) NoteMaterialsSheet(note, sessions, materials, busy, { showMaterials = false }, onRetryMaterial, onExportMaterial,
                    onUpload = { uploadVersionId = it; showMaterials = false }, uploads = uploads, target = uploadTarget,
                    onResumeUpload = onResumeUpload, onPauseUpload = onPauseUpload,
                    asr = asr, artifacts = artifacts,
                    processing = processing,
                    onRefreshUploadReceipt = onRefreshUploadReceipt,
                    onRefreshProcessing = onRefreshProcessing,
                    onPromoteConflict = onPromoteUploadConflict,
                    onAsr = { asrVersionId = it; showAsr = true })
                if (showWorkspaceMaterials) {
                    ModalBottomSheet(
                        onDismissRequest = {
                            showWorkspaceMaterials = false
                            setWorkspaceSidebarSection(NoteWorkspaceSection.Notes)
                        },
                    ) {
                        NoteMaterialsRail(
                            note,
                            sessions,
                            onRecordings = {
                                showWorkspaceMaterials = false
                                setWorkspaceSidebarSection(NoteWorkspaceSection.Notes)
                                afterInput { showRecordings = true }
                            },
                            onMaterials = {
                                showWorkspaceMaterials = false
                                setWorkspaceSidebarSection(NoteWorkspaceSection.Notes)
                                afterInput { showMaterials = true }
                            },
                            onBlock = { id ->
                                showWorkspaceMaterials = false
                                setWorkspaceSidebarSection(NoteWorkspaceSection.Notes)
                                val index = note.blocks.indexOfFirst { it.string("id") == id }
                                if (index >= 0) scope.launch { list.animateScrollToItem(index + 2) }
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight * 0.8f),
                        )
                    }
                }
                if (showRecordings) NoteRecordingsSheet(
                    sessions, recording, playback, { showRecordings = false }, onPlaybackToggle,
                    onPlaybackSeek, onPlaybackRate, onPauseResume, onStopRecording,
                    onContinueInterrupted = { session -> showRecordings = false; afterInput { onContinueRecording(session) } },
                    recordingAudioFiles = recordingAudioFiles,
                )
                completion?.takeIf { it.noteId == note.id }?.let { finished ->
                    NoteCompletionSheet(materials.entries.firstOrNull { it.id == finished.versionId }, onDismissCompletion,
                        skippedRecordings = finished.skippedRecordings,
                        unattributableArchives = finished.unattributableArchives,
                        autoSubmitTarget = uploadTarget,
                        autoSubmitEnabled = autoSubmitAuthorization?.let { auth -> uploadTarget?.binding?.let { auth.serverIdentity == it.serverIdentity && auth.ownerId == it.ownerId } } == true,
                        onEnableAutoSubmit = { target -> onDismissCompletion(); onEnableAutoSubmit(finished.versionId, target) },
                        onRevokeAutoSubmit = { onDismissCompletion(); onRevokeAutoSubmit() },
                        onMaterials = { onDismissCompletion(); openWorkspaceMaterials() },
                        onLibrary = { onDismissCompletion(); onOpen(null) })
                }
              }
            }
            materials.entries.firstOrNull { it.id == uploadVersionId }?.let { version ->
                NoteUploadConsentSheet(version, uploadTarget, { uploadVersionId = null }, onUpload)
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(horizontal = d.spaceLarge)
                .padding(bottom = if (note != null) d.noteDockClearance else d.spaceLarge).testTag("note-message"))
            if (showAsr) NoteAsrSurface(
                state = asr,
                currentTarget = uploadTarget,
                initialVersionId = asrVersionId,
                initialTaskId = initialAsrTaskId,
                searchTarget = searchTarget?.takeIf { it.noteId == note?.id && it.field == "transcript" },
                recordingSessions = allRecordingSessions,
                playback = playback,
                recordingCaptureActive = RecordingPlaybackController.captureActive(recording),
                recordingAudioFiles = recordingAudioFiles,
                onRecordingPlaybackToggle = onPlaybackToggle,
                onRecordingPlaybackSeek = onPlaybackSeek,
                onRecordingPlaybackRate = onPlaybackRate,
                onRecordingPlayFrom = onPlaybackPlayFrom,
                onSyncedRecordingPlayFrom = onSyncedRecordingPlayFrom,
                onDismiss = { showAsr = false },
                actions = asrActions,
            )
            artifactOverlay()
            if (legacyMigration.visible) LegacyQuickNoteMigrationScreen(
                state = legacyMigration,
                onRefresh = legacyMigrationActions.refresh,
                onPage = legacyMigrationActions.page,
                onSelect = legacyMigrationActions.select,
                onConfirm = legacyMigrationActions.confirm,
                onRevoke = legacyMigrationActions.revoke,
                onDismissPreview = legacyMigrationActions.dismissPreview,
                onOpenNote = legacyMigrationActions.openNote,
                onClose = legacyMigrationActions.close,
            )
        }
    }
}
