package com.pim.app.files

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto
import com.pim.core.contract.StorageSnapshotDto
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Native read-only files page (first slice). Formal root navigation stays
 * with the later successor slice; this page is composed directly by tests
 * and by that successor. No upload/delete/move/rename/share/write actions
 * exist here.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(
    modifier: Modifier = Modifier,
    viewModel: FilesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    FilesContent(
        state = state,
        onSelectSource = viewModel::selectSource,
        onOpenItem = { item -> if (item.isFolder()) viewModel.openFolder(item) else viewModel.openItem(item.id) },
        onBack = viewModel::goBack,
        onQueryChange = viewModel::updateQuery,
        onSearch = viewModel::submitSearch,
        onLoadMore = viewModel::loadMore,
        onRetry = viewModel::retry,
        onCloseDetail = viewModel::closeDetail,
        onOpenStorage = viewModel::openStorageSpace,
        onSelectStorageProvider = viewModel::selectStorageProvider,
        onRefreshStorage = viewModel::refreshStorage,
        onCloseStorage = viewModel::closeStorageSpace,
        modifier = modifier,
    )
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun FilesContent(
    state: FilesUiState,
    onSelectSource: (String) -> Unit,
    onOpenItem: (FileItemDto) -> Unit,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onCloseDetail: () -> Unit,
    onOpenStorage: () -> Unit,
    onSelectStorageProvider: (String?) -> Unit,
    onRefreshStorage: (String?) -> Unit,
    onCloseStorage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dimensions = PimTheme.dimensions
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(dimensions.spaceLarge)
            .testTag("files-screen"),
        verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.path.size > 1 || state.submittedQuery.isNotBlank()) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("files-back")) {
                    Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                }
            }
            Text("文件", style = MaterialTheme.typography.headlineMedium)
            val currentStorage = state.storageByProviderId[state.selectedProviderId]
            val currentSnapshot = currentStorage?.snapshot?.takeIf { it.state != "error" }
            TextButton(
                onClick = onOpenStorage,
                enabled = state.providers.isNotEmpty(),
                modifier = Modifier.testTag("files-storage-open"),
            ) {
                Column {
                    Text("存储空间")
                    Text(
                        text = currentSnapshot?.let(::storageUsageSummary)
                            ?: if (currentStorage?.loading == true) "正在读取…" else "查看各来源容量",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
            TextButton(onClick = onRetry, modifier = Modifier.testTag("files-refresh")) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Text("刷新")
            }
        }
        Text(
            state.path.joinToString(" / ") { it.label },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("files-path"),
        )

        if (state.providers.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                modifier = Modifier.fillMaxWidth().testTag("files-source-row"),
            ) {
                state.providers.forEach { provider ->
                    FilterChip(
                        selected = state.selectedProviderId == provider.id,
                        onClick = { onSelectSource(provider.id) },
                        label = { Text(provider.accountName ?: provider.provider) },
                        modifier = Modifier.testTag("files-source-${provider.id}"),
                    )
                }
            }
        }

        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            label = { Text("搜索文件") },
            singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                TextButton(onClick = onSearch, modifier = Modifier.testTag("files-search")) { Text("搜索") }
            },
            modifier = Modifier.fillMaxWidth().testTag("files-query"),
        )

        if (state.loadingProviders || state.loading || state.searching) {
            LinearProgressIndicator(Modifier.fillMaxWidth().testTag("files-loading"))
        }

        val failure = state.currentFailure
        if (failure != null) {
            PimStatusBanner(
                text = failure.message,
                tone = PimStatusTone.Error,
                modifier = Modifier.testTag("files-error"),
            )
            if (failure.retryable) {
                Button(onClick = onRetry, modifier = Modifier.testTag("files-retry")) {
                    Text("重试失败来源")
                }
            }
        }
        state.error?.let { providerFailure ->
            if (failure == null) {
                PimStatusBanner(
                    text = providerFailure.message,
                    tone = PimStatusTone.Error,
                    modifier = Modifier.testTag("files-providers-error"),
                )
            }
        }

        // Failed sources other than the selected one stay visible without
        // disturbing the loaded list; retry touches only that source.
        state.sources.filter { it.provider.id != state.selectedProviderId && it.hasFailure }.forEach { source ->
            PimStatusBanner(
                text = "${source.provider.accountName ?: source.provider.provider}：${source.displayFailure?.message ?: "加载失败"}",
                tone = PimStatusTone.Warning,
                modifier = Modifier.testTag("files-source-error-${source.provider.id}"),
            )
        }

        if (state.isEmptyFolder) {
            Text(
                "此目录为空",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("files-empty"),
            )
        } else if (state.submittedQuery.isNotBlank() && state.currentItems.isEmpty() && !state.searching && failure == null) {
            Text(
                "未找到匹配文件",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("files-empty"),
            )
        }

        state.currentItems.forEach { item ->
            val readable = item.indexStatus != "failed" && item.indexStatus != "error"
            OutlinedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = readable) { onOpenItem(item) }
                    .testTag("files-item-${item.id}"),
            ) {
                Row(
                    modifier = Modifier.padding(dimensions.spaceLarge),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dimensions.spaceMedium),
                ) {
                    Icon(
                        if (item.isFolder()) Icons.Filled.Folder else Icons.Filled.InsertDriveFile,
                        contentDescription = null,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.name,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            buildString {
                                append(item.path)
                                item.size?.let { append(" · "); append(it.toString()); append(" 字节") }
                                if (!readable) append(" · 暂不可读")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (state.canLoadMore) {
            Button(onClick = onLoadMore, modifier = Modifier.fillMaxWidth().testTag("files-load-more")) {
                Text("加载更多")
            }
        }
        if (state.loadingMore) {
            LinearProgressIndicator(Modifier.fillMaxWidth().testTag("files-loading-more"))
        }

        state.detailItem?.let { item ->
            Divider()
            Text(item.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("files-detail-title"))
            Text(item.path, style = MaterialTheme.typography.bodyMedium)
            item.mimeType?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            item.size?.let { Text("大小：$it 字节", style = MaterialTheme.typography.bodySmall) }
            if (state.detailLoading) {
                Text("正在读取…", style = MaterialTheme.typography.bodyMedium)
            }
            state.detailFailure?.let { detailFailure ->
                PimStatusBanner(
                    text = detailFailure.message,
                    tone = PimStatusTone.Warning,
                    modifier = Modifier.testTag("files-detail-error"),
                )
            }
            state.detailText?.let { content ->
                Text(
                    content + if (state.detailTextTruncated) "\n…（内容已截断）" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("files-detail-text"),
                )
            }
            TextButton(onClick = onCloseDetail, modifier = Modifier.testTag("files-detail-close")) {
                Text("关闭详情")
            }
        }

        if (state.storageDialogOpen) {
            val selectedProvider = state.providers.firstOrNull { it.id == state.storageProviderId }
            AlertDialog(
                onDismissRequest = onCloseStorage,
                title = {
                    Text(selectedProvider?.let(::storageProviderLabel) ?: "存储空间")
                },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 440.dp)
                            .verticalScroll(rememberScrollState())
                            .testTag("files-storage-dialog"),
                        verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                    ) {
                        if (selectedProvider == null) {
                            state.providers.forEach { provider ->
                                val storage = state.storageByProviderId[provider.id]
                                OutlinedCard(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectStorageProvider(provider.id) }
                                        .testTag("files-storage-source-${provider.id}"),
                                ) {
                                    Column(Modifier.padding(dimensions.spaceMedium)) {
                                        Text(storageProviderLabel(provider), style = MaterialTheme.typography.titleMedium)
                                        val snapshot = storage?.snapshot
                                        if (snapshot != null && snapshot.state != "error") {
                                            Text(storageUsageSummary(snapshot), style = MaterialTheme.typography.bodyMedium)
                                            storageProgress(snapshot)?.let { progress ->
                                                LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth())
                                            }
                                            storage?.failure?.let { failure ->
                                                Text(failure.message, color = MaterialTheme.colorScheme.error)
                                            }
                                            snapshot.verificationIssue?.let { issue ->
                                                Text(issue, color = MaterialTheme.colorScheme.error)
                                            }
                                        } else if (storage?.loading == true) {
                                            Text("正在读取存储空间…")
                                        } else {
                                            Text(storage?.failure?.message ?: snapshot?.verificationIssue ?: "暂无已确认数据")
                                        }
                                    }
                                }
                            }
                        } else {
                            val storage = state.storageByProviderId[selectedProvider.id]
                            val snapshot = storage?.snapshot
                            if (storage?.loading == true) {
                                Text("正在读取存储空间…")
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            if (snapshot == null || snapshot.state == "error") {
                                Text("暂无已确认数据", style = MaterialTheme.typography.bodyMedium)
                                val reason = storage?.failure?.message ?: snapshot?.verificationIssue
                                reason?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            } else {
                                Text("已用：${storageBytes(snapshot.usedBytes)}")
                                Text("总额：${storageQuota(snapshot)}")
                                Text("计量范围：${storageScopeLabel(snapshot.measurementScope)}")
                                if (snapshot.verificationIssue.isNullOrBlank() && snapshot.state == "connected") {
                                    Text("剩余：${storageBytes(snapshot.remainingBytes)}")
                                    if (snapshot.provider == "local") {
                                        Text("可分配：${storageBytes(snapshot.allocatableBytes)}")
                                        Text("有效预留：${storageBytes(snapshot.reservedBytes)}")
                                    }
                                }
                                snapshot.overLimitBytes?.takeIf { it > 0 }?.let {
                                    Text("超出额度：${storageBytes(it)}", color = MaterialTheme.colorScheme.error)
                                }
                                snapshot.objectCount?.let { count ->
                                    Text("存储对象：$count${snapshot.objectQuota?.let { " / $it" } ?: ""}")
                                }
                                snapshot.refreshedAt?.let { refreshedAt ->
                                    val displayTime = runCatching {
                                        OffsetDateTime.parse(refreshedAt).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                                    }.getOrDefault(refreshedAt)
                                    Text("最后成功刷新：$displayTime")
                                }
                                snapshot.verificationIssue?.let { issue ->
                                    Text(issue, color = MaterialTheme.colorScheme.error)
                                }
                                storage?.failure?.let { failure ->
                                    Text(failure.message, color = MaterialTheme.colorScheme.error)
                                }
                                snapshot.breakdown?.let { breakdown ->
                                    Divider()
                                    Text("互斥对象分类", style = MaterialTheme.typography.titleSmall)
                                    Text("普通文件：${storageBytes(breakdown.fileBytes)}")
                                    Text("笔记材料：${storageBytes(breakdown.noteBytes)}")
                                    Text("旧笔记材料：${storageBytes(breakdown.legacyNoteBytes)}")
                                    Text("回收内容：${storageBytes(breakdown.recycledBytes)}")
                                    Text("分享副本：${storageBytes(breakdown.shareBytes)}")
                                    Text("传输暂存：${storageBytes(breakdown.transferBytes)}")
                                    Text("共用对象：${storageBytes(breakdown.sharedBytes)}")
                                    Text("其他材料：${storageBytes(breakdown.otherBytes)}")
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Row {
                        TextButton(
                            onClick = {
                                if (selectedProvider == null) onCloseStorage()
                                else onSelectStorageProvider(null)
                            },
                        ) { Text(if (selectedProvider == null) "关闭" else "返回来源") }
                        TextButton(onClick = { onRefreshStorage(selectedProvider?.id) }) { Text("刷新") }
                    }
                },
            )
        }
    }
}

internal fun storageProviderLabel(provider: FileProviderDto): String = when (provider.provider) {
    "local" -> provider.accountName ?: "内置存储（服务器）"
    "onedrive" -> "OneDrive · ${provider.accountName ?: "来源"}"
    "google" -> "Google Drive · ${provider.accountName ?: "来源"}"
    else -> "${provider.provider} · ${provider.accountName ?: "来源"}"
}

internal fun storageBytes(bytes: Long?): String {
    if (bytes == null) return "未知"
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")
    var value = bytes.toDouble()
    var unitIndex = 0
    while (value >= 1024.0 && unitIndex < units.lastIndex) {
        value /= 1024.0
        unitIndex++
    }
    return String.format(Locale.ROOT, "%.2f %s", value, units[unitIndex])
}

internal fun storageQuota(snapshot: StorageSnapshotDto): String =
    if (snapshot.quotaBytes == null && snapshot.provider == "local") "不限额"
    else storageBytes(snapshot.quotaBytes)

internal fun storageUsageSummary(snapshot: StorageSnapshotDto): String =
    "${storageBytes(snapshot.usedBytes)} / ${storageQuota(snapshot)}"

internal fun storageProgress(snapshot: StorageSnapshotDto): Float? {
    val used = snapshot.usedBytes ?: return null
    val quota = snapshot.quotaBytes?.takeIf { it > 0 } ?: return null
    if (!snapshot.verificationIssue.isNullOrBlank() || snapshot.state != "connected") return null
    return (used.toDouble() / quota.toDouble()).coerceIn(0.0, 1.0).toFloat()
}

internal fun storageScopeLabel(scope: String): String = when (scope) {
    "pim-server-account" -> "PIM 账号服务器存储"
    "onedrive-drive-personal" -> "OneDrive 个人盘"
    "onedrive-drive-business" -> "OneDrive 工作盘"
    "onedrive-drive-documentLibrary" -> "SharePoint 文档库"
    "google-account" -> "Google 账号"
    else -> if (scope.startsWith("onedrive-drive-")) {
        "OneDrive 盘（类型未知：${scope.removePrefix("onedrive-drive-")}）"
    } else {
        scope.ifBlank { "未知" }
    }
}
