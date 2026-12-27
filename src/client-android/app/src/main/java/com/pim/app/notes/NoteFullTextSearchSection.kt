@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.pim.app.notes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import kotlinx.coroutines.launch

@Composable
internal fun NoteFullTextSearchSection(
    state: NoteSearchUiState,
    onClose: () -> Unit,
    onSearch: (String, NoteSearchMatch, NoteSearchSort, Set<NoteSearchScope>) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenResult: (NoteSearchHit) -> Unit,
    onSetMarkers: (String, Boolean?, Boolean?) -> Unit = { _, _, _ -> },
    organizationOffline: Boolean = false,
    selectionMode: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    bulkOffline: Boolean = false,
    onToggleSelection: (String) -> Unit = {},
    onAddSearchScope: () -> Unit = {},
    onReturnFocusHandled: (NoteSearchReturnFocus) -> Unit = {},
) {
    val d = PimTheme.dimensions
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val openResultScope = rememberCoroutineScope()
    val currentOnOpenResult by rememberUpdatedState(onOpenResult)
    var query by rememberSaveable(state.sessionGeneration) { mutableStateOf(state.query) }
    var matchName by rememberSaveable(state.sessionGeneration) { mutableStateOf(state.match.name) }
    var sortName by rememberSaveable(state.sessionGeneration) { mutableStateOf(state.sort.name) }
    var scopeNames by rememberSaveable(state.sessionGeneration) {
        mutableStateOf(ArrayList(state.scopes.map { it.name }))
    }
    val match = NoteSearchMatch.entries.firstOrNull { it.name == matchName } ?: NoteSearchMatch.All
    val sort = NoteSearchSort.entries.firstOrNull { it.name == sortName } ?: NoteSearchSort.Relevance
    val scopes = NoteSearchScope.entries.filter { it.name in scopeNames }.toSet()
    val queryFocus = remember { FocusRequester() }
    val queryInView = remember { BringIntoViewRequester() }
    val resultInView = remember { BringIntoViewRequester() }
    val returnFocus = state.returnFocus

    fun openResultAfterInputSettles(hit: NoteSearchHit) {
        openResultScope.launch {
            // Let the pointer callback return before changing the focused text field. Compose's
            // focus transaction and the activity launch must not share the same input event.
            withFrameNanos {}
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            withFrameNanos {}
            currentOnOpenResult(hit)
        }
    }

    LaunchedEffect(returnFocus) {
        if (returnFocus == null) return@LaunchedEffect
        withFrameNanos {}
        if (returnFocus.noteId == null) {
            queryFocus.requestFocus()
            queryInView.bringIntoView()
        } else {
            focusManager.clearFocus()
            resultInView.bringIntoView()
        }
        onReturnFocusHandled(returnFocus)
    }

    LaunchedEffect(state.query, state.match, state.sort, state.scopes) {
        query = state.query
        matchName = state.match.name
        sortName = state.sort.name
        scopeNames = ArrayList(state.scopes.map { it.name })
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
            NoteSearchScope.entries.forEach { option ->
                FilterChip(
                    selected = option in scopes,
                    onClick = {
                        val selected = if (option in scopes) scopes - option else scopes + option
                        scopeNames = ArrayList(selected.map { it.name })
                        if (state.hasSearched && query.isNotBlank()) {
                            onSearch(query, match, sort, selected)
                        }
                    },
                    label = { Text(option.label) },
                    modifier = Modifier.testTag("note-fulltext-scope-${option.name}"),
                )
            }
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
            if (selectionMode) {
                TextButton(onClick = onAddSearchScope, enabled = !bulkOffline && state.hasSearched && !state.cacheOnly) {
                    Text("全选当前搜索范围")
                }
            }
        }
        Button(
            onClick = { if (query.isNotBlank()) onSearch(query, match, sort, scopes) },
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
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.hasSearched && !state.loading && state.items.isEmpty() && state.error == null) {
            Text(
                when {
                    scopes.isEmpty() -> "当前未选择搜索范围"
                    state.cacheOnly -> "本机已选范围的缓存没有匹配内容"
                    else -> "没有找到匹配内容"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        state.items.forEach { hit ->
            key(hit.noteId) {
                NoteSearchResultCard(
                    hit,
                    onOpen = { openResultAfterInputSettles(hit) },
                    onSetMarkers = onSetMarkers,
                    organizationOffline = organizationOffline,
                    selectionMode = selectionMode,
                    selected = hit.noteId in selectedIds,
                    selectionEnabled = !bulkOffline,
                    onToggleSelection = { onToggleSelection(hit.noteId) },
                    modifier = if (hit.noteId == returnFocus?.noteId) {
                        Modifier.bringIntoViewRequester(resultInView)
                    } else {
                        Modifier
                    },
                )
            }
        }
        state.error?.let { failure ->
            val retryLabel = when {
                failure.restartFromFirstPage -> "从第一页重新搜索"
                state.items.isEmpty() -> "重试搜索"
                else -> "重试加载"
            }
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
    onSetMarkers: (String, Boolean?, Boolean?) -> Unit,
    organizationOffline: Boolean,
    selectionMode: Boolean,
    selected: Boolean,
    selectionEnabled: Boolean,
    onToggleSelection: () -> Unit,
    modifier: Modifier,
) {
    val d = PimTheme.dimensions
    var markerMenuExpanded by rememberSaveable(hit.noteId) { mutableStateOf(false) }
    OutlinedCard(
        modifier = modifier.fillMaxWidth()
            .combinedClickable(
                onClick = { if (selectionMode) { if (selectionEnabled) onToggleSelection() } else onOpen() },
                onLongClick = { if (selectionEnabled) onToggleSelection() },
            ).testTag("note-fulltext-result-${hit.noteId}"),
    ) {
        Column(Modifier.padding(d.spaceMedium), verticalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selectionMode) Checkbox(checked = selected, enabled = selectionEnabled, onCheckedChange = { onToggleSelection() })
                Text(hit.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Box {
                    TextButton(onClick = { markerMenuExpanded = true }, enabled = !organizationOffline, modifier = Modifier.testTag("note-search-markers-" + hit.noteId)) { Text("标记") }
                    DropdownMenu(expanded = markerMenuExpanded, onDismissRequest = { markerMenuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text(if (hit.isPinned) "取消置顶" else "置顶") },
                            enabled = !organizationOffline,
                            onClick = { markerMenuExpanded = false; onSetMarkers(hit.noteId, !hit.isPinned, null) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (hit.isFavorite) "取消收藏" else "收藏") },
                            enabled = !organizationOffline,
                            onClick = { markerMenuExpanded = false; onSetMarkers(hit.noteId, null, !hit.isFavorite) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (selected) "从批量选择移除" else "加入批量选择") },
                            enabled = selectionEnabled,
                            onClick = { markerMenuExpanded = false; onToggleSelection() },
                        )
                    }
                }
            }
            val markers = listOfNotNull(if (hit.isPinned) "置顶" else null, if (hit.isFavorite) "收藏" else null)
            if (markers.isNotEmpty()) Text(markers.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            val path = hit.folderPath.joinToString(" / ") { it.name }
            if (path.isNotBlank()) Text(path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
