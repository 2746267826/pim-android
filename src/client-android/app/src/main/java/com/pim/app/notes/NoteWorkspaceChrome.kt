package com.pim.app.notes

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pim.app.recording.RecordingSession
import com.pim.app.ui.theme.PimMotionSettings
import com.pim.app.ui.theme.PimTheme

@Composable
internal fun NoteWorkspaceSidebar(
    width: Dp,
    availableWidth: Dp,
    maximumWidth: Dp = NoteWorkspaceLayoutPolicy.MAX_WIDTH_DP.dp,
    mode: NoteWorkspaceSidebarMode,
    onModeChange: (NoteWorkspaceSidebarMode) -> Unit,
    allowModeChange: Boolean = true,
    onWidthChange: (Dp) -> Unit,
    onResetWidth: () -> Unit,
    onCollapse: () -> Unit,
    motion: PimMotionSettings,
    content: @Composable (NoteWorkspaceSidebarMode) -> Unit,
) {
    val maximum = minOf(
        NoteWorkspaceLayoutPolicy.MAX_WIDTH_DP.dp,
        maximumWidth,
        availableWidth * 0.45f,
        availableWidth - NoteWorkspaceLayoutPolicy.MIN_EDITOR_WIDTH_DP.dp,
    ).coerceAtLeast(NoteWorkspaceLayoutPolicy.MIN_WIDTH_DP.dp)
    val density = LocalDensity.current
    val latestWidth = rememberUpdatedState(width)
    val latestWidthChange = rememberUpdatedState(onWidthChange)
    Box(Modifier.width(width).fillMaxHeight().testTag("note-workspace-sidebar")) {
        Column(Modifier.fillMaxSize().padding(end = 44.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(enabled = allowModeChange, onClick = { onModeChange(NoteWorkspaceSidebarMode.Notes) },
                    modifier = Modifier.weight(1f).semantics { this.selected = mode == NoteWorkspaceSidebarMode.Notes }
                        .testTag("workspace-notes-tab")) {
                    Icon(Icons.Default.Description, null)
                    Text("笔记", maxLines = 1)
                }
                TextButton(enabled = allowModeChange, onClick = { onModeChange(NoteWorkspaceSidebarMode.Materials) },
                    modifier = Modifier.weight(1f).semantics { this.selected = mode == NoteWorkspaceSidebarMode.Materials }
                        .testTag("workspace-materials-tab")) {
                    Icon(Icons.Default.Layers, null)
                    Text("本篇材料", maxLines = 1)
                }
                IconButton(onClick = onCollapse, modifier = Modifier.testTag("workspace-collapse")) {
                    Icon(Icons.Default.ChevronLeft, "收起列表")
                }
            }
            Row(Modifier.fillMaxWidth().padding(end = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onResetWidth, modifier = Modifier.testTag("workspace-reset-sidebar-width")) {
                    Icon(Icons.Default.Restore, null)
                    Text("默认栏宽")
                }
            }
            Divider(color = MaterialTheme.colorScheme.outlineVariant)
            AnimatedContent(
                targetState = mode,
                transitionSpec = {
                    if (motion.enabled) {
                        fadeIn(animationSpec = tween(motion.panelDurationMillis)) togetherWith
                            fadeOut(animationSpec = tween(motion.panelDurationMillis))
                    } else {
                        EnterTransition.None togetherWith ExitTransition.None
                    }
                },
                label = "note-workspace-sidebar-content",
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) { targetMode ->
                content(targetMode)
            }
        }
        Box(
            Modifier.align(Alignment.CenterEnd)
                .width(44.dp)
                .fillMaxHeight()
                .focusable()
                .semantics {
                    contentDescription = "调整列表宽度"
                    role = Role.Button
                }
                .onKeyEvent { event ->
                    val step = if (event.isShiftPressed) 40.dp else 16.dp
                    when (event.key) {
                        Key.DirectionLeft -> { onWidthChange((width - step).coerceIn(240.dp, maximum)); true }
                        Key.DirectionRight -> { onWidthChange((width + step).coerceIn(240.dp, maximum)); true }
                        Key.Home -> { onResetWidth(); true }
                        Key.MoveEnd -> { onWidthChange(maximum); true }
                        else -> false
                    }
                }
                .pointerInput(maximum) {
                    var startWidth: Dp? = null
                    detectHorizontalDragGestures(
                        onDragStart = { startWidth = latestWidth.value },
                        onDragCancel = { startWidth?.let(latestWidthChange.value); startWidth = null },
                        onDragEnd = { startWidth = null },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val changeDp = with(density) { dragAmount.toDp() }
                            latestWidthChange.value((latestWidth.value + changeDp).coerceIn(240.dp, maximum))
                        },
                    )
                }
                .testTag("workspace-sidebar-resizer"),
            contentAlignment = Alignment.Center,
        ) {
            Spacer(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
        }
    }
}

@Composable
internal fun NoteWorkspaceEmptyEditor(
    modifier: Modifier = Modifier,
    onCreate: () -> Unit,
    onShowSidebar: () -> Unit,
    sidebarCollapsed: Boolean,
) {
    val d = PimTheme.dimensions
    Box(modifier.testTag("note-workspace-empty-editor")) {
        Column(
            Modifier.align(Alignment.Center).padding(d.spaceLarge),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            Icon(Icons.Default.Description, null, tint = MaterialTheme.colorScheme.primary)
            Text("选择一篇笔记", style = MaterialTheme.typography.titleLarge)
            Text("笔记会显示在这里", color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onCreate, modifier = Modifier.testTag("workspace-create-note")) { Text("新建笔记") }
        }
        if (sidebarCollapsed) {
            TextButton(onClick = onShowSidebar, modifier = Modifier.align(Alignment.TopStart).padding(d.spaceSmall)
                .testTag("workspace-show-sidebar")) { Text("显示列表") }
        }
    }
}

@Composable
internal fun NoteWorkspaceMaterialsPane(
    note: NoteDocument,
    sessions: List<RecordingSession>,
    onRecordings: () -> Unit,
    onMaterials: () -> Unit,
    onBlock: (String) -> Unit,
) {
    val d = PimTheme.dimensions
    val blocks = note.blocks.filter { it.string("kind") in listOf("photo", "ink") }
    LazyColumn(
        Modifier.fillMaxSize().testTag("workspace-materials-list"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(d.spaceLarge),
        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(d.spaceExtraSmall)) {
                Text(note.title.ifBlank { "未命名记录" }, style = MaterialTheme.typography.titleMedium)
                Text("本篇材料", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            TextButton(onClick = onRecordings, modifier = Modifier.fillMaxWidth().testTag("workspace-material-recordings")) {
                Icon(Icons.Default.GraphicEq, null)
                Text("录音 · " + sessions.size)
            }
        }
        items(blocks, key = { it.string("id") }) { block ->
            val isInk = block.string("kind") == "ink"
            val index = blocks.indexOf(block) + 1
            TextButton(onClick = { onBlock(block.string("id")) },
                modifier = Modifier.fillMaxWidth().testTag("workspace-material-block-" + block.string("id"))) {
                Icon(if (isInk) Icons.Default.Draw else Icons.Default.Image, null)
                Text((if (isInk) "手写卡片" else "照片") + " " + index, maxLines = 1)
            }
        }
        item {
            TextButton(onClick = onMaterials, modifier = Modifier.fillMaxWidth().testTag("workspace-material-versions")) {
                Icon(Icons.Default.Layers, null)
                Text("材料版本与上传")
            }
        }
    }
}
