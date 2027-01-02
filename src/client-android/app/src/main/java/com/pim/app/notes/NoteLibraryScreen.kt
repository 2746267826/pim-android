package com.pim.app.notes

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListPrefetchScope
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.layout.NestedPrefetchScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.pim.app.recording.RecordingState
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * The note library keeps mutable read and retry state in the visible rows. Compose's default
 * lazy-list prefetcher measures an off-screen row on the platform prefetch thread, which can
 * overlap a row update during connected tests and trip SnapshotStateObserver's thread check.
 * The library does not contain nested lazy content that needs prefetching, so keeping prefetch
 * disabled preserves the visible list behavior without scheduling those off-screen measurements.
 */
@OptIn(ExperimentalFoundationApi::class)
private object NoteLibraryPrefetchStrategy : LazyListPrefetchStrategy {
    override fun LazyListPrefetchScope.onScroll(delta: Float, layoutInfo: LazyListLayoutInfo) = Unit

    override fun LazyListPrefetchScope.onVisibleItemsUpdated(layoutInfo: LazyListLayoutInfo) = Unit

    override fun NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) = Unit
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun NoteLibraryScreen(
    state: NotesState, selectedId: String?, recording: RecordingState, busy: Boolean,
    onCreate: () -> Unit, onOpen: (String?) -> Unit, onExit: (() -> Unit)?,
    modifier: Modifier = Modifier,
    showCurrentNote: Boolean = false,
    uploads: NoteUploadsState = NoteUploadsState(),
    currentTarget: NoteUploadTarget? = null,
    autoSubmitAuthorization: NoteAutoSubmitAuthorization? = null,
    onEnableAutoSubmit: (NoteUploadTarget) -> Unit = {}, onRevokeAutoSubmit: () -> Unit = {},
    onResumeUpload: (String) -> Unit = {}, onPauseUpload: (String) -> Unit = {},
    asrTaskCount: Int = 0, onAsr: () -> Unit = {}, onImport: () -> Unit = {},
    onLegacyQuickNotes: () -> Unit = {},
    cloudNotes: CloudNotesState = CloudNotesState(), onRefreshCloudNotes: () -> Unit = {},
    onOpenCloudNote: (String, () -> Unit) -> Unit = { _, onFinished -> onFinished() },
    onReloadUploads: () -> Unit = {},
    onRetryLoad: () -> Unit = {}, onRetryReadNote: (String) -> Unit = {},
    onRefreshNotes: () -> Unit = {},
    noteSearch: NoteSearchUiState = NoteSearchUiState(),
    onOpenNoteSearch: (() -> Unit)? = null,
    onCloseNoteSearch: () -> Unit = {},
    onSearchNotes: (String, NoteSearchMatch, NoteSearchSort) -> Unit = { _, _, _ -> },
    onNoteSearchLoadMore: () -> Unit = {},
    onRetryNoteSearch: () -> Unit = {},
    onOpenNoteSearchResult: (NoteSearchHit) -> Unit = {},
    onNoteSearchReturnFocus: (NoteSearchReturnFocus) -> Unit = {},
    deviceOffline: Boolean = false,
    asr: NoteAsrRepositoryState = NoteAsrRepositoryState(),
    artifacts: NoteArtifactRepositoryState = NoteArtifactRepositoryState(),
    processing: NoteProcessingRepositoryState = NoteProcessingRepositoryState(),
    onRefreshProcessing: (String, String, NoteUploadTarget) -> Unit = { _, _, _ -> },
    uploadHistoryRequestCount: Int = 0,
    hasHiddenUploadJobs: Boolean = false,
    organization: NoteOrganizationState = NoteOrganizationState(),
    noteBulk: NoteBulkState = NoteBulkState(),
    organizationActions: NoteOrganizationActions = NoteOrganizationActions(),
    activeRecordingNoteId: String? = null,
) {
    val d = PimTheme.dimensions
    val historyJobs = rememberUploadJobsForTarget(uploads, currentTarget)
    var search by rememberSaveable { mutableStateOf("") }
    var showMore by rememberSaveable { mutableStateOf(false) }
    var showTopMore by rememberSaveable { mutableStateOf(false) }
    var showUploadHistory by rememberSaveable { mutableStateOf(false) }
    var uploadHistoryNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var cloudBusyId by remember { mutableStateOf<String?>(null) }
    var bulkDialogOpen by rememberSaveable { mutableStateOf(false) }
    var sortByCreated by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(uploadHistoryRequestCount) {
        if (uploadHistoryRequestCount > 0) showUploadHistory = true
    }
    LaunchedEffect(bulkDialogOpen, deviceOffline) {
        if (bulkDialogOpen && !deviceOffline && !organization.loaded && !organization.loading) {
            organizationActions.refresh()
        }
    }
    LaunchedEffect(noteBulk.operationId, noteBulk.attemptId, noteBulk.receipt?.status) {
        if (hasUnresolvedBulkAttempt(noteBulk) ||
            noteBulk.receipt?.status == com.pim.core.contract.NativeNoteBulkReceiptStatus.PROCESSING
        ) {
            bulkDialogOpen = true
        }
    }
    fun openBulkManager() {
        bulkDialogOpen = true
    }
    val entries = state.entries.filter { entry -> search.isBlank() || entry.title.contains(search, true) ||
        state.documents[entry.id]?.blocks?.any { it.string("kind") == "markdown" && it.string("text").contains(search, true) } == true }
        .sortedWith(
            if (sortByCreated) compareByDescending { entry -> state.documents[entry.id]?.createdAtMillis ?: 0L }
            // 最近编辑：编辑时间未知的旧记录以创建时间参与同一组比较，仅用于排序。
            else compareByDescending { entry ->
                state.documents[entry.id]?.let { it.lastEditedAtMillis ?: it.createdAtMillis } ?: 0L
            },
        )
    val interruptedByNote = interruptedRecordingsByNote(recording)
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
        ) {
            Text("排序", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { sortByCreated = false }, modifier = Modifier.testTag("notes-sort-edited")) {
                Text("最近编辑")
            }
            TextButton(onClick = { sortByCreated = true }, modifier = Modifier.testTag("notes-sort-created")) {
                Text("最近创建")
            }
        }
        // List read failures are rendered outside the LazyColumn so a compact notice can never
        // insert an item above the rows: the list's item indices and scroll offset stay stable and
        // the browsing position survives an update failure.
        state.loadFailure?.let { failure ->
            Box(Modifier.fillMaxWidth().padding(horizontal = d.spaceLarge)) {
                NoteLibraryFirstReadFailure(failure, busy, onRetryLoad)
            }
        }
        if (state.loadFailure == null && state.loadFailed) {
            Box(Modifier.fillMaxWidth().padding(horizontal = d.spaceLarge)) {
                NoteLibraryFirstReadFailure(
                    NoteLibraryLoadFailure(
                        scope = NoteLibraryReadScope.FirstRead,
                        reason = state.readFailures.lastOrNull()?.reason ?: "本机记录读取失败",
                    ),
                    busy,
                    onRetryLoad,
                )
            }
        }
        state.refreshFailure?.let { failure ->
            Box(Modifier.fillMaxWidth().padding(horizontal = d.spaceLarge)) {
                NoteLibraryRefreshFailure(failure, busy, onRetryLoad)
            }
        }
        LazyColumn(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = d.noteDocumentMaxWidth).weight(1f).fillMaxWidth().testTag("notes-library"),
            state = rememberLazyListState(prefetchStrategy = NoteLibraryPrefetchStrategy),
            contentPadding = PaddingValues(start = d.spaceLarge, end = d.spaceLarge, bottom = d.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(d.spaceMedium)
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (onExit != null) {
                        IconButton(onClick = onExit) { Icon(Icons.Default.ArrowBack, "返回应用") }
                    }
                    Spacer(Modifier.weight(1f))
                    Box {
                        IconButton(
                            onClick = { showTopMore = true },
                            modifier = Modifier.testTag("notes-top-more"),
                        ) { Icon(Icons.Default.MoreHoriz, "更多") }
                        DropdownMenu(expanded = showTopMore, onDismissRequest = { showTopMore = false }) {
                            DropdownMenuItem(
                                text = { Text("刷新本机记录") },
                                leadingIcon = { Icon(Icons.Default.Refresh, null) },
                                modifier = Modifier.testTag("notes-refresh"),
                                enabled = state.loaded && !busy,
                                onClick = {
                                    showTopMore = false
                                    onRefreshNotes()
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        when {
                                            uploads.loadFailed -> "上传记录 · 读取失败"
                                            historyJobs.isNotEmpty() -> "上传记录 · ${historyJobs.size} 个"
                                            else -> "上传记录"
                                        },
                                    )
                                },
                                leadingIcon = { Icon(Icons.Default.FileUpload, null) },
                                modifier = Modifier.testTag("notes-upload-history-open"),
                                onClick = {
                                    showTopMore = false
                                    uploadHistoryNoteId = null
                                    showUploadHistory = true
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(d.spaceSmall))
                if (state.importQuarantine.retainedCount > 0) {
                    PimStatusBanner(
                        "有导入失败的文件包暂存在本机。请重新选择文件后再试；较早的失败文件包可能会清理，已保存的笔记不会受影响。",
                        PimStatusTone.Warning,
                    )
                }
                Spacer(Modifier.height(d.spaceMedium))
                OutlinedTextField(search, { search = it }, label = { Text("搜索笔记") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, null) }, modifier = Modifier.fillMaxWidth().testTag("notes-search"))
                if (onOpenNoteSearch != null) {
                    Spacer(Modifier.height(d.spaceSmall))
                    OutlinedButton(
                        onClick = onOpenNoteSearch,
                        modifier = Modifier.fillMaxWidth().testTag("notes-fulltext-open"),
                    ) {
                        Icon(Icons.Default.Search, null)
                        Spacer(Modifier.width(d.spaceSmall))
                        Text("全文搜索")
                    }
                }
                if (noteSearch.visible) {
                    Spacer(Modifier.height(d.spaceSmall))
                    NoteFullTextSearchSection(
                        state = noteSearch,
                        onClose = onCloseNoteSearch,
                        onSearch = onSearchNotes,
                        onLoadMore = onNoteSearchLoadMore,
                        onRetry = onRetryNoteSearch,
                        onOpenResult = onOpenNoteSearchResult,
                        selectionMode = noteBulk.selectionMode,
                        selectionCount = noteBulk.selection.size,
                        bulkResultAvailable = noteBulk.receipt != null || hasUnresolvedBulkAttempt(noteBulk),
                        selectedIds = remember(noteBulk.selection) {
                            noteBulk.selection.asSequence().filter { it.kind == "note" }.map { it.id }.toSet()
                        },
                        selectionDisabled = deviceOffline || busy || organization.operation != null || noteBulk.loading || hasUnresolvedBulkAttempt(noteBulk) ||
                            noteBulk.receipt?.status == com.pim.core.contract.NativeNoteBulkReceiptStatus.PROCESSING,
                        onEnterSelection = organizationActions.enterBulkSelection,
                        onToggleSelection = { organizationActions.toggleBulkSelection("note", it) },
                        onAddSearchScope = {
                            organizationActions.addBulkScope("search")
                            openBulkManager()
                        },
                        onOpenBulkManager = ::openBulkManager,
                        onReturnFocusHandled = onNoteSearchReturnFocus,
                    )
                }
            }
            if (currentTarget != null) item(key = "note-organization") {
                NoteOrganizationPanel(
                    state = organization,
                    busy = busy,
                    actions = organizationActions,
                    activeRecordingNoteId = activeRecordingNoteId,
                    bulk = noteBulk,
                    offline = deviceOffline,
                    onBulkDialogOpenChange = { open ->
                        if (open) openBulkManager() else bulkDialogOpen = false
                    },
                )
            }
            if (showCurrentNote && selectedId != null) item(key = "workspace-current-note") {
                val title = noteDisplayTitle(state, selectedId)
                Column(Modifier.fillMaxWidth().padding(horizontal = d.spaceLarge, vertical = d.spaceSmall)) {
                    Text("当前笔记", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(title, Modifier.testTag("workspace-current-note-path"),
                        style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Divider()
            }
            recording.session?.takeIf { it.active && it.noteId != null && (!showCurrentNote || it.noteId != selectedId) }?.let { session ->
                val title = session.noteId?.let { noteDisplayTitle(state, it) } ?: "未命名记录"
                item {
                    OutlinedCard(onClick = { onOpen(session.noteId) }, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(d.spaceLarge), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(d.spaceMedium)) {
                            Icon(Icons.Default.GraphicEq, null, tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f)) {
                                Text("正在录音：$title", style = MaterialTheme.typography.titleSmall, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                                Text("点按返回原笔记，或继续在列表中浏览；离开编辑页不会结束录音",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            Icon(Icons.Default.ChevronRight, null)
                        }
                    }
                }
            }
            if (!state.loaded && !state.loadFailed) item {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = d.spaceMedium).testTag("notes-loading"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(d.spaceMedium),
                ) {
                    LinearProgressIndicator(Modifier.weight(1f))
                    Text(
                        "正在读取记录…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.loaded && state.entries.isEmpty()) item {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = d.noteHeaderClearance).testTag("notes-empty"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceVariant) {
                        Icon(Icons.Default.EditNote, null, Modifier.padding(d.spaceExtraLarge).size(d.minimumTouchTarget),
                            tint = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.height(d.spaceExtraLarge))
                    Text("从一页空白开始", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(d.spaceSmall))
                    Text("写笔记、拍照片，也可以随手写下来。\n需要时再开启录音。",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (state.loaded && entries.isEmpty() && state.entries.isNotEmpty()) item {
                Text("没有匹配的笔记", Modifier.testTag("notes-no-results"), style = MaterialTheme.typography.bodyMedium)
            }
            items(entries, key = { it.id }) { entry ->
                var statusExpanded by rememberSaveable { mutableStateOf(false) }
                val note = state.documents[entry.id]
                val selected = entry.id == selectedId
                val bodySync = note?.takeIf { currentTarget != null }?.let {
                    noteBodySyncStatus(
                        uploads.jobs,
                        it.id,
                        it.revision,
                        currentTarget,
                        jobsLoaded = uploads.loaded,
                        loadFailed = uploads.loadFailed,
                        deviceOffline = deviceOffline,
                    )
                }
                val bodyUpload = bodySync?.jobId?.let { id -> uploads.jobs.firstOrNull { it.id == id } }
                val uploadNotice = noteUploadNotice(bodyUpload)
                val recordingActive = recording.session?.let { it.noteId == entry.id && it.active } == true
                val processingEntry = bodyUpload?.let { job ->
                    currentTarget?.let { processing.entry(it.binding, job.noteId, job.versionId, it.generation) }
                }
                OutlinedCard(
                    onClick = { onOpen(entry.id) }, enabled = !entry.damaged && !busy,
                    modifier = Modifier.fillMaxWidth()
                        .semantics { this.selected = selected }
                        .testTag("note-open-${entry.id}"),
                    border = BorderStroke(
                        d.borderWidth,
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    ),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surface,
                    )
                ) {
                    Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            Icon(Icons.Default.Description, null, Modifier.size(d.iconSize), tint = MaterialTheme.colorScheme.primary)
                            Text(entry.title.ifBlank { "未命名记录" }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val snippet = note?.blocks?.firstOrNull { it.string("kind") == "markdown" && it.string("text").isNotBlank() }
                            ?.string("text")?.replace('\n', ' ')?.take(180)
                        if (snippet != null) Text(snippet, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (entry.damaged) {
                            Text(entry.readProblem ?: "无法读取，原材料保留", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                            NoteRowReadProblem(entry, busy) { onRetryReadNote(entry.id) }
                        } else {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(d.spaceSmall),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                                    Text(buildString {
                                        append("创建 ${note?.let(::noteDate).orEmpty()}")
                                        val photos = note?.blocks?.count { it.string("kind") == "photo" } ?: 0
                                        val inks = note?.blocks?.count { it.string("kind") == "ink" } ?: 0
                                        if (photos > 0) append(" · $photos 张照片")
                                        if (inks > 0) append(" · $inks 张手写")
                                    }, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(buildString {
                                        append("最后编辑 ")
                                        append(note?.lastEditedAtMillis?.let(::noteTime) ?: "编辑时间未知")
                                    }, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    // 未知编辑时间只在比较时取创建值；单独标出，避免把它当成已确认的编辑时刻。
                                    if (note != null && note.lastEditedAtMillis == null) {
                                        Text("排序按创建时间 ${noteDate(note)}", style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (interruptedByNote.containsKey(entry.id)) {
                                        Text(
                                            "录音已中断，点按查看并继续",
                                            modifier = Modifier.testTag("note-interrupted-recording-${entry.id}"),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = PimTheme.statusColors.onWarningContainer,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (!recordingActive) NoteRecordingLine(entry.id, recording)
                                }
                                Row(
                                    Modifier.weight(1f).heightIn(min = d.minimumTouchTarget)
                                        .testTag("note-list-status-toggle-${entry.id}")
                                        .semantics { stateDescription = if (statusExpanded) "已展开" else "已收起" }
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = if (statusExpanded) "收起本篇状态" else "展开本篇状态",
                                        ) { statusExpanded = !statusExpanded },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        Modifier.weight(1f),
                                        horizontalAlignment = Alignment.End,
                                        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
                                    ) {
                                        bodySync?.let { sync ->
                                            Text(
                                                sync.label,
                                                Modifier.testTag("note-sync-line-${entry.id}"),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = when (sync.tone) {
                                                    NoteUploadNoticeTone.Error -> MaterialTheme.colorScheme.error
                                                    NoteUploadNoticeTone.Warning -> PimTheme.statusColors.onWarningContainer
                                                    NoteUploadNoticeTone.Success -> PimTheme.statusColors.onSuccessContainer
                                                    NoteUploadNoticeTone.Info -> MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                textAlign = TextAlign.End,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        state.saveProblems[entry.id]?.let { problem ->
                                            Text(
                                                "本机保存失败：$problem",
                                                Modifier.testTag("note-save-problem-${entry.id}"),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                                textAlign = TextAlign.End,
                                            )
                                        }
                                        if (recordingActive) {
                                            NoteRecordingLine(entry.id, recording, maxLines = 2, textAlign = TextAlign.End)
                                        } else {
                                            Text(
                                                processingEntry?.let {
                                                    if (it.problem != null) "处理情况读取失败"
                                                    else it.status?.let { status -> noteProcessingStateLabel(status.state) }
                                                } ?: "处理情况",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                textAlign = TextAlign.End,
                                            )
                                        }
                                    }
                                    Icon(
                                        if (statusExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        modifier = Modifier.size(d.iconSize),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (statusExpanded) {
                                NoteLibraryStatusDetails(
                                    entry.id, bodySync, bodyUpload, currentTarget, asr, artifacts, processingEntry,
                                    deviceOffline, onRefreshProcessing,
                                    onOpenUploadHistory = {
                                        uploadHistoryNoteId = entry.id
                                        showUploadHistory = true
                                    },
                                )
                            }
                        }
                        if (uploadNotice != null) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    uploadNotice.label,
                                    Modifier.weight(1f).testTag("note-upload-notice-${entry.id}"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = when (uploadNotice.tone) {
                                        NoteUploadNoticeTone.Error -> MaterialTheme.colorScheme.error
                                        NoteUploadNoticeTone.Warning -> PimTheme.statusColors.onWarningContainer
                                        NoteUploadNoticeTone.Success -> PimTheme.statusColors.onSuccessContainer
                                        NoteUploadNoticeTone.Info -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(
                                    onClick = {
                                        uploadHistoryNoteId = entry.id
                                        showUploadHistory = true
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("note-upload-issue-${entry.id}"),
                                ) { Text("查看上传记录") }
                            }
                        } else if (bodySync?.jobId != null && bodySync.canOpenUploads) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    onClick = {
                                        uploadHistoryNoteId = entry.id
                                        showUploadHistory = true
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("note-upload-issue-${entry.id}"),
                                ) { Text("查看同步记录") }
                            }
                        }
                    }
                }
            }
            item {
                Spacer(Modifier.height(d.spaceMedium))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("云端笔记", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onRefreshCloudNotes, enabled = !cloudNotes.loading && !busy) {
                        Text(if (cloudNotes.loading) "正在刷新" else "刷新")
                    }
                }
                Text("列表会自动查找云端副本；点选后校验并下载。已有同一笔记时不会覆盖。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                cloudNotes.problem?.let { problem ->
                    PimStatusBanner(problem, if (cloudNotes.unsupported) PimStatusTone.Info else PimStatusTone.Warning)
                }
                if (cloudNotes.loading && cloudNotes.entries.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                cloudNotes.entries.forEach { cloud ->
                    OutlinedCard(
                        onClick = {
                            cloudBusyId = cloud.summary.noteId
                            // Busy-state flows can conflate a quick start and finish. The request
                            // completion callback releases this card for success and failure.
                            onOpenCloudNote(cloud.summary.noteId) {
                                if (cloudBusyId == cloud.summary.noteId) cloudBusyId = null
                            }
                        },
                        enabled = !busy && cloudBusyId == null && cloud.problem == null,
                        modifier = Modifier.fillMaxWidth().testTag("cloud-note-open-${cloud.summary.noteId}"),
                    ) {
                        Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            Text(cloud.summary.title.ifBlank { "未命名云端笔记" }, style = MaterialTheme.typography.titleMedium)
                            Text(cloud.problem ?: if (cloudBusyId == cloud.summary.noteId) "正在安全下载并校验材料…" else "点选后下载到本机笔记库",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (cloudNotes.loaded && cloudNotes.entries.isEmpty() && cloudNotes.problem == null) {
                    Text("暂无云端笔记", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                NoteAutoSubmitControl(currentTarget, autoSubmitAuthorization, onEnableAutoSubmit, onRevokeAutoSubmit)
                TextButton(onClick = { showMore = !showMore }, modifier = Modifier.fillMaxWidth().testTag("notes-more-toggle")) {
                    Text(if (showMore) "收起更多功能" else "更多功能")
                }
                if (showMore) {
                    OutlinedButton(onClick = onAsr, modifier = Modifier.fillMaxWidth().testTag("note-asr-open")) {
                        Icon(Icons.Default.GraphicEq, null); Spacer(Modifier.width(d.spaceSmall))
                        Text(if (asrTaskCount > 0) "录音转写任务 · $asrTaskCount 个" else "录音转写任务")
                    }
                    Spacer(Modifier.height(d.spaceSmall))
                    OutlinedButton(onClick = onLegacyQuickNotes,
                        modifier = Modifier.fillMaxWidth().testTag("legacy-quicknote-migration-open")) {
                        Icon(Icons.Default.MoveToInbox, null); Spacer(Modifier.width(d.spaceSmall))
                        Text("迁移旧快速记录")
                    }
                    Spacer(Modifier.height(d.spaceSmall))
                    Text("离线文档包用于备份或恢复旧包，不是日常同步步骤。包内可能含录音；网页端不支持导入录音。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(d.spaceSmall))
                    OutlinedButton(onClick = { if (!busy) onImport() }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("note-import-package")) {
                        Icon(Icons.Default.FileUpload, null); Spacer(Modifier.width(d.spaceSmall))
                        Text("导入可编辑文档包")
                    }
                }
            }
        }
        ExtendedFloatingActionButton(
            onClick = { if (state.loaded && !busy) onCreate() },
            modifier = Modifier.align(Alignment.End).padding(horizontal = d.spaceLarge, vertical = d.spaceSmall).testTag("notes-create")
                .semantics { if (!state.loaded || busy) disabled() },
            icon = { Icon(Icons.Default.Add, null) }, text = { Text(if (busy) "处理中" else "新建记录") },
            containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary
        )
    }
    if (showUploadHistory) {
        NoteUploadHistoryDialog(
            state = uploads.copy(jobs = historyJobs),
            target = currentTarget,
            focusNoteId = uploadHistoryNoteId,
            focusTitle = uploadHistoryNoteId?.let { noteDisplayTitle(state, it) },
            onResume = onResumeUpload,
            onPause = onPauseUpload,
            onReload = onReloadUploads,
            onShowAll = { uploadHistoryNoteId = null },
            hasHiddenJobs = hasHiddenUploadJobs,
            onDismiss = { showUploadHistory = false },
        )
    }
    if (bulkDialogOpen) NoteBulkDialog(
        state = noteBulk,
        folders = organization.folders,
        busy = busy || deviceOffline || noteBulk.loading || organization.loading || organization.operation != null,
        folderLoadFailure = organization.failure,
        onDismiss = { bulkDialogOpen = false },
        onPreview = organizationActions.previewBulk,
        onExecute = organizationActions.executeBulk,
        onRefreshReceipt = organizationActions.refreshBulkReceipt,
        onRetryFailed = organizationActions.retryFailedBulk,
        onRenameFolder = organizationActions.renameBulkFolder,
        onRemove = { item -> organizationActions.toggleBulkSelection(item.kind, item.id) },
    )
}

internal fun noteDate(note: NoteDocument): String = (note.source["createdAtMillis"] as? JsonPrimitive)?.longOrNull?.let {
    SimpleDateFormat("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(it))
}.orEmpty()

internal fun noteTime(millis: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(millis))

internal fun noteDisplayTitle(state: NotesState, id: String): String =
    state.documents[id]?.title?.takeIf { it.isNotBlank() }
        ?: state.entries.firstOrNull { it.id == id }?.title?.takeIf { it.isNotBlank() }
        ?: "未命名记录"
