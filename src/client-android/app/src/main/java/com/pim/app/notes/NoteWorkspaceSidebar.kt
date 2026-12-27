package com.pim.app.notes

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

internal enum class NoteWorkspaceSection {
    Notes,
    Materials,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteWorkspaceSidebar(
    modifier: Modifier = Modifier,
    section: NoteWorkspaceSection,
    onSectionChange: (NoteWorkspaceSection) -> Unit,
    notesContent: @Composable (Modifier) -> Unit,
    materialsContent: @Composable (Modifier) -> Unit,
    materialsEnabled: Boolean = true,
) {
    val saveableStateHolder = rememberSaveableStateHolder()
    Surface(modifier.fillMaxHeight().testTag("note-workspace-sidebar"), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize()) {
            TabRow(selectedTabIndex = if (section == NoteWorkspaceSection.Notes) 0 else 1) {
                Tab(
                    selected = section == NoteWorkspaceSection.Notes,
                    onClick = { onSectionChange(NoteWorkspaceSection.Notes) },
                    modifier = Modifier.testTag("note-workspace-tab-notes"),
                    text = { Text("笔记") },
                )
                Tab(
                    selected = section == NoteWorkspaceSection.Materials,
                    enabled = materialsEnabled,
                    onClick = { onSectionChange(NoteWorkspaceSection.Materials) },
                    modifier = Modifier.testTag("note-workspace-tab-materials"),
                    text = { Text("本篇材料") },
                )
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                saveableStateHolder.SaveableStateProvider(section.name) {
                    when (section) {
                        NoteWorkspaceSection.Notes -> notesContent(Modifier.fillMaxSize())
                        NoteWorkspaceSection.Materials -> materialsContent(Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

@Composable
internal fun NoteWorkspaceEmptySelection(
    sidebarExpanded: Boolean,
    onToggleSidebar: () -> Unit,
    onCreate: () -> Unit,
) {
    Box(Modifier.fillMaxSize().testTag("note-workspace-empty-selection"), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "选择一篇笔记开始编辑",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!sidebarExpanded) {
                Button(onClick = onToggleSidebar, modifier = Modifier.testTag("note-workspace-show-library")) {
                    Text("显示笔记列表")
                }
            }
            Button(onClick = onCreate, modifier = Modifier.testTag("note-workspace-create-note")) {
                Text("新建笔记")
            }
        }
    }
}

@Composable
internal fun NoteWorkspaceSplitLayout(
    sidebarVisible: Boolean,
    sidebarWidthDp: Float,
    onFractionChange: (Float) -> Unit,
    onResizeFinished: (Float) -> Unit,
    workspaceWidthDp: Float,
    fraction: Float,
    sidebar: @Composable () -> Unit,
    editor: @Composable () -> Unit,
) {
    Layout(
        content = {
            sidebar()
            editor()
            NoteWorkspaceResizeHandle(
                visible = sidebarVisible,
                workspaceWidthDp = workspaceWidthDp,
                fraction = fraction,
                onFractionChange = onFractionChange,
                onResizeFinished = onResizeFinished,
            )
        },
        modifier = Modifier.fillMaxSize().testTag("note-workspace-split"),
    ) { measurables, constraints ->
        val sidebarWidth = if (sidebarVisible) sidebarWidthDp.dp.roundToPx().coerceIn(0, constraints.maxWidth) else 0
        val editorWidth = (constraints.maxWidth - sidebarWidth).coerceAtLeast(0)
        val sidebarPlaceable = measurables[0].measure(Constraints.fixed(sidebarWidth, constraints.maxHeight))
        val editorPlaceable = measurables[1].measure(Constraints.fixed(editorWidth, constraints.maxHeight))
        val handleWidth = if (sidebarVisible) 44.dp.roundToPx().coerceAtMost(constraints.maxWidth) else 0
        val handlePlaceable = measurables[2].measure(Constraints.fixed(handleWidth, constraints.maxHeight))
        layout(constraints.maxWidth, constraints.maxHeight) {
            sidebarPlaceable.place(0, 0)
            editorPlaceable.place(sidebarWidth, 0)
            handlePlaceable.place(if (sidebarVisible) (sidebarWidth - 22.dp.roundToPx()).coerceAtLeast(0) else 0, 0)
        }
    }
}

@Composable
private fun NoteWorkspaceResizeHandle(
    visible: Boolean,
    workspaceWidthDp: Float,
    fraction: Float,
    onFractionChange: (Float) -> Unit,
    onResizeFinished: (Float) -> Unit,
) {
    val latestFraction = rememberUpdatedState(fraction)
    val latestFractionChange = rememberUpdatedState(onFractionChange)
    val latestResizeFinished = rememberUpdatedState(onResizeFinished)
    var candidateFraction by remember { mutableFloatStateOf(fraction) }
    var dragStartFraction by remember { mutableFloatStateOf(fraction) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(fraction) { candidateFraction = fraction }
    Box(
        Modifier
            .fillMaxHeight()
            .width(if (visible) 44.dp else 0.dp)
            .pointerInput(workspaceWidthDp) {
                detectDragGestures(
                    onDragStart = {
                        dragStartFraction = latestFraction.value
                        candidateFraction = dragStartFraction
                        dragging = true
                    },
                    onDragEnd = {
                        dragging = false
                        latestResizeFinished.value(candidateFraction)
                    },
                    onDragCancel = {
                        dragging = false
                        candidateFraction = dragStartFraction
                        latestFractionChange.value(dragStartFraction)
                    },
                ) { change, dragAmount ->
                    change.consume()
                    val next = (candidateFraction + dragAmount.x / workspaceWidthDp.coerceAtLeast(1f))
                        .coerceIn(
                            NativeNoteWorkspacePreferences.MINIMUM_SIDEBAR_FRACTION,
                            NativeNoteWorkspacePreferences.MAXIMUM_SIDEBAR_FRACTION,
                        )
                    candidateFraction = next
                    latestFractionChange.value(next)
                }
            }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                if (event.key == Key.Escape && dragging) {
                    candidateFraction = dragStartFraction
                    dragging = false
                    latestFractionChange.value(dragStartFraction)
                    return@onKeyEvent true
                }
                val amount = when (event.key) {
                    Key.DirectionLeft -> -16f
                    Key.DirectionRight -> 16f
                    Key.Home -> (NativeNoteWorkspacePreferences.DEFAULT_SIDEBAR_FRACTION - latestFraction.value) * workspaceWidthDp
                    Key.End -> (NativeNoteWorkspacePreferences.MAXIMUM_SIDEBAR_FRACTION - latestFraction.value) * workspaceWidthDp
                    else -> return@onKeyEvent false
                }
                val next = (latestFraction.value + amount / workspaceWidthDp.coerceAtLeast(1f)).coerceIn(
                    NativeNoteWorkspacePreferences.MINIMUM_SIDEBAR_FRACTION,
                    NativeNoteWorkspacePreferences.MAXIMUM_SIDEBAR_FRACTION,
                )
                candidateFraction = next
                latestFractionChange.value(next)
                latestResizeFinished.value(next)
                true
            }
            .focusable()
            .semantics { contentDescription = "调整侧栏宽度" }
            .testTag("note-workspace-resize-handle"),
    )
}
