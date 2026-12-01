package com.pim.app.notes

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingState
import com.pim.app.recording.recordingDuration

/**
 * 逐篇录音摘要。身份只取本机已有的录音会话身份（[com.pim.app.recording.RecordingSession.id]）
 * 及其所属笔记 [com.pim.app.recording.RecordingSession.noteId]：
 * 不按材料版本、上传任务或文件时间推断，也不新增服务端字段。
 *
 * 同一个会话可能同时出现在实时状态和归档里（录制中、刚结束时），因此必须按会话身份去重，
 * 否则会把当前录音和归档重复相加。
 */
internal enum class NoteRecordingState { Reading, None, Recorded, Recording, Paused, Unreadable }

internal data class NoteRecordingSummary(
    val state: NoteRecordingState,
    val durationMillis: Long = 0L,
    val recordingCount: Int = 0,
    val unreadableCount: Int = 0,
) {
    val line: String
        get() = when (state) {
            NoteRecordingState.Reading -> "录音信息读取中"
            NoteRecordingState.None -> "无录音"
            NoteRecordingState.Unreadable -> "录音读取失败，原始文件保留"
            NoteRecordingState.Recording -> "正在录音 ${recordingDuration(durationMillis)}"
            NoteRecordingState.Paused -> "录音已暂停 ${recordingDuration(durationMillis)}"
            NoteRecordingState.Recorded -> buildString {
                append("录音 ${recordingDuration(durationMillis)}")
                if (unreadableCount > 0) append(" · 部分录音读取失败")
            }
        }
}

/**
 * 只统计属于 [noteId] 的会话：
 * - 实际时长取已写入样本数（[com.pim.app.recording.RecordingSession.samples]），暂停期间没有新增样本，
 *   所以暂停时显示值自然停住，恢复后继续增长；
 * - 正在录制的会话从 [RecordingState.session] 计入，已结束会话从归档计入，按会话 id 去重；
 * - 读取失败的归档（manifest 损坏/problem=Damaged）不能伪装成“无录音”，也不能显示 0 秒；
 * - 尚未初始化时是“读取中”，不是“无录音”。
 *
 * 无法解析的 manifest 没有可用的 noteId，不能安全归属到任何一篇，故不参与逐篇判定。
 */
internal fun noteRecordingSummary(noteId: String, recording: RecordingState): NoteRecordingSummary {
    if (!recording.initialized) return NoteRecordingSummary(NoteRecordingState.Reading)

    val archived = recording.archives.filter { it.session?.noteId == noteId }
    val unreadableCount = archived.count { archive ->
        val session = archive.session ?: return@count false
        archive.damaged || session.problem == RecordingProblem.Damaged
    }
    val live = recording.session?.takeIf { it.noteId == noteId && it.active }

    // 实时会话放在后面，保证同一个 id 以实时样本为准（associateBy 后者覆盖前者）。
    val measured = (archived.mapNotNull { it.session } + listOfNotNull(live))
        .associateBy { it.id }
        .values
        .filter { it.problem != RecordingProblem.Damaged }
        .filter { it.samples > 0L || it.active }

    val durationMillis = measured.sumOf { it.durationMillis.coerceAtLeast(0L) }
    val recordingCount = measured.size

    if (live != null) {
        return when (live.phase) {
            RecordingPhase.Paused -> NoteRecordingSummary(
                NoteRecordingState.Paused,
                durationMillis,
                recordingCount,
                unreadableCount,
            )
            else -> NoteRecordingSummary(
                NoteRecordingState.Recording,
                durationMillis,
                recordingCount,
                unreadableCount,
            )
        }
    }
    if (durationMillis > 0L) {
        return NoteRecordingSummary(
            NoteRecordingState.Recorded,
            durationMillis,
            recordingCount,
            unreadableCount,
        )
    }
    if (unreadableCount > 0) {
        return NoteRecordingSummary(
            NoteRecordingState.Unreadable,
            durationMillis = 0L,
            unreadableCount = unreadableCount,
        )
    }
    return NoteRecordingSummary(NoteRecordingState.None)
}

/** 无法解析 manifest 的归档数量；它们无法安全归属到某一篇，由列表整体提示。 */
internal fun unattributedRecordingArchives(recording: RecordingState): Int =
    recording.archives.count { it.session == null }

/**
 * 列表行内的录音摘要。共享页面 `NoteLibraryScreen.kt` 由 #118 原岗接线，接线时每篇只渲染一行：
 * `NoteRecordingLine(entry.id, recording, noteReadable = !entry.damaged)`。
 * 笔记本体读不到时不渲染录音摘要，避免把“未知”写成“无录音”。
 */
@Composable
internal fun NoteRecordingLine(
    noteId: String,
    recording: RecordingState,
    noteReadable: Boolean = true,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    maxLines: Int = 1,
    textAlign: TextAlign = TextAlign.Start,
) {
    if (!noteReadable) return
    val summary = noteRecordingSummary(noteId, recording)
    Text(
        text = summary.line,
        modifier = modifier.testTag("note-duration-$noteId"),
        style = style,
        color = when (summary.state) {
            NoteRecordingState.Unreadable -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        textAlign = textAlign,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
