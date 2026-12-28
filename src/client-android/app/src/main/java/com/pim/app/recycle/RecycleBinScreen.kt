package com.pim.app.recycle

import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme

@Composable
fun RecycleBinScreen(
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    onOpenSettings: () -> Unit = {},
    viewModel: RecycleBinViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    RecycleBinContent(
        state = state,
        onBack = onBack,
        onOpenSettings = onOpenSettings,
        onRefresh = viewModel::refresh,
        onQueryChange = viewModel::updateQuery,
        onSearch = viewModel::submitSearch,
        onToggleSelection = viewModel::toggleSelection,
        onClearSelection = viewModel::clearSelection,
        onRequestAction = viewModel::requestAction,
        onDismissAction = viewModel::dismissAction,
        onConfirmAction = viewModel::confirmAction,
        onLoadMore = viewModel::loadMore,
        onClearReceipts = viewModel::clearReceipts,
        modifier = modifier,
    )
}

@Composable
internal fun RecycleBinContent(
    state: RecycleBinUiState,
    onBack: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    onRefresh: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onToggleSelection: (RecycleBinItemUi) -> Unit,
    onClearSelection: () -> Unit,
    onRequestAction: (RecycleBinAction) -> Unit,
    onDismissAction: () -> Unit,
    onConfirmAction: () -> Unit,
    onLoadMore: () -> Unit,
    onClearReceipts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dimensions = PimTheme.dimensions
    val hasSelection = state.selectedItems.isNotEmpty()
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("recycle-bin-screen"),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                onBack?.let { back ->
                    IconButton(onClick = back, modifier = Modifier.testTag("recycle-bin-back")) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
                Text("回收站", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = onRefresh,
                    enabled = state.canSearchOrRefresh,
                    modifier = Modifier.testTag("recycle-bin-refresh"),
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                    Text("刷新")
                }
            }
            Text("笔记、文件、任务和日历按领域分别处理，服务器回执决定最终状态。", style = MaterialTheme.typography.bodyMedium)

            OutlinedTextField(
                value = state.query,
                onValueChange = onQueryChange,
                enabled = state.canSearchOrRefresh,
                label = { Text("搜索回收项") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    TextButton(
                        onClick = onSearch,
                        enabled = state.canSearchOrRefresh,
                        modifier = Modifier.testTag("recycle-bin-search"),
                    ) { Text("搜索") }
                },
                modifier = Modifier.fillMaxWidth().testTag("recycle-bin-query"),
            )

            if (state.loading || state.loadingMore) {
                LinearProgressIndicator(Modifier.fillMaxWidth().testTag("recycle-bin-loading"))
            }
            state.error?.let { error ->
                PimStatusBanner(
                    text = error,
                    tone = if (state.accessError == null) PimStatusTone.Error else PimStatusTone.Warning,
                    modifier = Modifier.testTag("recycle-bin-error"),
                )
                if (state.accessError != null) {
                    Button(onClick = onOpenSettings, modifier = Modifier.testTag("recycle-bin-open-settings")) {
                        Text("打开账号与服务器设置")
                    }
                } else {
                    OutlinedButton(
                        onClick = onRefresh,
                        enabled = state.canSearchOrRefresh,
                        modifier = Modifier.testTag("recycle-bin-retry"),
                    ) {
                        Text("重试")
                    }
                }
            }
            if (state.unmappedCount > 0) {
                PimStatusBanner(
                    text = "服务器返回了 ${state.unmappedCount} 条暂不能归入四个固定领域的项目，已保留在当前结果之外。",
                    tone = PimStatusTone.Warning,
                    modifier = Modifier.testTag("recycle-bin-unmapped"),
                )
            }

            RecycleBinDomain.values().forEach { domain ->
                val items = state.items[domain].orEmpty()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = dimensions.spaceSmall)
                        .testTag("recycle-bin-group-" + domain.wireName),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(domain.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    Text(items.size.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (items.isEmpty()) {
                    Text("暂无${domain.title}回收项", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("recycle-bin-empty-${domain.wireName}"))
                } else {
                    items.forEach { item ->
                        RecycleBinItemCard(
                            item = item,
                            selected = item.key in state.selectedKeys,
                            enabled = state.canInteractWithItems,
                            onToggle = { onToggleSelection(item) },
                        )
                    }
                }
            }

            if (state.canLoadMore) {
                Button(onClick = onLoadMore, modifier = Modifier.fillMaxWidth().testTag("recycle-bin-load-more")) {
                    Text("加载更多")
                }
            }

            if (state.receipts.isNotEmpty()) {
                Divider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("逐项服务器回执", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onClearReceipts, modifier = Modifier.testTag("recycle-bin-clear-receipts")) { Text("清除") }
                }
                state.receipts.forEach { receipt ->
                    Column(
                        modifier = Modifier.fillMaxWidth().testTag("recycle-bin-receipt-${receipt.key}").padding(vertical = 4.dp),
                    ) {
                        Text("${receipt.domain} · ${receipt.title}", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${receipt.action} · ${receipt.status} · ${receipt.message}", style = MaterialTheme.typography.bodySmall)
                        receipt.source?.let { Text("来源：$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        receipt.restoreScope?.let {
                            Text("服务器恢复范围：$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }

        if (hasSelection) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("recycle-bin-selection-actions"),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp,
            ) {
                Column(
                    modifier = Modifier.padding(dimensions.spaceLarge),
                    verticalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                ) {
                    Divider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "已选择 ${state.selectedItems.size} 项，可跨领域提交",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f).testTag("recycle-bin-selection-summary"),
                        )
                        if (state.canInteractWithItems) {
                            TextButton(
                                onClick = onClearSelection,
                                modifier = Modifier.testTag("recycle-bin-clear-selection"),
                            ) {
                                Text("清除选择")
                            }
                        }
                    }
                    if (state.canInteractWithItems) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall),
                        ) {
                            Button(
                                onClick = { onRequestAction(RecycleBinAction.Restore) },
                                modifier = Modifier.weight(1f).testTag("recycle-bin-restore"),
                            ) {
                                Icon(Icons.Filled.Restore, contentDescription = null)
                                Text("恢复选中")
                            }
                            OutlinedButton(
                                onClick = { onRequestAction(RecycleBinAction.Purge) },
                                modifier = Modifier.weight(1f).testTag("recycle-bin-purge"),
                            ) {
                                Icon(Icons.Filled.Delete, contentDescription = null)
                                Text("永久清理")
                            }
                        }
                    } else if (state.busyAction != null) {
                        Text(
                            "正在${state.busyAction.title}，等待服务器逐项回执…",
                            modifier = Modifier.testTag("recycle-bin-busy"),
                        )
                    } else if (state.loading || state.loadingMore) {
                        Text("正在加载回收项…", modifier = Modifier.testTag("recycle-bin-loading-selection"))
                    }
                }
            }
        }
    }

    state.pendingAction?.let { action ->
        AlertDialog(
            modifier = Modifier.testTag("recycle-bin-action-confirmation"),
            onDismissRequest = onDismissAction,
            title = { Text(action.title + "回收项") },
            text = {
                Text(
                    if (action == RecycleBinAction.Purge) {
                        "将按领域逐项永久清理已选择的项目。来源网盘项目仍以来源回执为准，此操作无法撤销。"
                    } else {
                        "将按领域逐项提交恢复，并保留冲突、来源待处理和部分失败回执。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmAction, modifier = Modifier.testTag("recycle-bin-confirm")) { Text("确认${action.title}") }
            },
            dismissButton = {
                TextButton(onClick = onDismissAction, modifier = Modifier.testTag("recycle-bin-cancel")) { Text("取消") }
            },
        )
    }
}

@Composable
private fun RecycleBinItemCard(
    item: RecycleBinItemUi,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onToggle() }
            .testTag("recycle-bin-item-${item.key}"),
    ) {
        Row(
            modifier = Modifier.padding(PimTheme.dimensions.spaceMedium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
        ) {
            Checkbox(checked = selected, onCheckedChange = { onToggle() }, enabled = enabled)
            Column(Modifier.weight(1f)) {
                Text(item.item.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${item.domain.title} · ${item.item.type} · 来源 ${item.item.source}", style = MaterialTheme.typography.bodySmall)
                item.item.location?.let { Text("原位置：$it", style = MaterialTheme.typography.bodySmall) }
                item.item.restoreScope?.let { Text("恢复范围：$it", style = MaterialTheme.typography.bodySmall) }
                item.item.sourceAccount?.let { Text("来源账号：$it", style = MaterialTheme.typography.bodySmall) }
                item.item.recycledAt?.let { Text("回收时间：$it", style = MaterialTheme.typography.bodySmall) }
                if (item.item.affectedCount > 1) {
                    Text("关联项目：${item.item.affectedCount}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
