package com.pim.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.pim.app.notes.NoteRetentionItem
import com.pim.app.notes.NoteRetentionRepository
import com.pim.app.notes.NoteRetentionState
import com.pim.app.notes.NoteRetentionSummary
import com.pim.app.ui.components.PimSection
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class NoteRetentionUiState(
    val summary: NoteRetentionSummary = NoteRetentionSummary(),
    val busy: Boolean = false,
    val message: String? = null,
    val cacheBusy: Boolean = false,
    val cacheMessage: String? = null,
)

@HiltViewModel
class NoteRetentionViewModel @Inject constructor(
    private val repository: NoteRetentionRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(NoteRetentionUiState())
    val state = mutableState.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(busy = true, message = null)
            try {
                mutableState.value = NoteRetentionUiState(summary = repository.summary())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.value = mutableState.value.copy(
                    busy = false,
                    message = "读取本机保留项失败：${error.message ?: "未确认"}",
                )
            }
        }
    }

    fun checkAndRetry() {
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(busy = true, message = null)
            try {
                val summary = repository.retryNow()
                mutableState.value = NoteRetentionUiState(
                    summary = summary,
                    message = when {
                        summary.failedCount > 0 -> "仍有 ${summary.failedCount} 个本机清理项失败；原件保留，可再次检查"
                        summary.cleanedCount > 0 -> "已核对服务器回执与占用；可安全清理的副本已处理"
                        else -> "已核对当前保留项；没有可安全清理的本机副本"
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.value = mutableState.value.copy(
                    busy = false,
                    message = "清理检查失败：${error.message ?: "未确认"}",
                )
            }
        }
    }

    fun clearEphemeralCache() {
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(cacheBusy = true, cacheMessage = null)
            try {
                val result = repository.clearEphemeralCache()
                mutableState.value = NoteRetentionUiState(
                    summary = repository.summary(),
                    cacheMessage = if (result.succeeded) {
                        "已清理临时缓存 ${result.deletedFiles} 个文件 · " +
                            "${result.deletedBytes / 1024} KiB"
                    } else {
                        "临时缓存仍有 ${result.remainingFiles} 个文件清理失败；可再次检查"
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.value = mutableState.value.copy(
                    cacheBusy = false,
                    cacheMessage = "清理临时缓存失败：${error.message ?: "未确认"}",
                )
            }
        }
    }
}

@Composable
fun NoteRetentionSettingsSection(viewModel: NoteRetentionViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val summary = state.summary
    LaunchedEffect(Unit) { viewModel.refresh() }
    PimSection("存储与缓存", modifier = Modifier.testTag("settings-retention")) {
        Text(
            "自动清理已开启。服务器完整确认 Uploaded 后才尝试删除对应本机副本；" +
                "冲突、编辑/播放/导出占用、共享引用、账号或服务器切换及持久化不明确时保留原件。",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "本机固定材料：${summary.localVersionCount} 个版本 · " +
                android.text.format.Formatter.formatShortFileSize(context, summary.localBytes),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("settings-retention-local"),
        )
        Text(
            "已上传材料：${summary.uploadedCount} 个",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("settings-retention-uploaded"),
        )
        Text(
            "已上传并清理：${summary.cleanedCount} 个 · 释放约 " +
                android.text.format.Formatter.formatShortFileSize(context, summary.cleanedBytes),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("settings-retention-cleaned"),
        )
        Text(
            "受保护：${summary.protectedCount} 个 · " +
                android.text.format.Formatter.formatShortFileSize(context, summary.protectedBytes) +
                if (summary.crossDeviceBlockedCount > 0) "（其中 ${summary.crossDeviceBlockedCount} 个缺跨设备解决回执）" else "",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("settings-retention-protected"),
        )
        Text(
            "待上传/待处理：${summary.pendingCount} 个 · " +
                android.text.format.Formatter.formatShortFileSize(context, summary.pendingBytes),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("settings-retention-pending"),
        )
        Text(
            "临时缓存：${summary.ephemeralFiles} 个文件 · " +
                android.text.format.Formatter.formatShortFileSize(context, summary.ephemeralBytes) +
                "（播放器 ${summary.playerCacheFiles} / 缩略图 ${summary.thumbnailCacheFiles} / " +
                "页面恢复 ${summary.pageRestoreCacheFiles}）。与持久正文、固定版本、录音、历史和共享 Blob 分离。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("settings-retention-temp"),
        )
        OutlinedButton(
            onClick = viewModel::clearEphemeralCache,
            enabled = !state.busy && !state.cacheBusy,
            modifier = Modifier.fillMaxWidth().testTag("settings-retention-cache-clear"),
        ) {
            Text(if (state.cacheBusy) "正在清理临时缓存" else "清理播放器、缩略图与页面恢复缓存")
        }
        state.cacheMessage?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("settings-retention-cache-message"),
            )
        }
        OutlinedButton(
            onClick = viewModel::checkAndRetry,
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().testTag("settings-retention-check"),
        ) {
            Text(if (state.busy) "正在核对保留项" else "检查当前保留项")
        }
        if (summary.items.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                summary.items.take(20).forEach { item -> RetentionItemRow(item, context) }
            }
        }
        state.message?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (summary.failedCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("settings-retention-message"),
            )
        }
    }
}

@Composable
private fun RetentionItemRow(item: NoteRetentionItem, context: android.content.Context) {
    val label = when (item.state) {
        NoteRetentionState.Pending -> "待检查"
        NoteRetentionState.Protected -> "保留"
        NoteRetentionState.Cleaned -> "已清理"
        NoteRetentionState.Failed -> "清理失败"
    }
    val detail = buildString {
        append("r${item.revision} · $label")
        item.serverPhase?.takeIf { it.isNotBlank() }?.let { phase ->
            append(" · 服务器 $phase")
            when {
                item.hasConflict == true -> append("/冲突")
                item.isCurrent == true -> append("/当前版")
                item.isCurrent == false -> append("/非当前版")
                else -> Unit
            }
        }
        if (item.sizeBytes > 0) {
            append(" · ")
            append(android.text.format.Formatter.formatShortFileSize(context, item.sizeBytes))
        }
        item.reason?.takeIf { it.isNotBlank() }?.let { append("：$it") }
        if (item.crossDeviceResolutionBlocked) append("（跨设备解决回执缺失，按 BLOCKED 保留）")
        if (item.state == NoteRetentionState.Failed) {
            item.failures.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                append(" · ")
                append(it.take(120))
            }
        }
        if (item.state == NoteRetentionState.Cleaned && item.releasedBytes > 0) {
            append(" · 释放约 ")
            append(android.text.format.Formatter.formatShortFileSize(context, item.releasedBytes))
        }
    }
    Text(
        detail,
        style = MaterialTheme.typography.bodySmall,
        color = when (item.state) {
            NoteRetentionState.Failed -> MaterialTheme.colorScheme.error
            NoteRetentionState.Cleaned -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurface
        },
        modifier = Modifier.fillMaxWidth().testTag("settings-retention-record-${item.versionId}"),
    )
}
