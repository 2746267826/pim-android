package com.pim.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.notes.NoteMaterialCleanupRecord
import com.pim.app.notes.NoteMaterialCleanupStage
import com.pim.app.notes.NoteMaterialCleanupStatus
import com.pim.app.notes.NoteUploadPhase
import java.time.Instant
import com.pim.app.ui.components.PimSection

@Composable
fun StorageCacheScreen(
    viewModel: NoteStorageViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    StorageCacheContent(
        state = state,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onAutoCleanupChange = viewModel::setAutoCleanupEnabled,
        onClearCache = viewModel::clearCache,
        onRetryCleanup = viewModel::retryCleanup,
        modifier = modifier,
    )
}

@Composable
internal fun StorageCacheContent(
    state: NoteStorageUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onAutoCleanupChange: (Boolean) -> Unit,
    onClearCache: (NoteCacheCategory) -> Unit,
    onRetryCleanup: (versionId: String, path: String, sha256: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)
            .testTag("settings-detail-storage-cache"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("storage-cache-back")) {
            Text("返回设置")
        }
        Text("存储与缓存", style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("settings-detail-title"))
        if (!state.loaded) {
            Text("正在读取本机存储状态", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("storage-loading"))
        }

        PimSection("本机材料") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("自动清理")
                    Text("只有服务器返回 Uploaded 或 Conflict 后才会删除本机材料", style = MaterialTheme.typography.bodySmall)
                }
                Switch(
                    checked = state.autoCleanupEnabled,
                    onCheckedChange = onAutoCleanupChange,
                    modifier = Modifier.testTag("storage-auto-cleanup"),
                )
            }
            Text("已纳入统计的本机材料与缓存占用：" + state.totalDeviceBytes + " 字节")
            Text("已上传材料（完整回执）：" + state.uploadedBytes + " 字节")
            Text("已完成清理：" + state.completedBytes + " 字节")
            Text("待上传或受保护：" + state.pendingBytes + " 字节")
            Text("受保护材料：" + state.protectedBytes + " 字节")
            OutlinedButton(onClick = onRefresh, modifier = Modifier.fillMaxWidth().testTag("storage-inspect")) {
                Text("检查当前保留项")
            }
        }

        PimSection("上传回执与保留原因") {
            state.storageNotices.forEachIndexed { index, notice ->
                Text(
                    notice,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("storage-notice-$index"),
                )
            }
            if (state.receiptStatuses.isEmpty()) {
                val emptyLabel = when {
                    !state.loaded -> "正在读取上传队列"
                    state.storageNotices.isNotEmpty() -> "上传回执列表不完整，请先检查上方提示"
                    else -> "没有等待核对或等待本机清理的上传回执"
                }
                Text(emptyLabel, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                state.receiptStatuses.forEachIndexed { index, item ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("storage-receipt-row-$index")) {
                        Text("版本 " + item.versionId.take(8) + " · " + item.phase.receiptLabel())
                        Text("回执：" + (item.receiptPhase ?: "未知或未收到") + " · " + item.bytes + " 字节", style = MaterialTheme.typography.bodySmall)
                        Text(
                            item.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.testTag("storage-receipt-reason-$index"),
                        )
                    }
                    if (index < state.receiptStatuses.lastIndex) Divider()
                }
            }
        }

        PimSection("录音保护") {
            if (state.recordingProtections.isEmpty()) {
                val emptyLabel = if (state.loaded) {
                    "没有处于录音中或尚未安全封口的材料"
                } else {
                    "正在检查录音清单"
                }
                Text(emptyLabel, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                state.recordingProtections.forEachIndexed { index, item ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("storage-recording-row-$index")) {
                        Text(item.title + " · " + item.bytes + " 字节")
                        Text(item.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                    }
                    if (index < state.recordingProtections.lastIndex) Divider()
                }
            }
        }

        PimSection("缓存") {
            Text("网页本地数据与 AI 草稿不在可清理缓存目录中，清理操作不会触碰")
            state.caches.forEachIndexed { index, cache ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(cache.category.title)
                        Text(cache.category.description, style = MaterialTheme.typography.bodySmall)
                        Text(cache.bytes.toString() + " 字节 · " + cache.fileCount + " 项", style = MaterialTheme.typography.bodySmall)
                        cache.lastError?.let { Text(it, color = MaterialTheme.colorScheme.tertiary) }
                    }
                    OutlinedButton(
                        onClick = { onClearCache(cache.category) },
                        modifier = Modifier.testTag("storage-clear-" + cache.category.name.lowercase()),
                    ) { Text("清理") }
                }
                if (index < state.caches.lastIndex) Divider()
            }
        }

        PimSection("清理记录") {
            if (state.cleanupRecords.isEmpty()) {
                Text("暂无本机材料清理记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                state.cleanupRecords.forEachIndexed { index, record ->
                    CleanupRecordRow(record, index, onRetryCleanup)
                    if (index < state.cleanupRecords.lastIndex) Divider()
                }
            }
        }
        state.message?.let { Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("storage-message")) }
    }
}

@Composable
private fun CleanupRecordRow(
    record: NoteMaterialCleanupRecord,
    index: Int,
    onRetryCleanup: (versionId: String, path: String, sha256: String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("storage-cleanup-row-" + index)) {
        Text(record.path)
        Text(record.status.cleanupLabel() + " · 版本 " + record.versionId.take(8), style = MaterialTheme.typography.bodySmall)
        Text("已上传服务器版本：" + (record.serverVersionId ?: "未知"), style = MaterialTheme.typography.bodySmall)
        Text(
            "服务器当前版本：" + (record.serverCurrentVersionId ?: "未知"),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("storage-current-server-version-" + index),
        )
        Text("材料大小：" + record.sizeBytes + " 字节", style = MaterialTheme.typography.bodySmall)
        Text("材料 SHA-256：" + record.sha256, style = MaterialTheme.typography.bodySmall)
        Text("共享引用：" + (record.sharedReferenceStatus ?: "引用状态未知，材料保留"), style = MaterialTheme.typography.bodySmall)
        Text(
            "服务器回执：" + (record.receipt ?: "未知或未收到"),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("storage-cleanup-receipt-$index"),
        )
        Text("清理阶段：" + record.stage.cleanupStageLabel(), style = MaterialTheme.typography.bodySmall)
        Text(
            "最近尝试（UTC）：" + (record.lastAttemptAtMillis?.let { Instant.ofEpochMilli(it).toString() } ?: "尚未尝试"),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "已释放空间：" + record.releasedBytes + " 字节",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("storage-cleanup-released-bytes-$index"),
        )
        Text(
            record.reason ?: record.status.cleanupDefaultReason(record.receipt),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.testTag("storage-cleanup-reason-$index"),
        )
        record.error?.let { Text("错误：" + it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (record.status != NoteMaterialCleanupStatus.Completed) {
            if (record.receipt in setOf("Uploaded", "Conflict")) {
                TextButton(
                    onClick = { onRetryCleanup(record.versionId, record.path, record.sha256) },
                    modifier = Modifier.testTag("storage-retry-" + index),
                ) { Text("重试此项清理") }
            } else {
                Text("等待完整服务器回执，当前不可重试删除", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun NoteUploadPhase.receiptLabel(): String = when (this) {
    NoteUploadPhase.Queued -> "排队中"
    NoteUploadPhase.Uploading -> "上传中"
    NoteUploadPhase.WaitingForNetwork -> "等待网络"
    NoteUploadPhase.Paused -> "已暂停"
    NoteUploadPhase.NeedsLogin -> "需要登录"
    NoteUploadPhase.Failed -> "上传失败"
    NoteUploadPhase.Uploaded -> "上传已完成"
    NoteUploadPhase.Conflict -> "版本冲突"
}

private fun NoteMaterialCleanupStatus.cleanupLabel(): String = when (this) {
    NoteMaterialCleanupStatus.Pending -> "待清理"
    NoteMaterialCleanupStatus.Blocked -> "已保护"
    NoteMaterialCleanupStatus.Failed -> "清理失败，可重试"
    NoteMaterialCleanupStatus.Completed -> "已清理"
}

private fun NoteMaterialCleanupStatus.cleanupDefaultReason(receipt: String?): String = when {
    this != NoteMaterialCleanupStatus.Completed && receipt !in setOf("Uploaded", "Conflict") ->
        "服务器回执未确认整版材料，原件保留"
    this == NoteMaterialCleanupStatus.Pending -> "完整回执已保存，等待安全清理检查"
    this == NoteMaterialCleanupStatus.Blocked -> "材料仍受保护，本机原件保留"
    this == NoteMaterialCleanupStatus.Failed -> "清理失败，本机原件保留，可重试"
    else -> "已按完整回执与固定身份安全清理"
}

private fun NoteMaterialCleanupStage.cleanupStageLabel(): String = when (this) {
    NoteMaterialCleanupStage.Authorization -> "回执授权"
    NoteMaterialCleanupStage.Inspection -> "身份与占用检查"
    NoteMaterialCleanupStage.Deleting -> "删除本机副本"
    NoteMaterialCleanupStage.Completed -> "已完成"
}
