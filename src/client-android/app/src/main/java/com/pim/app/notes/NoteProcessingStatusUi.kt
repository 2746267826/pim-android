package com.pim.app.notes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pim.core.contract.NoteProcessingTaskKind

@Composable
internal fun NoteProcessingStatusDetails(
    tag: String,
    materialReceipt: String,
    localAsr: String,
    localDerived: String,
    server: NoteProcessingStatusView?,
    problem: String?,
    syncing: Boolean,
    onRefresh: () -> Unit,
) {
    var detailsExpanded by rememberSaveable(tag) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            "处理情况",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            noteProcessingMaterialLine(materialReceipt),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("note-processing-material-$tag"),
        )
        Text(
            localAsr,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("note-processing-asr-$tag"),
        )
        Text(
            localDerived,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("note-processing-derived-$tag"),
        )
        if (server != null) {
            Text(
                "整体进度：${noteProcessingStateLabel(server.state)}",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("note-processing-overall-$tag"),
            )
            Text(
                noteProcessingChainLine("转写", server.asr),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("note-processing-server-asr-$tag"),
            )
            Text(
                noteProcessingChainLine("整理", server.derived),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("note-processing-server-derived-$tag"),
            )
            server.pendingReason?.takeIf { it.isNotBlank() }?.let {
                Text(
                    "等待原因：$it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            server.issues.forEach { issue ->
                Text(
                    "${issue.task?.let { task -> "${taskName(task)}：" }.orEmpty()}${issue.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else if (!syncing) {
            Text(
                "还没有读取到服务器处理情况。上传、转写和整理状态会分别显示。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        problem?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (server != null) {
            TextButton(
                onClick = { detailsExpanded = !detailsExpanded },
                modifier = Modifier.testTag("note-processing-details-$tag"),
            ) { Text(if (detailsExpanded) "收起处理详情" else "查看处理详情") }
            if (detailsExpanded) {
                Column(Modifier.testTag("note-processing-diagnostic-$tag")) {
                    Text(noteProcessingChainDiagnosticLine("转写", server.asr),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(noteProcessingChainDiagnosticLine("整理", server.derived),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("笔记标识：${server.noteId} · 材料标识：${server.versionId}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("处理记录：${server.processingId} · 更新时间：${server.updatedAt}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        TextButton(
            onClick = onRefresh,
            enabled = !syncing,
            modifier = Modifier.testTag("note-processing-refresh-$tag"),
        ) {
            Text(if (syncing) "正在读取处理情况" else "刷新处理情况")
        }
    }
}

private fun taskName(task: NoteProcessingTaskKind): String = when (task) {
    NoteProcessingTaskKind.ASR -> "转写"
    NoteProcessingTaskKind.DERIVED -> "整理"
}
