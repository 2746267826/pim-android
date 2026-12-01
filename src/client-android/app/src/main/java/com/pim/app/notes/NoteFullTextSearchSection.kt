@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.pim.app.notes

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme

@Composable
internal fun NoteFullTextSearchSection(
    state: NoteSearchUiState,
    onClose: () -> Unit,
    onSearch: (String, NoteSearchMatch, NoteSearchSort) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenResult: (NoteSearchHit) -> Unit,
) {
    val d = PimTheme.dimensions
    var query by rememberSaveable { mutableStateOf(state.query) }
    var matchName by rememberSaveable { mutableStateOf(state.match.name) }
    var sortName by rememberSaveable { mutableStateOf(state.sort.name) }
    val match = NoteSearchMatch.entries.firstOrNull { it.name == matchName } ?: NoteSearchMatch.All
    val sort = NoteSearchSort.entries.firstOrNull { it.name == sortName } ?: NoteSearchSort.Relevance

    LaunchedEffect(state.query, state.match, state.sort) {
        query = state.query
        matchName = state.match.name
        sortName = state.sort.name
    }

    OutlinedCard(Modifier.fillMaxWidth().testTag("note-fulltext-search-panel")) {
        Column(Modifier.padding(d.spaceLarge), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (state.cacheOnly) "搜索本机缓存" else "搜索服务器笔记",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                IconButton(onClick = onClose, modifier = Modifier.testTag("note-fulltext-search-close")) {
                    Icon(Icons.Default.Close, "关闭全文搜索")
                }
            }
            when {
                state.offline -> PimStatusBanner(
                    OFFLINE_SEARCH_BANNER,
                    PimStatusTone.Info,
                    Modifier.testTag("note-fulltext-offline-banner"),
                )
                state.cacheOnly -> PimStatusBanner(
                    SERVER_UNREACHABLE_SEARCH_BANNER,
                    PimStatusTone.Warning,
                    Modifier.testTag("note-fulltext-offline-banner"),
                )
            }
            Text(
                if (state.cacheOnly) {
                    "仅检索当前账号和服务器在本机确认归属的标题与正文缓存；未缓存的处理结果不参与。"
                } else {
                    "联网时检索服务器当前内容；本机待同步改动按最新文字补充，并标记“正在同步”。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = {
                    Text(
                        if (state.cacheOnly) "标题或正文" else "标题、正文、转写、总结、概览或标签",
                    )
                },
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, null) },
                modifier = Modifier.fillMaxWidth().testTag("note-fulltext-search-query"),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(d.spaceSmall),
            ) {
                NoteSearchMatch.entries.forEach { option ->
                    FilterChip(
                        selected = match == option,
                        onClick = { matchName = option.name },
                        label = { Text(option.label) },
                        modifier = Modifier.testTag("note-fulltext-match-${option.name}"),
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(d.spaceSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("排序", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                NoteSearchSort.entries.forEach { option ->
                    FilterChip(
                        selected = sort == option,
                        onClick = { sortName = option.name },
                        label = { Text(option.label) },
                        modifier = Modifier.testTag("note-fulltext-sort-${option.name}"),
                    )
                }
            }
            Button(
                onClick = { if (query.isNotBlank()) onSearch(query, match, sort) },
                enabled = !state.loading && query.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("note-fulltext-search-submit"),
            ) {
                Icon(Icons.Default.Search, null); Spacer(Modifier.width(d.spaceSmall))
                Text(
                    when {
                        state.loading && state.cacheOnly -> "正在搜索本机缓存"
                        state.loading -> "正在搜索服务器"
                        state.cacheOnly -> "搜索本机缓存"
                        else -> "搜索"
                    },
                )
            }
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.items.isEmpty()) {
                state.error?.let { failure ->
                    NoteSearchFailureNotice(failure, retryLabel = "重试搜索", onRetry = onRetry)
                }
            }
            when {
                state.hasSearched && !state.loading && state.items.isEmpty() && state.error == null ->
                    Text(
                        if (state.cacheOnly) {
                            "本机缓存中没有找到匹配内容。仅检索当前账号和服务器已确认归属的标题与正文缓存。"
                        } else {
                            "没有找到匹配内容。可减少关键词或切换为“任一包含”。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                state.items.isNotEmpty() -> Text(
                    "已加载 ${state.items.size} / ${state.totalCount} 篇",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.items.forEach { hit ->
                NoteSearchResultCard(hit, onOpen = { onOpenResult(hit) })
            }
            if (state.items.isNotEmpty()) {
                state.error?.let { failure ->
                    NoteSearchFailureNotice(failure, retryLabel = "重试加载", onRetry = onRetry)
                }
            }
            if (state.hasMore && state.error == null) {
                TextButton(
                    onClick = onLoadMore,
                    enabled = !state.loadingMore && !state.loading,
                    modifier = Modifier.fillMaxWidth().testTag("note-fulltext-search-more"),
                ) {
                    if (state.loadingMore) Text("正在加载更多…")
                    else Text("加载更多搜索结果")
                }
            }
        }
    }
}

@Composable
private fun NoteSearchFailureNotice(
    failure: NoteSearchFailure,
    retryLabel: String,
    onRetry: () -> Unit,
) {
    PimStatusBanner(
        buildString {
            append(failure.message)
            failure.code?.let { append(" · 错误码 $it") }
            failure.correlationId?.let { append(" · 关联编号 $it") }
        },
        if (failure.retryable) PimStatusTone.Warning else PimStatusTone.Error,
    )
    if (failure.retryable) {
        TextButton(onClick = onRetry, modifier = Modifier.testTag("note-fulltext-search-retry")) {
            Icon(Icons.Default.Refresh, null)
            Text(retryLabel)
        }
    }
}

@Composable
private fun NoteSearchResultCard(hit: NoteSearchHit, onOpen: () -> Unit) {
    val d = PimTheme.dimensions
    OutlinedCard(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth().testTag("note-fulltext-result-${hit.noteId}"),
    ) {
        Column(Modifier.padding(d.spaceMedium), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Text(hit.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (hit.snippet.isNotBlank()) {
                Text(
                    hit.snippet,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (hit.fields.isNotEmpty()) {
                Text(
                    hit.fields.joinToString(" · ") { field ->
                        if (field.index != null) "${field.label} 第 ${field.index} 块" else field.label
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            when (hit.syncState) {
                NoteSearchSyncState.Syncing -> Text(
                    "正在同步",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("note-fulltext-sync-${hit.noteId}"),
                )
                NoteSearchSyncState.Synced -> Text(
                    "已同步",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.testTag("note-fulltext-sync-${hit.noteId}"),
                )
                NoteSearchSyncState.Conflict -> Text(
                    "冲突待确认",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("note-fulltext-sync-${hit.noteId}"),
                )
                NoteSearchSyncState.None -> Unit
            }
            if (hit.localCache && hit.syncState == NoteSearchSyncState.None) {
                Text(
                    "本机缓存",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
