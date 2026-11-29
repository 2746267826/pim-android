package com.pim.app.notes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pim.app.ui.theme.PimTheme

@Composable
internal fun NoteLibraryStatusSummary(noteId: String, status: NoteLibraryStatus) {
    Column(
        Modifier.fillMaxWidth()
            .testTag("note-library-status-$noteId")
            .semantics(mergeDescendants = true) { contentDescription = status.accessibilityLabel },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        NoteLibraryStatusLine("上传", status.upload, "note-upload-status-$noteId")
        NoteLibraryStatusLine("转写", status.transcription, "note-asr-status-$noteId")
        NoteLibraryStatusLine("整理", status.organization, "note-derived-status-$noteId")
    }
}

@Composable
private fun NoteLibraryStatusLine(label: String, value: String, tag: String) {
    Text(
        "$label：$value",
        Modifier.testTag(tag),
        style = MaterialTheme.typography.labelMedium,
        color = noteLibraryStatusColor(value),
        maxLines = 1,
    )
}

@Composable
private fun noteLibraryStatusColor(value: String): Color = when (value) {
    "上传失败", "有冲突", "需核对", "受阻断", "状态未知", "未读取" -> MaterialTheme.colorScheme.error
    "需原账号", "需重新登录", "需登录查看", "已暂停", "已停止" -> PimTheme.statusColors.onWarningContainer
    "已上传", "已完成" -> PimTheme.statusColors.onSuccessContainer
    "上传中", "转写中", "整理中", "已排队", "等待上传", "等待网络", "待上传", "待核对", "待发送", "读取中" ->
        MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
