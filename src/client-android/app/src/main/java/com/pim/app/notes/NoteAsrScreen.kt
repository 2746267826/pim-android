package com.pim.app.notes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import com.pim.app.recording.RecordingPlaybackState
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.core.contract.AiAsrDestinationConsent
import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NoteAsrSegmentDto
import com.pim.core.contract.NoteAsrRouteConsent
import com.pim.core.contract.NoteAsrRouteConfigDto
import com.pim.core.contract.NoteAsrSourceDto
import java.io.File

data class NoteAsrActions(
    val refresh: () -> Unit = {},
    val refreshTask: (String) -> Unit = {},
    val loadSegments: (String) -> Unit = {},
    val stop: (String) -> Unit = {},
    val retry: (String, List<Int>) -> Unit = { _, _ -> },
    val retranscribeSegment: (String, Int, AiAsrDestinationConsent?, NoteAsrRouteConsent) -> Unit = { _, _, _, _ -> },
    val replayRetranscription: (String, Int) -> Unit = { _, _ -> },
    val markNoContent: (String, Int) -> Unit = { _, _ -> },
    val restoreNoContent: (String, Int) -> Unit = { _, _ -> },
    val start: (String, NoteAsrDestinationDto, String) -> Unit = { _, _, _ -> },
    val replayStart: (String) -> Unit = {},
    val replayRetry: (String) -> Unit = {},
    val resolveTranscriptResult: (String, Int, String, String, String) -> Unit = { _, _, _, _, _ -> },
    val replayTranscriptResult: (String) -> Unit = {},
    val openDerived: (versionId: String, noteId: String, asrTaskId: String?) -> Unit = { _, _, _ -> },
    val exportTask: (String) -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteAsrSurface(
    state: NoteAsrRepositoryState,
    currentTarget: NoteUploadTarget?,
    initialVersionId: String?,
    initialTaskId: String? = null,
    searchTarget: NativeNoteSearchTarget? = null,
    onDismiss: () -> Unit,
    onOpenTask: ((NoteAsrTaskRecord) -> Unit)? = null,
    actions: NoteAsrActions,
    recordingSessions: List<RecordingSession> = emptyList(),
    playback: RecordingPlaybackState = RecordingPlaybackState(),
    recordingCaptureActive: Boolean = false,
    recordingAudioFiles: (RecordingSession) -> List<File> = { emptyList() },
    onRecordingPlaybackToggle: (RecordingSession) -> Unit = {},
    onRecordingPlaybackSeek: (RecordingSession, Long) -> Unit = { _, _ -> },
    onRecordingPlaybackRate: (Float) -> Unit = {},
    onRecordingPlayFrom: (RecordingSession, Long) -> Unit = { _, _ -> },
    onSyncedRecordingPlayFrom: (NoteAsrTaskRecord, String, Long) -> Unit = { _, _, _ -> },
) {
    var selectedTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var transcriptTargetApplied by rememberSaveable(
        searchTarget?.noteId,
        searchTarget?.query,
        searchTarget?.index,
    ) { mutableStateOf(false) }
    var consentVersionId by rememberSaveable { mutableStateOf(initialVersionId) }
    val selected = state.tasks.firstOrNull { it.taskId == selectedTaskId }
    val transcriptTarget = searchTarget?.takeIf { it.field == "transcript" }
    val boundTasks = remember(state.tasks, currentTarget?.binding) {
        state.tasks.filter { currentTarget == null || it.isBoundTo(currentTarget) }
    }
    val targetTask = remember(boundTasks, currentTarget?.binding, transcriptTarget) {
        if (currentTarget == null) null else chooseTranscriptTask(boundTasks, transcriptTarget)
    }
    LaunchedEffect(initialTaskId, boundTasks) {
        initialTaskId?.let { taskId ->
            if (boundTasks.any { it.taskId == taskId }) selectedTaskId = taskId
        }
    }
    LaunchedEffect(initialVersionId) { consentVersionId = initialVersionId }
    LaunchedEffect(transcriptTarget?.noteId, transcriptTarget?.query, transcriptTarget?.index, targetTask?.taskId) {
        if (transcriptTarget != null && !transcriptTargetApplied && targetTask != null) {
            selectedTaskId = targetTask.taskId
            transcriptTargetApplied = true
        }
    }
    BackHandler {
        if (selectedTaskId != null) selectedTaskId = null else onDismiss()
    }
    LaunchedEffect(currentTarget?.binding) { actions.refresh() }
    LaunchedEffect(selectedTaskId, selected?.task?.revision) {
        if (selected?.task != null && selected.isBoundTo(currentTarget)) actions.loadSegments(selected.taskId)
    }
    val canOfferStart = consentVersionId != null &&
        state.destinations.isNotEmpty() &&
        state.destinationBinding == currentTarget?.binding &&
        state.sourceBinding == currentTarget?.binding &&
        state.sources.any { it.versionId == consentVersionId } &&
        state.tasks.none { it.versionId == consentVersionId && it.task != null }
    Surface(Modifier.fillMaxSize().testTag("note-asr-screen"), color = MaterialTheme.colorScheme.background) {
        if (selected == null) {
            NoteAsrTaskList(
                state = state,
                currentTarget = currentTarget,
                initialVersionId = initialVersionId,
                searchTarget = transcriptTarget,
                hasTargetTask = targetTask != null,
                onDismiss = onDismiss,
                onRefresh = actions.refresh,
                onOpen = { taskId ->
                    state.tasks.firstOrNull { it.taskId == taskId }?.let { task ->
                        onOpenTask?.invoke(task) ?: run { selectedTaskId = taskId }
                    }
                },
                onRefreshTask = actions.refreshTask,
            )
        } else {
            NoteAsrTaskDetail(
                record = selected,
                state = state,
                currentTarget = currentTarget,
                onBack = { selectedTaskId = null },
                onRefreshTask = actions.refreshTask,
                onLoadSegments = actions.loadSegments,
                onStop = actions.stop,
                onRetry = { indexes -> actions.retry(selected.taskId, indexes) },
                onRetranscribeSegment = { index, target, route ->
                    actions.retranscribeSegment(selected.taskId, index, target.destination, route)
                },
                onMarkNoContent = { index -> actions.markNoContent(selected.taskId, index) },
                onRestoreNoContent = { index -> actions.restoreNoContent(selected.taskId, index) },
                onResolveTranscriptResult = { index, choice, revision, resultIdentity ->
                    actions.resolveTranscriptResult(selected.taskId, index, choice, revision, resultIdentity)
                },
                onReplayRetranscription = { index ->
                    actions.replayRetranscription(selected.taskId, index)
                },
                onReplayTranscriptResult = { actions.replayTranscriptResult(selected.taskId) },
                onReplayStart = actions.replayStart,
                onReplayRetry = actions.replayRetry,
                onOpenDerived = actions.openDerived,
                onExportTask = actions.exportTask,
                searchTarget = transcriptTarget,
                recordingSessions = recordingSessions,
                playback = playback,
                recordingCaptureActive = recordingCaptureActive,
                recordingAudioFiles = recordingAudioFiles,
                onRecordingPlaybackToggle = onRecordingPlaybackToggle,
                onRecordingPlaybackSeek = onRecordingPlaybackSeek,
                onRecordingPlaybackRate = onRecordingPlaybackRate,
                onRecordingPlayFrom = onRecordingPlayFrom,
                onSyncedRecordingPlayFrom = onSyncedRecordingPlayFrom,
            )
        }
    }
    if (canOfferStart) {
        val versionId = checkNotNull(consentVersionId)
        NoteAsrConsentSheet(
            versionId = versionId,
            source = state.sources.firstOrNull { it.versionId == versionId },
            target = currentTarget,
            destinations = state.destinations,
            onDismiss = { consentVersionId = null },
            onConfirm = { destination, language ->
                consentVersionId = null
                actions.start(versionId, destination, language)
            },
        )
    }
}

@Composable
internal fun NoteAsrTaskList(
    state: NoteAsrRepositoryState,
    currentTarget: NoteUploadTarget?,
    initialVersionId: String?,
    searchTarget: NativeNoteSearchTarget? = null,
    hasTargetTask: Boolean = false,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    onRefreshTask: (String) -> Unit,
) {
    val d = PimTheme.dimensions
    val source = state.sources.firstOrNull { it.versionId == initialVersionId }
    val tasks = remember(state.tasks, initialVersionId) {
        state.tasks.sortedWith(compareByDescending<NoteAsrTaskRecord> { it.versionId == initialVersionId }
            .thenByDescending { it.createdAtMillis })
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = d.spaceSmall, vertical = d.spaceSmall),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss, modifier = Modifier.testTag("note-asr-close")) {
                Icon(Icons.Default.ArrowBack, "返回笔记")
            }
            Column(Modifier.weight(1f)) {
                Text("录音转写", style = MaterialTheme.typography.titleLarge)
                Text("录音转写 · 单独授权", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onRefresh, enabled = !state.syncing,
                modifier = Modifier.testTag("note-asr-refresh")) {
                Icon(Icons.Default.Refresh, "刷新")
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).testTag("note-asr-tasks"),
            contentPadding = PaddingValues(horizontal = d.spaceLarge, vertical = d.spaceMedium),
            verticalArrangement = Arrangement.spacedBy(d.spaceMedium),
        ) {
            if (state.syncing) item(key = "note-asr-loading") {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (searchTarget != null) item(key = "note-asr-search-target") {
                PimStatusBanner(
                    if (hasTargetTask) {
                        "全文搜索命中：转写。已选择本机同一笔记的转写任务，正在打开录音转写。"
                    } else {
                        "全文搜索命中：转写。本机没有绑定该笔记的转写任务；未自动创建收费任务，也不会伪造片段。"
                    },
                    if (hasTargetTask) PimStatusTone.Info else PimStatusTone.Warning,
                    Modifier.testTag("note-asr-search-target"),
                )
            }
            item(key = "note-asr-upload-consent-notice") {
                PimStatusBanner(
                    "同意上传只表示保存材料，不代表同意转写。转写会把录音发送给第三方服务，可能产生费用，需要单独确认。",
                    PimStatusTone.Info,
                    Modifier.testTag("note-asr-after-upload-notice"),
                )
            }
            if (!state.newTaskAvailable) item(key = "note-asr-destination-unavailable") {
                PimStatusBanner(state.newTaskProblem, PimStatusTone.Warning,
                    Modifier.testTag("note-asr-destination-unavailable"))
            }
            state.sourceProblem?.let { problem ->
                item(key = "note-asr-source-problem") { PimStatusBanner(problem, PimStatusTone.Warning) }
            }
            state.message?.let { problem ->
                item(key = "note-asr-message") { PimStatusBanner(problem, PimStatusTone.Warning) }
            }
            if (state.loadFailed) item(key = "note-asr-load-failed") {
                PimStatusBanner("部分本机转写任务无法读取；其余任务保留，损坏文件未被覆盖。", PimStatusTone.Error)
            }
            if (initialVersionId != null) item(key = "note-asr-fixed-source-$initialVersionId") {
                FixedSourceCard(initialVersionId, source)
            }
            if (state.tasks.isEmpty() && !state.syncing) item(key = "note-asr-empty") {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                        Text("没有已保存的转写任务", style = MaterialTheme.typography.titleMedium)
                        Text("从已保存的笔记材料打开录音转写。选择服务并确认前，不会发送录音。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            items(tasks, key = { it.taskId }) { record ->
                TaskCard(record, currentTarget, onOpen)
                val status = record.statusView(currentTarget)
                if (status.status == NoteAsrStatus.VerificationPending && record.task == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                        TextButton(onClick = { onRefreshTask(record.taskId) },
                            modifier = Modifier.testTag("note-asr-refresh-task-${record.taskId}")) {
                            Text("核对原任务")
                        }
                        TextButton(onClick = { onOpen(record.taskId) },
                            modifier = Modifier.testTag("note-asr-replay-start-${record.taskId}")) {
                            Text("查看并核对")
                        }
                    }
                }
                if (record.pendingRetry?.requiresExplicitReplay() == true) {
                    TextButton(onClick = { onOpen(record.taskId) },
                        modifier = Modifier.testTag("note-asr-replay-retry-${record.taskId}")) {
                        Text("查看并核对重试")
                    }
                }
            }
            item(key = "note-asr-footer") {
                Text("录音转写任务会保存在服务器上；切换账号或服务器后，原账号任务仍保留，需要切回原账号查看。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun FixedSourceCard(versionId: String, source: NoteAsrSourceDto?) {
    val d = PimTheme.dimensions
    val sourceTag = if (source == null) {
        "note-asr-source-unavailable-$versionId"
    } else {
        "note-asr-source-$versionId"
    }
    // Keep one merge boundary for the source facts. Tagging a child layout as
    // well exposes the same test tag through both merged and unmerged nodes.
    OutlinedCard(
        Modifier.fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .testTag(sourceTag),
    ) {
        Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                Icon(Icons.Default.LibraryMusic, null, tint = MaterialTheme.colorScheme.primary)
                Text("转写来源", style = MaterialTheme.typography.titleMedium)
            }
            if (source == null) {
                Text("已保存材料暂时无法核对，无法确认录音范围。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            } else {
                Text(source.title.ifBlank { "未命名记录" }, style = MaterialTheme.typography.titleSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${source.recordings} 条录音 · ${asrDuration(source.totalSamples, source.sampleRate)}",
                    style = MaterialTheme.typography.bodyMedium)
                Text(
                    when {
                        source.hasConflict -> "材料有冲突；转写仍使用开始时选定的材料"
                        source.isCurrent -> "当前已保存的材料"
                        else -> "转写仍使用开始时选定的材料"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (source.hasConflict) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskCard(record: NoteAsrTaskRecord, currentTarget: NoteUploadTarget?, onOpen: (String) -> Unit) {
    val d = PimTheme.dimensions
    val status = record.statusView(currentTarget)
    val task = record.task
    val presentation = record.listPresentation(currentTarget)
    OutlinedCard(Modifier.fillMaxWidth().testTag("note-asr-task-${record.taskId}")) {
        Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { onOpen(record.taskId) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                Icon(statusIcon(status.status), null, tint = statusTone(status.status).let {
                    if (it == PimStatusTone.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                })
                Column(Modifier.weight(1f)) {
                    Text(presentation.title,
                        style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(presentation.subtitle,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Default.ChevronRight, null)
            }
            TextButton(
                onClick = { onOpen(record.taskId) },
                modifier = Modifier.testTag("note-asr-task-open-${record.taskId}"),
            ) { Text("查看任务与录音转写") }
            Text(status.label, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier
                    .testTag("note-asr-phase-${record.taskId}")
                    .semantics { stateDescription = status.label })
            Text(status.detail, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (presentation.showProgress && task != null) {
                val progress = if (task.totalSamples <= 0) 0f
                else (task.completedSamples.toDouble() / task.totalSamples).toFloat().coerceIn(0f, 1f)
                LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth())
                Text("已完成 ${task.completedSegments}/${task.totalSegments} 段 · 已转写 ${asrDuration(task.completedSamples, task.sampleRate)}",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("note-asr-progress-${record.taskId}"))
            }
        }
    }
}

@Composable
private fun NoteAsrTaskDetail(
    record: NoteAsrTaskRecord,
    state: NoteAsrRepositoryState,
    currentTarget: NoteUploadTarget?,
    onBack: () -> Unit,
    onRefreshTask: (String) -> Unit,
    onLoadSegments: (String) -> Unit,
    onStop: (String) -> Unit,
    onRetry: (List<Int>) -> Unit,
    onRetranscribeSegment: (Int, NoteAsrRetranscriptionTarget, NoteAsrRouteConsent) -> Unit,
    onMarkNoContent: (Int) -> Unit,
    onRestoreNoContent: (Int) -> Unit,
    onResolveTranscriptResult: (Int, String, String, String) -> Unit,
    onReplayRetranscription: (Int) -> Unit,
    onReplayTranscriptResult: () -> Unit,
    onReplayStart: (String) -> Unit,
    onReplayRetry: (String) -> Unit,
    onOpenDerived: (String, String, String?) -> Unit,
    onExportTask: (String) -> Unit,
    searchTarget: NativeNoteSearchTarget? = null,
    recordingSessions: List<RecordingSession>,
    playback: RecordingPlaybackState,
    recordingCaptureActive: Boolean,
    recordingAudioFiles: (RecordingSession) -> List<File>,
    onRecordingPlaybackToggle: (RecordingSession) -> Unit,
    onRecordingPlaybackSeek: (RecordingSession, Long) -> Unit,
    onRecordingPlaybackRate: (Float) -> Unit,
    onRecordingPlayFrom: (RecordingSession, Long) -> Unit,
    onSyncedRecordingPlayFrom: (NoteAsrTaskRecord, String, Long) -> Unit,
) {
    val d = PimTheme.dimensions
    val status = record.statusView(currentTarget)
    val bound = record.isBoundTo(currentTarget)
    if (!bound) {
        UnboundTaskDetail(record.taskId, onBack)
        return
    }
    var selectingRetry by rememberSaveable(record.taskId) { mutableStateOf(false) }
    var selected by remember(record.task?.revision, record.taskId) { mutableStateOf<Set<Int>>(emptySet()) }
    var confirmStop by rememberSaveable { mutableStateOf(false) }
    var confirmRetry by rememberSaveable { mutableStateOf(false) }
    var replayStart by rememberSaveable { mutableStateOf(false) }
    var replayRetry by rememberSaveable { mutableStateOf(false) }
    var processingDetailsExpanded by rememberSaveable(record.taskId) { mutableStateOf(false) }
    val task = record.task
    val currentDestinations = state.destinations.takeIf { state.destinationBinding == currentTarget?.binding }.orEmpty()
    val currentRouteConfig = state.routeConfig.takeIf { state.routeConfigBinding == currentTarget?.binding }
    val retranscriptionTargets = remember(currentRouteConfig, currentDestinations) {
        currentRouteConfig?.let { configuredRetranscriptionTargets(it, currentDestinations) }.orEmpty()
    }
    val groups = record.recordingGroups()
    val targetSegmentIndex = searchTarget?.index?.takeIf { it > 0 }?.minus(1)
    val targetSegmentKnown = targetSegmentIndex != null &&
        record.segments.any { it.index == targetSegmentIndex }
    val targetSegment = remember(record.segments, searchTarget, targetSegmentIndex) {
        searchTarget?.takeIf { it.field == "transcript" }?.let { target ->
            if (targetSegmentIndex != null) {
                record.segments.firstOrNull {
                    it.index == targetSegmentIndex &&
                        noteSearchTextMatches(it.transcript.orEmpty(), target.query)
                }
            } else {
                record.segments.firstOrNull {
                    noteSearchTextMatches(it.transcript.orEmpty(), target.query)
                }
            }
        }
    }
    val pendingRetryNeedsReplay = record.pendingRetry?.requiresExplicitReplay() == true
    LaunchedEffect(pendingRetryNeedsReplay) {
        if (pendingRetryNeedsReplay) {
            selectingRetry = false
            selected = emptySet()
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = d.spaceSmall, vertical = d.spaceSmall),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "返回任务列表") }
            Column(Modifier.weight(1f)) {
                Text("录音转写", style = MaterialTheme.typography.titleLarge)
                Text(checkNotNull(record.detailSourceTitle(currentTarget)),
                    style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { onRefreshTask(record.taskId) }, enabled = !state.syncing,
                modifier = Modifier.testTag("note-asr-refresh-task-${record.taskId}")) {
                Icon(Icons.Default.Refresh, "刷新任务")
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).testTag("note-asr-detail-${record.taskId}"),
            contentPadding = PaddingValues(horizontal = d.spaceLarge, vertical = d.spaceMedium),
            verticalArrangement = Arrangement.spacedBy(d.spaceMedium),
        ) {
            item {
                PimStatusBanner("${status.label} · ${status.detail}", statusTone(status.status),
                    Modifier.testTag("note-asr-phase-${record.taskId}"))
            }
            if (searchTarget != null) item(key = "note-asr-search-target") {
                val excerpt = targetSegment?.transcript?.let { noteSearchExcerpt(it, searchTarget.query) }
                OutlinedCard(
                    Modifier.fillMaxWidth()
                        .border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium)
                        .testTag("note-asr-search-target"),
                ) {
                    Column(
                        Modifier.padding(d.spaceMedium),
                        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            Text("全文搜索命中", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary)
                            Text("转写", style = MaterialTheme.typography.labelMedium)
                            (targetSegment?.let { it.index + 1 } ?: targetSegmentIndex?.plus(1))?.let {
                                Text("第 $it 段", style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Text(
                            when {
                                state.segmentsLoadingTaskId == record.taskId -> "正在加载录音转写…"
                                excerpt != null -> "已定位到当前任务中的同一转写片段。"
                                record.segments.isEmpty() -> "当前任务还没有可显示的转写文字；不会伪造命中片段。"
                                targetSegmentIndex != null && !targetSegmentKnown ->
                                    "当前本机任务没有服务器记录的第 ${targetSegmentIndex + 1} 段；不会拿其他片段冒充。"
                                else -> "服务器记录的转写片段未包含该搜索词；不会伪造高亮。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        excerpt?.let {
                            NoteSearchExcerptText(it, tag = "note-asr-search-excerpt")
                        }
                    }
                }
            }
            if (record.canClaimWholeComplete()) item {
                Button(
                    onClick = { onOpenDerived(record.versionId, record.noteId, record.taskId) },
                    modifier = Modifier.fillMaxWidth()
                        .testTag("note-asr-open-derived-${record.taskId}"),
                ) {
                    Text("生成完整记录与独立分析")
                }
            }
            if (record.canClaimWholeComplete()) item {
                OutlinedButton(
                    onClick = { onExportTask(record.taskId) },
                    modifier = Modifier.fillMaxWidth()
                        .testTag("note-asr-export-task-" + record.taskId),
                ) {
                    Text("导出原录音与转写")
                }
            }
            state.message?.let { problem ->
                item { PimStatusBanner(problem, PimStatusTone.Warning) }
            }
            if (status.status == NoteAsrStatus.VerificationPending) item {
                PimStatusBanner(
                    "还没有确认任务是否开始。请先核对原任务，系统不会自动再次发送或另建任务。",
                    PimStatusTone.Warning,
                    Modifier.testTag("note-asr-verification-pending-${record.taskId}"),
                )
                if (task == null) TextButton(
                    onClick = { replayStart = true },
                    enabled = bound,
                    modifier = Modifier.testTag("note-asr-replay-start-${record.taskId}"),
                ) { Text("核对并重试原任务") }
            }
            if (task?.backgroundProcessingAvailable == false) item {
                PimStatusBanner(
                    "服务器暂不支持后台处理。任务和材料仍会保留，当前不会继续执行。",
                    PimStatusTone.Warning,
                    Modifier.testTag("note-asr-background-unavailable-${record.taskId}"),
                )
            }
            item {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                        Text("录音与处理服务", style = MaterialTheme.typography.titleMedium)
                        Text(
                            (if (record.sourceRecordings.isEmpty()) "录音来源暂无法核对 · "
                            else "${record.sourceRecordings.size} 条录音 · ") +
                                asrDuration(record.effectiveTotalSamples, record.effectiveSampleRate),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text("语言：${record.language}", style = MaterialTheme.typography.bodyMedium)
                        if (record.destinationDisplayName.isNotBlank()) {
                            Text("处理服务：${record.destinationDisplayName}", style = MaterialTheme.typography.bodySmall)
                        }
                        val localRoute = task?.route == "local"
                        if (localRoute) {
                            Text("本机处理；录音不会发送给云端服务。",
                                style = MaterialTheme.typography.bodySmall)
                        } else if (record.destination == null) {
                            Text("当前没有可核对的云端授权；不会自动发送录音。",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        } else {
                            Text("录音会发送给已确认的第三方服务，可能产生费用。",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(
                            onClick = { processingDetailsExpanded = !processingDetailsExpanded },
                            modifier = Modifier.testTag("note-asr-processing-details-${record.taskId}"),
                        ) { Text(if (processingDetailsExpanded) "收起处理详情" else "查看处理详情") }
                        if (processingDetailsExpanded) {
                            Text("材料标识：${record.versionId}", style = MaterialTheme.typography.bodySmall)
                            if (record.destinationModel.isNotBlank()) {
                                Text("模型：${record.destinationModel}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (record.destinationLanguages.isNotEmpty()) {
                                Text("目标支持语言：${record.destinationLanguages.joinToString(" / ")}",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            DestinationDetails(record.destination, localRoute)
                        }
                    }
                }
            }
            if (task != null) {
                item {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            Text("转写进度", style = MaterialTheme.typography.titleMedium)
                            val noContentSegments = task.noContentSegments ?: record.segments.count { it.isNoContentMarked() }
                            Text("已完成 ${task.completedSegments} 段 · 无内容 ${noContentSegments} 段 · ${task.failedSegments} 段失败或待核对",
                                style = MaterialTheme.typography.bodyMedium)
                            Text("已转写时长 " +
                                "${asrDuration(task.completedSamples, task.sampleRate)}/${asrDuration(task.totalSamples, task.sampleRate)}",
                                style = MaterialTheme.typography.bodyMedium)
                            val progress = if (task.totalSamples <= 0) 0f
                            else (task.completedSamples.toDouble() / task.totalSamples).toFloat().coerceIn(0f, 1f)
                            LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth()
                                .testTag("note-asr-progress-${record.taskId}"))
                            Text(if (record.canClaimWholeComplete()) {
                                if (noContentSegments > 0) "全部片段均已处理，其中 ${noContentSegments} 段标记为无内容。"
                                else "全部片段已有非空文字。"
                            } else
                                "还有空白、缺失、失败或尚未读取的片段，整篇还未完成。",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (record.canClaimWholeComplete()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                        OutlinedButton(onClick = { onLoadSegments(record.taskId) }, enabled = bound && !state.syncing,
                            modifier = Modifier.testTag("note-asr-load-segments-${record.taskId}")) {
                            Text(if (record.segmentsComplete) "重新加载录音转写" else "加载录音转写")
                        }
                        if (!task.stopRequested && task.phase in setOf("Queued", "Running")) {
                            TextButton(onClick = { confirmStop = true }, enabled = bound,
                                modifier = Modifier.testTag("note-asr-stop-${record.taskId}")) { Text("停止后续发送") }
                        }
                        if (record.segments.any(record::isRetryEligible) && !pendingRetryNeedsReplay) {
                            TextButton(onClick = { selectingRetry = true }, enabled = bound,
                                modifier = Modifier.testTag("note-asr-retry-${record.taskId}")) { Text("选择失败片段重试") }
                        }
                    }
                }
            }
            if (state.segmentsLoadingTaskId == record.taskId) item {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (selectingRetry && !pendingRetryNeedsReplay) item {
                Text("只重试选中的失败或待核对片段。已完成或正在处理的内容不会再次发送。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (groups.isEmpty() && task != null) item {
                Text("尚未加载录音转写。能显示任务状态不代表已取得文字结果。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            groups.forEach { group ->
                val candidateSession = record.playbackSessionFor(group.recordingId, recordingSessions)
                val candidateFiles = candidateSession?.let(recordingAudioFiles).orEmpty()
                val playbackSession = candidateSession?.takeIf { session ->
                    session.samples > 0L && session.chunks.any { it.samples > 0L } &&
                        session.chunks.filter { it.samples > 0L }.all { chunk ->
                        candidateFiles.any { it.name == chunk.fileName && it.isFile }
                    }
                }
                val syncedPlaybackAvailable = record.destination != null &&
                    record.task?.route?.equals("local", ignoreCase = true) != true
                item(key = "recording-${group.recordingId}") {
                    RecordingTranscriptHeader(
                        record = record,
                        group = group,
                        session = playbackSession,
                        playback = playback,
                        captureActive = recordingCaptureActive,
                        audioFiles = playbackSession?.let(recordingAudioFiles).orEmpty(),
                        onPlaybackToggle = onRecordingPlaybackToggle,
                        onPlaybackSeek = onRecordingPlaybackSeek,
                        onPlaybackRate = onRecordingPlaybackRate,
                        onSyncedPlaybackStart = onSyncedRecordingPlayFrom,
                    )
                }
                items(group.items, key = { "${group.recordingId}-${it.index}" }) { segment ->
                    TranscriptSegmentRow(
                        record = record,
                        segment = segment,
                        session = playbackSession,
                        canPlayFromSegment = !recordingCaptureActive &&
                            (playbackSession != null || syncedPlaybackAvailable) &&
                            record.canPlaySegment(segment),
                        selecting = selectingRetry && !pendingRetryNeedsReplay,
                        selected = segment.index in selected,
                        enabled = bound && !pendingRetryNeedsReplay,
                        onSelection = { checked ->
                            selected = if (checked) selected + segment.index else selected - segment.index
                        },
                        onRetryThisSegment = {
                            selected = setOf(segment.index)
                            selectingRetry = true
                        },
                        retranscriptionTargets = retranscriptionTargets,
                        routeConfig = currentRouteConfig,
                        onRetranscribeThisSegment = { target, route ->
                            onRetranscribeSegment(segment.index, target, route)
                        },
                        onReplayRetranscription = { onReplayRetranscription(segment.index) },
                        onMarkNoContent = { onMarkNoContent(segment.index) },
                        onRestoreNoContent = { onRestoreNoContent(segment.index) },
                        onResolveTranscriptResult = { choice, revision, resultIdentity ->
                            onResolveTranscriptResult(segment.index, choice, revision, resultIdentity)
                        },
                        onReplayTranscriptResult = onReplayTranscriptResult,
                        onRefreshTask = { onRefreshTask(record.taskId) },
                        onPlayFromSegment = { session, samples ->
                            if (session == null) {
                                onSyncedRecordingPlayFrom(record, group.recordingId, samples)
                            } else {
                                onRecordingPlayFrom(session, samples)
                            }
                        },
                    )
                }
            }
            if (selectingRetry && !pendingRetryNeedsReplay) item {
                Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                    TextButton(onClick = { selectingRetry = false; selected = emptySet() }) { Text("取消选择") }
                    Button(onClick = { confirmRetry = true }, enabled = bound && selected.isNotEmpty(),
                        modifier = Modifier.testTag("note-asr-retry-continue-${record.taskId}")) {
                        Text("核对并重试 ${selected.size} 段")
                    }
                }
            }
            if (pendingRetryNeedsReplay) item {
                PimStatusBanner(
                    "重试结果还没确认。请先核对原重试请求，不会自动再次发送或更换片段。",
                    PimStatusTone.Warning,
                )
                TextButton(onClick = { replayRetry = true }, enabled = bound,
                    modifier = Modifier.testTag("note-asr-replay-retry-${record.taskId}")) {
                    Text("核对原重试请求")
                }
            }
            item {
                Text("有有效句级时间时会显示句子时间和说话人，并从句子位置播放。时间轴无效时会显示完整片段正文，并回退到片段起点播放。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (confirmStop) AlertDialog(
        onDismissRequest = { confirmStop = false },
        title = { Text("停止后续转写？") },
        text = { Text("不会再发送下一段录音；已完成内容会保留。已经发送给第三方服务的请求仍可能收费，停止无法撤回这些请求。") },
        confirmButton = {
            TextButton(onClick = { confirmStop = false; onStop(record.taskId) }) { Text("确认停止") }
        },
        dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("继续转写") } },
    )
    if (confirmRetry) {
        var chargeConsent by remember(confirmRetry) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { confirmRetry = false },
            title = { Text("重试选中的片段？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                    Text("仍使用开始转写时选择的服务和语言。重试可能再次发送并重复收费，已完成的片段不会重做。")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(chargeConsent, { chargeConsent = it },
                            modifier = Modifier.testTag("note-asr-retry-charge-check"))
                        Text("我确认重试失败或待核对的片段可能再次收费", Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmRetry = false; selectingRetry = false; onRetry(selected.toList()); selected = emptySet() },
                    enabled = chargeConsent,
                    modifier = Modifier.testTag("note-asr-retry-confirm"),
                ) { Text("确认重试") }
            },
            dismissButton = { TextButton(onClick = { confirmRetry = false }) { Text("取消") } },
        )
    }
    if (replayStart) FreshConfirmationDialog(
        title = "确认后重试原任务？",
        body = "先刷新核对。只有服务器仍未确认原任务时，才会再次提交相同材料、服务、语言和同意条件，不会另建任务。",
        tag = "note-asr-replay-start-confirm",
        onDismiss = { replayStart = false },
        onConfirm = { replayStart = false; onReplayStart(record.taskId) },
    )
    if (replayRetry) FreshConfirmationDialog(
        title = "核对并重试原请求？",
        body = "原重试请求可能已经执行。继续会核对并重试同一请求和同一组片段，可能再次收费。已完成或仍在处理的片段不会重发。",
        tag = "note-asr-replay-retry-confirm",
        onDismiss = { replayRetry = false },
        onConfirm = { replayRetry = false; onReplayRetry(record.taskId) },
    )
}

@Composable
private fun UnboundTaskDetail(taskId: String, onBack: () -> Unit) {
    val d = PimTheme.dimensions
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = d.spaceSmall, vertical = d.spaceSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "返回任务列表") }
            Column(Modifier.weight(1f)) {
                Text("录音转写", style = MaterialTheme.typography.titleLarge)
                Text("原账号任务", style = MaterialTheme.typography.labelMedium)
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).testTag("note-asr-detail-$taskId"),
            contentPadding = PaddingValues(horizontal = d.spaceLarge, vertical = d.spaceMedium),
            verticalArrangement = Arrangement.spacedBy(d.spaceMedium),
        ) {
            item {
                PimStatusBanner(
                    "原账号任务，当前不可访问",
                    PimStatusTone.Error,
                    Modifier.testTag("note-asr-binding-mismatch-$taskId"),
                )
            }
            item {
                Text(
                    "本机记录未删除，但当前页面不会显示旧账号/服务器的材料标题、目标或逐段文字，" +
                        "也不会用当前账号读取、停止或重试该任务。切回创建它的账号和服务器后可恢复查看。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun RecordingTranscriptHeader(
    record: NoteAsrTaskRecord,
    group: NoteAsrRecordingGroup,
    session: RecordingSession?,
    playback: RecordingPlaybackState,
    captureActive: Boolean,
    audioFiles: List<File>,
    onPlaybackToggle: (RecordingSession) -> Unit,
    onPlaybackSeek: (RecordingSession, Long) -> Unit,
    onPlaybackRate: (Float) -> Unit,
    onSyncedPlaybackStart: (NoteAsrTaskRecord, String, Long) -> Unit,
) {
    val d = PimTheme.dimensions
    Column(
        Modifier.fillMaxWidth().testTag("note-asr-recording-${group.recordingId}"),
        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
        Text(group.label, style = MaterialTheme.typography.titleMedium)
        val recording = session
        if (recording == null) {
            val syncedPlaybackAvailable = record.destination != null &&
                record.task?.route?.equals("local", ignoreCase = true) != true
            val currentSyncedPlayback = playback.sessionId == group.recordingId && playback.totalSamples > 0L
            val syncedSession = if (currentSyncedPlayback) {
                record.syncedPlaybackPlaceholder(group.recordingId, playback.totalSamples)
            } else {
                null
            }
            Text(
                if (syncedPlaybackAvailable) "已同步 · 在线读取已保存材料中的录音"
                else "本机录音原件不可用，当前任务没有已同步录音可读取",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (syncedPlaybackAvailable && syncedSession != null && playback.active) {
                RecordingPlaybackPlayer(
                    session = syncedSession,
                    playback = playback,
                    enabled = !captureActive,
                    audioFiles = emptyList(),
                    onToggle = { onPlaybackToggle(syncedSession) },
                    onSeek = onPlaybackSeek,
                    onRate = onPlaybackRate,
                )
            } else if (syncedPlaybackAvailable) {
                playback.problem.takeIf { currentSyncedPlayback }?.let { problem ->
                    Text(problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                OutlinedButton(
                    onClick = { onSyncedPlaybackStart(record, group.recordingId, 0L) },
                    enabled = !captureActive,
                    modifier = Modifier.testTag("note-asr-synced-play-" + record.taskId + "-" + group.recordingId),
                ) {
                    Text("播放已同步录音")
                }
            }
        } else {
            Text("本地", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val recordingPlayback = playback.takeIf { it.sessionId == recording.id }
                ?: RecordingPlaybackState(
                    sessionId = recording.id,
                    positionSamples = playback.pendingPositions[recording.id] ?: 0L,
                    totalSamples = recording.samples,
                )
            RecordingPlaybackPlayer(
                session = recording,
                playback = recordingPlayback,
                enabled = !captureActive && recording.problem != RecordingProblem.Damaged,
                audioFiles = audioFiles,
                onToggle = { onPlaybackToggle(recording) },
                onSeek = onPlaybackSeek,
                onRate = onPlaybackRate,
            )
            if (captureActive) {
                Text(
                    "录音进行中，暂不能回放已有录音",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Divider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun TranscriptSegmentRow(
    record: NoteAsrTaskRecord,
    segment: NoteAsrSegmentDto,
    session: RecordingSession?,
    canPlayFromSegment: Boolean,
    selecting: Boolean,
    selected: Boolean,
    enabled: Boolean,
    onSelection: (Boolean) -> Unit,
    onRetryThisSegment: () -> Unit,
    onPlayFromSegment: (RecordingSession?, Long) -> Unit,
    retranscriptionTargets: List<NoteAsrRetranscriptionTarget> = emptyList(),
    routeConfig: NoteAsrRouteConfigDto? = null,
    onRetranscribeThisSegment: (NoteAsrRetranscriptionTarget, NoteAsrRouteConsent) -> Unit = { _, _ -> },
    onReplayRetranscription: () -> Unit = {},
    onMarkNoContent: () -> Unit = {},
    onRestoreNoContent: () -> Unit = {},
    onResolveTranscriptResult: (String, String, String) -> Unit = { _, _, _ -> },
    onReplayTranscriptResult: () -> Unit = {},
    onRefreshTask: () -> Unit = {},
) {
    val d = PimTheme.dimensions
    val eligible = record.isRetryEligible(segment)
    val noContent = segment.isNoContentMarked()
    val retranscriptionRunning = segment.isRetranscriptionRunning()
    val retranscriptionEligible = record.canRetranscribeSegment(segment) &&
        retranscriptionTargets.isNotEmpty() && routeConfig != null
    val pendingRetranscription = record.pendingRetranscriptionFor(segment.index)
    val pendingResultChoice = record.pendingTranscriptResult?.takeIf { it.segmentIndex == segment.index }
    val displayedResultFence = record.task?.revision?.let { revision ->
        revision to segment.transcriptCandidateIdentity()
    }
    val defaultTarget = record.defaultRetranscriptionTarget(segment, retranscriptionTargets)
    var selectedTargetKey by rememberSaveable(
        record.taskId, segment.index, defaultTarget?.key, retranscriptionTargets.map { it.key },
    ) {
        mutableStateOf(defaultTarget?.key.orEmpty())
    }
    val selectedTarget = retranscriptionTargets.firstOrNull { it.key == selectedTargetKey } ?: defaultTarget
    var selectedExecutionMode by rememberSaveable(
        record.taskId, segment.index, defaultTarget?.key, segment.adoptedExecutionMode,
    ) {
        mutableStateOf(defaultTarget?.let(segment::defaultRetranscriptionExecutionMode) ?: "realtime")
    }
    var batchScopeConfirmed by rememberSaveable(record.taskId, segment.index) { mutableStateOf(false) }
    var detailsExpanded by rememberSaveable(record.taskId, segment.index) { mutableStateOf(false) }
    var actionMenuExpanded by rememberSaveable(record.taskId, segment.index) { mutableStateOf(false) }
    var pendingAction by rememberSaveable(record.taskId, segment.index) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().testTag("note-asr-segment-${record.taskId}-${segment.index}")) {
        Column(Modifier.padding(vertical = d.spaceMedium), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                if (selecting) Checkbox(
                    checked = selected,
                    onCheckedChange = onSelection,
                    enabled = enabled && eligible,
                    modifier = Modifier.testTag("note-asr-segment-select-${segment.index}"),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "${recordingSegmentRange(segment)} · ${noteAsrSegmentStatusLabel(record, segment)}",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier
                            .testTag("note-asr-segment-status-${record.taskId}-${segment.index}")
                            .semantics { stateDescription = noteAsrSegmentStatusLabel(record, segment) },
                    )
                }
                Box {
                    IconButton(
                        onClick = { actionMenuExpanded = true },
                        enabled = enabled,
                        modifier = Modifier.testTag("note-asr-segment-actions-${record.taskId}-${segment.index}"),
                    ) {
                        Icon(Icons.Default.MoreVert, "片段操作")
                    }
                    DropdownMenu(
                        expanded = actionMenuExpanded,
                        onDismissRequest = { actionMenuExpanded = false },
                    ) {
                        if (retranscriptionEligible) DropdownMenuItem(
                            text = { Text("重新转写此段") },
                            onClick = { actionMenuExpanded = false; pendingAction = "retranscribe" },
                            modifier = Modifier.testTag("note-asr-retranscribe-segment-${record.taskId}-${segment.index}"),
                        )
                        DropdownMenuItem(
                            text = { Text(if (noContent) "撤销无内容标记" else "标为无内容") },
                            enabled = true,
                            onClick = {
                                actionMenuExpanded = false
                                pendingAction = if (noContent) "restore" else "mark"
                            },
                            modifier = Modifier.testTag("note-asr-no-content-segment-${record.taskId}-${segment.index}"),
                        )
                        if (eligible) DropdownMenuItem(
                            text = { Text("重试此段") },
                            onClick = { actionMenuExpanded = false; onRetryThisSegment() },
                        )
                    }
                }
            }
            if (pendingRetranscription?.blocksAnotherSubmission == true) {
                PimStatusBanner(
                    "重新转写操作仍待核对。先查询原子任务；未找到时核对原任务和片段，" +
                        "身份未变再按同一 retryId 重放。",
                    PimStatusTone.Warning)
                if (pendingRetranscription.phase in setOf(
                        NoteAsrIntentPhase.Prepared,
                        NoteAsrIntentPhase.Submitting,
                        NoteAsrIntentPhase.VerificationPending,
                        NoteAsrIntentPhase.Accepted,
                    )) {
                    TextButton(
                        onClick = onReplayRetranscription,
                        enabled = enabled,
                        modifier = Modifier.testTag(
                            "note-asr-replay-retranscription-${record.taskId}-${segment.index}",
                        ),
                    ) { Text("按原 retryId 核对或重放") }
                }
            }
            val transcript = segment.transcript.orEmpty()
            if (noContent) {
                Text("无内容", style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("note-asr-segment-no-content-${record.taskId}-${segment.index}"))
                Text("原文字和人工修改状态已保留，撤销标记后恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "录音内 ${asrDuration(segment.recordingOffsetSamples)} · 全篇 ${asrDuration(segment.timelineOffsetSamples)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { onPlayFromSegment(session, segment.recordingOffsetSamples) },
                    enabled = canPlayFromSegment,
                    modifier = Modifier.testTag("note-asr-audio-preview-${record.taskId}-${segment.index}"),
                ) { Text("试听原音频") }
            } else if (transcript.isBlank()) {
                Text("未识别到文字", style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("待核实", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "录音内 ${asrDuration(segment.recordingOffsetSamples)} · 全篇 ${asrDuration(segment.timelineOffsetSamples)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { onPlayFromSegment(session, segment.recordingOffsetSamples) },
                    enabled = canPlayFromSegment,
                    modifier = Modifier.testTag("note-asr-audio-preview-${record.taskId}-${segment.index}"),
                ) { Text("试听原音频") }
            } else {
                val sentenceTimeline = record.validSentenceTimeline(segment)
                if (sentenceTimeline == null) {
                    segment.sentenceTimelineFallbackReason()?.let { reason ->
                        Text(
                            reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("note-asr-segment-timeline-fallback-${record.taskId}-${segment.index}"),
                        )
                    }
                    Text(
                        transcript,
                        modifier = Modifier.fillMaxWidth()
                            .clickable(enabled = canPlayFromSegment, role = Role.Button) {
                                onPlayFromSegment(session, segment.recordingOffsetSamples)
                            }
                            .testTag("note-asr-segment-transcript-${record.taskId}-${segment.index}"),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                } else {
                    Column(
                        Modifier.fillMaxWidth().testTag("note-asr-segment-transcript-${record.taskId}-${segment.index}"),
                        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
                    ) {
                        sentenceTimeline.forEach { sentence ->
                            val sentenceOffset = record.sentencePlaybackOffset(segment, sentence)
                            Text(
                                (if (sentence.timestampEstimated == true) "≈" else "") +
                                    "${sentenceRecordingRange(record, segment, sentence)} · ${sentence.speakerLabel()}",
                                modifier = Modifier.testTag(
                                    "note-asr-sentence-timing-${record.taskId}-${segment.index}-${sentence.ordinal}",
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                sentence.text,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable(enabled = canPlayFromSegment && sentenceOffset != null, role = Role.Button) {
                                        sentenceOffset?.let { onPlayFromSegment(session, it) }
                                    }
                                    .testTag("note-asr-sentence-${record.taskId}-${segment.index}-${sentence.ordinal}"),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }
            segment.pendingTranscript?.takeIf(String::isNotBlank)?.let { pendingTranscript ->
                Column(
                    Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant,
                        MaterialTheme.shapes.medium).padding(d.spaceMedium)
                        .testTag("note-asr-pending-transcript-" + record.taskId + "-" + segment.index),
                    verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
                ) {
                    Text("重新转写结果待比较", style = MaterialTheme.typography.titleSmall)
                    Text("当前文字", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(transcript.ifBlank { "（当前片段没有文字）" }, style = MaterialTheme.typography.bodyMedium)
                    Text("新转写", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(pendingTranscript, style = MaterialTheme.typography.bodyMedium)
                    if (noContent) {
                        Text("此片段已标记为无内容。待处理候选会保留，撤销标记后可重新核对。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (pendingResultChoice?.requiresVerification == true) {
                        PimStatusBanner("结果选择回执待核对。刷新后读取原片段状态，只能继续同一选择。",
                            PimStatusTone.Warning)
                        Text("操作编号：" + pendingResultChoice.operationId, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            TextButton(onClick = onRefreshTask, enabled = enabled,
                                modifier = Modifier.testTag("note-asr-refresh-result-choice-" + record.taskId + "-" + segment.index)) {
                                Text("刷新原任务")
                            }
                            TextButton(onClick = onReplayTranscriptResult, enabled = enabled,
                                modifier = Modifier.testTag("note-asr-replay-result-choice-" + record.taskId + "-" + segment.index)) {
                                Text("按原选择继续")
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            TextButton(
                                onClick = { displayedResultFence?.let { (revision, identity) ->
                                    onResolveTranscriptResult("current", revision, identity)
                                } },
                                enabled = enabled && displayedResultFence != null,
                                modifier = Modifier.testTag("note-asr-keep-current-transcript-" + record.taskId + "-" + segment.index),
                            ) { Text("保留当前文字") }
                            Button(
                                onClick = { displayedResultFence?.let { (revision, identity) ->
                                    onResolveTranscriptResult("new", revision, identity)
                                } },
                                enabled = enabled && displayedResultFence != null,
                                modifier = Modifier.testTag("note-asr-adopt-new-transcript-" + record.taskId + "-" + segment.index),
                            ) { Text("采用新转写") }
                        }
                    }
                }
            }
            val retranscriptionTaskId = segment.retranscriptionTaskId
                ?: pendingRetranscription?.retryId?.takeUnless { pendingRetranscription.phase == NoteAsrIntentPhase.Rejected }
            if (retranscriptionTaskId != null &&
                (pendingRetranscription?.requiresVerification == true ||
                    pendingRetranscription?.phase == NoteAsrIntentPhase.Accepted || segment.isRetranscriptionRunning())) {
                Text("重新转写任务编号：" + retranscriptionTaskId, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("note-asr-retranscription-task-id-" + record.taskId + "-" + segment.index))
                TextButton(onClick = onRefreshTask, enabled = enabled,
                    modifier = Modifier.testTag("note-asr-refresh-retranscription-" + record.taskId + "-" + segment.index)) {
                    Text("刷新原任务核对进度")
                }
            }
            segment.retranscriptionError?.takeIf(String::isNotBlank)?.let { reason ->
                Text(
                    "重新转写：$reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("note-asr-retranscription-problem-${record.taskId}-${segment.index}"),
                )
            }
            segment.attempts.lastOrNull()?.errorMessage?.takeIf(String::isNotBlank)?.let { reason ->
                Text(
                    reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("note-asr-segment-problem-${record.taskId}-${segment.index}"),
                )
            }
            if (eligible) TextButton(
                onClick = onRetryThisSegment,
                enabled = enabled,
                modifier = Modifier.testTag("note-asr-retry-segment-${record.taskId}-${segment.index}"),
            ) { Text("重试此段") }
            if (segment.attempts.isNotEmpty() || segment.sentenceTimelineDiagnostics().isNotEmpty()) {
                TextButton(
                    onClick = { detailsExpanded = !detailsExpanded },
                    modifier = Modifier.testTag("note-asr-segment-details-${record.taskId}-${segment.index}"),
                ) { Text(if (detailsExpanded) "收起处理详情" else "处理详情") }
            }
            if (detailsExpanded) {
                Text(
                    "内部片 ${segment.index + 1} · 录音段 ${segment.recordingSegment} · 分块 ${segment.chunkIndex} · " +
                        "全篇 ${asrDuration(segment.timelineOffsetSamples)} · 源样本偏移 ${segment.sourceOffsetSamples}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                segment.sentenceTimelineDiagnostics().forEach { diagnostic ->
                    Text("句级时间诊断：" + diagnostic, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                segment.attempts.forEachIndexed { attemptIndex, attempt ->
                    Text(
                        "尝试 ${attemptIndex + 1}：${noteAsrWireStatusLabel(attempt.status)} · 请求编号 ${attempt.requestId}" +
                            (attempt.errorMessage?.takeIf(String::isNotBlank)?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (attempt.errorMessage.isNullOrBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .testTag("note-asr-attempt-status-${record.taskId}-${segment.index}-$attemptIndex")
                            .semantics { stateDescription = attempt.status },
                    )
                }
            }
            if (selecting && !eligible) Text(
                if (segment.status in setOf("Succeeded", "Running", "Queued"))
                    "不可选择：成功、排队或运行中的片段不会被重跑。"
                else "不可选择：该片已达尝试上限或不符合服务器恢复条件。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    when (pendingAction) {
        "retranscribe" -> AlertDialog(
            onDismissRequest = { pendingAction = null },
            title = { Text("重新转写这一段？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                    Text("范围：" + recordingSegmentRange(segment) + "。原文字会保留，重新发送范围仅限本片。")
                    if (routeConfig == null) {
                        PimStatusBanner("当前账号的 ASR 路由配置尚未读取，请刷新任务列表。", PimStatusTone.Warning)
                    } else if (retranscriptionTargets.isEmpty()) {
                        PimStatusBanner("当前账号没有可用的已配置转写目标。", PimStatusTone.Warning)
                    }
                    retranscriptionTargets.forEach { option ->
                        Row(Modifier.fillMaxWidth().clickable { selectedTargetKey = option.key },
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(
                                selected = selectedTarget?.key == option.key,
                                onClick = { selectedTargetKey = option.key },
                                modifier = Modifier.testTag(
                                    "note-asr-retranscription-target-${record.taskId}-${segment.index}-${option.key}",
                                ),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(option.label, style = MaterialTheme.typography.titleSmall)
                                Text(option.model + " · " + option.route,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    val selectedRoute = selectedTarget?.route
                    Row(Modifier.fillMaxWidth().clickable { selectedExecutionMode = "realtime" },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = selectedRoute == "local" || selectedExecutionMode != "batch",
                            onClick = { selectedExecutionMode = "realtime" },
                            modifier = Modifier.testTag(
                                "note-asr-retranscription-mode-${record.taskId}-${segment.index}-realtime",
                            ),
                        )
                        Text(if (selectedRoute == "local") "本机实时" else "普通调用")
                    }
                    if (selectedRoute == "cloud-multimodal") {
                        Row(Modifier.fillMaxWidth().clickable { selectedExecutionMode = "batch" },
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(
                                selected = selectedExecutionMode == "batch",
                                onClick = { selectedExecutionMode = "batch" },
                                modifier = Modifier.testTag(
                                    "note-asr-retranscription-mode-${record.taskId}-${segment.index}-batch",
                                ),
                            )
                            Text("Batch")
                        }
                        if (selectedExecutionMode == "batch") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = batchScopeConfirmed,
                                    onCheckedChange = { batchScopeConfirmed = it })
                                Text("确认 Batch 只提交本片范围，并接受相应计费方式。")
                            }
                        }
                    }
                    Text("默认沿用本片最近采用的目标与执行方式。云端服务可能再次收费。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedTarget != null && routeConfig != null &&
                        (selectedTarget.route != "cloud-multimodal" || selectedExecutionMode != "batch" || batchScopeConfirmed),
                    onClick = {
                        val target = selectedTarget
                        val config = routeConfig
                        if (target != null && config != null) {
                            val mode = if (target.route == "cloud-multimodal") selectedExecutionMode else "realtime"
                            pendingAction = null
                            onRetranscribeThisSegment(target, NoteAsrRouteConsent(
                                configRevision = config.revision,
                                confirmed = true,
                                consentVersion = config.consentVersion,
                                executionMode = mode,
                                route = target.route,
                                batchScopeConfirmed = mode == "batch" && batchScopeConfirmed,
                            ))
                        }
                    },
                ) { Text("确认重新转写") }
            },
            dismissButton = { TextButton(onClick = { pendingAction = null }) { Text("取消") } },
        )
        "mark" -> AlertDialog(
            onDismissRequest = { pendingAction = null },
            title = { Text("标记为无内容？") },
            text = { Text("服务器会保存当前文字、人工修改状态和说话人信息。标记后仍可试听原音频，也可以撤销标记。") },
            confirmButton = {
                TextButton(onClick = { pendingAction = null; onMarkNoContent() }) { Text("确认标记") }
            },
            dismissButton = { TextButton(onClick = { pendingAction = null }) { Text("取消") } },
        )
        "restore" -> AlertDialog(
            onDismissRequest = { pendingAction = null },
            title = { Text("撤销无内容标记？") },
            text = { Text("会恢复服务器保存的原文字和人工修改状态。如果此前没有文字，片段会显示待重新转写。") },
            confirmButton = {
                TextButton(onClick = { pendingAction = null; onRestoreNoContent() }) { Text("确认撤销") }
            },
            dismissButton = { TextButton(onClick = { pendingAction = null }) { Text("取消") } },
        )
    }
}

private fun noteAsrSegmentStatusLabel(record: NoteAsrTaskRecord, segment: NoteAsrSegmentDto): String = when {
    segment.isNoContentMarked() -> "无内容"
    record.pendingRetranscriptionFor(segment.index)?.phase in setOf(
        NoteAsrIntentPhase.Prepared, NoteAsrIntentPhase.Submitting, NoteAsrIntentPhase.VerificationPending,
    ) -> "重新转写待核对"
    record.pendingRetranscriptionFor(segment.index)?.phase == NoteAsrIntentPhase.Accepted -> "重新转写已提交"
    segment.isRetranscriptionRunning() -> "重新转写中"
    segment.awaitingExplicitRetranscription == true -> "待重新转写"
    segment.transcript.isNullOrBlank() -> "未识别到文字，待核实"
    else -> noteAsrWireStatusLabel(segment.status)
}

private fun sentenceRecordingRange(
    record: NoteAsrTaskRecord,
    segment: NoteAsrSegmentDto,
    sentence: com.pim.core.contract.NoteAsrTranscriptSentenceDto,
): String {
    val sampleRate = record.effectiveSampleRate.toDouble()
    val startWithin = (sentence.startSeconds * sampleRate).toLong()
    val endWithin = (sentence.endSeconds * sampleRate).toLong()
    val start = startWithin
    val end = endWithin
    return if (startWithin < 0L || endWithin < 0L ||
        segment.recordingOffsetSamples < 0L ||
        segment.samples > Long.MAX_VALUE - segment.recordingOffsetSamples ||
        start < segment.recordingOffsetSamples ||
        end > segment.recordingOffsetSamples + segment.samples ||
        end <= start || start < 0L || end < 0L) {
        "录音时间范围待核对"
    } else {
        "录音内 ${asrDuration(start)}–${asrDuration(end)}"
    }
}

private fun recordingSegmentRange(segment: NoteAsrSegmentDto): String {
    val start = segment.recordingOffsetSamples
    val samples = segment.samples
    if (start < 0L || samples <= 0L || start > Long.MAX_VALUE - samples) return "录音时间范围待核对"
    return "${asrDuration(start)}–${asrDuration(start + samples)}"
}

@Composable
private fun DestinationDetails(destination: AiAsrDestinationConsent?, localRoute: Boolean) {
    if (destination == null) {
        Text(
            if (localRoute) "在本机处理，没有发送到云端" else "处理服务未记录，录音不会自动发送",
            style = MaterialTheme.typography.bodySmall,
            color = if (localRoute) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.error,
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall)) {
        Text("服务标识：${destination.modelId}", style = MaterialTheme.typography.bodySmall)
        Text("模型版本：${destination.modelRevision}", style = MaterialTheme.typography.bodySmall)
        Text("服务地址：${destination.endpoint}", style = MaterialTheme.typography.bodySmall)
        Text("服务配置：${destination.presetId} · ${destination.presetVersion}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun FreshConfirmationDialog(
    title: String,
    body: String,
    tag: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    var confirmed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall)) {
                Text(body)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(confirmed, { confirmed = it }, modifier = Modifier.testTag("$tag-check"))
                    Text("页面重建后重新核对并明确同意", Modifier.weight(1f))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmed, modifier = Modifier.testTag(tag)) {
                Text("确认核对同一标识")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteAsrConsentSheet(
    versionId: String,
    source: NoteAsrSourceDto?,
    target: NoteUploadTarget?,
    destinations: List<NoteAsrDestinationDto>,
    onDismiss: () -> Unit,
    onConfirm: (NoteAsrDestinationDto, String) -> Unit,
) {
    val d = PimTheme.dimensions
    val pinnedTarget = remember(versionId, target?.binding) { target }
    var selectedIndex by remember(destinations.map { it.consentIdentity() }) { mutableStateOf(0) }
    val selected = destinations.getOrNull(selectedIndex) ?: destinations.firstOrNull()
    LaunchedEffect(destinations) {
        if (selectedIndex !in destinations.indices) selectedIndex = 0
    }
    var language by remember(versionId, selected?.consentIdentity()) {
        mutableStateOf(selected?.languages?.firstOrNull { it == "auto" } ?: selected?.languages?.firstOrNull().orEmpty())
    }
    var consent by remember(versionId, pinnedTarget?.binding, selected?.consentIdentity()) {
        mutableStateOf(false)
    }
    val same = pinnedTarget != null && pinnedTarget.binding == target?.binding
    ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(d.spaceLarge)
            .testTag("note-asr-consent-$versionId"), verticalArrangement = Arrangement.spacedBy(d.spaceMedium)) {
            Text("确认发送录音进行转写", style = MaterialTheme.typography.titleLarge)
            Text("已锁定所选原始材料，不会改用其他材料。", style = MaterialTheme.typography.bodySmall)
            Text(source?.let { "${it.recordings} 条录音 · ${asrDuration(it.totalSamples, it.sampleRate)} · " +
                (if (it.hasConflict) "材料有冲突" else if (it.isCurrent) "当前保存的材料" else "较早保存的材料") }
                ?: "还没有读到服务器上的材料信息，暂时无法确认录音范围。",
                style = MaterialTheme.typography.bodyMedium)
            if (pinnedTarget == null) Text("请先登录。", color = MaterialTheme.colorScheme.error)
            else {
                Text("账号：${pinnedTarget.name.ifBlank { pinnedTarget.binding.ownerId.take(8) }}",
                    style = MaterialTheme.typography.titleSmall)
                Text("服务器：${pinnedTarget.binding.serverIdentity}", style = MaterialTheme.typography.bodyMedium)
                if (!same) Text("账号或服务器已变化，请关闭后重新核对。", color = MaterialTheme.colorScheme.error)
            }
            if (destinations.isEmpty()) {
                PimStatusBanner("当前账号没有可用的转写服务。", PimStatusTone.Warning)
            } else {
                Text("选择转写服务", style = MaterialTheme.typography.titleMedium)
                destinations.forEachIndexed { index, option ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { selectedIndex = index }
                            .testTag("note-asr-destination-${option.modelId}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = index == selectedIndex,
                            onClick = { selectedIndex = index },
                        )
                        Column(Modifier.weight(1f)) {
                            Text(option.displayLabel(), style = MaterialTheme.typography.titleSmall)
                            Text(option.model,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                selected?.let {
                    DestinationDetails(it)
                    Text(
                        if (it.backgroundProcessingAvailable)
                            "可以在后台继续处理"
                        else "服务器暂不支持后台处理，任务可能只保存而不会执行。",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (it.backgroundProcessingAvailable) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                    )
                    Text("选择语言", style = MaterialTheme.typography.titleSmall)
                    it.languages.forEach { option ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { language = option }
                                .testTag("note-asr-language-$option"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = language == option, onClick = { language = option })
                            Text(option)
                        }
                    }
                    Text("发送后，整份材料中的录音会交给所选第三方服务，可能产生费用。上传同意不代表同意转写。",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(consent, { consent = it }, enabled = same && selected != null && language.isNotBlank(),
                    modifier = Modifier.testTag("note-asr-consent-check"))
                Text("我同意将这份已保存材料中的全部录音发送给所选服务，并知悉可能产生费用及第三方处理。",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
            Button(
                onClick = { if (consent && same) selected?.let { onConfirm(it, language) } },
                enabled = consent && same && selected != null && language.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("note-asr-submit-$versionId"),
            ) { Text("确认发送并创建任务") }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("暂不发送") }
        }
    }
}

@Composable
private fun DestinationDetails(destination: NoteAsrDestinationDto) {
    var detailsExpanded by rememberSaveable(destination.modelId, destination.modelRevision) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall)) {
        Text("服务：${destination.displayName}", style = MaterialTheme.typography.bodySmall)
        Text("模型：${destination.model}", style = MaterialTheme.typography.bodySmall)
        Text("语言：${destination.languages.joinToString(" / ")}", style = MaterialTheme.typography.bodySmall)
        TextButton(
            onClick = { detailsExpanded = !detailsExpanded },
            modifier = Modifier.testTag("note-asr-service-details-${destination.modelId}"),
        ) { Text(if (detailsExpanded) "收起服务详情" else "查看服务详情") }
        if (detailsExpanded) {
            Text("服务地址：${destination.endpoint}", style = MaterialTheme.typography.bodySmall)
            Text("服务标识：${destination.modelId}", style = MaterialTheme.typography.bodySmall)
            Text("模型版本：${destination.modelRevision}", style = MaterialTheme.typography.bodySmall)
            Text("服务配置：${destination.presetId} · ${destination.presetVersion}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun statusIcon(status: NoteAsrStatus) = when (status) {
    NoteAsrStatus.Succeeded -> Icons.Default.CheckCircleOutline
    NoteAsrStatus.NeedsAttention, NoteAsrStatus.BindingUnavailable -> Icons.Default.ErrorOutline
    NoteAsrStatus.VerificationPending, NoteAsrStatus.Unknown, NoteAsrStatus.Stopped -> Icons.Default.WarningAmber
    NoteAsrStatus.Running -> Icons.Default.GraphicEq
    NoteAsrStatus.Queued, NoteAsrStatus.Prepared -> Icons.Default.HourglassEmpty
}

private fun statusTone(status: NoteAsrStatus) = when (status) {
    NoteAsrStatus.Succeeded -> PimStatusTone.Success
    NoteAsrStatus.NeedsAttention, NoteAsrStatus.BindingUnavailable -> PimStatusTone.Error
    NoteAsrStatus.VerificationPending, NoteAsrStatus.Unknown, NoteAsrStatus.Stopped -> PimStatusTone.Warning
    NoteAsrStatus.Queued, NoteAsrStatus.Running, NoteAsrStatus.Prepared -> PimStatusTone.Info
}
