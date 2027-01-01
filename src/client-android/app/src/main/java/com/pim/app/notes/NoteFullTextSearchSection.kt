@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.pim.app.notes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
    selectionMode: Boolean = false,
    selectionCount: Int = 0,
    bulkResultAvailable: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    selectionDisabled: Boolean = false,
    onEnterSelection: () -> Unit = {},
    onToggleSelection: (String) -> Unit = {},
    onAddSearchScope: () -> Unit = {},
    onOpenBulkManager: () -> Unit = {},
    onReturnFocusHandled: (NoteSearchReturnFocus) -> Unit = {},
) {
    val d = PimTheme.dimensions
    var query by rememberSaveable(state.sessionGeneration) { mutableStateOf(state.query) }
    var matchName by rememberSaveable(state.sessionGeneration) { mutableStateOf(state.match.name) }
    var sortName by rememberSaveable(state.sessionGeneration) { mutableStateOf(state.sort.name) }
    val match = NoteSearchMatch.entries.firstOrNull { it.name == matchName } ?: NoteSearchMatch.All
    val sort = NoteSearchSort.entries.firstOrNull { it.name == sortName } ?: NoteSearchSort.Relevance
    val queryFocus = remember { FocusRequester() }
    val queryInView = remember { BringIntoViewRequester() }
    val resultInView = remember { BringIntoViewRequester() }
    val returnFocus = state.returnFocus

    LaunchedEffect(returnFocus) {
        if (returnFocus == null) return@LaunchedEffect
        withFrameNanos {}
        if (returnFocus.noteId == null) {
            queryFocus.requestFocus()
            queryInView.bringIntoView()
        } else {
            resultInView.bringIntoView()
        }
        onReturnFocusHandled(returnFocus)
    }

    LaunchedEffect(state.query, state.match, state.sort) {
        query = state.query
        matchName = state.match.name
        sortName = state.sort.name
    }

    Column(
        Modifier.fillMaxWidth().testTag("note-fulltext-search-panel"),
        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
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
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(if (state.cacheOnly) "标题或正文" else "搜索关键词") },
            placeholder = { Text("多个关键词用空格分隔") },
            singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, null) },
            modifier = Modifier.fillMaxWidth()
                .focusRequester(queryFocus)
                .bringIntoViewRequester(queryInView)
                .testTag("note-fulltext-search-query"),
        )
        FlowRow(
            Modifier.fillMaxWidth().testTag("note-fulltext-search-filters"),
            horizontalArrangement = Arrangement.spacedBy(d.spaceSmall),
            verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            NoteSearchMatch.entries.forEach { option ->
                FilterChip(
                    selected = match == option,
                    onClick = { matchName = option.name },
                    label = { Text(option.label) },
                    modifier = Modifier.testTag("note-fulltext-match-${option.name}"),
                )
            }
            NoteSearchSort.entries.forEach { option ->
                FilterChip(
                    selected = sort == option,
                    onClick = { sortName = option.name },
                    label = { Text(option.label) },
                    modifier = Modifier.testTag("note-fulltext-sort-${option.name}"),
                )
            }
            if (state.items.isNotEmpty()) {
                Text(
                    "已加载 ${state.items.size} / ${state.totalCount} 篇",
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Button(
            onClick = { if (query.isNotBlank()) onSearch(query, match, sort) },
            enabled = !state.loading && query.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("note-fulltext-search-submit"),
        ) {
            Icon(Icons.Default.Search, null)
            Spacer(Modifier.width(d.spaceSmall))
            Text(
                when {
                    state.loading && state.cacheOnly -> "正在搜索本机缓存"
                    state.loading -> "正在搜索服务器"
                    state.cacheOnly -> "搜索本机缓存"
                    else -> "搜索"
                },
            )
        }
        if (selectionMode) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "已选 $selectionCount 项",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = onAddSearchScope,
                    enabled = !selectionDisabled && state.hasSearched && state.query.isNotBlank() &&
                        query.trim() == state.query && match == state.match && !state.loading && !state.loadingMore &&
                        !state.cacheOnly && !state.offline && state.error == null,
                    modifier = Modifier.testTag("note-fulltext-select-all-matches"),
                ) { Text("全选服务器匹配") }
                TextButton(
                    onClick = onOpenBulkManager,
                    enabled = selectionCount > 0 || bulkResultAvailable,
                    modifier = Modifier.testTag("note-fulltext-bulk-list"),
                ) { Text(if (selectionCount == 0 && bulkResultAvailable) "批量结果" else "清单") }
            }
        } else if (state.visible) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = onEnterSelection,
                    enabled = !selectionDisabled,
                    modifier = Modifier.testTag("note-fulltext-bulk-enter"),
                ) { Text("多选管理") }
            }
        }
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.hasSearched && !state.loading && state.items.isEmpty() && state.error == null) {
            Text(
                if (state.cacheOnly) "本机标题与正文缓存没有匹配内容" else "没有找到匹配内容",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        state.items.forEach { hit ->
            key(hit.noteId) {
                NoteSearchResultCard(
                    hit,
                    onOpen = { onOpenResult(hit) },
                    modifier = if (hit.noteId == returnFocus?.noteId) {
                        Modifier.bringIntoViewRequester(resultInView)
                    } else {
                        Modifier
                    },
                    selectionMode = selectionMode,
                    selected = hit.noteId in selectedIds,
                    selectionEnabled = !selectionDisabled,
                    onToggleSelection = { onToggleSelection(hit.noteId) },
                )
            }
        }
        state.error?.let { failure ->
            val retryLabel = if (state.items.isEmpty()) "重试搜索" else "重试加载"
            NoteSearchFailureNotice(failure, retryLabel = retryLabel, onRetry = onRetry)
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

@Composable
private fun NoteSearchFailureNotice(
    failure: NoteSearchFailure,
    retryLabel: String,
    onRetry: () -> Unit,
) {
    var expanded by remember(failure) { mutableStateOf(false) }
    PimStatusBanner(
        failure.message,
        if (failure.retryable) PimStatusTone.Warning else PimStatusTone.Error,
    )
    if (failure.diagnosticId != null) {
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.testTag("note-fulltext-search-error-details"),
        ) {
            Text(if (expanded) "收起错误详情" else "查看错误详情")
        }
        if (expanded) {
            Column(Modifier.testTag("note-fulltext-search-error-reference")) {
                failure.code?.let { Text("错误码 $it") }
                failure.httpStatus?.let { Text("HTTP $it") }
                failure.correlationId?.let { Text("服务端关联编号 $it") }
                Text("本机诊断编号 ${failure.diagnosticId}")
            }
        }
    }
    if (failure.retryable) {
        TextButton(onClick = onRetry, modifier = Modifier.testTag("note-fulltext-search-retry")) {
            Icon(Icons.Default.Refresh, null)
            Text(retryLabel)
        }
    }
}

@Composable
private fun NoteSearchResultCard(
    hit: NoteSearchHit,
    onOpen: () -> Unit,
    modifier: Modifier,
    selectionMode: Boolean,
    selected: Boolean,
    selectionEnabled: Boolean,
    onToggleSelection: () -> Unit,
) {
    val d = PimTheme.dimensions
    OutlinedCard(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth().testTag("note-fulltext-result-${hit.noteId}"),
    ) {
        Column(Modifier.padding(d.spaceMedium), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    hit.title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (selectionMode) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = { onToggleSelection() },
                        enabled = selectionEnabled,
                        modifier = Modifier.testTag("note-fulltext-select-" + hit.noteId),
                    )
                }
            }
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
