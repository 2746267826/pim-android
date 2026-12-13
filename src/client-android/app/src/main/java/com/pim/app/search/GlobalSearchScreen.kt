@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.pim.app.search

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.notes.NativeNotesActivity
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.shell.PimShellActivity
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.SearchGroupFailure
import com.pim.core.contract.SearchResult
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun GlobalSearchScreen(
    modifier: Modifier = Modifier,
    viewModel: GlobalSearchViewModel = hiltViewModel(),
    onOpenResult: ((SearchResult, String) -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val open = onOpenResult ?: { result, query -> openGlobalSearchResult(context, result, query) }

    GlobalSearchContent(
        state = state,
        onQueryChange = viewModel::updateQuery,
        onScopeChange = viewModel::selectScope,
        onMatchChange = viewModel::selectMatch,
        onSortChange = viewModel::selectSort,
        onSubmit = viewModel::submit,
        onLoadMore = viewModel::loadMore,
        onRetryPage = viewModel::retryPage,
        onRetryDomain = viewModel::retryDomain,
        onOpenResult = { result -> open(result, state.submittedQuery) },
        modifier = modifier,
    )
}

@Composable
internal fun GlobalSearchContent(
    state: GlobalSearchUiState,
    onQueryChange: (String) -> Unit,
    onScopeChange: (GlobalSearchScope) -> Unit,
    onMatchChange: (GlobalSearchMatch) -> Unit,
    onSortChange: (GlobalSearchSort) -> Unit,
    onSubmit: () -> Unit,
    onLoadMore: () -> Unit,
    onRetryPage: () -> Unit,
    onRetryDomain: (String) -> Unit,
    onOpenResult: (SearchResult) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dimensions = PimTheme.dimensions
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(dimensions.spaceLarge)
            .testTag("global-search-screen"),
        verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
    ) {
        Text("全局搜索", style = MaterialTheme.typography.headlineMedium)
        Text(
            "默认聚合任务、日程与笔记；文件搜索仍使用独立入口。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.sessionChanged) {
            PimStatusBanner(
                "账号或服务器已切换，搜索结果已清空，请重新搜索。",
                PimStatusTone.Warning,
                Modifier.testTag("global-search-session-changed"),
            )
        }

        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            label = { Text("搜索关键词") },
            placeholder = { Text("多个关键词用空格分隔") },
            singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, null) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
            modifier = Modifier.fillMaxWidth().testTag("global-search-query"),
        )

        FlowRow(
            modifier = Modifier.fillMaxWidth().testTag("global-search-scope-filters"),
            horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            GlobalSearchScope.entries.forEach { scope ->
                FilterChip(
                    selected = state.scope == scope,
                    onClick = { onScopeChange(scope) },
                    label = { Text(scope.label) },
                    modifier = Modifier.testTag("global-search-scope-${scope.wireValue}"),
                )
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().testTag("global-search-match-sort-filters"),
            horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            GlobalSearchMatch.entries.forEach { match ->
                FilterChip(
                    selected = state.match == match,
                    onClick = { onMatchChange(match) },
                    label = { Text(match.label) },
                    modifier = Modifier.testTag("global-search-match-${match.wireValue}"),
                )
            }
            GlobalSearchSort.entries.forEach { sort ->
                FilterChip(
                    selected = state.sort == sort,
                    onClick = { onSortChange(sort) },
                    label = { Text(sort.label) },
                    modifier = Modifier.testTag("global-search-sort-${sort.wireValue}"),
                )
            }
        }

        Button(
            onClick = onSubmit,
            enabled = !state.loading && state.query.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("global-search-submit"),
        ) {
            Icon(Icons.Default.Search, null)
            Spacer(Modifier.width(dimensions.spaceSmall))
            Text(if (state.loading) "正在搜索" else "搜索")
        }

        if (state.loading) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth().testTag("global-search-loading"),
            )
        }

        state.revisionReset?.let { code ->
            PimStatusBanner(
                when (code) {
                    GlobalSearchPager.NOTE_STALE_CODE -> "笔记搜索结果已更新，已从第一页重新查询。"
                    GlobalSearchPager.CROSS_DOMAIN_STALE_CODE -> "搜索结果已变化，已从第一页重新查询。"
                    else -> "搜索结果已更新，已从第一页重新查询。"
                },
                PimStatusTone.Info,
                Modifier.testTag("global-search-reset"),
            )
        }

        state.error?.let { failure ->
            GlobalSearchFailureNotice(
                title = "搜索失败",
                failure = failure,
                onRetry = onSubmit,
                testTag = "global-search-error",
            )
        }

        if (state.hasSearched && !state.loading && state.error == null &&
            state.groups.isNotEmpty() &&
            state.groups.all { it.items.isEmpty() && it.failure == null }
        ) {
            Text(
                "没有找到匹配内容",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("global-search-empty"),
            )
        }

        state.groups.forEach { group ->
            GlobalSearchGroupSection(
                group = group,
                retrying = group.domain in state.loadingDomains,
                onRetry = { onRetryDomain(group.domain) },
                onOpenResult = onOpenResult,
            )
        }

        if (state.hasSearched && !state.loading) {
            Text(
                "已加载 ${state.items.size} / ${state.totalCount} 条",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("global-search-progress"),
            )
        }

        state.pageError?.let { failure ->
            GlobalSearchFailureNotice(
                title = "加载更多失败",
                failure = failure,
                onRetry = onRetryPage,
                testTag = "global-search-page-error",
            )
        }

        if (state.canLoadMore) {
            TextButton(
                onClick = onLoadMore,
                enabled = !state.loadingMore,
                modifier = Modifier.fillMaxWidth().testTag("global-search-more"),
            ) {
                Text(if (state.loadingMore) "正在加载更多…" else "加载更多")
            }
        }
    }
}

@Composable
private fun GlobalSearchGroupSection(
    group: GlobalSearchGroupState,
    retrying: Boolean,
    onRetry: () -> Unit,
    onOpenResult: (SearchResult) -> Unit,
) {
    val dimensions = PimTheme.dimensions
    Column(
        modifier = Modifier.fillMaxWidth().testTag("global-search-group-${group.domain}"),
        verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${group.label} ${group.totalCount}",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            if (retrying) {
                Text(
                    "正在重试",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        group.failure?.let { failure ->
            GlobalSearchGroupFailureNotice(
                domain = group.domain,
                failure = failure,
                retrying = retrying,
                onRetry = onRetry,
            )
        }
        group.items.forEach { result ->
            GlobalSearchResultCard(
                result = result,
                onOpen = { onOpenResult(result) },
            )
        }
    }
}

@Composable
private fun GlobalSearchGroupFailureNotice(
    domain: String,
    failure: SearchGroupFailure,
    retrying: Boolean,
    onRetry: () -> Unit,
) {
    PimStatusBanner(
        failure.message.ifBlank { "该领域搜索暂时不可用" },
        if (failure.retryable) PimStatusTone.Warning else PimStatusTone.Error,
        Modifier.testTag("global-search-group-error-$domain"),
    )
    Text(
        buildString {
            append("错误码 ")
            append(failure.code)
            if (failure.correlationId.isNotBlank()) {
                append(" · 关联编号 ")
                append(failure.correlationId)
            }
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (failure.retryable) {
        TextButton(
            onClick = onRetry,
            enabled = !retrying,
            modifier = Modifier.testTag("global-search-domain-retry-$domain"),
        ) {
            Icon(Icons.Default.Refresh, null)
            Text(if (retrying) "正在重试" else "重试${GlobalSearchDomain.fromWire(domain)?.label.orEmpty()}")
        }
    }
}

@Composable
private fun GlobalSearchFailureNotice(
    title: String,
    failure: GlobalSearchFailure,
    onRetry: () -> Unit,
    testTag: String,
) {
    PimStatusBanner(
        "$title：${failure.message}",
        if (failure.retryable) PimStatusTone.Warning else PimStatusTone.Error,
        Modifier.testTag(testTag),
    )
    Column(Modifier.testTag("$testTag-reference")) {
        failure.code?.let { Text("错误码 $it", style = MaterialTheme.typography.labelSmall) }
        failure.httpStatus?.let { Text("HTTP $it", style = MaterialTheme.typography.labelSmall) }
        failure.correlationId?.let {
            Text("服务端关联编号 $it", style = MaterialTheme.typography.labelSmall)
        }
        failure.diagnosticId?.let {
            Text("本机诊断编号 $it", style = MaterialTheme.typography.labelSmall)
        }
    }
    if (failure.retryable) {
        TextButton(
            onClick = onRetry,
            modifier = Modifier.testTag("$testTag-retry"),
        ) {
            Icon(Icons.Default.Refresh, null)
            Text("重试")
        }
    }
}

@Composable
private fun GlobalSearchResultCard(
    result: SearchResult,
    onOpen: () -> Unit,
) {
    val dimensions = PimTheme.dimensions
    val domain = result.domainOrDefault()
    val fields = result.matchedFields.orEmpty()
        .map(::globalSearchFieldLabel)
        .distinct()
    OutlinedCard(
        onClick = onOpen,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("global-search-result-$domain-${result.id}"),
    ) {
        Column(
            Modifier.padding(dimensions.spaceMedium),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    GlobalSearchDomain.fromWire(domain)?.label ?: result.moduleName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                formatGlobalSearchTime(result.updatedAt ?: result.createdAt)?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                result.title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (result.snippet.isNotBlank()) {
                Text(
                    result.snippet,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (fields.isNotEmpty()) {
                Text(
                    "命中 ${fields.joinToString(" · ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

internal fun openGlobalSearchResult(
    context: Context,
    result: SearchResult,
    query: String,
) {
    val intent = when (result.domainOrDefault()) {
        GlobalSearchDomain.Note.wireValue -> {
            val location = result.fieldLocations?.firstOrNull()
            NativeNotesActivity.intent(
                context = context,
                id = result.id,
                fromLibrary = true,
                searchQuery = query,
                searchField = location?.field,
                searchIndex = location?.index,
            )
        }
        else -> {
            val route = result.url.takeIf {
                it.startsWith("/tasks?") || it.startsWith("/calendar?")
            } ?: return
            PimShellActivity.intentFor(context, route)
        }
    }
    if (context !is Activity) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}

private val globalSearchTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.SIMPLIFIED_CHINESE)

private fun formatGlobalSearchTime(value: String?): String? = value
    ?.takeIf(String::isNotBlank)
    ?.let {
        runCatching {
            Instant.parse(it).atZone(ZoneId.systemDefault()).format(globalSearchTimeFormatter)
        }.getOrNull()
    }
