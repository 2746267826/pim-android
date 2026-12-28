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

    /**
     * Material Adaptive reports hinge bounds in window pixels. The workspace inserts the
     * separating hinge width between panes so neither pane renders under a vertical fold.
     */
    fun verticalHingeGap(windowWidth: Dp, density: Density): Dp {
        val windowWidthPx = with(density) { windowWidth.toPx() }
        val hinge = directive.excludedBounds.firstOrNull { bounds ->
            bounds.left > 0f && bounds.right < windowWidthPx && bounds.right > bounds.left
        } ?: return 0.dp
        return with(density) { (hinge.right - hinge.left).toDp() }
    }
}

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

internal fun separatingVerticalHingeGap(
    excludedBounds: List<Rect>,
    windowWidth: Dp,
    density: Density,
): Dp {
    val windowWidthPx = with(density) { windowWidth.toPx() }
    val hinge = excludedBounds.firstOrNull { bounds ->
        bounds.left > 0f && bounds.right < windowWidthPx && bounds.right > bounds.left
    } ?: return 0.dp
    return with(density) { (hinge.right - hinge.left).toDp() }
}
