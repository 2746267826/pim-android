package com.pim.app.notes

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.pim.app.recording.*
import com.pim.app.ui.components.PimButton
import com.pim.app.ui.theme.PimTheme
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteMaterialsSheet(
    note: NoteDocument, sessions: List<RecordingSession>, materials: NoteMaterialsState, busy: Boolean,
    onDismiss: () -> Unit, onRetry: (String) -> Unit, onExport: (String) -> Unit,
    onUpload: (String) -> Unit = {}, uploads: NoteUploadsState = NoteUploadsState(), target: NoteUploadTarget? = null,
    onResumeUpload: (String) -> Unit = {}, onPauseUpload: (String) -> Unit = {},
    onAsr: (String) -> Unit = {}, asr: NoteAsrRepositoryState = NoteAsrRepositoryState(),
    artifacts: NoteArtifactRepositoryState = NoteArtifactRepositoryState(),
    processing: NoteProcessingRepositoryState = NoteProcessingRepositoryState(),
    onRefreshUploadReceipt: (String) -> Unit = {}, onPromoteConflict: (String, String) -> Unit = { _, _ -> },
    onRefreshProcessing: (String, String, NoteUploadTarget) -> Unit = { _, _, _ -> },
) {
    val d = PimTheme.dimensions
    val versions = materials.entries.filter { it.noteId == note.id }
    val targetJobs = rememberUploadJobsForTarget(uploads, target)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        LazyColumn(Modifier.fillMaxWidth().testTag("material-version-sheet"),
            contentPadding = PaddingValues(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceLarge)) {
            item {
                Text("材料版本", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(d.spaceSmall))
                Text("每版包含当时的笔记、照片、可编辑笔迹和全部录音；后续修改不会改变旧版。此处区分本机材料准备、服务器接收和转写/整理任务；只有确认服务器接收后才算上传完成，付费处理需另行确认。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (versions.isEmpty()) Text("还没有固定版本，点击右上角“结束”后准备。", Modifier.padding(top = d.spaceMedium))
                if (materials.loadFailed || materials.entries.any { it.noteId == null })
                    Text("部分版本暂时无法读取或确定归属，原文件保留，没有改用当前新稿。", color = MaterialTheme.colorScheme.error)
            }
            items(versions, key = { it.id }) { version ->
                OutlinedCard(Modifier.fillMaxWidth().testTag("material-version-${version.id}")) {
                    Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            Icon(when (version.phase) {
                                NoteMaterialPhase.Ready -> Icons.Default.CheckCircleOutline
                                NoteMaterialPhase.Preparing -> Icons.Default.HourglassEmpty
                                NoteMaterialPhase.Failed -> Icons.Default.ErrorOutline
                            }, null, tint = if (version.phase == NoteMaterialPhase.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                            Text("r${version.revision} · ${materialPhaseText(version.phase)}", style = MaterialTheme.typography.titleSmall)
                        }
                        Text("${version.recordingCount} 次录音 · ${version.segmentCount} 段 · ${if (version.matches(note, sessions)) "与当前材料相同" else "有未纳入固定版本的修改或补录"}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (version.phase == NoteMaterialPhase.Ready) {
                            val jobs = targetJobs.filter { it.versionId == version.id }
                            if (jobs.isEmpty())
                                Text("本机材料已齐备 · 尚未加入服务器上传队列", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${version.fileCount} 个文件 · ${android.text.format.Formatter.formatShortFileSize(LocalContext.current, version.sizeBytes)}",
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { onDismiss(); onExport(version.id) }, enabled = !busy,
                                modifier = Modifier.testTag("material-export-${version.id}")) { Text("导出完整材料包（含录音）") }
                            Button(onClick = { onUpload(version.id) }, enabled = !busy,
                                modifier = Modifier.testTag("material-upload-${version.id}")) { Text("确认上传此版本") }
                            OutlinedButton(
                                onClick = { onDismiss(); onAsr(version.id) },
                                enabled = !busy,
                                modifier = Modifier.testTag("material-asr-${version.id}"),
                            ) {
                                Icon(Icons.Default.GraphicEq, null)
                                Spacer(Modifier.width(d.spaceSmall))
                                Text("逐段转写")
                            }
                            Text(
                                "转写是独立的收费与第三方发送操作，需另外核对目标并明确同意。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (jobs.isNotEmpty()) NoteUploadJobs(
                                uploads.copy(jobs = jobs),
                                target,
                                onResumeUpload,
                                onPauseUpload,
                                asr = asr,
                                artifacts = artifacts,
                                processing = processing,
                                localMaterial = version,
                                showConflictActions = true,
                                onRefreshReceipt = onRefreshUploadReceipt,
                                onRefreshProcessing = onRefreshProcessing,
                                onPromoteConflict = onPromoteConflict,
                            )
                        }
                        if (version.phase == NoteMaterialPhase.Preparing)
                            Text("可继续编辑。系统中断后续作同一版本，不会自动开麦。", style = MaterialTheme.typography.bodySmall)
                        version.problem?.let { Text(it.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        if (version.phase == NoteMaterialPhase.Failed) TextButton(onClick = { onRetry(version.id) }, enabled = !busy,
                            modifier = Modifier.testTag("material-retry-${version.id}")) { Text("重试此版本，不改用新稿") }
                    }
                }
            }
            item {
                Text("首次准备占用额外空间，未变材料跨版本复用；暂无自动清理或导入。导出包含原始音频和照片（可能含 EXIF），请谨慎分享。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onDismiss) { Text("返回编辑") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteRecordingsSheet(
    sessions: List<RecordingSession>, recording: RecordingState, playback: RecordingPlaybackState,
    onDismiss: () -> Unit, onPlaybackToggle: (RecordingSession) -> Unit,
    onPlaybackSeek: (RecordingSession, Long) -> Unit, onPlaybackRate: (Float) -> Unit,
    onPauseResume: () -> Unit, onStop: () -> Unit,
    onContinueInterrupted: (RecordingSession) -> Unit = {},
    recordingAudioFiles: (RecordingSession) -> List<File> = { emptyList() },
) {
    val d = PimTheme.dimensions
    val orderedSessions = sessions.sortedWith(compareBy({ it.createdAtMillis }, { it.id }))
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        LazyColumn(Modifier.fillMaxWidth().testTag("note-recordings-sheet"),
            contentPadding = PaddingValues(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceLarge)) {
            item {
                Text("本篇录音", style = MaterialTheme.typography.titleLarge)
                Text("每条录音显示一个播放器，内部文件边界不单独展示。逐段转写会先显示当前账号的实际 ASR 目标并单独征求同意；上传材料本身不会发送给模型。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (orderedSessions.isEmpty()) Text("还没有录音，关闭面板后点击左下角开始。", Modifier.padding(top = d.spaceLarge))
            }
            items(orderedSessions, key = { it.id }) { session ->
                Column(verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                    val index = orderedSessions.indexOf(session) + 1
                    Text("录音 $index · ${recordingDuration(session.durationMillis)}", style = MaterialTheme.typography.titleMedium)
                    Text(when {
                        session.phase == RecordingPhase.Paused && session.problem != null ->
                            "录音无法继续，原始材料仍保留在本机"
                        session.phase == RecordingPhase.Recording && session.problem != null ->
                            "录音无法继续，原始材料仍保留在本机"
                        session.phase == RecordingPhase.Recording -> "录音中"
                        session.phase == RecordingPhase.Paused -> "已暂停，暂停时间不计入时长"
                        session.phase == RecordingPhase.Interrupted && session.samples == 0L &&
                            session.problem == RecordingProblem.Empty ->
                            "没有采集到有效音频，未保存为录音"
                        session.phase == RecordingPhase.Completed -> "已保存本机"
                        session.canContinue -> "录音已中断，可继续本次录音；已保存的材料保留"
                        else -> "录音无法继续，原始材料仍保留在本机"
                    }, color = if (session.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("note-recording-status-${session.id}"))
                    if (recording.autoResumed && recording.session?.id == session.id && session.phase == RecordingPhase.Recording) {
                        Text(
                            "已自动续接，正在录音；仍是同一条录音，编号不变",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("note-recording-auto-resumed"),
                        )
                    }
                    if (session.samples > 0 && session.materializable.not() && session.phase == RecordingPhase.Interrupted) {
                        Text(
                            "这条录音不会纳入新的整篇材料版本，但文件、时长和失败原因都保留；可继续正常补录或结束本篇。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    session.problem?.let { Text(it.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    if (session.active && session.problem == null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                            TextButton(onClick = onPauseResume) { Text(if (session.phase == RecordingPhase.Paused) "继续录音" else "暂停录音") }
                            TextButton(onClick = onStop, modifier = Modifier.testTag("note-stop-recording")) { Text("停止这次录音") }
                        }
                        Text("停止后仍可写笔记、再录一段；右上角“结束”才会固定整篇材料。", style = MaterialTheme.typography.bodySmall)
                    } else if (session.canContinue) {
                        val nextSegment = if (session.currentSegmentSamples > 0) session.currentSegment + 1 else session.currentSegment
                        OutlinedButton(
                            onClick = { onContinueInterrupted(session) },
                            enabled = !recording.active && !recording.preparing,
                            modifier = Modifier.fillMaxWidth().testTag("note-continue-interrupted-recording-sheet"),
                        ) {
                            Icon(Icons.Default.PlayArrow, null)
                            Spacer(Modifier.width(d.spaceSmall))
                            Text(
                                "继续本次录音 · 内部第 $nextSegment 段",
                                modifier = Modifier.testTag("note-continue-interrupted-recording-label"),
                            )
                        }
                        Text("仍归为录音 $index；继续后追加内部段，不会新建录音编号。", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (session.samples > 0L) {
                        val capturing = RecordingPlaybackController.captureActive(recording)
                        RecordingPlaybackPlayer(
                            session = session,
                            playback = playback.takeIf { it.sessionId == session.id }
                                ?: RecordingPlaybackState(
                                    sessionId = session.id,
                                    positionSamples = playback.pendingPositions[session.id] ?: 0L,
                                    totalSamples = session.samples,
                                ),
                            enabled = !capturing && session.problem != RecordingProblem.Damaged,
                            audioFiles = recordingAudioFiles(session),
                            onToggle = { onPlaybackToggle(session) },
                            onSeek = onPlaybackSeek,
                            onRate = onPlaybackRate,
                        )
                        when {
                            capturing -> Text(
                                "录音进行中，暂不能回放已有录音",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            session.problem == RecordingProblem.Damaged -> Text(
                                "这条录音材料无法读取，不能回放",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                            session.phase == RecordingPhase.Paused -> Text(
                                "录音已暂停，可试听已有录音；继续录音前会停止回放",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Divider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            item { Text("单段录音满 3 小时自动接续下一段。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteCompletionSheet(
    version: NoteMaterialEntry?, onDismiss: () -> Unit, skippedRecordings: Int = 0,
    unattributableArchives: Int = 0, autoSubmitTarget: NoteUploadTarget? = null,
    autoSubmitEnabled: Boolean = false, onEnableAutoSubmit: (NoteUploadTarget) -> Unit = {}, onRevokeAutoSubmit: () -> Unit = {},
    onMaterials: () -> Unit, onLibrary: () -> Unit
) {
    val d = PimTheme.dimensions
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(d.spaceExtraLarge).testTag("note-completion"),
            verticalArrangement = Arrangement.spacedBy(d.spaceLarge)) {
            Icon(Icons.Default.CheckCircleOutline, null, Modifier.size(d.minimumTouchTarget), tint = PimTheme.statusColors.onSuccessContainer)
            Text("记录已保存在本机", style = MaterialTheme.typography.titleLarge)
            Text(when (version?.phase) {
                NoteMaterialPhase.Ready -> "这次记录的完整材料已准备好。你可以继续编辑或补录，旧版本会保留。"
                NoteMaterialPhase.Failed -> "原始记录已保存，但完整材料准备失败。请在材料版本中查看并重试。"
                else -> "完整材料正在本机后台准备，你可以离开页面，也可以继续编辑或补录。"
            }, style = MaterialTheme.typography.bodyMedium)
            if (skippedRecordings > 0) {
                Text(
                    "有 $skippedRecordings 条录音未纳入本版" +
                        if (unattributableArchives > 0) {
                            "（其中 $unattributableArchives 个损坏会话无法确定归属）"
                        } else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("note-completion-skipped-recordings"),
                )
                Text(
                    "这些录音的原始文件、时长和失败状态仍保留在本机；可在“本篇录音”中查看。后续正常补录和再次结束不会受它们阻塞。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(if (autoSubmitEnabled) "已对当前账号和服务器开启持续授权：之后结束记录后，完整材料会自动加入后台上传队列。上传不自动发起付费转写或 AI 分析。"
                else "材料先保存在本机。可在笔记库开启或撤销持续上传授权，或在材料版本中逐版核对后上传。上传不自动发起付费转写或 AI 分析。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (autoSubmitTarget != null) {
                Text("目标：${autoSubmitTarget.name.ifBlank { "当前登录账号" }} · ${autoSubmitTarget.binding.serverIdentity}", style = MaterialTheme.typography.bodySmall)
                if (!autoSubmitEnabled) Button(onClick = { onEnableAutoSubmit(autoSubmitTarget) }, Modifier.fillMaxWidth().testTag("note-enable-auto-submit")) {
                    Text("开启持续授权并安排本次材料")
                } else OutlinedButton(onClick = onRevokeAutoSubmit, Modifier.fillMaxWidth().testTag("note-revoke-auto-submit")) {
                    Text("撤销持续授权")
                }
            } else Text("当前没有已登录的上传目标；材料仍保存在本机。", style = MaterialTheme.typography.bodySmall)
            PimButton(onDismiss, Modifier.fillMaxWidth().testTag("note-continue-editing")) { Text("继续编辑") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onMaterials, modifier = Modifier.weight(1f)) { Text("查看材料版本") }
                TextButton(onClick = onLibrary, modifier = Modifier.weight(1f)) { Text("返回笔记列表") }
            }
        }
    }
}

internal fun materialPhaseText(phase: NoteMaterialPhase): String = when (phase) {
    NoteMaterialPhase.Preparing -> "本机准备中"
    NoteMaterialPhase.Ready -> "本机材料已齐备"
    NoteMaterialPhase.Failed -> "本机准备失败"
}
