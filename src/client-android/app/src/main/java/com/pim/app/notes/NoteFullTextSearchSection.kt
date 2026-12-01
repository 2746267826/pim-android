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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import kotlin.math.abs

private data class NoteSearchRestartAnchor(
    val revision: String?,
    val index: Int,
    val nearbyNoteIds: List<String>,
)

@Composable
internal fun NoteFullTextSearchSection(
    state: NoteSearchUiState,
    onClose: () -> Unit,
    onSearch: (String, NoteSearchMatch, NoteSearchSort, Set<NoteSearchScope>) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenResult: (NoteSearchHit) -> Unit,
) {
    val d = PimTheme.dimensions
    var query by rememberSaveable { mutableStateOf(state.query) }
    var matchName by rememberSaveable { mutableStateOf(state.match.name) }
    var sortName by rememberSaveable { mutableStateOf(state.sort.name) }
    var scopeNames by rememberSaveable { mutableStateOf(ArrayList(state.scopes.map { it.name })) }
    val match = NoteSearchMatch.entries.firstOrNull { it.name == matchName } ?: NoteSearchMatch.All
    val sort = NoteSearchSort.entries.firstOrNull { it.name == sortName } ?: NoteSearchSort.Relevance
    val scopes = NoteSearchScope.entries.filter { it.name in scopeNames }.toSet()
    val resultPositions = remember(state.query, state.match, state.sort, state.scopes) {
        mutableMapOf<String, LayoutCoordinates>()
    }
    var restartAnchor by remember(state.query, state.match, state.sort, state.scopes) {
        mutableStateOf<NoteSearchRestartAnchor?>(null)
    }
    val restoreAnchor = restartAnchor?.takeIf { !state.loading && it.revision != state.resultSetRevision }
    val returnFocus = state.returnFocus
    val restartId = restoreAnchor?.let { anchor ->
        val loadedIds = state.items.map { it.noteId }.toSet()
        anchor.nearbyNoteIds.firstOrNull { it in loadedIds }
            ?: state.items.getOrNull(anchor.index.coerceAtMost(state.items.lastIndex))?.noteId
    }
    val restoreId = if (returnFocus != null) returnFocus.noteId else restartId
    val restoreRequester = remember { BringIntoViewRequester() }
    val queryFocusRequester = remember { FocusRequester() }
    LaunchedEffect(restoreAnchor, returnFocus, restoreId) {
        if (restoreAnchor == null && returnFocus == null) return@LaunchedEffect
        if (restoreId != null) {
            withFrameNanos {}
            withFrameNanos {}
            restoreRequester.bringIntoView()
        } else if (returnFocus != null) {
            queryFocusRequester.requestFocus()
        }
        restartAnchor = null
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
            Text("搜索服务器笔记", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton(onClick = onClose, modifier = Modifier.testTag("note-fulltext-search-close")) {
                Icon(Icons.Default.Close, "关闭服务器全文搜索")
            }
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索关键词") },
            placeholder = { Text("多个关键词用空格分隔") },
            singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, null) },
            modifier = Modifier.fillMaxWidth().focusRequester(queryFocusRequester).testTag("note-fulltext-search-query"),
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
                        if (state.hasSearched && query.isNotBlank()) onSearch(query, match, sort, selected)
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
        }
        Button(
            onClick = { if (query.isNotBlank()) onSearch(query, match, sort, scopes) },
            enabled = !state.loading && query.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("note-fulltext-search-submit"),
        ) {
            Icon(Icons.Default.Search, null)
            Spacer(Modifier.width(d.spaceSmall))
            Text(if (state.loading) "正在搜索服务器" else "搜索")
        }
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.hasSearched && !state.loading && state.items.isEmpty() && state.error == null) {
            Text(
                if (state.scopes.isEmpty()) "当前未选择搜索范围" else "没有找到匹配内容",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        state.items.forEach { hit ->
            key(hit.noteId) {
                DisposableEffect(resultPositions) {
                    onDispose { resultPositions.remove(hit.noteId) }
                }
                NoteSearchResultCard(
                    hit,
                    onOpen = { onOpenResult(hit) },
                    modifier = Modifier
                        .then(if (hit.noteId == restoreId) Modifier.bringIntoViewRequester(restoreRequester) else Modifier)
                        .onGloballyPositioned { resultPositions[hit.noteId] = it },
                )
            }
        }
        state.error?.let { failure ->
            val retryLabel = when {
                failure.restartFromFirstPage -> "从第一页重新搜索"
                state.items.isEmpty() -> "重试搜索"
                else -> "重试加载"
            }
            NoteSearchFailureNotice(failure, retryLabel = retryLabel, onRetry = {
                if (failure.restartFromFirstPage && state.items.isNotEmpty()) {
                    val visibleIndex = state.items.indexOfFirst { hit ->
                        val position = resultPositions[hit.noteId]
                        position?.isAttached == true && position.boundsInRoot().height > 0f
                    }
                    val anchorIndex = if (visibleIndex >= 0) visibleIndex else state.items.lastIndex
                    restartAnchor = NoteSearchRestartAnchor(
                        state.resultSetRevision,
                        anchorIndex,
                        state.items.withIndex().sortedBy { abs(it.index - anchorIndex) }.map { it.value.noteId },
                    )
                }
                onRetry()
            })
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
private fun NoteSearchResultCard(hit: NoteSearchHit, onOpen: () -> Unit, modifier: Modifier) {
    val d = PimTheme.dimensions
    OutlinedCard(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth().testTag("note-fulltext-result-${hit.noteId}"),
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
        }
    }
}
