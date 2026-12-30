package com.pim.app.notes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme

/**
 * Explicit callbacks exposed by the pure Compose surface.
 *
 * Network integration is intentionally absent. Every state-changing action is
 * hoisted so a later writer can persist it through the official generated
 * contract without this screen creating operations or mutating source data.
 */
data class NoteArtifactScreenActions(
    val dismiss: () -> Unit = {},
    val selectKind: (NoteArtifactKind) -> Unit = {},
    val refresh: (NoteArtifactKind) -> Unit = {},
    val changeContentView: (NoteArtifactKind, NoteArtifactContentView) -> Unit = { _, _ -> },
    val viewCandidateSource: (NoteArtifactKind, String) -> Unit = { _, _ -> },
    val openTaskSuggestions: (NoteArtifactKind, String) -> Unit = { _, _ -> },
    val selectCandidate: (NoteArtifactKind, String) -> Unit = { _, _ -> },
    val changeDraftText: (NoteArtifactDraftEditRequest) -> Unit = {},
    val saveLocalDraft: (NoteArtifactDraftSaveRequest) -> Unit = {},
    val saveServerRevision: (NoteArtifactDraftSaveRequest) -> Unit = {},
    val regenerate: (NoteArtifactKind) -> Unit = {},
    val stop: (NoteArtifactKind) -> Unit = {},
    val recover: (NoteArtifactKind) -> Unit = {},
    val retryFailedSteps: (NoteArtifactKind, List<String>, Boolean) -> Unit = { _, _, _ -> },
)

@Composable
fun NoteArtifactScreen(
    state: NoteArtifactUiState,
    actions: NoteArtifactScreenActions = NoteArtifactScreenActions(),
) {
    val kind = state.selectedKind
    val editor = state.editor(kind)

    Surface(
        modifier = Modifier.fillMaxSize().testTag("note-artifact-screen"),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(Modifier.fillMaxSize()) {
            NoteArtifactHeader(
                kind = kind,
                loading = state.loading,
                onDismiss = actions.dismiss,
                onRefresh = { actions.refresh(kind) },
            )
            NoteArtifactKindTabs(
                state = state,
                onSelected = actions.selectKind,
            )
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f).testTag("note-artifact-list"),
                contentPadding = PaddingValues(
                    start = PimTheme.dimensions.spaceLarge,
                    top = PimTheme.dimensions.spaceMedium,
                    end = PimTheme.dimensions.spaceLarge,
                    bottom = PimTheme.dimensions.spaceExtraLarge,
                ),
                verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceMedium),
            ) {
                if (state.loading) {
                    item(key = "note-artifact-loading") {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (state.loadFailed) {
                    item(key = "note-artifact-load-failed") {
                        PimStatusBanner(
                            text = "部分本机稿无法读取；其余草稿保留，损坏文件没有被覆盖。",
                            tone = PimStatusTone.Error,
                            modifier = Modifier.testTag("note-artifact-load-failed"),
                        )
                    }
                }
                state.message?.let { message ->
                    item(key = "note-artifact-message") {
                        PimStatusBanner(
                            text = message.text,
                            tone = message.level.toStatusTone(),
                            modifier = Modifier.testTag("note-artifact-message"),
                        )
                    }
                }
                item(key = "note-artifact-material") {
                    FixedArtifactMaterialCard(state.material)
                }
                item(key = "note-artifact-coverage") {
                    ArtifactCoverageCard(state.coverage)
                }
                item(key = "note-artifact-work-${kind.name}") {
                    ArtifactWorkCard(
                        editor = editor,
                        onRegenerate = { actions.regenerate(kind) },
                        onStop = { actions.stop(kind) },
                        onRecover = { actions.recover(kind) },
                        onRetrySteps = { keys, confirmed ->
                            actions.retryFailedSteps(kind, keys, confirmed)
                        },
                    )
                }
                item(key = "note-artifact-content-switch-${kind.name}") {
                    ArtifactContentViewSwitch(
                        editor = editor,
                        onViewChanged = { view -> actions.changeContentView(kind, view) },
                    )
                }
                item(key = "note-artifact-content-${kind.name}") {
                    when (editor.contentView) {
                        NoteArtifactContentView.LocalDraft -> LocalDraftPanel(
                            editor = editor,
                            onTextChanged = actions.changeDraftText,
                            onSave = actions.saveLocalDraft,
                            onSaveServer = actions.saveServerRevision,
                        )
                        NoteArtifactContentView.ServerOriginal -> ServerOriginalPanel(editor)
                    }
                }
                item(key = "note-artifact-candidates-heading-${kind.name}") {
                    Column(verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceExtraSmall)) {
                        Text(
                            text = "服务器提供的结果",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = "每份结果都会标明来源和时间。查看服务器原文时，不会混入本机尚未同步的修改。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (editor.candidates.isEmpty()) {
                    item(key = "note-artifact-candidates-empty-${kind.name}") {
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Text(
                                text = "还没有读取到服务器上的结果。本机稿仍可继续查看和保存。",
                                modifier = Modifier.padding(PimTheme.dimensions.spaceLarge),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
                items(
                    items = editor.candidates,
                    key = { candidate -> "note-artifact-candidate-${kind.name}-${candidate.candidateId}" },
                ) { candidate ->
                    CandidateCard(
                        editor = editor,
                        candidate = candidate,
                        onViewSource = { actions.viewCandidateSource(kind, candidate.candidateId) },
                        onTaskSuggestions = {
                            actions.openTaskSuggestions(kind, candidate.candidateId)
                        },
                        onSelect = { actions.selectCandidate(kind, candidate.candidateId) },
                    )
                }
                item(key = "note-artifact-candidate-boundary-${kind.name}") {
                    Text(
                        text = if (editor.isDirty) {
                            "本机稿有未同步修改。刷新或切换结果只会更新服务器上的显示；本机文字会保留，直到你明确保存或选择采用其他结果。"
                        } else {
                            "刷新只读取服务器状态；选择结果需要你确认。本机稿与服务器原文会分开显示。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (editor.isDirty) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("note-artifact-draft-boundary-${kind.name}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun NoteArtifactHeader(
    kind: NoteArtifactKind,
    loading: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
) {
    val dimensions = PimTheme.dimensions
    Row(
        modifier = Modifier.fillMaxWidth().padding(
            horizontal = dimensions.spaceSmall,
            vertical = dimensions.spaceSmall,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.testTag("note-artifact-close"),
        ) {
            Icon(Icons.Default.ArrowBack, contentDescription = "返回笔记")
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = "笔记结果",
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${kind.displayName()} · 基于已保存材料 · 本机稿单独保存",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = onRefresh,
            enabled = !loading,
            modifier = Modifier.testTag("note-artifact-refresh-${kind.name}"),
        ) {
            Icon(Icons.Default.Refresh, contentDescription = "刷新服务器状态")
        }
    }
}

@Composable
private fun NoteArtifactKindTabs(
    state: NoteArtifactUiState,
    onSelected: (NoteArtifactKind) -> Unit,
) {
    val selectedIndex = when (state.selectedKind) {
        NoteArtifactKind.FullRecord -> 0
        NoteArtifactKind.Analysis -> 1
    }
    TabRow(
        selectedTabIndex = selectedIndex,
        modifier = Modifier.fillMaxWidth().testTag("note-artifact-kind-tabs"),
    ) {
        Tab(
            selected = selectedIndex == 0,
            onClick = { onSelected(NoteArtifactKind.FullRecord) },
            modifier = Modifier.testTag("note-artifact-kind-FullRecord"),
            text = {
                ArtifactTabLabel(
                    label = "完整记录",
                    dirty = state.fullRecord.isDirty,
                )
            },
        )
        Tab(
            selected = selectedIndex == 1,
            onClick = { onSelected(NoteArtifactKind.Analysis) },
            modifier = Modifier.testTag("note-artifact-kind-Analysis"),
            text = {
                ArtifactTabLabel(
                    label = "独立分析",
                    dirty = state.analysis.isDirty,
                )
            },
        )
    }
}

@Composable
private fun ArtifactTabLabel(label: String, dirty: Boolean) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label)
        if (dirty) {
            Text(
                text = "本机未同步",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun FixedArtifactMaterialCard(material: NoteArtifactMaterialUi) {
    val dimensions = PimTheme.dimensions
    var detailsExpanded by rememberSaveable(material.materialVersionId) { mutableStateOf(false) }
    OutlinedCard(
        Modifier.fillMaxWidth()
            .semantics(mergeDescendants = true) {
                stateDescription = "已保存材料来源，不随当前草稿变化"
            }
            .testTag("note-artifact-material"),
    ) {
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Description,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text("结果来源", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                text = material.title.ifBlank { "未命名材料来源" },
                style = MaterialTheme.typography.titleSmall,
            )
            if (material.summary.isNotBlank()) {
                Text(
                    text = material.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("来自“${material.title.ifBlank { "未命名材料" }}”保存时的内容，之后的编辑不会改变这份来源。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("保存时间：${material.fixedAtLabel}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(
                onClick = { detailsExpanded = !detailsExpanded },
                modifier = Modifier.testTag("note-artifact-material-details"),
            ) { Text(if (detailsExpanded) "收起来源详情" else "查看来源详情") }
            if (detailsExpanded) {
                ArtifactFact("账号", material.ownerLabel)
                ArtifactFact("服务器", material.serverLabel)
                ArtifactFact("笔记标识", material.noteId)
                ArtifactFact("材料标识", material.materialVersionId)
            }
        }
    }
}

@Composable
private fun ArtifactCoverageCard(coverage: NoteArtifactCoverageUi) {
    val dimensions = PimTheme.dimensions
    OutlinedCard(
        Modifier.fillMaxWidth()
            .semantics(mergeDescendants = true) {
                stateDescription = if (coverage.complete) "材料已全部处理" else "材料还有未完成项"
            }
            .testTag("note-artifact-coverage"),
    ) {
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (coverage.complete) Icons.Default.CheckCircle
                    else Icons.Default.WarningAmber,
                    contentDescription = null,
                    tint = if (coverage.complete) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error,
                )
                Text("材料处理情况", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                text = if (coverage.complete) "所需材料都已处理完成。"
                else "还有材料未处理完成，结果可能不完整。",
                style = MaterialTheme.typography.bodyMedium,
                color = if (coverage.complete) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.error,
            )
            CoverageCount("正文内容", coverage.textBlocks, null)
            CoverageCount(
                "转写段",
                coverage.transcriptSegments,
                coverage.completedTranscriptSegments,
            )
            CoverageCount("照片", coverage.photos, coverage.completedPhotos)
            CoverageCount("手写内容", coverage.inkPreviews, coverage.completedInkPreviews)
            CoverageCount(
                "照片内容",
                coverage.visionBatches,
                coverage.completedVisionBatches,
            )
            Text("尚未完成", style = MaterialTheme.typography.titleSmall)
            if (coverage.gapMessages.isEmpty()) {
                Text(
                    text = "目前没有发现未完成的材料。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                coverage.gapMessages.forEachIndexed { index, gap ->
                    Text(
                        text = "${index + 1}. $gap",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("note-artifact-coverage-gap-$index"),
                    )
                }
            }
        }
    }
}

@Composable
private fun CoverageCount(label: String, total: Int, completed: Int?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.width(PimTheme.dimensions.spaceSmall))
        Text(
            text = if (completed == null) "$total 个已纳入" else "$completed/$total 已完成",
            style = MaterialTheme.typography.bodyMedium,
            color = if (completed == null || completed >= total) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.error
            },
        )
    }
}

@Composable
private fun ArtifactWorkCard(
    editor: NoteArtifactEditorUiState,
    onRegenerate: () -> Unit,
    onStop: () -> Unit,
    onRecover: () -> Unit,
    onRetrySteps: (List<String>, Boolean) -> Unit,
) {
    val dimensions = PimTheme.dimensions
    var confirmRegenerate by rememberSaveable(editor.kind) { mutableStateOf(false) }
    var confirmRetry by rememberSaveable(editor.kind, editor.taskId) { mutableStateOf(false) }
    var detailsExpanded by rememberSaveable(editor.kind, editor.taskId) { mutableStateOf(false) }
    var selectedStepKeys by rememberSaveable(editor.kind, editor.taskId) {
        mutableStateOf(emptyList<String>())
    }
    val selectedRetryableStepKeys = selectedStepKeys.filter { key ->
        editor.retryableSteps.any { it.key == key }
    }
    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text("重新生成结果") },
            text = {
                Text(
                    "重新生成会创建一份新结果，可能产生额外费用。不会覆盖本机稿或已保存的结果；" +
                        "只有你之后明确选择，才会改变当前结果。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRegenerate = false
                        onRegenerate()
                    },
                    modifier = Modifier.testTag("note-artifact-confirm-regenerate-${editor.kind.name}"),
                ) { Text("同意并重新生成") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRegenerate = false }) { Text("取消") }
            },
        )
    }
    OutlinedCard(Modifier.fillMaxWidth().testTag("note-artifact-work-${editor.kind.name}")) {
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Text(
                text = "${editor.kind.displayName()} · ${editor.workPhase.displayName()}",
                style = MaterialTheme.typography.titleMedium,
            )
            if (confirmRetry) {
                AlertDialog(
                    onDismissRequest = { confirmRetry = false },
                    title = { Text("仅重试所选内容？") },
                    text = {
                        Text(
                            "只会重试已选中的未完成内容；已完成和正在处理的内容不会再次发送。" +
                                "这可能产生额外费用，并可能再次请求同一个处理服务。" +
                                "原任务、成功结果与本机稿都会保留。",
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                confirmRetry = false
                                onRetrySteps(selectedRetryableStepKeys, true)
                            },
                            enabled = selectedRetryableStepKeys.isNotEmpty() && editor.canRetrySelectedSteps,
                            modifier = Modifier.testTag("note-artifact-confirm-retry-${editor.kind.name}"),
                        ) { Text("确认重试所选内容") }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmRetry = false }) { Text("取消") }
                    },
                )
            }
            editor.problem?.let { problem ->
                PimStatusBanner(
                    text = problem,
                    tone = PimStatusTone.Warning,
                    modifier = Modifier.testTag("note-artifact-problem-${editor.kind.name}"),
                )
            }
            val failedSteps = editor.recoverySteps.filter { it.status !in setOf("Succeeded", "Running", "Queued") }
            failedSteps.firstOrNull()?.failureLabel?.let { reason ->
                Text("有内容未处理完成：$reason",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = { confirmRegenerate = true },
                enabled = editor.canRegenerate,
                modifier = Modifier.fillMaxWidth()
                    .testTag("note-artifact-regenerate-${editor.kind.name}"),
            ) {
                Text("重新生成")
            }
            OutlinedButton(
                onClick = onStop,
                enabled = editor.canStop,
                modifier = Modifier.fillMaxWidth()
                    .testTag("note-artifact-stop-${editor.kind.name}"),
            ) {
                Text("停止生成")
            }
            if (editor.canRecover) {
                PimStatusBanner(
                    text = if (editor.retryReceiptPending) {
                        "上次重试结果还没确认；请先核对原请求，不会自动创建新的重试请求。"
                    } else {
                        "上次结果${editor.workPhase.displayName()}。系统不会自动重发；可先核对原任务状态。"
                    },
                    tone = PimStatusTone.Warning,
                    modifier = Modifier.testTag("note-artifact-recovery-notice-${editor.kind.name}"),
                )
                Button(
                    onClick = onRecover,
                    modifier = Modifier.fillMaxWidth()
                        .testTag("note-artifact-recover-${editor.kind.name}"),
                ) {
                    Text(if (editor.retryReceiptPending) "核对原重试请求" else "核对原任务状态")
                }
            }
            if (editor.taskId != null || editor.workDetail != null || editor.recoverySteps.isNotEmpty()) {
                TextButton(
                    onClick = { detailsExpanded = !detailsExpanded },
                    modifier = Modifier.testTag("note-artifact-processing-details-${editor.kind.name}"),
                ) { Text(if (detailsExpanded) "收起处理详情" else "查看处理详情") }
            }
            if (detailsExpanded) {
                editor.workDetail?.let { detail ->
                    Text(detail, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                editor.taskId?.let { taskId ->
                    ArtifactFact("处理记录", taskId)
                    editor.taskPhase?.let { ArtifactFact("服务器状态", it) }
                }
                ArtifactFact("服务器当前结果", confirmedHeadVersionLabel(editor))
                ArtifactFact("本机编辑基线", editor.localBaseLabel)
                if (editor.recoverySteps.isNotEmpty()) {
                    StepRecoveryPanel(
                        editor = editor,
                        selectedStepKeys = selectedRetryableStepKeys,
                        onSelectionChanged = { selectedStepKeys = it },
                        onAskConfirm = { confirmRetry = true },
                    )
                }
            }
        }
    }
}

@Composable
private fun StepRecoveryPanel(
    editor: NoteArtifactEditorUiState,
    selectedStepKeys: List<String>,
    onSelectionChanged: (List<String>) -> Unit,
    onAskConfirm: () -> Unit,
) {
    val dimensions = PimTheme.dimensions
    val retryableCount = editor.retryableSteps.size
    OutlinedCard(
        Modifier.fillMaxWidth().testTag("note-artifact-step-recovery-${editor.kind.name}"),
    ) {
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Text("重试未完成内容", style = MaterialTheme.typography.titleMedium)
            Text(
                if (editor.taskPhase == "Blocked") {
                    "这项处理被材料问题挡住了。请先修复已保存材料，再重试。"
                } else if (selectedStepKeys.size >= 20 && retryableCount > selectedStepKeys.size) {
                    "一次最多重试 20 项。请先完成当前选择，再处理其他失败步骤。"
                } else {
                    "只可选择尚未完成的步骤。已完成或正在处理的步骤不会再次发送。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            editor.recoverySteps.forEach { step ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                ) {
                    Checkbox(
                        checked = step.key in selectedStepKeys,
                        onCheckedChange = { checked ->
                            if (step.canRetry) onSelectionChanged(
                                if (checked) selectedStepKeys + step.key
                                else selectedStepKeys - step.key,
                            )
                        },
                        enabled = step.canRetry && editor.taskPhase != "Blocked" &&
                            !isRunningTaskPhase(editor.taskPhase.orEmpty()) &&
                            (step.key in selectedStepKeys || selectedStepKeys.size < 20),
                        modifier = Modifier.testTag(
                            "note-artifact-step-select-${editor.kind.name}-${step.key}",
                        ),
                    )
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(dimensions.spaceExtraSmall),
                    ) {
                        Text(
                            "${step.key} · ${step.statusLabel} · 尝试 ${step.attemptCount} 次",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        step.failureLabel?.let { failure ->
                            Text(
                                failure,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!step.canRetry) {
                            Text(
                                "该步骤不会被重发。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            Button(
                onClick = onAskConfirm,
                enabled = editor.canRetrySelectedSteps && selectedStepKeys.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()
                    .testTag("note-artifact-retry-steps-${editor.kind.name}"),
            ) {
                Text(
                    when {
                        retryableCount == 0 -> "没有可重试步骤"
                        selectedStepKeys.isEmpty() -> "选择要重试的失败步骤"
                        else -> "仅重试已选 ${selectedStepKeys.size} 个步骤"
                    },
                )
            }
        }
    }
}

@Composable
private fun ArtifactContentViewSwitch(
    editor: NoteArtifactEditorUiState,
    onViewChanged: (NoteArtifactContentView) -> Unit,
) {
    val dimensions = PimTheme.dimensions
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
    ) {
        Text("查看来源", style = MaterialTheme.typography.titleSmall)
        if (editor.contentView == NoteArtifactContentView.LocalDraft) {
            Button(
                onClick = { onViewChanged(NoteArtifactContentView.LocalDraft) },
                modifier = Modifier.fillMaxWidth().testTag("note-artifact-view-local"),
            ) {
                Text("本机稿")
            }
        } else {
            OutlinedButton(
                onClick = { onViewChanged(NoteArtifactContentView.LocalDraft) },
                modifier = Modifier.fillMaxWidth().testTag("note-artifact-view-local"),
            ) {
                Text("本机稿")
            }
        }
        if (editor.contentView == NoteArtifactContentView.ServerOriginal) {
            Button(
                onClick = { onViewChanged(NoteArtifactContentView.ServerOriginal) },
                modifier = Modifier.fillMaxWidth().testTag("note-artifact-view-server"),
            ) {
                Text("服务器原文")
            }
        } else {
            OutlinedButton(
                onClick = { onViewChanged(NoteArtifactContentView.ServerOriginal) },
                modifier = Modifier.fillMaxWidth().testTag("note-artifact-view-server"),
            ) {
                Text("服务器原文")
            }
        }
        Text(
            text = "两个来源分开显示；服务器原文只读，本机稿可编辑并单独标明是否已同步。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LocalDraftPanel(
    editor: NoteArtifactEditorUiState,
    onTextChanged: (NoteArtifactDraftEditRequest) -> Unit,
    onSave: (NoteArtifactDraftSaveRequest) -> Unit,
    onSaveServer: (NoteArtifactDraftSaveRequest) -> Unit,
) {
    val dimensions = PimTheme.dimensions
    val draft = editor.draft
    var baseDetailsExpanded by rememberSaveable(editor.kind, draft?.localDraftId) { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth().testTag("note-artifact-local-${editor.kind.name}")) {
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceMedium),
        ) {
            Text("本机稿 · 全文编辑", style = MaterialTheme.typography.titleMedium)
            Text(
                text = if (draft?.baseServerArtifactVersionId.isNullOrBlank()) {
                    "编辑基线：尚未关联服务器结果"
                } else {
                    "编辑基线：基于已有服务器结果"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("note-artifact-base-${editor.kind.name}"),
            )
            if (draft == null) {
                PimStatusBanner(
                    text = "本机稿尚未准备好。当前不能编辑或保存，请先完成本机草稿加载。",
                    tone = PimStatusTone.Warning,
                    modifier = Modifier.testTag("note-artifact-draft-unavailable-${editor.kind.name}"),
                )
            } else {
                PimStatusBanner(
                    text = if (draft.dirty) {
                        "本机稿尚未同步。刷新或切换结果不会覆盖这些文字。"
                    } else {
                        "本机稿已保存，尚未同步到服务器；编辑后会立即标明尚未同步。"
                    },
                    tone = if (draft.dirty) PimStatusTone.Warning else PimStatusTone.Info,
                    modifier = Modifier.testTag("note-artifact-dirty-state-${editor.kind.name}"),
                )
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = { text ->
                        onTextChanged(
                            NoteArtifactDraftEditRequest(
                                kind = editor.kind,
                                localDraftId = draft.localDraftId,
                                expectedLocalRevision = draft.localRevision,
                                text = text,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(min = 240.dp)
                        .testTag("note-artifact-editor-${editor.kind.name}"),
                    label = { Text("全文内容（本机稿）") },
                    supportingText = { Text("保存在本机") },
                    textStyle = MaterialTheme.typography.bodyLarge,
                    maxLines = Int.MAX_VALUE,
                )
                Button(
                    onClick = {
                        onSave(
                            NoteArtifactDraftSaveRequest(
                                kind = editor.kind,
                                localDraftId = draft.localDraftId,
                                expectedLocalRevision = draft.localRevision,
                                text = draft.text,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                        .testTag("note-artifact-save-${editor.kind.name}"),
                ) {
                    Text(if (draft.dirty) "保存本机稿" else "确认本机稿已保存")
                }
                OutlinedButton(
                    onClick = {
                        onSaveServer(
                            NoteArtifactDraftSaveRequest(
                                kind = editor.kind,
                                localDraftId = draft.localDraftId,
                                expectedLocalRevision = draft.localRevision,
                                text = draft.text,
                            ),
                        )
                    },
                    enabled = editor.canSaveManualRevision,
                    modifier = Modifier.fillMaxWidth()
                        .testTag("note-artifact-save-server-${editor.kind.name}"),
                ) {
                    Text(
                        when {
                            draft.dirty -> "先保存本机稿再同步到服务器"
                            editor.confirmedHeadCandidate == null -> "请先选择服务器上的当前结果"
                            else -> "将本机稿保存到服务器"
                        },
                    )
                }
                if (!draft.baseServerArtifactVersionId.isNullOrBlank()) {
                    TextButton(
                        onClick = { baseDetailsExpanded = !baseDetailsExpanded },
                        modifier = Modifier.testTag("note-artifact-base-details-${editor.kind.name}"),
                    ) { Text(if (baseDetailsExpanded) "收起版本信息" else "查看版本信息") }
                    if (baseDetailsExpanded) {
                        ArtifactFact("服务器结果标识", draft.baseServerArtifactVersionId)
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerOriginalPanel(editor: NoteArtifactEditorUiState) {
    val dimensions = PimTheme.dimensions
    val candidate = editor.viewedCandidate
    var sourceDetailsExpanded by rememberSaveable(editor.kind, candidate?.candidateId) { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth().testTag("note-artifact-server-original-${editor.kind.name}")) {
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Text("服务器原文 · 只读", style = MaterialTheme.typography.titleMedium)
            if (candidate == null) {
                Text(
                    text = "尚未选择要查看的结果。请从下方列表选择“查看服务器原文”。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "${candidate.origin.displayName()} · ${candidate.createdAtLabel}",
                    style = MaterialTheme.typography.titleSmall,
                )
                TextButton(
                    onClick = { sourceDetailsExpanded = !sourceDetailsExpanded },
                    modifier = Modifier.testTag("note-artifact-server-source-details-${editor.kind.name}"),
                ) { Text(if (sourceDetailsExpanded) "收起来源详情" else "查看来源详情") }
                if (sourceDetailsExpanded) {
                    ArtifactFact("结果标识", candidate.serverVersionId)
                    ArtifactFact("来源基线", candidate.baseServerArtifactVersionId ?: "尚无服务器基线")
                }
                Text(
                    text = "此处只显示服务器原文，不包含本机尚未同步的修改。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectionContainer {
                    Text(
                        text = candidate.text.ifBlank { "（这份结果没有可显示的文字）" },
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.testTag(
                            "note-artifact-server-text-${editor.kind.name}-${candidate.candidateId}",
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun CandidateCard(
    editor: NoteArtifactEditorUiState,
    candidate: NoteArtifactCandidateUi,
    onViewSource: () -> Unit,
    onTaskSuggestions: () -> Unit,
    onSelect: () -> Unit,
) {
    val dimensions = PimTheme.dimensions
    var sourceDetailsExpanded by rememberSaveable(editor.kind, candidate.candidateId) { mutableStateOf(false) }
    val isCurrent = editor.confirmedHeadCandidateId == candidate.candidateId
    val isPending = editor.isSelectingCandidate(candidate.candidateId)
    OutlinedCard(
        Modifier.fillMaxWidth()
            .semantics {
                stateDescription = when {
                    isCurrent && editor.isDirty -> "服务器当前结果；本机稿有未同步修改"
                    isCurrent -> "服务器当前结果"
                    isPending -> "正在确认选择"
                    else -> "未选用"
                }
            }
            .testTag("note-artifact-candidate-${editor.kind.name}-${candidate.candidateId}"),
    ) {
        Column(
            modifier = Modifier.padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = candidate.origin.displayName(),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (isCurrent) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(dimensions.iconSize),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "当前服务器结果",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag(
                            "note-artifact-current-${editor.kind.name}-${candidate.candidateId}",
                        ),
                    )
                }
            }
            Text(
                text = candidate.createdAtLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = { sourceDetailsExpanded = !sourceDetailsExpanded },
                modifier = Modifier.testTag("note-artifact-candidate-details-${editor.kind.name}-${candidate.candidateId}"),
            ) { Text(if (sourceDetailsExpanded) "收起来源详情" else "查看来源详情") }
            if (sourceDetailsExpanded) {
                ArtifactFact("来源基线", candidate.baseServerArtifactVersionId ?: "尚无服务器基线")
                ArtifactFact("结果标识", candidate.serverVersionId)
            }
            if (candidate.isServerHead) {
                Text(
                    text = "服务器当前结果",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (candidate.hasConflict) {
                Text(
                    text = "这份结果与当前版本存在冲突。选择前请核对来源详情。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = candidate.text.ifBlank { "（这份结果没有可显示的文字）" },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
            )
            if (editor.isDirty) {
                Text(
                    text = "本机稿有未同步修改。选择后会更新服务器当前结果，但不会覆盖本机文字或改变编辑基线。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            OutlinedButton(
                onClick = onViewSource,
                modifier = Modifier.fillMaxWidth()
                    .testTag("note-artifact-view-source-${editor.kind.name}-${candidate.candidateId}"),
            ) {
                Text("查看服务器原文")
            }
            OutlinedButton(
                onClick = onTaskSuggestions,
                modifier = Modifier.fillMaxWidth()
                    .testTag("note-artifact-task-suggestions-${editor.kind.name}-${candidate.candidateId}"),
            ) {
                Text("从此版本提取任务建议")
            }
            Button(
                onClick = onSelect,
                enabled = editor.canSelectCandidate(candidate.candidateId),
                modifier = Modifier.fillMaxWidth()
                    .testTag("note-artifact-select-${editor.kind.name}-${candidate.candidateId}"),
            ) {
                Text(
                    when {
                        isCurrent -> "服务器当前结果"
                        isPending -> "正在确认选择…"
                        editor.isDirty -> "采用此结果（保留本机稿）"
                        else -> "采用这份结果"
                    },
                )
            }
        }
    }
}

@Composable
private fun ArtifactFact(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceExtraSmall)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun confirmedHeadVersionLabel(editor: NoteArtifactEditorUiState): String {
    val selected = editor.confirmedHeadCandidate
    return when {
        selected != null -> selected.origin.displayName()
        !editor.confirmedHeadCandidateId.isNullOrBlank() ->
            "当前结果尚未加载到列表"
        else -> "尚未确认当前结果"
    }
}

private fun NoteArtifactKind.displayName(): String = when (this) {
    NoteArtifactKind.FullRecord -> "完整记录"
    NoteArtifactKind.Analysis -> "独立分析"
}

private fun NoteArtifactCandidateOrigin.displayName(): String = when (this) {
    NoteArtifactCandidateOrigin.ModelOriginal -> "模型生成"
    NoteArtifactCandidateOrigin.ManualRevision -> "手动修改"
    NoteArtifactCandidateOrigin.FollowUpCandidate -> "后续生成"
}

private fun NoteArtifactWorkPhase.displayName(): String = when (this) {
    NoteArtifactWorkPhase.Idle -> "尚未生成"
    NoteArtifactWorkPhase.Running -> "生成中"
    NoteArtifactWorkPhase.Ready -> "已有结果"
    NoteArtifactWorkPhase.Failed -> "失败"
    NoteArtifactWorkPhase.Unknown -> "结果未知"
    NoteArtifactWorkPhase.Stopped -> "已停止"
}

private fun NoteArtifactMessageLevel.toStatusTone(): PimStatusTone = when (this) {
    NoteArtifactMessageLevel.Info -> PimStatusTone.Info
    NoteArtifactMessageLevel.Warning -> PimStatusTone.Warning
    NoteArtifactMessageLevel.Error -> PimStatusTone.Error
}
