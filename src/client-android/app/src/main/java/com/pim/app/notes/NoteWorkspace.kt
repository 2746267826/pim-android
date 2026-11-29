package com.pim.app.notes

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pim.app.ui.theme.PimTheme

internal data class NoteWorkspacePreference(
    val listFraction: Float = NOTE_WORKSPACE_DEFAULT_FRACTION,
    val listCollapsed: Boolean = false,
)

@Stable
internal class NoteWorkspaceState(
    val preference: NoteWorkspacePreference,
    val onChange: (NoteWorkspacePreference) -> Unit,
    val onPersist: (NoteWorkspacePreference) -> Unit,
)

private val NoteWorkspacePreferenceSaver = listSaver<NoteWorkspacePreference, Any>(
    save = { preference ->
        listOf(
            preference.listFraction.coerceIn(NOTE_WORKSPACE_MIN_FRACTION, NOTE_WORKSPACE_MAX_FRACTION),
            preference.listCollapsed,
        )
    },
    restore = {
        NoteWorkspacePreference(
            listFraction = (it[0] as Number).toFloat()
                .coerceIn(NOTE_WORKSPACE_MIN_FRACTION, NOTE_WORKSPACE_MAX_FRACTION),
            listCollapsed = it[1] as Boolean,
        )
    },
)

@Composable
internal fun rememberNoteWorkspaceState(store: NoteWorkspacePreferenceStore): NoteWorkspaceState {
    val initial = remember(store) { store.load() }
    var preference by rememberSaveable(store, stateSaver = NoteWorkspacePreferenceSaver) {
        mutableStateOf(initial)
    }
    val latestStore by rememberUpdatedState(store)
    return NoteWorkspaceState(
        preference = preference,
        onChange = { preference = it },
        onPersist = {
            preference = it
            latestStore.save(it)
        },
    )
}

internal const val NOTE_WORKSPACE_DEFAULT_FRACTION = 0.32f
internal const val NOTE_WORKSPACE_MIN_FRACTION = 0.22f
internal const val NOTE_WORKSPACE_MAX_FRACTION = 0.5f
internal val NOTE_WORKSPACE_MIN_LIST_WIDTH = 260.dp
internal val NOTE_WORKSPACE_MAX_LIST_WIDTH = 480.dp
internal val NOTE_WORKSPACE_MIN_EDITOR_WIDTH = 560.dp
internal val NOTE_WORKSPACE_DIVIDER_WIDTH = 16.dp
internal val NOTE_WORKSPACE_COLLAPSED_WIDTH = 56.dp

internal fun noteWorkspaceListWidth(availableWidth: Dp, fraction: Float): Dp {
    val maxByEditor = (availableWidth - NOTE_WORKSPACE_DIVIDER_WIDTH - NOTE_WORKSPACE_MIN_EDITOR_WIDTH)
        .coerceAtLeast(NOTE_WORKSPACE_MIN_LIST_WIDTH)
    val maxWidth = minOf(NOTE_WORKSPACE_MAX_LIST_WIDTH, maxByEditor)
    val minWidth = if (maxWidth < NOTE_WORKSPACE_MIN_LIST_WIDTH) maxWidth else NOTE_WORKSPACE_MIN_LIST_WIDTH
    return (availableWidth * fraction.coerceIn(NOTE_WORKSPACE_MIN_FRACTION, NOTE_WORKSPACE_MAX_FRACTION))
        .coerceIn(minWidth, maxWidth)
}

internal fun noteWorkspaceFractionBounds(availableWidth: Dp): ClosedFloatingPointRange<Float> {
    if (availableWidth <= 0.dp) return NOTE_WORKSPACE_MIN_FRACTION..NOTE_WORKSPACE_MAX_FRACTION
    val min = (NOTE_WORKSPACE_MIN_LIST_WIDTH.value / availableWidth.value)
        .coerceAtLeast(NOTE_WORKSPACE_MIN_FRACTION)
    val maxByEditor = (availableWidth - NOTE_WORKSPACE_DIVIDER_WIDTH - NOTE_WORKSPACE_MIN_EDITOR_WIDTH).value /
        availableWidth.value
    val max = minOf(
        NOTE_WORKSPACE_MAX_FRACTION,
        maxByEditor,
        NOTE_WORKSPACE_MAX_LIST_WIDTH.value / availableWidth.value,
    )
    return if (max < min) min..min else min..max
}

internal class NoteWorkspacePreferenceStore(
    private val preferences: SharedPreferences,
    private val scope: String = "",
) {
    private fun scoped(key: String) = if (scope.isBlank()) key else "$scope:$key"

    fun load(): NoteWorkspacePreference {
        val fraction = runCatching { preferences.getFloat(scoped(KEY_LIST_FRACTION), NOTE_WORKSPACE_DEFAULT_FRACTION) }
            .getOrDefault(NOTE_WORKSPACE_DEFAULT_FRACTION)
        return NoteWorkspacePreference(
            listFraction = if (fraction.isFinite()) {
                fraction.coerceIn(NOTE_WORKSPACE_MIN_FRACTION, NOTE_WORKSPACE_MAX_FRACTION)
            } else {
                NOTE_WORKSPACE_DEFAULT_FRACTION
            },
            listCollapsed = preferences.getBoolean(scoped(KEY_LIST_COLLAPSED), false),
        )
    }

    fun save(preference: NoteWorkspacePreference) {
        preferences.edit()
            .putFloat(scoped(KEY_LIST_FRACTION), preference.listFraction.coerceIn(NOTE_WORKSPACE_MIN_FRACTION, NOTE_WORKSPACE_MAX_FRACTION))
            .putBoolean(scoped(KEY_LIST_COLLAPSED), preference.listCollapsed)
            .apply()
    }

    companion object {
        const val PREFERENCES = "pim_note_workspace"
        const val KEY_LIST_FRACTION = "list_fraction"
        const val KEY_LIST_COLLAPSED = "list_collapsed"
    }
}

@Composable
internal fun NoteWorkspaceDivider(
    availableWidth: Dp,
    fraction: Float,
    onFractionChange: (Float) -> Unit,
    onDragStopped: (Float) -> Unit,
) {
    val density = LocalDensity.current
    val latestWidth by rememberUpdatedState(availableWidth)
    val latestOnChange by rememberUpdatedState(onFractionChange)
    val latestOnStopped by rememberUpdatedState(onDragStopped)
    val range = noteWorkspaceFractionBounds(availableWidth)
    var liveFraction by remember { mutableStateOf(fraction) }
    LaunchedEffect(fraction) { liveFraction = fraction }
    val dragState = rememberDraggableState { delta ->
        val widthPx = with(density) { latestWidth.toPx() }
        if (widthPx > 0f) {
            val next = (liveFraction + delta / widthPx).coerceIn(range)
            liveFraction = next
            latestOnChange(next)
        }
    }
    Box(
        Modifier.width(NOTE_WORKSPACE_DIVIDER_WIDTH)
            .fillMaxHeight()
            .semantics { contentDescription = "调整笔记列表宽度" }
            .testTag("note-workspace-divider")
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                onDragStopped = { latestOnStopped(liveFraction) },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.width(2.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
    }
}

internal enum class NoteWorkspaceSidebarMode { Notes, Materials }

@Composable
internal fun NoteWorkspace(
    preference: NoteWorkspacePreference,
    onPreferenceChange: (NoteWorkspacePreference) -> Unit,
    onPreferencePersist: (NoteWorkspacePreference) -> Unit,
    hasSelection: Boolean,
    onCreate: () -> Unit,
    list: @Composable (Modifier, Boolean, (() -> Unit)?) -> Unit,
    materials: @Composable (Modifier) -> Unit,
    editor: @Composable (Modifier, Boolean, () -> Unit) -> Unit,
    emptyEditor: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize().testTag("note-workspace")) {
        val d = PimTheme.dimensions
        val wide = maxWidth >= d.noteWideBreakpoint
        var sidebarMode by rememberSaveable { mutableStateOf(NoteWorkspaceSidebarMode.Notes) }
        var focusMaterials by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(hasSelection) {
            if (!hasSelection) {
                sidebarMode = NoteWorkspaceSidebarMode.Notes
                focusMaterials = false
            }
        }
        if (!wide) {
            Box(
                Modifier.fillMaxSize()
                    .testTag(if (hasSelection) "note-workspace-editor" else "note-workspace-list"),
            ) {
                if (hasSelection) editor(Modifier.fillMaxSize(), false) {}
                else list(Modifier.fillMaxSize(), false, null)
            }
            return@BoxWithConstraints
        }
        val sidebarVisible = !hasSelection || !preference.listCollapsed || focusMaterials
        val openMaterials = {
            if (hasSelection) {
                sidebarMode = NoteWorkspaceSidebarMode.Materials
                if (preference.listCollapsed) focusMaterials = true
            }
        }
        Row(Modifier.fillMaxSize()) {
            if (!sidebarVisible) {
                NoteWorkspaceCollapsedRail(
                    onExpand = {
                        val next = preference.copy(listCollapsed = false)
                        onPreferenceChange(next)
                        onPreferencePersist(next)
                    },
                    onCreate = onCreate,
                    onMaterials = openMaterials.takeIf { hasSelection },
                )
            } else {
                val listWidth = noteWorkspaceListWidth(maxWidth, preference.listFraction)
                val showingMaterials = sidebarMode == NoteWorkspaceSidebarMode.Materials
                val sidebarWidth = if (showingMaterials) {
                    d.noteMaterialsRailWidth
                } else {
                    listWidth
                }
                Box(
                    Modifier.width(sidebarWidth)
                        .fillMaxHeight()
                        .semantics {
                            if (showingMaterials) {
                                contentDescription = "本篇材料侧栏"
                            }
                        }
                        .testTag("note-workspace-list"),
                ) {
                    Column(Modifier.fillMaxSize()) {
                        val collapse = {
                            val next = preference.copy(listCollapsed = true)
                            onPreferenceChange(next)
                            onPreferencePersist(next)
                            focusMaterials = false
                        }.takeIf { hasSelection }
                        NoteWorkspaceSidebarTabs(
                            canShowMaterials = hasSelection,
                            onNotes = {
                                sidebarMode = NoteWorkspaceSidebarMode.Notes
                                if (preference.listCollapsed) {
                                    val next = preference.copy(listCollapsed = false)
                                    onPreferenceChange(next)
                                    onPreferencePersist(next)
                                }
                                focusMaterials = false
                            },
                            onMaterials = openMaterials,
                        )
                        when (sidebarMode) {
                            NoteWorkspaceSidebarMode.Notes -> list(Modifier.weight(1f), true, collapse)
                            NoteWorkspaceSidebarMode.Materials -> materials(Modifier.weight(1f))
                        }
                    }
                }
                NoteWorkspaceDivider(
                    availableWidth = maxWidth,
                    fraction = preference.listFraction,
                    onFractionChange = { onPreferenceChange(preference.copy(listFraction = it)) },
                    onDragStopped = { fraction ->
                        onPreferencePersist(preference.copy(listFraction = fraction))
                    },
                )
            }
            Box(
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .testTag("note-workspace-editor"),
            ) {
                if (hasSelection) editor(Modifier.fillMaxSize(), true, openMaterials)
                else emptyEditor(Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun NoteWorkspaceSidebarTabs(
    canShowMaterials: Boolean,
    onNotes: () -> Unit,
    onMaterials: () -> Unit,
) {
    val d = PimTheme.dimensions
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = d.spaceSmall, vertical = d.spaceExtraSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onNotes,
                modifier = Modifier.weight(1f).testTag("note-workspace-notes-tab"),
            ) { Text("笔记", maxLines = 1) }
            TextButton(
                onClick = onMaterials,
                enabled = canShowMaterials,
                modifier = Modifier.weight(1f).testTag("note-workspace-materials-tab"),
            ) { Text("本篇材料", maxLines = 1) }
        }
        Divider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun NoteWorkspaceCollapsedRail(
    onExpand: () -> Unit,
    onCreate: () -> Unit,
    onMaterials: (() -> Unit)? = null,
) {
    val d = PimTheme.dimensions
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.width(NOTE_WORKSPACE_COLLAPSED_WIDTH)
            .fillMaxHeight()
            .testTag("note-workspace-collapsed"),
    ) {
        Column(
            Modifier.fillMaxSize().padding(vertical = d.spaceSmall),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            IconButton(
                onClick = onExpand,
                modifier = Modifier.size(d.minimumTouchTarget).testTag("note-workspace-list-expand"),
            ) {
                Icon(Icons.Default.ChevronRight, "展开笔记列表")
            }
            Spacer(Modifier.height(d.spaceSmall))
            IconButton(
                onClick = onCreate,
                modifier = Modifier.size(d.minimumTouchTarget).testTag("note-workspace-create"),
            ) {
                Icon(Icons.Default.Add, "新建记录")
            }
            if (onMaterials != null) {
                Spacer(Modifier.height(d.spaceSmall))
                IconButton(
                    onClick = onMaterials,
                    modifier = Modifier.size(d.minimumTouchTarget).testTag("note-workspace-collapsed-materials"),
                ) {
                    Icon(Icons.Default.Layers, "本篇材料")
                }
            }
            Spacer(Modifier.height(d.spaceSmall))
            Icon(
                Icons.Default.EditNote,
                null,
                Modifier.size(d.iconSize),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun NoteWorkspaceEmptyEditor(
    onCreate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val d = PimTheme.dimensions
    Column(
        modifier.fillMaxSize().padding(d.spaceExtraLarge).testTag("note-workspace-empty"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Default.EditNote,
            null,
            Modifier.size(d.minimumTouchTarget),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(d.spaceLarge))
        Text("选择一篇笔记", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(d.spaceSmall))
        Text(
            "从左侧列表选择已有记录，或新建一篇继续写。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(d.spaceLarge))
        Button(onClick = onCreate, modifier = Modifier.testTag("note-workspace-empty-create")) {
            Icon(Icons.Default.Add, null, Modifier.size(d.iconSize))
            Text("新建记录", Modifier.padding(start = d.spaceSmall))
        }
    }
}
