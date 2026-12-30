package com.pim.app.notes

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Divider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NativeNoteFolderDto
import com.pim.core.contract.NativeNoteTagDto
import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
internal fun NoteOrganizationDialog(
    repository: NoteOrganizationRepository,
    onDismiss: () -> Unit,
    onOpenNote: (String) -> Unit,
    onMarkersChanged: () -> Unit,
) {
    val state by repository.state.collectAsStateWithLifecycle()
    val sessionGeneration by repository.sessionIdentityChanges.collectAsStateWithLifecycle()
    val currentTarget = repository.target()
    val coroutineScope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var showTagPicker by rememberSaveable { mutableStateOf(false) }
    var actionsNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var moveNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var refreshAfterOpeningNote by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(repository, sessionGeneration, currentTarget) {
        showTagPicker = false
        actionsNoteId = null
        moveNoteId = null
        refreshAfterOpeningNote = false
        repository.refresh(force = true)
    }
    DisposableEffect(lifecycle, repository) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (refreshAfterOpeningNote || repository.target() != repository.state.value.target) {
                    refreshAfterOpeningNote = false
                    coroutineScope.launch { repository.refresh(force = true) }
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                OrganizationHeader(
                    state = state,
                    onDismiss = onDismiss,
                    onRefresh = { coroutineScope.launch { repository.refresh(force = true) } },
                    onBackFromDirectory = { folderId ->
                        coroutineScope.launch { repository.openDirectory(folderId) }
                    },
                    onBackFromTag = { coroutineScope.launch { repository.returnFromTag() } },
                    onBackFromFavorites = { coroutineScope.launch { repository.toggleFavorites() } },
                )
                OrganizationScopeControls(
                    state = state,
                    onOpenRoot = { coroutineScope.launch { repository.openDirectory(null) } },
                    onOpenTagPicker = { showTagPicker = true },
                    onToggleFavorites = { coroutineScope.launch { repository.toggleFavorites() } },
                    onReturnFromTag = { coroutineScope.launch { repository.returnFromTag() } },
                )
                state.message?.let { message ->
                    Text(
                        message,
                        Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                state.failure?.let { failure ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge)) {
                        PimStatusBanner(
                            text = if (failure.conflict) "并发更新：" + failure.message else failure.message,
                            tone = PimStatusTone.Warning,
                        )
                        Text(
                            "诊断编号 " + failure.diagnosticId,
                            Modifier.padding(top = PimTheme.dimensions.spaceExtraSmall),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (currentTarget == null) {
                    PimStatusBanner(
                        "请先登录并连接服务器，再查看服务器笔记库。",
                        PimStatusTone.Info,
                        Modifier.padding(PimTheme.dimensions.spaceLarge),
                    )
                } else if (state.target != currentTarget) {
                    OrganizationLoadingMessage("正在确认当前账号和服务器…")
                } else {
                    OrganizationScopeHeading(
                        state = state,
                        onOpenDirectory = { folderId ->
                            coroutineScope.launch { repository.openDirectory(folderId) }
                        },
                        onToggleDescendants = { include ->
                            coroutineScope.launch { repository.setIncludeDescendants(include) }
                        },
                    )
                    OrganizationSortControls(
                        sort = state.sort,
                        onSelect = { sort -> coroutineScope.launch { repository.setSort(sort) } },
                    )
                    OrganizationResults(
                        state = state,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        onOpenDirectory = { folderId ->
                            coroutineScope.launch { repository.openDirectory(folderId) }
                        },
                        onOpenNote = { noteId ->
                            refreshAfterOpeningNote = true
                            onOpenNote(noteId)
                        },
                        onOpenActions = { actionsNoteId = it },
                        onLoadMore = { coroutineScope.launch { repository.loadMore() } },
                    )
                }
            }
        }
    }

    if (showTagPicker) {
        TagPickerDialog(
            tags = state.tags,
            onDismiss = { showTagPicker = false },
            onSelect = { tagId ->
                showTagPicker = false
                coroutineScope.launch { repository.openTag(tagId) }
            },
        )
    }
    val actionsNote = state.page?.items?.firstOrNull { it.noteId == actionsNoteId }
    if (actionsNote != null) {
        OrganizationNoteActionsDialog(
            note = actionsNote,
            pending = actionsNote.noteId in state.pendingNoteIds,
            onDismiss = { actionsNoteId = null },
            onMove = {
                actionsNoteId = null
                moveNoteId = actionsNote.noteId
            },
            onSetPinned = { pinned ->
                actionsNoteId = null
                coroutineScope.launch {
                    repository.setPinned(actionsNote.noteId, pinned)
                    onMarkersChanged()
                }
            },
            onSetFavorite = { favorite ->
                actionsNoteId = null
                coroutineScope.launch {
                    repository.setFavorite(actionsNote.noteId, favorite)
                    onMarkersChanged()
                }
            },
        )
    }
    val moveNote = state.page?.items?.firstOrNull { it.noteId == moveNoteId }
    if (moveNote != null) {
        MoveOrganizationNoteDialog(
            note = moveNote,
            folders = state.folders,
            pending = moveNote.noteId in state.pendingNoteIds,
            onDismiss = { moveNoteId = null },
            onConfirm = { folderId ->
                moveNoteId = null
                coroutineScope.launch { repository.moveNote(moveNote.noteId, folderId) }
            },
        )
    }
}

@Composable
private fun OrganizationHeader(
    state: NoteOrganizationState,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onBackFromDirectory: (String?) -> Unit,
    onBackFromTag: () -> Unit,
    onBackFromFavorites: () -> Unit,
) {
    val backLabel = when (state.scope) {
        is NoteOrganizationScope.Directory -> if (state.scope.folderId == null) "关闭" else "返回上级"
        is NoteOrganizationScope.Tag -> "返回目录"
        NoteOrganizationScope.Favorites -> {
            if (state.returnScope is NoteOrganizationScope.Tag) "返回标签" else "返回目录"
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
    ) {
        TextButton(
            onClick = when (state.scope) {
                is NoteOrganizationScope.Directory -> {
                    val scope = state.scope
                    if (scope.folderId == null) onDismiss else {
                        val path = state.page?.path.orEmpty()
                        onBackFromDirectory(path.getOrNull(path.lastIndex - 1)?.folderId)
                    }
                }
                is NoteOrganizationScope.Tag -> onBackFromTag
                NoteOrganizationScope.Favorites -> onBackFromFavorites
            },
        ) { Text(backLabel) }
        Text(
            "服务器笔记库",
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        TextButton(onClick = onRefresh, enabled = !state.loading && !state.loadingMore) {
            Text(if (state.loading) "正在刷新" else "刷新")
        }
    }
    Divider()
}

@Composable
private fun OrganizationScopeControls(
    state: NoteOrganizationState,
    onOpenRoot: () -> Unit,
    onOpenTagPicker: () -> Unit,
    onToggleFavorites: () -> Unit,
    onReturnFromTag: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge),
        horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = if (state.scope is NoteOrganizationScope.Tag) onReturnFromTag else onOpenRoot,
            enabled = state.scope !is NoteOrganizationScope.Directory,
            modifier = Modifier.testTag("notes-organization-directory"),
        ) { Text("目录") }
        TextButton(onClick = onOpenTagPicker, modifier = Modifier.testTag("notes-organization-tags")) {
            Text("标签")
        }
        val favoritesLabel = if (state.scope is NoteOrganizationScope.Favorites) {
            if (state.returnScope is NoteOrganizationScope.Tag) "返回标签" else "返回目录"
        } else {
            "收藏"
        }
        TextButton(
            onClick = onToggleFavorites,
            modifier = Modifier.testTag("notes-organization-favorites"),
        ) { Text(favoritesLabel) }
    }
}

@Composable
private fun OrganizationScopeHeading(
    state: NoteOrganizationState,
    onOpenDirectory: (String?) -> Unit,
    onToggleDescendants: (Boolean) -> Unit,
) {
    val page = state.page
    when (val scope = state.scope) {
        is NoteOrganizationScope.Directory -> {
            val path = page?.path.orEmpty()
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = PimTheme.dimensions.spaceLarge),
                horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceExtraSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onOpenDirectory(null) }) { Text("根目录") }
                path.forEachIndexed { index, segment ->
                    Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { onOpenDirectory(segment.folderId) }) {
                        Text(segment.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (scope.folderId != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge),
                    horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("笔记范围", style = MaterialTheme.typography.labelMedium)
                    FilterChip(
                        selected = scope.includeDescendants,
                        onClick = { onToggleDescendants(!scope.includeDescendants) },
                        label = { Text(if (scope.includeDescendants) "包含子文件夹" else "仅本层") },
                        modifier = Modifier.testTag("notes-organization-descendants"),
                    )
                }
            }
        }
        is NoteOrganizationScope.Tag -> {
            Text(
                "标签：" + scope.name + " · " + (page?.total ?: 0) + " 篇",
                Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        NoteOrganizationScope.Favorites -> {
            Text(
                "收藏 · " + (page?.total ?: 0) + " 篇",
                Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge),
                style = MaterialTheme.typography.titleSmall,
            )
        }
    }
}

@Composable
private fun OrganizationSortControls(
    sort: NoteOrganizationSort,
    onSelect: (NoteOrganizationSort) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = PimTheme.dimensions.spaceLarge),
        horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("排序", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        NoteOrganizationSort.entries.forEach { option ->
            FilterChip(
                selected = sort == option,
                onClick = { onSelect(option) },
                label = { Text(option.label) },
                modifier = Modifier.testTag("notes-organization-sort-" + option.wireValue),
            )
        }
    }
}

@Composable
private fun OrganizationResults(
    state: NoteOrganizationState,
    modifier: Modifier = Modifier,
    onOpenDirectory: (String?) -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenActions: (String) -> Unit,
    onLoadMore: () -> Unit,
) {
    val holder = rememberSaveableStateHolder()
    val page = state.page
    val stateKey = state.target?.let { target ->
        target.binding.serverIdentity + ":" + target.binding.ownerId + ":" + state.scope.key
    } ?: "no-target:" + state.scope.key

    holder.SaveableStateProvider(stateKey) {
        LazyColumn(
            modifier.fillMaxWidth().testTag("notes-organization-results"),
            state = rememberLazyListState(),
            contentPadding = PaddingValues(
                start = PimTheme.dimensions.spaceLarge,
                end = PimTheme.dimensions.spaceLarge,
                top = PimTheme.dimensions.spaceSmall,
                bottom = PimTheme.dimensions.spaceLarge,
            ),
            verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
        ) {
            if (state.scope is NoteOrganizationScope.Directory && page != null && page.folders.isNotEmpty()) {
                item(key = "folder-heading") {
                    Text("文件夹", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(page.folders, key = { "folder:" + it.folderId }) { folder ->
                    OutlinedCard(
                        onClick = { onOpenDirectory(folder.folderId) },
                        modifier = Modifier.fillMaxWidth().testTag("notes-organization-folder-" + folder.folderId),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(PimTheme.dimensions.spaceLarge),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(folder.name, style = MaterialTheme.typography.titleSmall)
                                Text("打开文件夹", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("›", style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            }
            if (page != null && page.items.isNotEmpty()) {
                var previousPinned: Boolean? = null
                page.items.forEachIndexed { index, note ->
                    val pinned = note.isPinned == true
                    if (index == 0 || previousPinned != pinned) {
                        item(key = "note-group-" + note.noteId) {
                            Text(
                                if (pinned) "置顶" else "其他笔记",
                                Modifier.padding(top = PimTheme.dimensions.spaceSmall),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    item(key = "note:" + note.noteId) {
                        OrganizationNoteCard(
                            note = note,
                            sort = state.sort,
                            pending = note.noteId in state.pendingNoteIds,
                            onOpen = { onOpenNote(note.noteId) },
                            onManage = { onOpenActions(note.noteId) },
                        )
                    }
                    previousPinned = pinned
                }
            }
            if (page == null && state.loading) {
                item(key = "organization-loading") { OrganizationLoadingMessage("正在读取服务器笔记…") }
            }
            if (page != null && page.items.isEmpty() && page.folders.isEmpty()) {
                item(key = "organization-empty") {
                    Text("此处暂无笔记。", Modifier.fillMaxWidth().padding(vertical = PimTheme.dimensions.spaceLarge))
                }
            }
            if (page?.nextCursor != null) {
                item(key = "organization-load-more") {
                    OutlinedButton(
                        onClick = onLoadMore,
                        enabled = !state.loadingMore,
                        modifier = Modifier.fillMaxWidth().testTag("notes-organization-load-more"),
                    ) {
                        Text(if (state.loadingMore) "正在读取更多笔记…" else "加载更多")
                    }
                }
            }
            if (state.loadingMore) {
                item(key = "organization-loading-more") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OrganizationNoteCard(
    note: NativeNoteDirectoryItemDto,
    sort: NoteOrganizationSort,
    pending: Boolean,
    onOpen: () -> Unit,
    onManage: () -> Unit,
) {
    val path = note.folderPath.joinToString(" / ") { it.name }.ifBlank { "根目录" }
    val time = when (sort) {
        NoteOrganizationSort.RecentEdited -> note.lastModifiedAt ?: note.createdAt
        NoteOrganizationSort.RecentCreated -> note.createdAt
    }
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = !pending,
                onClick = onOpen,
                onLongClick = onManage,
            )
            .testTag("notes-organization-note-" + note.noteId),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(PimTheme.dimensions.spaceLarge),
            verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceExtraSmall),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    note.title.ifBlank { "未命名笔记" },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (note.isPinned == true) Text("置顶", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                if (note.isFavorite == true) {
                    Spacer(Modifier.width(PimTheme.dimensions.spaceExtraSmall))
                    Text("收藏", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = onManage, enabled = !pending) {
                    Text(if (pending) "处理中" else "操作")
                }
            }
            Text("位置：" + path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "创建 " + formatOrganizationTime(note.createdAt) + " · " +
                    (if (sort == NoteOrganizationSort.RecentEdited) "编辑 " else "排序 ") + formatOrganizationTime(time),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (note.audio.recordingCount > 0) {
                Text(
                    "录音 " + formatOrganizationDuration(note.audio.totalDurationMilliseconds),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            note.tags.orEmpty().takeIf { it.isNotEmpty() }?.let { tags ->
                Text("标签：" + tags.joinToString("、") { it.name }, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun OrganizationNoteActionsDialog(
    note: NativeNoteDirectoryItemDto,
    pending: Boolean,
    onDismiss: () -> Unit,
    onMove: () -> Unit,
    onSetPinned: (Boolean) -> Unit,
    onSetFavorite: (Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(note.title.ifBlank { "未命名笔记" }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall)) {
                TextButton(onClick = onMove, enabled = !pending, modifier = Modifier.fillMaxWidth()) { Text("移动到文件夹…") }
                TextButton(
                    onClick = { onSetPinned(note.isPinned != true) },
                    enabled = !pending,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (note.isPinned == true) "取消置顶" else "置顶") }
                TextButton(
                    onClick = { onSetFavorite(note.isFavorite != true) },
                    enabled = !pending,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (note.isFavorite == true) "取消收藏" else "收藏") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

@Composable
private fun TagPickerDialog(
    tags: List<NativeNoteTagDto>,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择标签") },
        text = {
            if (tags.isEmpty()) {
                Text("当前账号还没有可浏览的标签。")
            } else {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceExtraSmall),
                ) {
                    tags.forEach { tag ->
                        TextButton(
                            onClick = { onSelect(tag.tagId) },
                            modifier = Modifier.fillMaxWidth().testTag("notes-organization-tag-" + tag.tagId),
                        ) {
                            Text(tag.name + " · " + tag.noteCount + " 篇", Modifier.weight(1f))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun MoveOrganizationNoteDialog(
    note: NativeNoteDirectoryItemDto,
    folders: List<NativeNoteFolderDto>,
    pending: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit,
) {
    var selectedFolderId by remember(note.noteId) { mutableStateOf(note.folderId) }
    val options = remember(folders) { organizationFolderOptions(folders) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("移动笔记") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceExtraSmall),
            ) {
                OrganizationFolderChoice(
                    label = "根目录",
                    selected = selectedFolderId == null,
                    onClick = { selectedFolderId = null },
                )
                options.forEach { option ->
                    OrganizationFolderChoice(
                        label = option.path,
                        selected = selectedFolderId == option.folderId,
                        onClick = { selectedFolderId = option.folderId },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(selectedFolderId) },
                enabled = !pending && selectedFolderId != note.folderId,
            ) { Text("移动") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !pending) { Text("取消") } },
    )
}

@Composable
private fun OrganizationFolderChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("notes-organization-folder-choice-" + label), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        TextButton(onClick = onClick, modifier = Modifier.weight(1f)) {
            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private data class OrganizationFolderOption(val folderId: String, val path: String)

private fun organizationFolderOptions(folders: List<NativeNoteFolderDto>): List<OrganizationFolderOption> {
    val byId = folders.associateBy { it.folderId }
    return folders.map { folder ->
        val names = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        var current: NativeNoteFolderDto? = folder
        while (current != null && visited.add(current.folderId)) {
            names += current.name
            current = current.parentFolderId?.let(byId::get)
        }
        OrganizationFolderOption(folder.folderId, names.asReversed().joinToString(" / "))
    }.sortedBy { it.path.lowercase(Locale.ROOT) }
}

@Composable
private fun OrganizationLoadingMessage(message: String) {
    Column(
        Modifier.fillMaxWidth().padding(PimTheme.dimensions.spaceLarge),
        verticalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
    ) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun formatOrganizationTime(value: String): String {
    val millis = runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull() ?: return value
    return SimpleDateFormat("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(millis))
}

private fun formatOrganizationDuration(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    val remainingSeconds = seconds % 60
    return if (minutes == 0L) remainingSeconds.toString() + " 秒" else minutes.toString() + " 分 " + remainingSeconds + " 秒"
}
