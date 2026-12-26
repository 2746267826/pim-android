@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.pim.app.notes

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.OutlinedTextField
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
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NativeNoteFolderDto
import com.pim.core.contract.NativeNoteTagDto
import com.pim.core.contract.NativeNoteTagSummaryDto
import com.pim.core.contract.UnifiedRecycleBinItemDto

data class NoteOrganizationActions(
    val refresh: () -> Unit = {},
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
)

@Composable
internal fun NoteOrganizationPanel(
    state: NoteOrganizationState,
    busy: Boolean,
    actions: NoteOrganizationActions,
    activeRecordingNoteId: String? = null,
    modifier: Modifier = Modifier,
) {
    var showFolderCreate by rememberSaveable { mutableStateOf(false) }
    var showTags by rememberSaveable { mutableStateOf(false) }
    var showRecycleBin by rememberSaveable { mutableStateOf(false) }
    var directoryExpanded by rememberSaveable { mutableStateOf(false) }
    var folderForAction by rememberSaveable { mutableStateOf<String?>(null) }
    var noteForMove by rememberSaveable { mutableStateOf<String?>(null) }
    var noteForTags by rememberSaveable { mutableStateOf<String?>(null) }
    var folderForDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var noteForRecycle by rememberSaveable { mutableStateOf<String?>(null) }
    var tagForAction by remember { mutableStateOf<NativeNoteTagDto?>(null) }
    var tagForDelete by remember { mutableStateOf<NativeNoteTagDto?>(null) }
    var tagMerge by remember { mutableStateOf<TagMergeCandidate?>(null) }
    val organizationBusy = busy || state.operation != null

    OutlinedCard(modifier = modifier.fillMaxWidth().testTag("note-organization-panel")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("笔记目录", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = {
                        if (!directoryExpanded && !state.loaded && !state.loading) actions.refresh()
                        directoryExpanded = !directoryExpanded
                    },
                    enabled = !organizationBusy,
                    modifier = Modifier.testTag("note-organization-toggle"),
                ) {
                    Text(if (directoryExpanded) "收起" else "展开")
                }
                TextButton(onClick = { showTags = true; actions.refreshTags() }, enabled = !organizationBusy, modifier = Modifier.testTag("note-tags-open")) {
                    Text("标签")
                }
                TextButton(onClick = { showRecycleBin = true; actions.refreshRecycleBin() }, enabled = !organizationBusy, modifier = Modifier.testTag("note-recycle-bin-open")) {
                    Text("回收站")
                }
            }
            if (directoryExpanded) {
                if (state.path.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { actions.openFolder(null) }, enabled = !organizationBusy, modifier = Modifier.testTag("note-folder-root")) { Text("根目录") }
                        state.path.forEachIndexed { index, segment ->
                            Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(
                                onClick = { actions.openFolder(segment.folderId) },
                                enabled = !organizationBusy && index != state.path.lastIndex,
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
                            onCheckedChange = { checked -> if (!organizationBusy) actions.setIncludeDescendants(checked) },
                            modifier = Modifier.testTag("note-folder-descendants"),
                        )
                        Text("包含子文件夹中的笔记", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showFolderCreate = true }, enabled = !organizationBusy, modifier = Modifier.testTag("note-folder-create")) { Text("新建文件夹") }
                    TextButton(onClick = actions.refresh, enabled = !organizationBusy && !state.loading, modifier = Modifier.testTag("note-organization-refresh")) {
                        Text(if (state.loading) "正在刷新" else "刷新")
                    }
                }
                state.failure?.let { failure ->
                    Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = actions.refresh, enabled = !organizationBusy, modifier = Modifier.testTag("note-organization-retry")) { Text("重试") }
                }
                state.operationFailure?.let { failure -> Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (state.operation != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(state.operation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!state.loaded && state.failure == null) {
                    Text("正在读取服务器目录…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (state.loaded) {
                    state.folders.filter { it.parentFolderId == state.folderId }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }).forEach { folder ->
                        FolderOrganizationRow(
                            folder = folder,
                            enabled = !organizationBusy,
                            onOpen = { actions.openFolder(folder.folderId) },
                            onRename = { folderForAction = folder.folderId },
                            onDelete = { folderForDelete = folder.folderId; actions.previewDeleteFolder(folder.folderId) },
                            onMove = { folderForAction = folder.folderId },
                        )
                    }
                    state.items.forEach { item ->
                        OrganizationNoteRow(
                            item = item,
                            enabled = !organizationBusy,
                            onOpen = { actions.openNote(item) },
                            onMove = { noteForMove = item.noteId },
                            onTags = { noteForTags = item.noteId },
                            onRecycle = { noteForRecycle = item.noteId },
                        )
                    }
                    if (state.folders.none { it.parentFolderId == state.folderId } && state.items.isEmpty()) {
                        Text(if (state.folderId == null) "根目录为空" else "此文件夹为空", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("note-organization-empty"))
                    }
                }
            }
        }
    }

    if (showFolderCreate) OrganizationTextDialog("新建文件夹", "创建", onDismiss = { showFolderCreate = false }, onConfirm = { name -> showFolderCreate = false; actions.createFolder(name, state.folderId) })
    folderForAction?.let { folderId ->
        state.folders.firstOrNull { it.folderId == folderId }?.let { folder ->
            FolderActionDialog(folder, state.folders, onDismiss = { folderForAction = null }, onRename = { name -> folderForAction = null; actions.renameFolder(folder.folderId, name) }, onMove = { parent -> folderForAction = null; actions.moveFolder(folder.folderId, parent) })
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
                        else -> "正在读取删除范围…"
                    })
                },
                confirmButton = {
                    TextButton(
                        onClick = { actions.deleteFolder(folder.folderId, preview?.previewToken) },
                        enabled = preview != null && !organizationBusy && !state.folderDeletePreviewLoading,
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
            currentFolderId = state.items.firstOrNull { it.noteId == noteId }?.folderId,
            onDismiss = { noteForMove = null },
            onSelected = { folderId -> noteForMove = null; actions.moveNote(noteId, folderId) },
        )
    }
    noteForTags?.let { noteId ->
        state.items.firstOrNull { it.noteId == noteId }?.let { item ->
            TagEditorDialog(noteId, item.tags.orEmpty(), state.tags, onDismiss = { noteForTags = null }, onSave = { names -> noteForTags = null; actions.saveTags(noteId, names) })
        }
    }
    if (showTags) TagBrowserDialog(state.tags, state.selectedTagId, state.tagItems, onDismiss = { showTags = false }, onRefresh = actions.refreshTags, onBrowse = actions.browseTag, onOpenNote = { id -> state.tagItems.firstOrNull { it.noteId == id }?.let(actions.openNote) }, onRename = { tagForAction = it }, onDelete = { tagForDelete = it })
    tagForAction?.let { tag ->
        OrganizationTextDialog(
            "重命名标签", "继续", onDismiss = { tagForAction = null },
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
            confirmButton = { TextButton(onClick = { tagMerge = null; actions.renameTag(merge.source, merge.name) }) { Text("合并并保存") } },
            dismissButton = { TextButton(onClick = { tagMerge = null }) { Text("取消") } },
        )
    }
    tagForDelete?.let { tag ->
        AlertDialog(
            onDismissRequest = { tagForDelete = null },
            title = { Text("删除标签") },
            text = { Text("删除“" + tag.name + "”会移除 " + tag.noteCount + " 篇正常笔记以及回收站笔记上的关联，标签本身会进入回收站并可恢复。") },
            confirmButton = { TextButton(onClick = { tagForDelete = null; actions.deleteTag(tag.tagId) }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { tagForDelete = null }) { Text("取消") } },
        )
    }
    noteForRecycle?.let { noteId ->
        state.items.firstOrNull { it.noteId == noteId }?.let { item ->
            AlertDialog(
                onDismissRequest = { noteForRecycle = null },
                title = { Text("回收笔记") },
                text = { Text(if (activeRecordingNoteId == noteId) "“" + item.title.ifBlank { "未命名笔记" } + "”正在录音。确认后会先停止并保存录音和清单，保存成功后再提交回收。" else "“" + item.title.ifBlank { "未命名笔记" } + "”会从目录和标签结果中移出，并保留在回收站直到手动清理。") },
                confirmButton = { TextButton(onClick = { noteForRecycle = null; actions.recycleNote(noteId) }, enabled = !organizationBusy) { Text("回收") } },
                dismissButton = { TextButton(onClick = { noteForRecycle = null }) { Text("取消") } },
            )
        }
    }
    if (showRecycleBin) RecycleBinDialog(
        state = state,
        busy = organizationBusy,
        onDismiss = { showRecycleBin = false },
        onRefresh = actions.refreshRecycleBin,
        onPreviewRestore = actions.previewRestoreRecycleItem,
        onRestore = actions.restoreRecycleItem,
        onPurge = actions.purgeRecycleItems,
    )
}

private data class TagMergeCandidate(val source: NativeNoteTagDto, val target: NativeNoteTagDto, val name: String)

@Composable
private fun FolderOrganizationRow(folder: NativeNoteFolderDto, enabled: Boolean, onOpen: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit, onMove: () -> Unit) {
    var expanded by rememberSaveable(folder.folderId) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).combinedClickable(
            enabled = enabled,
            onClick = onOpen,
            onLongClick = { expanded = true },
        ).testTag("note-folder-" + folder.folderId),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("文件夹  " + folder.name, modifier = Modifier.weight(1f).padding(start = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = { expanded = true }, enabled = enabled) { Text("更多") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("重命名") }, onClick = { expanded = false; onRename() })
            DropdownMenuItem(text = { Text("移动") }, onClick = { expanded = false; onMove() })
            DropdownMenuItem(text = { Text("回收") }, onClick = { expanded = false; onDelete() })
        }
    }
}

@Composable
private fun OrganizationNoteRow(item: NativeNoteDirectoryItemDto, enabled: Boolean, onOpen: () -> Unit, onMove: () -> Unit, onTags: () -> Unit, onRecycle: () -> Unit) {
    var expanded by rememberSaveable(item.noteId) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).combinedClickable(
            enabled = enabled,
            onClick = onOpen,
            onLongClick = { expanded = true },
        ).testTag("note-organization-item-" + item.noteId),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 6.dp, bottom = 6.dp)) {
            Text(item.title.ifBlank { "未命名笔记" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val path = item.folderPath.joinToString(" / ") { it.name }
            if (path.isNotBlank()) Text(path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (item.tags.orEmpty().isNotEmpty()) Text(item.tags.orEmpty().joinToString(" · ") { it.name }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        TextButton(onClick = onTags, enabled = enabled) { Text("标签") }
        TextButton(onClick = onMove, enabled = enabled) { Text("移动") }
        Box {
            TextButton(onClick = { expanded = true }, enabled = enabled) { Text("更多") }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("编辑标签") }, enabled = enabled, onClick = { expanded = false; onTags() })
                DropdownMenuItem(text = { Text("移动到文件夹") }, enabled = enabled, onClick = { expanded = false; onMove() })
                DropdownMenuItem(text = { Text("回收笔记") }, enabled = enabled, onClick = { expanded = false; onRecycle() })
            }
        }
    }
}

@Composable
private fun OrganizationTextDialog(title: String, confirmLabel: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit, initialValue: String = "") {
    var value by rememberSaveable(title, initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value, { value = it }, singleLine = true, label = { Text("名称") }, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { if (value.trim().isNotEmpty()) onConfirm(value.trim()) }) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun FolderActionDialog(folder: NativeNoteFolderDto, folders: List<NativeNoteFolderDto>, onDismiss: () -> Unit, onRename: (String) -> Unit, onMove: (String?) -> Unit) {
    var rename by rememberSaveable(folder.folderId) { mutableStateOf(false) }
    var move by rememberSaveable(folder.folderId) { mutableStateOf(false) }
    when {
        rename -> OrganizationTextDialog("重命名文件夹", "保存", onDismiss, onRename, folder.name)
        move -> FolderPickerDialog("移动文件夹", folders, folder.parentFolderId, onDismiss, onMove, folder.folderId)
        else -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(folder.name) },
            text = { Text("选择要执行的目录操作。") },
            confirmButton = { TextButton(onClick = { move = true }) { Text("移动") } },
            dismissButton = { Row { TextButton(onClick = { rename = true }) { Text("重命名") }; TextButton(onClick = onDismiss) { Text("关闭") } } },
        )
    }
}

@Composable
private fun FolderPickerDialog(title: String, folders: List<NativeNoteFolderDto>, currentFolderId: String?, onDismiss: () -> Unit, onSelected: (String?) -> Unit, excludedFolderId: String? = null) {
    var selected by rememberSaveable(title, currentFolderId) { mutableStateOf(currentFolderId) }
    val options = folders.filter { it.folderId != excludedFolderId && !isFolderDescendant(it.folderId, excludedFolderId, folders) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn {
                item { Row(Modifier.fillMaxWidth().clickable { selected = null }, verticalAlignment = Alignment.CenterVertically) { RadioButton(selected == null, { selected = null }); Text("根目录") } }
                items(options, key = { it.folderId }) { folder -> Row(Modifier.fillMaxWidth().clickable { selected = folder.folderId }, verticalAlignment = Alignment.CenterVertically) { RadioButton(selected == folder.folderId, { selected = folder.folderId }); Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
            }
        },
        confirmButton = { TextButton(onClick = { onSelected(selected) }) { Text("确定") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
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
private fun TagEditorDialog(noteId: String, currentTags: List<NativeNoteTagSummaryDto>, tags: List<NativeNoteTagDto>, onDismiss: () -> Unit, onSave: (List<String>) -> Unit) {
    var selected by remember(noteId) { mutableStateOf(currentTags.map { it.name }.toSet()) }
    var newTag by rememberSaveable(noteId) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑标签") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LazyColumn { items(tags, key = { it.tagId }) { tag ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = selected.any { it.equals(tag.name, ignoreCase = true) }, onCheckedChange = { checked -> selected = if (checked) selected + tag.name else selected.filterNot { it.equals(tag.name, ignoreCase = true) }.toSet() })
                        Text(tag.name)
                    }
                } }
                OutlinedTextField(newTag, { newTag = it }, singleLine = true, label = { Text("添加标签") }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { onSave((selected + newTag.split(',').map(String::trim).filter(String::isNotEmpty)).toList()) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun TagBrowserDialog(tags: List<NativeNoteTagDto>, selectedTagId: String?, tagItems: List<NativeNoteDirectoryItemDto>, onDismiss: () -> Unit, onRefresh: () -> Unit, onBrowse: (String) -> Unit, onOpenNote: (String) -> Unit, onRename: (NativeNoteTagDto) -> Unit, onDelete: (NativeNoteTagDto) -> Unit) {
    var expandedTag by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("标签浏览") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("按标签查看正常笔记", modifier = Modifier.weight(1f)); TextButton(onClick = onRefresh) { Text("刷新") } }
                LazyColumn { items(tags, key = { it.tagId }) { tag ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { onBrowse(tag.tagId) }, modifier = Modifier.weight(1f)) { Text(tag.name + "（" + tag.noteCount + "）", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        TextButton(onClick = { expandedTag = if (expandedTag == tag.tagId) null else tag.tagId }) { Text("管理") }
                        if (expandedTag == tag.tagId) { TextButton(onClick = { expandedTag = null; onRename(tag) }) { Text("改名") }; TextButton(onClick = { expandedTag = null; onDelete(tag) }) { Text("删除") } }
                    }
                } }
                if (selectedTagId != null) {
                    Divider()
                    Text("当前标签笔记", style = MaterialTheme.typography.titleSmall)
                    tagItems.forEach { item -> TextButton(onClick = { onOpenNote(item.noteId) }, modifier = Modifier.fillMaxWidth()) { Text(item.title.ifBlank { "未命名笔记" }, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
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
                    if (!state.recycleLoaded && state.failure == null) LinearProgressIndicator(Modifier.fillMaxWidth())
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
