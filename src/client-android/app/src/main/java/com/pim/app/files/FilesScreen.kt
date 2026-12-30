package com.pim.app.files

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.FileItemDto

/**
 * Native read-only files page. The root directory exposes the unified
 * recycle-bin entry while file mutations remain owned by their existing
 * flows. No upload/delete/move/rename/share/write actions exist here.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(
    modifier: Modifier = Modifier,
    onOpenRecycleBin: () -> Unit = {},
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
        onOpenRecycleBin = onOpenRecycleBin,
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
    onOpenRecycleBin: () -> Unit = {},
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

        if (state.path.size == 1 && state.submittedQuery.isBlank()) {
            OutlinedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenRecycleBin)
                    .testTag("files-open-recycle-bin"),
            ) {
                Row(
                    modifier = Modifier.padding(dimensions.spaceLarge),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dimensions.spaceMedium),
                ) {
                    Icon(Icons.Filled.Delete, contentDescription = null)
                    Column {
                        Text("回收站", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "查看笔记、文件、任务和日历的统一回收项",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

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
    }
}
