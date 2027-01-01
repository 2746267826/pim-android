@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.pim.app.notes

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Divider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

import com.pim.core.contract.NativeNoteBulkItem
import com.pim.core.contract.NativeNoteBulkPreviewStatus
import com.pim.core.contract.NativeNoteBulkReceiptStatus
import com.pim.core.contract.NativeNoteBulkResultStatus
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NativeNoteFolderDto
import com.pim.core.contract.NativeNoteTagDto
import com.pim.core.contract.NativeNoteTagSummaryDto
import com.pim.core.contract.UnifiedRecycleBinItemDto

data class NoteOrganizationActions(
    val refresh: () -> Unit = {},
    val refreshFavorites: () -> Unit = {},
    val setMarkers: (String, Boolean?, Boolean?) -> Unit = { _, _, _ -> },
    val openFolder: (String?) -> Unit = {},
    val setIncludeDescendants: (Boolean) -> Unit = {},
    val createFolder: (String, String?) -> Unit = { _, _ -> },
    val renameFolder: (String, String) -> Unit = { _, _ -> },
    val moveFolder: (String, String?) -> Unit = { _, _ -> },
    val previewDeleteFolder: (String) -> Unit = {},
    val deleteFolder: (String, String?) -> Unit = { _, _ -> },
    val openNote: (NativeNoteDirectoryItemDto) -> Unit = {},
    val moveNote: (String, String?) -> Unit = { _, _ -> },
    val saveTags: (String, List<String>) -> Unit = { _, _ -> },
    val refreshTags: () -> Unit = {},
    val browseTag: (String) -> Unit = {},
    val renameTag: (NativeNoteTagDto, String) -> Unit = { _, _ -> },
    val deleteTag: (String) -> Unit = {},
    val refreshRecycleBin: () -> Unit = {},
    val previewRestoreRecycleItem: (UnifiedRecycleBinItemDto) -> Unit = {},
    val restoreRecycleItem: (UnifiedRecycleBinItemDto) -> Unit = {},
    val purgeRecycleItems: (List<UnifiedRecycleBinItemDto>) -> Unit = {},
    val recycleNote: (String) -> Unit = {},
    val enterBulkSelection: () -> Unit = {},
    val exitBulkSelection: () -> Unit = {},
    val toggleBulkSelection: (String, String) -> Unit = { _, _ -> },
    val addBulkScope: (String) -> Unit = {},
    val previewBulk: (String, String?) -> Unit = { _, _ -> },
    val executeBulk: () -> Unit = {},
    val refreshBulkReceipt: () -> Unit = {},
    val retryFailedBulk: () -> Unit = {},
    val renameBulkFolder: (String, String) -> Unit = { _, _ -> },
    val setDirectorySort: (String) -> Unit = {},
    val setFavoritesSort: (String) -> Unit = {},
    val setTagSort: (String) -> Unit = {},
)

@Composable
internal fun NoteOrganizationPanel(
    state: NoteOrganizationState,
    busy: Boolean,
    actions: NoteOrganizationActions,
    activeRecordingNoteId: String? = null,
    bulk: NoteBulkState = NoteBulkState(),
    offline: Boolean = false,
    onBulkDialogOpenChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showFolderCreate by rememberSaveable { mutableStateOf(false) }
    var showTags by rememberSaveable { mutableStateOf(false) }
    var showRecycleBin by rememberSaveable { mutableStateOf(false) }
    var directoryExpanded by rememberSaveable { mutableStateOf(false) }
    var showingFavorites by rememberSaveable { mutableStateOf(false) }
    var folderForAction by rememberSaveable { mutableStateOf<String?>(null) }
    var noteForMove by rememberSaveable { mutableStateOf<String?>(null) }
    var noteForTags by rememberSaveable { mutableStateOf<String?>(null) }
    var folderForDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var noteForRecycle by rememberSaveable { mutableStateOf<String?>(null) }
    var tagForAction by remember { mutableStateOf<NativeNoteTagDto?>(null) }
    var tagForDelete by remember { mutableStateOf<NativeNoteTagDto?>(null) }
    var tagMerge by remember { mutableStateOf<TagMergeCandidate?>(null) }
    val organizationBusy = busy || state.operation != null || bulk.loading
    val bulkAttemptPending = hasUnresolvedBulkAttempt(bulk) ||
        bulk.receipt?.status == NativeNoteBulkReceiptStatus.PROCESSING
    val bulkSelectionEnabled = !offline && !organizationBusy && !bulkAttemptPending

    OutlinedCard(modifier = modifier.fillMaxWidth().testTag("note-organization-panel")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("笔记目录", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = {
                        if (!directoryExpanded && !offline && !state.loaded && !state.loading) actions.refresh()
                        directoryExpanded = !directoryExpanded
                    },
                    enabled = !organizationBusy,
                    modifier = Modifier.testTag("note-organization-toggle"),
                ) {
                    Text(if (directoryExpanded) "收起" else "展开")
                }
                TextButton(onClick = { showTags = true; if (!offline) actions.refreshTags() }, enabled = !organizationBusy, modifier = Modifier.testTag("note-tags-open")) {
                    Text("标签")
                }
                TextButton(
                    onClick = {
                        val openingFavorites = !showingFavorites
                        showingFavorites = openingFavorites
                        if (openingFavorites && !offline && !state.favoritesLoaded && !state.favoritesLoading) actions.refreshFavorites()
                    },
                    enabled = !organizationBusy,
                    modifier = Modifier.testTag("note-favorites-open"),
                ) { Text(if (showingFavorites) "返回目录" else "收藏") }
                TextButton(onClick = { showRecycleBin = true; if (!offline) actions.refreshRecycleBin() }, enabled = !organizationBusy, modifier = Modifier.testTag("note-recycle-bin-open")) {
                    Text("回收站")
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (bulk.selectionMode) {
                    Text("已选 " + bulk.selection.size + " 项", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    TextButton(onClick = { actions.addBulkScope(currentOrganizationBulkScope(showingFavorites)); onBulkDialogOpenChange(true) }, enabled = bulkSelectionEnabled) { Text("全选当前范围") }
                    val bulkResultAvailable = bulk.receipt != null || hasUnresolvedBulkAttempt(bulk)
                    TextButton(
                        onClick = { onBulkDialogOpenChange(true) },
                        enabled = bulk.selection.isNotEmpty() || bulkResultAvailable,
                        modifier = Modifier.testTag("note-bulk-list"),
                    ) { Text(if (bulk.selection.isEmpty() && bulkResultAvailable) "批量结果" else "清单") }
                    TextButton(onClick = actions.exitBulkSelection, enabled = bulkSelectionEnabled) { Text("取消") }
                } else {
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = actions.enterBulkSelection, enabled = !offline && !organizationBusy, modifier = Modifier.testTag("note-bulk-enter")) { Text("多选管理") }
                }
            }
            if (showingFavorites) {
                OrganizationSortRow(state.favoritesSort, actions.setFavoritesSort, !organizationBusy && !offline)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("全部收藏", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = actions.refreshFavorites,
                        enabled = !organizationBusy && !offline && !state.favoritesLoading,
                        modifier = Modifier.testTag("note-favorites-refresh"),
                    ) { Text(if (state.favoritesLoading) "正在刷新" else "刷新") }
                }
                state.favoritesFailure?.let { failure ->
                    Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = actions.refreshFavorites, enabled = !organizationBusy && !offline, modifier = Modifier.testTag("note-favorites-retry")) { Text("重试") }
                }
                if (!state.favoritesLoaded && (state.favoritesLoading || offline)) {
                    Text(if (offline) "离线时无法读取收藏，联网后可重试" else "正在读取收藏…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (state.favoritesLoaded && state.favoritesItems.isEmpty()) {
                    Text("还没有收藏笔记", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("note-favorites-empty"))
                } else {
                    state.favoritesItems.forEach { item ->
                        OrganizationNoteRow(
                            item = item,
                            enabled = !organizationBusy,
                            actionsEnabled = !organizationBusy && !offline,
                            onOpen = { actions.openNote(item) },
                            onMove = { noteForMove = item.noteId },
                            onTags = { noteForTags = item.noteId },
                            onRecycle = { noteForRecycle = item.noteId },
                            onTogglePinned = { actions.setMarkers(item.noteId, !item.isPinned.orFalse(), null) },
                            onToggleFavorite = { actions.setMarkers(item.noteId, null, false) },
                            selectionMode = bulk.selectionMode,
                            selected = bulk.selection.any { it.kind == "note" && it.id == item.noteId },
                            selectionEnabled = bulkSelectionEnabled,
                            onToggleSelection = { actions.toggleBulkSelection("note", item.noteId) },
                        )
                    }
                }
            } else if (directoryExpanded) {
                if (state.path.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { actions.openFolder(null) }, enabled = !organizationBusy && !offline, modifier = Modifier.testTag("note-folder-root")) { Text("根目录") }
                        state.path.forEachIndexed { index, segment ->
                            Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(
                                onClick = { actions.openFolder(segment.folderId) },
                                enabled = !organizationBusy && !offline && index != state.path.lastIndex,
                                modifier = Modifier.testTag("note-folder-breadcrumb-" + segment.folderId),
                            ) { Text(segment.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                } else {
                    Text("根目录", style = MaterialTheme.typography.bodyMedium)
                }
                if (state.folderId == null) {
                    Text("根目录只显示直属文件夹和笔记", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = state.includeDescendants,
                            onCheckedChange = { checked -> if (!organizationBusy && !offline) actions.setIncludeDescendants(checked) },
                            enabled = !organizationBusy && !offline,
                            modifier = Modifier.testTag("note-folder-descendants"),
                        )
                        Text("包含子文件夹中的笔记", style = MaterialTheme.typography.bodySmall)
                    }
                }
                OrganizationSortRow(state.directorySort, actions.setDirectorySort, !organizationBusy && !offline)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showFolderCreate = true }, enabled = !organizationBusy && !offline, modifier = Modifier.testTag("note-folder-create")) { Text("新建文件夹") }
                    TextButton(onClick = actions.refresh, enabled = !organizationBusy && !offline && !state.loading, modifier = Modifier.testTag("note-organization-refresh")) {
                        Text(if (state.loading) "正在刷新" else "刷新")
                    }
                }
                state.failure?.let { failure ->
                    Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = actions.refresh, enabled = !organizationBusy && !offline, modifier = Modifier.testTag("note-organization-retry")) { Text("重试") }
                }
                state.operationFailure?.let { failure -> Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (state.operation != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(state.operation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!state.loaded && state.failure == null) {
                    Text(if (offline) "离线时无法读取目录，联网后可重试" else "正在读取服务器目录…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (state.loaded) {
                    state.folders.filter { it.parentFolderId == state.folderId }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }).forEach { folder ->
                        FolderOrganizationRow(
                            folder = folder,
                            enabled = !organizationBusy,
                            actionsEnabled = !organizationBusy && !offline,
                            navigationEnabled = !organizationBusy && !offline,
                            onOpen = { actions.openFolder(folder.folderId) },
                            onRename = { folderForAction = folder.folderId },
                            onDelete = { folderForDelete = folder.folderId; actions.previewDeleteFolder(folder.folderId) },
                            onMove = { folderForAction = folder.folderId },
                            selectionMode = bulk.selectionMode,
                            selected = bulk.selection.any { it.kind == "folder" && it.id == folder.folderId },
                            selectionEnabled = bulkSelectionEnabled,
                            onToggleSelection = { actions.toggleBulkSelection("folder", folder.folderId) },
                        )
                    }
                    state.items.forEach { item ->
                        OrganizationNoteRow(
                            item = item,
                            enabled = !organizationBusy,
                            actionsEnabled = !organizationBusy && !offline,
                            onOpen = { actions.openNote(item) },
                            onMove = { noteForMove = item.noteId },
                            onTags = { noteForTags = item.noteId },
                            onRecycle = { noteForRecycle = item.noteId },
                            onTogglePinned = { actions.setMarkers(item.noteId, !item.isPinned.orFalse(), null) },
                            onToggleFavorite = { actions.setMarkers(item.noteId, null, !item.isFavorite.orFalse()) },
                            selectionMode = bulk.selectionMode,
                            selected = bulk.selection.any { it.kind == "note" && it.id == item.noteId },
                            selectionEnabled = bulkSelectionEnabled,
                            onToggleSelection = { actions.toggleBulkSelection("note", item.noteId) },
                        )
                    }
                    if (state.folders.none { it.parentFolderId == state.folderId } && state.items.isEmpty()) {
                        Text(if (state.folderId == null) "根目录为空" else "此文件夹为空", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("note-organization-empty"))
                    }
                }
            }
        }
    }

    if (showFolderCreate) OrganizationTextDialog("新建文件夹", "创建", onDismiss = { showFolderCreate = false }, onConfirm = { name -> showFolderCreate = false; actions.createFolder(name, state.folderId) }, enabled = !offline && !organizationBusy)
    folderForAction?.let { folderId ->
        state.folders.firstOrNull { it.folderId == folderId }?.let { folder ->
            FolderActionDialog(folder, state.folders, enabled = !offline && !organizationBusy, onDismiss = { folderForAction = null }, onRename = { name -> folderForAction = null; actions.renameFolder(folder.folderId, name) }, onMove = { parent -> folderForAction = null; actions.moveFolder(folder.folderId, parent) })
        }
    }
    folderForDelete?.let { folderId ->
        state.folders.firstOrNull { it.folderId == folderId }?.let { folder ->
            val preview = state.folderDeletePreview?.takeIf { it.folderId == folderId }
            AlertDialog(
                onDismissRequest = { folderForDelete = null },
                title = { Text("回收文件夹") },
                text = {
                    Text(when {
                        state.folderDeletePreviewLoading -> "正在读取“" + folder.name + "”包含的文件夹和笔记数量…"
                        state.operationFailure != null && preview != null -> "回收结果尚未确认，可重试。" + state.operationFailure
                        preview != null -> "“" + folder.name + "”及其 " + preview.folderCount + " 个文件夹和 " + preview.noteCount + " 篇笔记会进入回收站，材料仍可恢复。"
                        state.operationFailure != null -> "无法读取删除范围，请关闭后重试。"
                        offline -> "联网后可读取回收范围"
                        else -> "正在读取删除范围…"
                    })
                },
                confirmButton = {
                    TextButton(
                        onClick = { actions.deleteFolder(folder.folderId, preview?.previewToken) },
                        enabled = preview != null && !organizationBusy && !offline && !state.folderDeletePreviewLoading,
                    ) { Text("回收") }
                },
                dismissButton = { TextButton(onClick = { folderForDelete = null }) { Text("取消") } },
            )
        }
    }
    noteForMove?.let { noteId ->
        FolderPickerDialog(
            title = "移动笔记",
            folders = state.folders,
            currentFolderId = organizationItems(state).firstOrNull { it.noteId == noteId }?.folderId,
            onDismiss = { noteForMove = null },
            onSelected = { folderId -> noteForMove = null; actions.moveNote(noteId, folderId) },
            enabled = !organizationBusy && !offline,
        )
    }
    noteForTags?.let { noteId ->
        organizationItems(state).firstOrNull { it.noteId == noteId }?.let { item ->
            TagEditorDialog(noteId, item.tags.orEmpty(), state.tags, enabled = !organizationBusy && !offline, onDismiss = { noteForTags = null }, onSave = { names -> noteForTags = null; actions.saveTags(noteId, names) })
        }
    }
    if (showTags) TagBrowserDialog(
        tags = state.tags,
        selectedTagId = state.selectedTagId,
        tagItems = state.tagItems,
        sort = state.tagSort,
        onSort = actions.setTagSort,
        selectionMode = bulk.selectionMode,
        selection = bulk.selection,
        offline = offline,
        selectionEnabled = bulkSelectionEnabled,
        onToggleSelection = { actions.toggleBulkSelection("note", it) },
        onAddScope = { actions.addBulkScope("tag"); onBulkDialogOpenChange(true) },
        onDismiss = { showTags = false },
        onRefresh = actions.refreshTags,
        onBrowse = actions.browseTag,
        onOpenNote = { id -> state.tagItems.firstOrNull { it.noteId == id }?.let(actions.openNote) },
        onRename = { tagForAction = it },
        onDelete = { tagForDelete = it },
    )
    tagForAction?.let { tag ->
        OrganizationTextDialog(
            "重命名标签", "继续", onDismiss = { tagForAction = null },
            enabled = !organizationBusy && !offline,
            onConfirm = { name ->
                tagForAction = null
                val target = state.tags.firstOrNull { it.tagId != tag.tagId && it.name.equals(name, ignoreCase = true) }
                if (target == null) actions.renameTag(tag, name) else tagMerge = TagMergeCandidate(tag, target, name)
            },
            initialValue = tag.name,
        )
    }
    tagMerge?.let { merge ->
        AlertDialog(
            onDismissRequest = { tagMerge = null },
            title = { Text("合并标签") },
            text = { Text("“" + merge.source.name + "”将并入已有标签“" + merge.target.name + "”。源标签关联 " + merge.source.noteCount + " 篇，目标标签关联 " + merge.target.noteCount + " 篇，重复笔记会自动去重。") },
            confirmButton = { TextButton(onClick = { tagMerge = null; actions.renameTag(merge.source, merge.name) }, enabled = !organizationBusy && !offline) { Text("合并并保存") } },
            dismissButton = { TextButton(onClick = { tagMerge = null }) { Text("取消") } },
        )
    }
    tagForDelete?.let { tag ->
        AlertDialog(
            onDismissRequest = { tagForDelete = null },
            title = { Text("删除标签") },
            text = { Text("删除“" + tag.name + "”会移除 " + tag.noteCount + " 篇正常笔记以及回收站笔记上的关联，标签本身会进入回收站并可恢复。") },
            confirmButton = { TextButton(onClick = { tagForDelete = null; actions.deleteTag(tag.tagId) }, enabled = !organizationBusy && !offline) { Text("删除") } },
            dismissButton = { TextButton(onClick = { tagForDelete = null }) { Text("取消") } },
        )
    }
    noteForRecycle?.let { noteId ->
        organizationItems(state).firstOrNull { it.noteId == noteId }?.let { item ->
            AlertDialog(
                onDismissRequest = { noteForRecycle = null },
                title = { Text("回收笔记") },
                text = { Text(if (activeRecordingNoteId == noteId) "“" + item.title.ifBlank { "未命名笔记" } + "”正在录音。确认后会先停止并保存录音和清单，保存成功后再提交回收。" else "“" + item.title.ifBlank { "未命名笔记" } + "”会从目录和标签结果中移出，并保留在回收站直到手动清理。") },
                confirmButton = { TextButton(onClick = { noteForRecycle = null; actions.recycleNote(noteId) }, enabled = !organizationBusy && !offline) { Text("回收") } },
                dismissButton = { TextButton(onClick = { noteForRecycle = null }) { Text("取消") } },
            )
        }
    }
    if (showRecycleBin) RecycleBinDialog(
        state = state,
        busy = organizationBusy || offline,
        offline = offline,
        onDismiss = { showRecycleBin = false },
        onRefresh = actions.refreshRecycleBin,
        onPreviewRestore = actions.previewRestoreRecycleItem,
        onRestore = actions.restoreRecycleItem,
        onPurge = actions.purgeRecycleItems,
    )
}

private data class TagMergeCandidate(val source: NativeNoteTagDto, val target: NativeNoteTagDto, val name: String)

@Composable
private fun FolderOrganizationRow(
    folder: NativeNoteFolderDto,
    enabled: Boolean,
    actionsEnabled: Boolean,
    navigationEnabled: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onMove: () -> Unit,
    selectionMode: Boolean,
    selected: Boolean,
    selectionEnabled: Boolean,
    onToggleSelection: () -> Unit,
) {
    var expanded by rememberSaveable(folder.folderId) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).combinedClickable(
            enabled = enabled,
            onClick = { if (selectionMode) { if (selectionEnabled) onToggleSelection() } else if (navigationEnabled) onOpen() },
            onLongClick = {
                if (selectionMode) {
                    if (selectionEnabled) onToggleSelection()
                } else if (selectionEnabled) {
                    onToggleSelection()
                } else {
                    expanded = true
                }
            },
        ).testTag("note-folder-" + folder.folderId),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectionMode) Checkbox(
            checked = selected,
            enabled = selectionEnabled,
            onCheckedChange = { onToggleSelection() },
            modifier = Modifier.testTag("note-folder-selection-" + folder.folderId),
        )
        Text("文件夹  " + folder.name, modifier = Modifier.weight(1f).padding(start = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = { expanded = true }, enabled = enabled) { Text("更多") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("重命名") }, enabled = actionsEnabled, onClick = { expanded = false; onRename() })
            DropdownMenuItem(text = { Text("移动") }, enabled = actionsEnabled, onClick = { expanded = false; onMove() })
            DropdownMenuItem(text = { Text("回收") }, enabled = actionsEnabled, onClick = { expanded = false; onDelete() })
            DropdownMenuItem(text = { Text(if (selected) "从批量选择移除" else "加入批量选择") }, enabled = selectionEnabled, onClick = { expanded = false; onToggleSelection() })
        }
    }
}

@Composable
private fun OrganizationNoteRow(
    item: NativeNoteDirectoryItemDto,
    enabled: Boolean,
    actionsEnabled: Boolean,
    onOpen: () -> Unit,
    onMove: () -> Unit,
    onTags: () -> Unit,
    onRecycle: () -> Unit,
    onTogglePinned: () -> Unit,
    onToggleFavorite: () -> Unit,
    selectionMode: Boolean,
    selected: Boolean,
    selectionEnabled: Boolean,
    onToggleSelection: () -> Unit,
) {
    var expanded by rememberSaveable(item.noteId) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).combinedClickable(
            enabled = enabled,
            onClick = { if (selectionMode) { if (selectionEnabled) onToggleSelection() } else onOpen() },
            onLongClick = {
                if (selectionMode) {
                    if (selectionEnabled) onToggleSelection()
                } else if (selectionEnabled) {
                    onToggleSelection()
                } else {
                    expanded = true
                }
            },
        ).testTag("note-organization-item-" + item.noteId),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectionMode) Checkbox(
            checked = selected,
            enabled = selectionEnabled,
            onCheckedChange = { onToggleSelection() },
            modifier = Modifier.testTag("note-item-selection-" + item.noteId),
        )
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 6.dp, bottom = 6.dp)) {
            Text(item.title.ifBlank { "未命名笔记" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val markers = listOfNotNull(
                if (item.isPinned == true) "置顶" else null,
                if (item.isFavorite == true) "收藏" else null,
            )
            if (markers.isNotEmpty()) Text(markers.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            val path = item.folderPath.joinToString(" / ") { it.name }
            if (path.isNotBlank()) Text(path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (item.tags.orEmpty().isNotEmpty()) Text(item.tags.orEmpty().joinToString(" · ") { it.name }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        TextButton(onClick = onTags, enabled = actionsEnabled) { Text("标签") }
        TextButton(onClick = onMove, enabled = actionsEnabled) { Text("移动") }
        Box {
            TextButton(onClick = { expanded = true }, enabled = enabled) { Text("更多") }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("编辑标签") }, enabled = actionsEnabled, onClick = { expanded = false; onTags() })
                DropdownMenuItem(text = { Text(if (item.isPinned == true) "取消置顶" else "置顶") }, enabled = actionsEnabled, onClick = { expanded = false; onTogglePinned() })
                DropdownMenuItem(text = { Text(if (item.isFavorite == true) "取消收藏" else "收藏") }, enabled = actionsEnabled, onClick = { expanded = false; onToggleFavorite() })
                DropdownMenuItem(text = { Text("移动到文件夹") }, enabled = actionsEnabled, onClick = { expanded = false; onMove() })
                DropdownMenuItem(text = { Text("回收笔记") }, enabled = actionsEnabled, onClick = { expanded = false; onRecycle() })
                DropdownMenuItem(text = { Text(if (selected) "从批量选择移除" else "加入批量选择") }, enabled = selectionEnabled, onClick = { expanded = false; onToggleSelection() })
            }
        }
    }
}

private fun Boolean?.orFalse(): Boolean = this == true

internal fun currentOrganizationBulkScope(showingFavorites: Boolean): String =
    if (showingFavorites) "favorites" else "directory"

private fun organizationItems(state: NoteOrganizationState): List<NativeNoteDirectoryItemDto> =
    (state.items + state.favoritesItems + state.tagItems).distinctBy { it.noteId }

@Composable
internal fun NoteBulkDialog(
    state: NoteBulkState,
    folders: List<NativeNoteFolderDto>,
    busy: Boolean,
    folderLoadFailure: String? = null,
    onDismiss: () -> Unit,
    onPreview: (String, String?) -> Unit,
    onExecute: () -> Unit,
    onRefreshReceipt: () -> Unit,
    onRetryFailed: () -> Unit,
    onRenameFolder: (String, String) -> Unit,
    onRemove: (NativeNoteBulkItem) -> Unit,
) {
    var targetPicker by rememberSaveable { mutableStateOf(false) }
    var renameFolderId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameFolderInitialName by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批量移动与回收") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.failure?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                folderLoadFailure?.let {
                    Text("文件夹列表读取失败，移动目标暂时只显示根目录：" + it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                val preview = state.preview
                if (preview != null) {
                    Text("影响 " + preview.folderCount + " 个文件夹、" + preview.noteCount + " 篇笔记", style = MaterialTheme.typography.titleSmall)
                    if (state.action == "move") {
                        val targetPath = preview.targetPath.joinToString(" / ") { it.name }.ifBlank { "根目录" }
                        Text("目标：" + targetPath)
                    }
                    LazyColumn(Modifier.heightIn(max = 340.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(preview.items, key = { it.kind + ":" + it.id }) { item ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text((if (item.kind == "folder") "文件夹 · " else "笔记 · ") + item.name, style = MaterialTheme.typography.bodyMedium)
                                val sourcePath = item.path.joinToString(" / ") { it.name }.ifBlank { "根目录" }
                                Text("当前位置：" + sourcePath)
                                item.newName?.takeIf { it != item.name }?.let {
                                    Text("移动后名称：" + it, color = MaterialTheme.colorScheme.primary)
                                }
                                Text("包含 " + item.folderCount + " 个文件夹、" + item.noteCount + " 篇笔记 · " + bulkPreviewStatus(item.status.name), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                item.message?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                                if (item.kind == "folder" && item.status == NativeNoteBulkPreviewStatus.RENAME) {
                                    TextButton(
                                        onClick = {
                                            renameFolderId = item.id
                                            renameFolderInitialName = item.newName ?: item.name
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.testTag("note-bulk-rename-${item.id}"),
                                    ) { Text("调整移入名称") }
                                }
                                item.members.forEach { member ->
                                    val path = member.path.joinToString(" / ") { it.name }
                                    Text((if (member.kind == "folder") "文件夹 · " else "笔记 · ") + if (path.isBlank()) member.name else path + " / " + member.name, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                } else {
                    Text("已选 " + state.selection.size + " 项。文件夹会按服务器最新子树复核。")
                    LazyColumn(Modifier.heightIn(max = 280.dp)) {
                        items(state.selection, key = { it.kind + ":" + it.id }) { item ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text((if (item.kind == "folder") "文件夹 · " else "笔记 · ") + item.id, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                TextButton(onClick = { onRemove(item) }, enabled = !busy) { Text("移除") }
                            }
                        }
                    }
                }
                state.receipt?.let { receipt ->
                    Text("操作结果 · " + bulkReceiptStatus(receipt.status), style = MaterialTheme.typography.titleSmall)
                    receipt.items.forEach { item ->
                        val status = when (item.status) {
                            NativeNoteBulkResultStatus.SUCCEEDED -> "已完成"
                            NativeNoteBulkResultStatus.UNCHANGED -> "原地未变"
                            NativeNoteBulkResultStatus.FAILED -> "失败"
                            NativeNoteBulkResultStatus.PROCESSING -> "处理中"
                        }
                        Text((if (item.kind == "folder") "文件夹 " else "笔记 ") + item.id + " · " + status + (item.message?.let { " · " + it } ?: ""), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Row {
                if (hasUnresolvedBulkAttempt(state)) {
                    TextButton(onClick = onRefreshReceipt, enabled = !busy, modifier = Modifier.testTag("note-bulk-reconcile")) { Text("查询原回执") }
                } else if (state.receipt?.status == NativeNoteBulkReceiptStatus.PROCESSING) {
                    TextButton(onClick = onRefreshReceipt, enabled = !busy, modifier = Modifier.testTag("note-bulk-reconcile")) { Text("查询原回执") }
                } else if (state.preview == null || state.action == "selection") {
                    TextButton(onClick = { onPreview("selection", null) }, enabled = !busy && state.selection.isNotEmpty()) { Text("复核清单") }
                    TextButton(onClick = { targetPicker = true }, enabled = !busy && state.selection.isNotEmpty()) { Text("移动…") }
                    TextButton(onClick = { onPreview("recycle", null) }, enabled = !busy && state.selection.isNotEmpty()) { Text("回收预览") }
                } else if (state.receipt?.status == NativeNoteBulkReceiptStatus.COMPLETED && state.receipt.items.any { it.status == NativeNoteBulkResultStatus.FAILED }) {
                    TextButton(onClick = onRetryFailed, enabled = !busy) { Text("复核失败项并重试") }
                } else if (state.receipt?.status == NativeNoteBulkReceiptStatus.COMPLETED) {
                    TextButton(onClick = onDismiss, enabled = !busy) { Text("完成") }
                } else if (state.receipt?.status == NativeNoteBulkReceiptStatus.STALE || state.receipt?.status == NativeNoteBulkReceiptStatus.CLOSED) {
                    TextButton(onClick = { onPreview(state.action ?: "recycle", state.targetFolderId) }, enabled = !busy) { Text("重新复核") }
                } else {
                    TextButton(
                        onClick = onExecute,
                        enabled = !busy && state.preview?.canSubmit == true && state.action in setOf("move", "recycle") && state.receipt == null,
                        modifier = Modifier.testTag("note-bulk-execute"),
                    ) { Text(if (state.action == "move") "确认并移动" else "确认并回收") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
    if (targetPicker) {
        val selectedFolders = state.selection.filter { it.kind == "folder" }.map { it.id }.toSet()
        FolderPickerDialog(
            title = "选择移动目标",
            folders = folders,
            currentFolderId = null,
            onDismiss = { targetPicker = false },
            onSelected = { folderId -> targetPicker = false; onPreview("move", folderId) },
            excludedFolderIds = selectedFolders,
            enabled = !busy,
        )
    }
    renameFolderId?.let { folderId ->
        OrganizationTextDialog(
            title = "调整移入后的文件夹名称",
            confirmLabel = "重新预览",
            onDismiss = { renameFolderId = null },
            onConfirm = { name ->
                renameFolderId = null
                onRenameFolder(folderId, name)
            },
            initialValue = renameFolderInitialName,
            enabled = !busy,
        )
    }
}

private fun bulkPreviewStatus(value: String): String = when (value) {
    "READY" -> "可提交"
    "UNCHANGED" -> "位置不变"
    "RENAME" -> "移动时需要改名"
    "UNAVAILABLE" -> "项目已不可用"
    "RECORDING" -> "录音中，禁止回收"
    else -> value
}

private fun bulkReceiptStatus(status: NativeNoteBulkReceiptStatus): String = when (status) {
    NativeNoteBulkReceiptStatus.COMPLETED -> "已完成"
    NativeNoteBulkReceiptStatus.PROCESSING -> "处理中"
    NativeNoteBulkReceiptStatus.STALE -> "范围已变化"
    NativeNoteBulkReceiptStatus.CLOSED -> "已安全关闭，可重新尝试"
}

@Composable
private fun OrganizationSortRow(sort: String, onSort: (String) -> Unit, enabled: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("排序", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = { onSort("recent-edited") }, enabled = enabled, modifier = Modifier.testTag("organization-sort-edited")) {
            Text(if (sort == "recent-edited") "最近编辑 ✓" else "最近编辑")
        }
        TextButton(onClick = { onSort("recent-created") }, enabled = enabled, modifier = Modifier.testTag("organization-sort-created")) {
            Text(if (sort == "recent-created") "最近创建 ✓" else "最近创建")
        }
    }
}

@Composable
private fun OrganizationTextDialog(
    title: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    initialValue: String = "",
    enabled: Boolean = true,
) {
    var value by rememberSaveable(title, initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value, { value = it }, enabled = enabled, singleLine = true, label = { Text("名称") }, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { if (value.trim().isNotEmpty()) onConfirm(value.trim()) }, enabled = enabled) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun FolderActionDialog(
    folder: NativeNoteFolderDto,
    folders: List<NativeNoteFolderDto>,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    onMove: (String?) -> Unit,
) {
    var rename by rememberSaveable(folder.folderId) { mutableStateOf(false) }
    var move by rememberSaveable(folder.folderId) { mutableStateOf(false) }
    when {
        rename -> OrganizationTextDialog("重命名文件夹", "保存", onDismiss, onRename, folder.name, enabled)
        move -> FolderPickerDialog("移动文件夹", folders, folder.parentFolderId, onDismiss, onMove, folder.folderId, enabled = enabled)
        else -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(folder.name) },
            text = { Text("选择要执行的目录操作。") },
            confirmButton = { TextButton(onClick = { move = true }, enabled = enabled) { Text("移动") } },
            dismissButton = { Row { TextButton(onClick = { rename = true }, enabled = enabled) { Text("重命名") }; TextButton(onClick = onDismiss) { Text("关闭") } } },
        )
    }
}

@Composable
private fun FolderPickerDialog(
    title: String,
    folders: List<NativeNoteFolderDto>,
    currentFolderId: String?,
    onDismiss: () -> Unit,
    onSelected: (String?) -> Unit,
    excludedFolderId: String? = null,
    excludedFolderIds: Set<String> = emptySet(),
    enabled: Boolean = true,
) {
    val options = folders.filter { folder ->
        folder.folderId != excludedFolderId &&
            !isFolderDescendant(folder.folderId, excludedFolderId, folders) &&
            folder.folderId !in excludedFolderIds &&
            excludedFolderIds.none { root -> isFolderDescendant(folder.folderId, root, folders) }
    }
    var browsingFolderId by rememberSaveable(title, currentFolderId) {
        mutableStateOf(currentFolderId?.takeIf { id -> options.any { it.folderId == id } })
    }
    val currentPath = folderPath(browsingFolderId, options)
    val childFolders = options.filter { it.parentFolderId == browsingFolderId }
    val parentFolderId = currentPath.getOrNull(currentPath.lastIndex - 1)?.folderId
    val pathLabel = (listOf("根目录") + currentPath.map { it.name }).joinToString(" / ")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(pathLabel, modifier = Modifier.testTag("note-folder-picker-path"))
                Row {
                    TextButton(
                        onClick = { browsingFolderId = null },
                        enabled = enabled && browsingFolderId != null,
                        modifier = Modifier.testTag("note-folder-picker-root"),
                    ) { Text("返回根目录") }
                    if (browsingFolderId != null) {
                        TextButton(
                            onClick = { browsingFolderId = parentFolderId },
                            enabled = enabled,
                            modifier = Modifier.testTag("note-folder-picker-parent"),
                        ) { Text("上一级") }
                    }
                }
                LazyColumn(Modifier.heightIn(max = 280.dp)) {
                    if (childFolders.isEmpty()) {
                        item { Text("此目录下没有子文件夹") }
                    }
                    items(childFolders, key = { it.folderId }) { folder ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { browsingFolderId = folder.folderId },
                                enabled = enabled,
                                modifier = Modifier.weight(1f).testTag("note-folder-picker-open-${folder.folderId}"),
                            ) { Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            TextButton(
                                onClick = { onSelected(folder.folderId) },
                                enabled = enabled,
                                modifier = Modifier.testTag("note-folder-picker-select-${folder.folderId}"),
                            ) { Text("选择") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSelected(browsingFolderId) },
                enabled = enabled,
                modifier = Modifier.testTag("note-folder-picker-select-current"),
            ) { Text(if (browsingFolderId == null) "选择根目录" else "选择此文件夹") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun folderPath(folderId: String?, folders: List<NativeNoteFolderDto>): List<NativeNoteFolderDto> {
    val foldersById = folders.associateBy { it.folderId }
    val path = mutableListOf<NativeNoteFolderDto>()
    val visited = mutableSetOf<String>()
    var currentFolderId = folderId
    while (currentFolderId != null && visited.add(currentFolderId)) {
        val folder = foldersById[currentFolderId] ?: break
        path += folder
        currentFolderId = folder.parentFolderId
    }
    return path.asReversed()
}

private fun isFolderDescendant(folderId: String, ancestorId: String?, folders: List<NativeNoteFolderDto>): Boolean {
    if (ancestorId == null) return false
    var current = folders.firstOrNull { it.folderId == folderId }?.parentFolderId
    val visited = mutableSetOf<String>()
    while (current != null && visited.add(current)) {
        if (current == ancestorId) return true
        current = folders.firstOrNull { it.folderId == current }?.parentFolderId
    }
    return false
}

@Composable
private fun TagEditorDialog(
    noteId: String,
    currentTags: List<NativeNoteTagSummaryDto>,
    tags: List<NativeNoteTagDto>,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    var selected by remember(noteId) { mutableStateOf(currentTags.map { it.name }.toSet()) }
    var newTag by rememberSaveable(noteId) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑标签") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LazyColumn { items(tags, key = { it.tagId }) { tag ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = selected.any { it.equals(tag.name, ignoreCase = true) }, enabled = enabled, onCheckedChange = { checked -> selected = if (checked) selected + tag.name else selected.filterNot { it.equals(tag.name, ignoreCase = true) }.toSet() })
                        Text(tag.name)
                    }
                } }
                OutlinedTextField(newTag, { newTag = it }, enabled = enabled, singleLine = true, label = { Text("添加标签") }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { onSave((selected + newTag.split(',').map(String::trim).filter(String::isNotEmpty)).toList()) }, enabled = enabled) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun TagBrowserDialog(
    tags: List<NativeNoteTagDto>,
    selectedTagId: String?,
    tagItems: List<NativeNoteDirectoryItemDto>,
    sort: String,
    onSort: (String) -> Unit,
    selectionMode: Boolean,
    selection: List<NativeNoteBulkItem>,
    offline: Boolean,
    selectionEnabled: Boolean,
    onToggleSelection: (String) -> Unit,
    onAddScope: () -> Unit,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onBrowse: (String) -> Unit,
    onOpenNote: (String) -> Unit,
    onRename: (NativeNoteTagDto) -> Unit,
    onDelete: (NativeNoteTagDto) -> Unit,
) {
    var expandedTag by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("标签浏览") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("按标签查看正常笔记", modifier = Modifier.weight(1f)); TextButton(onClick = onRefresh, enabled = !offline) { Text("刷新") } }
                LazyColumn { items(tags, key = { it.tagId }) { tag ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { onBrowse(tag.tagId) }, enabled = !offline, modifier = Modifier.weight(1f)) { Text(tag.name + "（" + tag.noteCount + "）", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        TextButton(onClick = { expandedTag = if (expandedTag == tag.tagId) null else tag.tagId }, enabled = !offline) { Text("管理") }
                        if (expandedTag == tag.tagId) { TextButton(onClick = { expandedTag = null; onRename(tag) }, enabled = !offline) { Text("改名") }; TextButton(onClick = { expandedTag = null; onDelete(tag) }, enabled = !offline) { Text("删除") } }
                    }
                } }
                if (selectedTagId != null) {
                    Divider()
                    OrganizationSortRow(sort, onSort, !offline)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("当前标签笔记", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        if (selectionMode) TextButton(onClick = onAddScope, enabled = selectionEnabled) { Text("全选此标签") }
                    }
                    tagItems.forEach { item ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (selectionMode) Checkbox(
                                checked = selection.any { it.kind == "note" && it.id == item.noteId },
                                enabled = selectionEnabled,
                                onCheckedChange = { onToggleSelection(item.noteId) },
                            )
                            Column(Modifier.weight(1f)) {
                                TextButton(onClick = { if (selectionMode) { if (selectionEnabled) onToggleSelection(item.noteId) } else onOpenNote(item.noteId) }, enabled = !selectionMode || selectionEnabled, modifier = Modifier.fillMaxWidth()) {
                                    Text(item.title.ifBlank { "未命名笔记" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                val markers = listOfNotNull(if (item.isPinned == true) "置顶" else null, if (item.isFavorite == true) "收藏" else null)
                                if (markers.isNotEmpty()) Text(markers.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                val path = item.folderPath.joinToString(" / ") { it.name }
                                if (path.isNotBlank()) Text(path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (tagItems.isEmpty()) Text("此标签暂无正常笔记", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun RecycleBinDialog(
    state: NoteOrganizationState,
    busy: Boolean,
    offline: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onPreviewRestore: (UnifiedRecycleBinItemDto) -> Unit,
    onRestore: (UnifiedRecycleBinItemDto) -> Unit,
    onPurge: (List<UnifiedRecycleBinItemDto>) -> Unit,
) {
    var selected by remember(state.recycleItems) { mutableStateOf(emptySet<String>()) }
    var restoreCandidate by remember { mutableStateOf<UnifiedRecycleBinItemDto?>(null) }
    var confirmPurge by remember { mutableStateOf(false) }
    if (restoreCandidate == null && !confirmPurge) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("笔记回收站") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("已回收项目", modifier = Modifier.weight(1f)); TextButton(onClick = onRefresh, enabled = !busy) { Text("刷新") } }
                    if (!state.recycleLoaded && state.failure == null) {
                        if (offline) {
                            Text("离线时无法读取回收站，联网后可重试", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                    state.recycleItems.forEach { item ->
                        val key = recycleItemKey(item)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = key in selected, enabled = !busy, onCheckedChange = { checked -> selected = if (checked) selected + key else selected - key })
                            Column(Modifier.weight(1f)) {
                                Text(item.title.ifBlank { "未命名项目" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(listOf(item.domain, item.type, item.source).filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(item.location ?: "原位置未提供", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (item.affectedCount > 1) Text("包含 " + item.affectedCount + " 项", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(
                                onClick = { restoreCandidate = item; onPreviewRestore(item) },
                                enabled = !busy,
                            ) { Text("恢复") }
                        }
                    }
                    if (state.recycleLoaded && state.recycleItems.isEmpty()) Text("回收站为空", style = MaterialTheme.typography.bodySmall)
                    state.failure?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(onClick = { confirmPurge = true }, enabled = selected.isNotEmpty() && !busy) { Text("永久清理所选") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        )
    }
    restoreCandidate?.let { item ->
        val preview = state.restorePreview?.takeIf { it.itemKey == recycleItemKey(item) }
        AlertDialog(
            onDismissRequest = { restoreCandidate = null },
            title = { Text("恢复回收项目") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.restorePreviewLoading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("正在读取恢复范围和冲突处理方式…")
                    } else if (preview == null) {
                        Text(state.operationFailure ?: "无法读取恢复预览，请关闭后重试。", color = MaterialTheme.colorScheme.error)
                    } else {
                        RestorePreviewContent(item, preview)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { restoreCandidate = null; onRestore(item) },
                    enabled = !busy && !state.restorePreviewLoading && preview != null,
                ) { Text("确认恢复") }
            },
            dismissButton = { TextButton(onClick = { restoreCandidate = null }) { Text("取消") } },
        )
    }
    if (confirmPurge) {
        val items = state.recycleItems.filter { recycleItemKey(it) in selected }
        AlertDialog(
            onDismissRequest = { confirmPurge = false },
            title = { Text("永久清理回收项目") },
            text = { Text("将永久清理所选 " + items.size + " 项。此操作无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = { confirmPurge = false; selected = emptySet(); if (items.isNotEmpty()) onPurge(items) },
                    enabled = items.isNotEmpty() && !busy,
                ) { Text("永久清理") }
            },
            dismissButton = { TextButton(onClick = { confirmPurge = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun RestorePreviewContent(item: UnifiedRecycleBinItemDto, preview: NoteRecycleRestorePreview) {
    when {
        preview.folder != null -> {
            val folder = preview.folder
            val targetPath = folder.targetPath.joinToString(" / ") { it.name }.ifBlank { "根目录" }
            Text("文件夹“" + item.title.ifBlank { "未命名文件夹" } + "”将恢复到" + targetPath + "。")
            Text("包含 " + folder.folderCount + " 个文件夹和 " + folder.noteCount + " 篇笔记。")
            if (folder.parentMissing) {
                Text("原上级文件夹已不存在，将恢复到根目录。", color = MaterialTheme.colorScheme.error)
            }
            if (folder.nameWillChange && folder.proposedName != null) {
                Text("目标位置已有同名文件夹，恢复后的名称为“" + folder.proposedName + "”。")
            }
        }
        preview.tag != null -> {
            val tag = preview.tag
            Text("标签“" + item.title.ifBlank { "未命名标签" } + "”将恢复，当前仍存在的笔记关联会按服务器结果去重。")
            Text("原关联 " + tag.associatedNoteCount + " 篇，当前可恢复 " + tag.remainingNoteCount + " 篇，其中 " + tag.recycledNoteCount + " 篇仍在回收范围内。")
            if (tag.requiresReuseConfirmation && tag.existingTagName != null) {
                Text("已有同名标签“" + tag.existingTagName + "”，确认后将复用该标签并补回 " + tag.additionalAssociationCount + " 个新关联。")
            } else {
                Text("恢复后将补回 " + tag.additionalAssociationCount + " 个标签关联。")
            }
        }
        else -> Text("笔记“" + item.title.ifBlank { "未命名笔记" } + "”将恢复到笔记库。")
    }
}

private fun recycleItemKey(item: UnifiedRecycleBinItemDto): String =
    item.domain + ":" + item.type + ":" + item.id
