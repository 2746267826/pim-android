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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.notes.NoteMaterialCleanupStatus
import com.pim.app.ui.components.PimSection

@Composable
fun StorageCacheScreen(
    viewModel: NoteStorageViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)
            .testTag("settings-detail-storage-cache"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        androidx.compose.material3.TextButton(onClick = onBack, modifier = Modifier.testTag("storage-cache-back")) {
            Text("返回设置")
        }
        Text("存储与缓存", style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("settings-detail-title"))

        PimSection("本机材料") {
            Text("当前设备占用：" + state.totalDeviceBytes + " 字节")
            Text("已完成清理：" + state.completedBytes + " 字节")
            Text("待上传或受保护：" + state.pendingBytes + " 字节")
            Text("受保护材料：" + state.protectedBytes + " 字节")
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("自动清理")
                    Text("只有服务器返回 Uploaded 或 Conflict 后才会删除本机材料", style = MaterialTheme.typography.bodySmall)
                }
                Switch(
                    checked = state.autoCleanupEnabled,
                    onCheckedChange = viewModel::setAutoCleanupEnabled,
                    modifier = Modifier.testTag("storage-auto-cleanup"),
                )
            }
            OutlinedButton(onClick = viewModel::refresh, modifier = Modifier.fillMaxWidth().testTag("storage-inspect")) {
                Text("检查当前保留项")
            }
        }

        PimSection("缓存") {
            state.caches.forEachIndexed { index, cache ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(cache.category.title)
                        Text(cache.category.description, style = MaterialTheme.typography.bodySmall)
                        Text(cache.bytes.toString() + " 字节 · " + cache.fileCount + " 项", style = MaterialTheme.typography.bodySmall)
                        cache.lastError?.let { Text(it, color = MaterialTheme.colorScheme.tertiary) }
                    }
                    OutlinedButton(
                        onClick = { viewModel.clearCache(cache.category) },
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
                state.cleanupRecords.take(60).forEachIndexed { index, record ->
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("storage-cleanup-row-" + index)) {
                        Text(record.path)
                        Text(record.status.cleanupLabel() + " · 版本 " + record.versionId.take(8), style = MaterialTheme.typography.bodySmall)
                        record.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                        record.error?.let { Text("错误：" + it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        if (record.status != NoteMaterialCleanupStatus.Completed) {
                            androidx.compose.material3.TextButton(
                                onClick = { viewModel.retryCleanup(record.versionId) },
                                modifier = Modifier.testTag("storage-retry-" + index),
                            ) { Text("重试清理") }
                        }
                    }
                    if (index < state.cleanupRecords.take(60).lastIndex) Divider()
                }
            }
        }
        state.message?.let { Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("storage-message")) }
    }
}

private fun NoteMaterialCleanupStatus.cleanupLabel(): String = when (this) {
    NoteMaterialCleanupStatus.Pending -> "待清理"
    NoteMaterialCleanupStatus.Blocked -> "已保护"
    NoteMaterialCleanupStatus.Failed -> "清理失败，可重试"
    NoteMaterialCleanupStatus.Completed -> "已清理"
}
