package com.pim.app.notes

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pim.core.network.BoundUploadSession
import com.pim.app.ui.theme.PimTheme

internal fun uploadPhaseText(phase: NoteUploadPhase): String = when (phase) {
    NoteUploadPhase.Queued -> "等待上传"
    NoteUploadPhase.Uploading -> "正在上传"
    NoteUploadPhase.WaitingForNetwork -> "等待网络恢复"
    NoteUploadPhase.Paused -> "上传已暂停"
    NoteUploadPhase.NeedsLogin -> "请登录原账号继续"
    NoteUploadPhase.Failed -> "上传未完成，可重试"
    NoteUploadPhase.Uploaded -> "已保存到服务器"
    NoteUploadPhase.Conflict -> "两份材料有冲突，等待选择"
}

internal data class NoteUploadCardVisibility(
    val sameTarget: Boolean,
    val showProgress: Boolean,
    val showReceipt: Boolean,
    val showConflict: Boolean,
    val allowPause: Boolean,
    val allowResume: Boolean,
    val allowRefreshReceipt: Boolean,
    val allowPromotion: Boolean,
)

private val activeUploadPhases = setOf(NoteUploadPhase.Queued, NoteUploadPhase.Uploading, NoteUploadPhase.WaitingForNetwork)
private val resumableUploadPhases = setOf(
    NoteUploadPhase.Paused,
    NoteUploadPhase.NeedsLogin,
    NoteUploadPhase.Failed,
    NoteUploadPhase.WaitingForNetwork,
)

internal fun uploadResumeLabel(phase: NoteUploadPhase): String =
    if (phase == NoteUploadPhase.WaitingForNetwork) "重试上传" else "继续上传"

@Composable
internal fun rememberUploadJobsForTarget(uploads: NoteUploadsState, target: NoteUploadTarget?): List<NoteUploadJob> {
    val binding = target?.binding
    return remember(uploads.jobs, binding) {
        if (binding == null) emptyList()
        else uploads.jobs.filter { it.ownerId == binding.ownerId && it.serverIdentity == binding.serverIdentity }
    }
}

internal fun NoteUploadJob.cardVisibility(
    target: NoteUploadTarget?,
    busy: Boolean,
    showConflictActions: Boolean,
): NoteUploadCardVisibility {
    val sameTarget = target?.binding == BoundUploadSession(serverIdentity, ownerId)
    val active = phase in activeUploadPhases
    val conflict = phase == NoteUploadPhase.Conflict
    return NoteUploadCardVisibility(
        sameTarget = sameTarget,
        showProgress = sameTarget && active,
        showReceipt = sameTarget,
        showConflict = sameTarget && conflict,
        allowPause = sameTarget && active,
        allowResume = sameTarget && phase in resumableUploadPhases,
        allowRefreshReceipt = sameTarget && !busy,
        allowPromotion = sameTarget && !busy && showConflictActions && conflict,
    )
}

@Composable
internal fun NoteUploadJobs(
    state: NoteUploadsState,
    target: NoteUploadTarget?,
    onResume: (String) -> Unit,
    onPause: (String) -> Unit,
    asr: NoteAsrRepositoryState = NoteAsrRepositoryState(),
    artifacts: NoteArtifactRepositoryState = NoteArtifactRepositoryState(),
    processing: NoteProcessingRepositoryState = NoteProcessingRepositoryState(),
    localMaterial: NoteMaterialEntry? = null,
    showHeading: Boolean = true,
    initiallyExpanded: Boolean = false,
    showProcessingStatuses: Boolean = true,
    showConflictActions: Boolean = false,
    onReload: (() -> Unit)? = null,
    onRefreshReceipt: (String) -> Unit = {},
    onRefreshProcessing: (String, String, NoteUploadTarget) -> Unit = { _, _, _ -> },
    onPromoteConflict: (String, String) -> Unit = { _, _ -> },
) {
    val d = PimTheme.dimensions
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    Column(verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
        if (showHeading) Text("材料上传", style = MaterialTheme.typography.titleSmall)
        if (state.loadFailed) Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            Text(
                "部分上传任务无法读取，原文件保留；其余任务继续处理。",
                Modifier.weight(1f),
                color = MaterialTheme.colorScheme.error,
            )
            onReload?.let { reload ->
                TextButton(onClick = reload, modifier = Modifier.testTag("note-upload-reload")) {
                    Text("重新读取")
                }
            }
        }
        (if (expanded) state.jobs else state.jobs.take(3)).forEach { job ->
            val busy = job.id in state.busyJobIds
            val visibility = job.cardVisibility(target, busy, showConflictActions)
            val receipt = job.serverUpload
            var detailsExpanded by rememberSaveable(job.id) { mutableStateOf(false) }
            val materialTitle = job.localVersion?.title?.takeIf(String::isNotBlank)
                ?: localMaterial?.title?.takeIf(String::isNotBlank)
                ?: "这份材料"
            OutlinedCard(Modifier.fillMaxWidth().testTag("note-upload-${job.id}")) {
                Column(Modifier.padding(d.spaceMedium), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                    Text("$materialTitle · ${if (visibility.sameTarget) uploadPhaseText(job.phase) else "请切回原账号继续"}",
                        style = MaterialTheme.typography.titleSmall)
                    Text(if (visibility.sameTarget) "上传到当前账号" else "这次上传只属于原账号和服务器。请切回后查看原因并继续。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (job.phase in activeUploadPhases) {
                        if (visibility.showProgress) {
                            val progressBytes = receipt?.confirmedBytes() ?: job.uploadedBytes
                            val progress = if (job.totalBytes == 0L) 0f
                                else (progressBytes.toDouble() / job.totalBytes).toFloat().coerceIn(0f, 1f)
                            LinearProgressIndicator(progress, Modifier.fillMaxWidth())
                            Text(
                                if (receipt == null) "正在传送材料；尚未收到服务器确认"
                                else "材料正在传送，服务器已收到部分内容",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(onClick = { onPause(job.id) }, enabled = visibility.allowPause,
                            modifier = Modifier.testTag("note-upload-pause-${job.id}")) { Text("暂停上传") }
                    }
                    if (job.phase in resumableUploadPhases)
                        TextButton(onClick = { onResume(job.id) }, enabled = visibility.allowResume,
                            modifier = Modifier.testTag("note-upload-resume-${job.id}")) { Text(uploadResumeLabel(job.phase)) }
                    if (visibility.showReceipt) {
                        Text(uploadReceiptPhaseText(job), style = MaterialTheme.typography.bodySmall,
                            color = if (job.phase == NoteUploadPhase.Conflict) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("note-upload-receipt-status-${job.id}"))
                    }
                    if (visibility.sameTarget) {
                        TextButton(onClick = { onRefreshReceipt(job.id) }, enabled = visibility.allowRefreshReceipt,
                            modifier = Modifier.testTag("note-upload-receipt-refresh-${job.id}")) {
                            Text(if (busy) "正在核对上传情况" else "重新核对上传情况")
                        }
                    }
                    if (visibility.sameTarget) {
                        TextButton(
                            onClick = { detailsExpanded = !detailsExpanded },
                            modifier = Modifier.testTag("note-upload-receipt-toggle-${job.id}"),
                        ) { Text(if (detailsExpanded) "收起上传详情" else "查看上传详情") }
                        if (detailsExpanded) {
                            Text("保存时版本：${job.revision} · 材料标识：${job.versionId}",
                                style = MaterialTheme.typography.bodySmall)
                            Text("上传记录：${job.id}", style = MaterialTheme.typography.bodySmall)
                            Text("账号：${job.ownerName.ifBlank { job.ownerId }} · 服务器：${job.serverIdentity}",
                                style = MaterialTheme.typography.bodySmall)
                            Text("已传送 ${job.uploadedBytes} / ${job.totalBytes} 字节",
                                style = MaterialTheme.typography.bodySmall)
                            receipt?.let { uploaded ->
                                Text("服务器收到 ${uploaded.files.count { it.isComplete() }} / ${uploaded.files.size} 个完整文件",
                                    style = MaterialTheme.typography.bodySmall)
                                Text("服务器原始状态：${uploaded.phase}", style = MaterialTheme.typography.bodySmall)
                                uploaded.files.forEach { file ->
                                    Column(Modifier.fillMaxWidth().testTag("note-upload-receipt-file-${job.id}-${file.index}"),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("${file.kind} · ${file.path}", style = MaterialTheme.typography.bodySmall)
                                        Text(
                                            "分块 ${file.uploadedParts.size}/${file.partCount}：${formatUploadedPartIndexes(file.uploadedParts)}" +
                                                if (file.isComplete()) " · 文件完整" else " · 文件未完整",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            } ?: Text("尚未收到服务器分块确认。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (visibility.sameTarget && showProcessingStatuses) {
                        NoteProcessingStatuses(
                            job,
                            target,
                            asr,
                            artifacts,
                            processing,
                            onRefreshProcessing,
                        )
                    }
                    if (visibility.sameTarget) job.problem?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (visibility.showConflict) {
                        if (showConflictActions) NoteUploadConflictPanel(job, localMaterial, busy,
                            visibility.allowPromotion, visibility.allowRefreshReceipt, onRefreshReceipt, onPromoteConflict)
                        else Text("两份材料都已保留。请打开已保存的材料，查看内容后选择要保留的一份。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (visibility.sameTarget && job.phase == NoteUploadPhase.Uploaded)
                        Text("材料已保存到服务器。录音转写和结果整理还需单独进行。", style = MaterialTheme.typography.bodySmall)
                    if (visibility.sameTarget) state.jobMessages[job.id]?.let { message ->
                        Text(message, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("note-upload-message-${job.id}"))
                    }
                }
            }
        }
        if (state.jobs.size > 3) TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起上传记录" else "查看全部上传记录") }
    }
}

@Composable
internal fun NoteLibraryStatusDetails(
    noteId: String,
    sync: NoteBodySyncStatus?,
    job: NoteUploadJob?,
    target: NoteUploadTarget?,
    asr: NoteAsrRepositoryState,
    artifacts: NoteArtifactRepositoryState,
    processing: NoteProcessingEntry?,
    offline: Boolean,
    onRefreshProcessing: (String, String, NoteUploadTarget) -> Unit,
    onOpenUploadHistory: () -> Unit = {},
) {
    val d = PimTheme.dimensions
    val style = MaterialTheme.typography.bodySmall
    Column(
        Modifier.fillMaxWidth().testTag("note-list-status-details-$noteId"),
        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
        Divider()
        if (job == null || target == null) {
            Text("上传：${sync?.label ?: "登录后核对"}", style = style)
            val waiting = when (sync?.state) {
                null, NoteBodySyncState.BoundElsewhere -> "请登录原账号后核对"
                NoteBodySyncState.Unknown -> "状态未知"
                else -> "上传完成后可查看"
            }
            Text("转写：$waiting", style = style)
            Text("整理：$waiting", style = style)
        } else {
            Text("上传：${uploadPhaseText(job.phase)}", style = style)
            Text(
                uploadReceiptPhaseText(job),
                Modifier.testTag("note-list-upload-receipt-${job.id}"),
                style = style,
            )
            job.problem?.let { Text(it, style = style, color = MaterialTheme.colorScheme.error) }
            TextButton(
                onClick = onOpenUploadHistory,
                modifier = Modifier.testTag("note-list-status-upload-history-$noteId"),
            ) { Text("查看关联上传记录") }
            val hasCompleteReceipt = job.serverUpload?.let { receipt ->
                receipt.noteId == job.noteId && receipt.versionId == job.versionId &&
                    receipt.phase in setOf("Uploaded", "Conflict") &&
                    receipt.files.isNotEmpty() && receipt.files.all { it.isComplete() }
            } == true
            val canReadServer = hasCompleteReceipt && !offline
            val refresh = { onRefreshProcessing(job.noteId, job.versionId, target) }
            LaunchedEffect(job.id, target.binding, target.generation, canReadServer) {
                if (canReadServer && processing == null) refresh()
            }
            val fallback = when {
                processing?.syncing == true -> "正在读取"
                processing?.problem != null -> "暂时无法读取"
                !hasCompleteReceipt -> "上传完成后可查看"
                offline -> "当前离线，联网后可核对"
                else -> "等待核对"
            }
            val server = processing?.status
            val localAsr = asr.latestTaskFor(job, target)
            val localArtifact = artifacts.latestTaskFor(job, target)
            Text(
                server?.let { noteProcessingChainLine("转写", it.asr) }
                    ?: localAsr?.let { processingStatusLabel("转写", it, null, target) }
                    ?: "转写：$fallback",
                style = style,
            )
            Text(
                server?.let { noteProcessingChainLine("整理", it.derived) }
                    ?: localArtifact?.let { processingStatusLabel("整理", null, it, target) }
                    ?: "整理：$fallback",
                style = style,
            )
            processing?.problem?.let { Text(it, style = style, color = MaterialTheme.colorScheme.error) }
            if (canReadServer) {
                TextButton(onClick = refresh, enabled = processing?.syncing != true) {
                    Text(if (processing?.problem != null) "重试读取" else "刷新处理情况")
                }
            }
        }
    }
}

private fun NoteAsrRepositoryState.latestTaskFor(job: NoteUploadJob, target: NoteUploadTarget) =
    tasks.filter { it.versionId == job.versionId && it.noteId == job.noteId && it.binding == target.binding }
        .maxByOrNull { it.updatedAtMillis }

private fun NoteArtifactRepositoryState.latestTaskFor(job: NoteUploadJob, target: NoteUploadTarget) =
    tasks.filter { it.materialVersionId == job.versionId && it.noteId == job.noteId && it.binding == target.binding }
        .maxByOrNull { it.updatedAtMillis }

@Composable
private fun NoteProcessingStatuses(
    job: NoteUploadJob,
    target: NoteUploadTarget?,
    asr: NoteAsrRepositoryState,
    artifacts: NoteArtifactRepositoryState,
    processing: NoteProcessingRepositoryState,
    onRefreshProcessing: (String, String, NoteUploadTarget) -> Unit,
) {
    val asrTask = target?.let { asr.latestTaskFor(job, it) }
    val artifactTask = target?.let { artifacts.latestTaskFor(job, it) }
    val entry = target?.let {
        processing.entry(it.binding, job.noteId, job.versionId, it.generation)
    }
    NoteProcessingStatusDetails(
        tag = job.id,
        materialReceipt = uploadReceiptPhaseText(job),
        localAsr = "本机 ${processingStatusLabel("转写", asrTask, null, target)}",
        localDerived = "本机 ${processingStatusLabel("整理", null, artifactTask, target)}",
        server = entry?.status,
        problem = entry?.problem,
        syncing = entry?.syncing == true,
        onRefresh = {
            target?.let { onRefreshProcessing(job.noteId, job.versionId, it) }
        },
    )
}

@Composable
private fun NoteUploadConflictPanel(
    job: NoteUploadJob,
    localMaterial: NoteMaterialEntry?,
    busy: Boolean,
    promotionEnabled: Boolean,
    refreshEnabled: Boolean,
    onRefreshReceipt: (String) -> Unit,
    onPromoteConflict: (String, String) -> Unit,
) {
    val d = PimTheme.dimensions
    var detailsExpanded by rememberSaveable(job.id) { mutableStateOf(false) }
    Text("两份材料需要核对", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
    Text("两份材料都已保留。请查看内容后选择要保留的一份。如果服务器内容又有更新，选择可能无法提交，请重新核对后再试。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    TextButton(
        onClick = { detailsExpanded = !detailsExpanded },
        modifier = Modifier.testTag("note-upload-conflict-details-${job.id}"),
    ) { Text(if (detailsExpanded) "收起冲突详情" else "查看冲突详情") }
    val local = job.localVersion
    OutlinedCard(Modifier.fillMaxWidth().testTag("note-upload-conflict-local-${job.id}")) {
        Column(Modifier.padding(d.spaceMedium), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Text("本机保存的材料", style = MaterialTheme.typography.titleSmall)
            Text(local?.title?.takeIf(String::isNotBlank) ?: "本机材料",
                style = MaterialTheme.typography.bodyMedium)
            Text(local?.let { "${it.recordingCount} 条录音 · ${it.fileCount} 项内容" }
                ?: localMaterial?.let { "${it.recordingCount} 条录音 · ${it.fileCount} 项内容" }
                ?: "材料摘要暂时无法读取，本机材料仍保留",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (detailsExpanded) {
                Text("保存时版本：${job.revision} · 材料标识：${job.versionId}",
                    style = MaterialTheme.typography.bodySmall)
                Text(local?.let { "材料大小：${android.text.format.Formatter.formatShortFileSize(LocalContext.current, it.sizeBytes)}" }
                    ?: localMaterial?.let { "材料大小：${android.text.format.Formatter.formatShortFileSize(LocalContext.current, it.sizeBytes)}" }
                    ?: "本机材料摘要暂不可用", style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = { onPromoteConflict(job.id, job.versionId) }, enabled = promotionEnabled,
                modifier = Modifier.fillMaxWidth().testTag("note-conflict-keep-local-${job.id}")) {
                Text(if (busy) "正在保存选择" else "保留本机材料")
            }
        }
    }
    val remote = job.conflictRemoteVersion
    OutlinedCard(Modifier.fillMaxWidth().testTag("note-upload-conflict-server-${job.id}")) {
        Column(Modifier.padding(d.spaceMedium), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Text("服务器上的材料", style = MaterialTheme.typography.titleSmall)
            if (remote == null) {
                Text("还没有读到服务器上的材料信息。请先重新核对，再选择要保留的一份。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            } else {
                Text(remote.title.ifBlank { "服务器上的材料" }, style = MaterialTheme.typography.bodyMedium)
                Text("${remote.recordingCount} 条录音 · ${remote.fileCount} 项内容",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (detailsExpanded) {
                    Text("保存时版本：${remote.revision} · 材料标识：${remote.versionId}",
                        style = MaterialTheme.typography.bodySmall)
                    Text("材料大小：${android.text.format.Formatter.formatShortFileSize(LocalContext.current, remote.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = { onPromoteConflict(job.id, remote.versionId) }, enabled = promotionEnabled,
                    modifier = Modifier.fillMaxWidth().testTag("note-conflict-keep-server-${job.id}")) {
                    Text(if (busy) "正在保存选择" else "保留服务器材料")
                }
            }
            TextButton(onClick = { onRefreshReceipt(job.id) }, enabled = refreshEnabled,
                modifier = Modifier.testTag("note-conflict-refresh-${job.id}")) {
                Text(if (busy) "正在核对双方材料" else "重新核对双方材料")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteUploadConsentSheet(version: NoteMaterialEntry, target: NoteUploadTarget?, onDismiss: () -> Unit,
    onSubmit: (String, NoteUploadTarget) -> Unit) {
    val d = PimTheme.dimensions
    val pinnedTarget = remember(version.id) { target }
    // Recreating a page must not carry approval over to a freshly captured account/server.
    var consent by remember(version.id, pinnedTarget?.binding) { mutableStateOf(false) }
    val same = pinnedTarget != null && pinnedTarget.binding == target?.binding
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(d.spaceLarge).testTag("note-upload-consent"),
            verticalArrangement = Arrangement.spacedBy(d.spaceMedium)) {
            Text("上传已保存的材料", style = MaterialTheme.typography.titleLarge)
            Text("${version.recordingCount} 条录音 · ${version.fileCount} 项内容", style = MaterialTheme.typography.bodyMedium)
            Text("包含保存时的正文、原照片（可能带有拍摄信息）、手写内容和全部录音。之后的编辑和补录不会改变这份材料。", style = MaterialTheme.typography.bodyMedium)
            if (pinnedTarget == null) Text("请先从设置登录。旧登录若缺少可靠账号标识，需要重新登录后才能上传。", color = MaterialTheme.colorScheme.error)
            else {
                Text("账号：${pinnedTarget.name.ifBlank { "当前登录账号" }}", style = MaterialTheme.typography.titleSmall)
                Text("服务器：${pinnedTarget.binding.serverIdentity}", style = MaterialTheme.typography.bodyMedium)
                if (!same) Text("账号或服务器已变化，请关闭后重新核对目标。", color = MaterialTheme.colorScheme.error)
            }
            Text("本次只将材料保存至上述服务器，不自动调用模型。录音和笔记仍保留本机；上传进度可在材料版本与笔记库查看。", style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(consent, { consent = it }, enabled = same && version.phase == NoteMaterialPhase.Ready, modifier = Modifier.testTag("note-upload-consent-check"))
                Text("确认将这份已保存材料中的全部原始内容上传至上述账号和服务器", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
            Button(onClick = { if (consent && same) { onSubmit(version.id, pinnedTarget!!); onDismiss() } },
                enabled = consent && same && version.phase == NoteMaterialPhase.Ready,
                modifier = Modifier.fillMaxWidth().testTag("note-upload-submit")) { Text("加入后台上传队列") }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("保留本机，暂不上传") }
        }
    }
}
