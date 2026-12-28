package com.pim.app.notes

import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Immutable
internal data class NoteWorkspaceAdaptiveState(
    val windowInfo: WindowAdaptiveInfo,
    val directive: PaneScaffoldDirective,
) {
    val usesTwoPanes: Boolean
        get() = noteWorkspaceUsesTwoPanes(windowInfo, directive)

    val posture: Posture
        get() = windowInfo.windowPosture

    fun verticalHingePlacement(
        windowWidth: Dp,
        density: Density,
        workspaceWindowLeftPx: Float,
    ): NoteWorkspaceHingePlacement? = separatingVerticalHingePlacement(
        excludedBounds = directive.excludedBounds,
        windowWidth = windowWidth,
        density = density,
        workspaceWindowLeftPx = workspaceWindowLeftPx,
    )
}

@Immutable
internal data class NoteWorkspaceHingePlacement(
    /** Horizontal start of the hinge's left edge, relative to this workspace. */
    val left: Dp,
    val gap: Dp,
)

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun rememberNoteWorkspaceAdaptiveState(): NoteWorkspaceAdaptiveState {
    val windowInfo = currentWindowAdaptiveInfo()
    return NoteWorkspaceAdaptiveState(
        windowInfo = windowInfo,
        directive = calculatePaneScaffoldDirective(windowInfo),
    )
}

internal fun noteWorkspaceUsesTwoPanes(
    windowInfo: WindowAdaptiveInfo,
    directive: PaneScaffoldDirective,
): Boolean = directive.maxHorizontalPartitions > 1 && !windowInfo.windowPosture.isTabletop

internal fun separatingVerticalHingePlacement(
    excludedBounds: List<Rect>,
    windowWidth: Dp,
    density: Density,
    workspaceWindowLeftPx: Float = 0f,
): NoteWorkspaceHingePlacement? {
    val windowWidthPx = with(density) { windowWidth.toPx() }
    val hinge = excludedBounds.firstOrNull { bounds ->
        val localLeft = bounds.left - workspaceWindowLeftPx
        val localRight = bounds.right - workspaceWindowLeftPx
        val isVertical = bounds.height > bounds.width
        isVertical && localLeft > 0f && localRight < windowWidthPx && localRight > localLeft
    } ?: return null
    return with(density) {
        NoteWorkspaceHingePlacement(
            left = (hinge.left - workspaceWindowLeftPx).toDp(),
            gap = (hinge.right - hinge.left).toDp(),
        )
    }
}
