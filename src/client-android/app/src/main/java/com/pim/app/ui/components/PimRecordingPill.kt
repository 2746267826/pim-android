package com.pim.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MicNone
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.recording.recordingDuration
import com.pim.app.ui.theme.PimTheme
import kotlinx.coroutines.delay

private const val RecordingIdleCollapseMillis = 5_000L

/**
 * The single active-recording control. It starts expanded, collapses after five seconds without
 * interaction, and keeps the latest recording phase visible when expanded again.
 */
@Composable
fun PimRecordingPill(
    state: RecordingState,
    noteTitle: String,
    onPauseOrResume: () -> Unit,
    modifier: Modifier = Modifier,
    onDetails: (() -> Unit)? = null,
    onContinueInterrupted: (() -> Unit)? = null,
    onStartNew: (() -> Unit)? = null,
    canStartNew: Boolean = true,
    compact: Boolean = false,
    onExpandedHeightChange: (Dp) -> Unit = {},
) {
    val session = state.session ?: return
    val title = noteTitle.ifBlank { "未命名记录" }
    val density = LocalDensity.current
    var expanded by rememberSaveable(session.id) { mutableStateOf(true) }
    var interactionCount by rememberSaveable(session.id) { mutableStateOf(0) }

    LaunchedEffect(expanded, interactionCount) {
        if (expanded) {
            delay(RecordingIdleCollapseMillis)
            expanded = false
        }
    }

    val interact: () -> Unit = { interactionCount++ }
    val expand: () -> Unit = {
        expanded = true
        interactionCount++
    }
    val collapse: () -> Unit = {
        expanded = false
        interactionCount++
    }
    if (!expanded) {
        LaunchedEffect(session.id) { onExpandedHeightChange(0.dp) }
        CollapsedRecordingControl(
            state = state,
            session = session,
            title = title,
            onExpand = expand,
            modifier = modifier,
        )
    } else {
        ExpandedRecordingControl(
            state = state,
            session = session,
            title = title,
            onPauseOrResume = {
                interact()
                onPauseOrResume()
            },
            onDetails = onDetails?.let { details ->
                {
                    interact()
                    details()
                }
            },
            onContinueInterrupted = onContinueInterrupted?.let { continueRecording ->
                {
                    interact()
                    continueRecording()
                }
            },
            onStartNew = onStartNew?.let { startNew ->
                {
                    interact()
                    startNew()
                }
            },
            canStartNew = canStartNew,
            onCollapse = collapse,
            compact = compact,
            onMeasuredHeight = { heightPx ->
                onExpandedHeightChange(with(density) { heightPx.toDp() })
            },
            modifier = modifier,
        )
    }
}

/**
 * The recording entry before this note owns a session. It intentionally uses the same overlaid
 * position as [PimRecordingPill] but never renders at the same time as the active control.
 */
@Composable
fun PimRecordingEntry(
    recording: RecordingState,
    activeOtherTitle: String?,
    canRecord: Boolean,
    onRecord: () -> Unit,
    modifier: Modifier = Modifier,
    onContinueInterrupted: () -> Unit = {},
    interruptedSession: RecordingSession? = null,
) {
    val d = PimTheme.dimensions
    PimFloatingSurface(modifier.testTag("recording-entry")) {
        if (interruptedSession != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = onContinueInterrupted,
                    enabled = canRecord,
                    contentPadding = PaddingValues(horizontal = d.spaceMedium),
                    modifier = Modifier.heightIn(min = d.minimumTouchTarget)
                        .testTag("note-continue-interrupted-recording"),
                ) {
                    Icon(Icons.Default.PlayArrow, null, Modifier.size(d.iconSize))
                    Spacer(Modifier.width(d.spaceExtraSmall))
                    Text("继续本次录音", maxLines = 1)
                }
                TextButton(
                    onClick = onRecord,
                    enabled = canRecord,
                    contentPadding = PaddingValues(horizontal = d.spaceMedium),
                    modifier = Modifier.heightIn(min = d.minimumTouchTarget)
                        .testTag("note-start-recording"),
                ) {
                    Text("新录音", maxLines = 1)
                }
            }
        } else {
            TextButton(
                onClick = onRecord,
                enabled = canRecord,
                contentPadding = PaddingValues(horizontal = d.spaceMedium),
                modifier = Modifier.heightIn(min = d.minimumTouchTarget)
                    .testTag("note-start-recording"),
            ) {
                Icon(Icons.Default.MicNone, null, Modifier.size(d.iconSize))
                Spacer(Modifier.width(d.spaceSmall))
                Text(
                    when {
                        recording.preparing -> "正在开启"
                        activeOtherTitle != null -> "《$activeOtherTitle》正在录音"
                        else -> "开始录音"
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun CollapsedRecordingControl(
    state: RecordingState,
    session: RecordingSession,
    title: String,
    onExpand: () -> Unit,
    modifier: Modifier,
) {
    val d = PimTheme.dimensions
    val status = recordingStatusLabel(state, session)
    PimFloatingSurface(modifier.testTag("recording-pill")) {
        Box(
            Modifier.size(d.minimumTouchTarget)
                .testTag("recording-pill-collapsed")
                .focusable()
                .onPreviewKeyEvent { event ->
                    val keyboardActivation = event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar)
                    if (keyboardActivation) onExpand()
                    keyboardActivation
                }
                .clickable(
                    role = Role.Button,
                    onClickLabel = "展开录音控件",
                    onClick = onExpand,
                )
                .semantics {
                    contentDescription = "展开录音控件：$title，$status"
                },
            contentAlignment = Alignment.Center,
        ) {
            RecordingWaveform(
                state = state,
                session = session,
                accessibilityLabel = null,
                modifier = Modifier.size(d.recordingWaveWidth, d.recordingWaveHeight)
                    .testTag("recording-pill-waveform"),
            )
        }
    }
}

@Composable
private fun ExpandedRecordingControl(
    state: RecordingState,
    session: RecordingSession,
    title: String,
    onPauseOrResume: () -> Unit,
    onDetails: (() -> Unit)?,
    onContinueInterrupted: (() -> Unit)?,
    onStartNew: (() -> Unit)?,
    canStartNew: Boolean,
    onCollapse: () -> Unit,
    compact: Boolean,
    onMeasuredHeight: (Int) -> Unit,
    modifier: Modifier,
) {
    val d = PimTheme.dimensions
    val paused = session.phase == RecordingPhase.Paused
    val status = recordingStatusLabel(state, session)
    val statusColor = when (session.phase) {
        RecordingPhase.Paused -> MaterialTheme.colorScheme.onSurfaceVariant
        RecordingPhase.Interrupted -> MaterialTheme.colorScheme.error
        RecordingPhase.Completed -> MaterialTheme.colorScheme.onSurfaceVariant
        RecordingPhase.Recording -> MaterialTheme.colorScheme.primary
    }
    PimFloatingSurface(
        modifier = modifier.testTag("recording-pill"),
        shape = if (compact) MaterialTheme.shapes.extraLarge else CircleShape,
    ) {
        if (compact) {
            Column(
                Modifier.defaultMinSize(minHeight = d.minimumTouchTarget)
                    .onSizeChanged { onMeasuredHeight(it.height) }
                    .padding(horizontal = d.spaceMedium, vertical = d.spaceSmall),
                verticalArrangement = Arrangement.spacedBy(d.spaceExtraSmall),
            ) {
                RecordingInfo(
                    state = state,
                    session = session,
                    title = title,
                    status = status,
                    statusColor = statusColor,
                    onDetails = onDetails,
                    compact = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RecordingActions(
                        paused = paused,
                        session = session,
                        onPauseOrResume = onPauseOrResume,
                        onContinueInterrupted = onContinueInterrupted,
                        onStartNew = onStartNew,
                        canStartNew = canStartNew,
                        onCollapse = onCollapse,
                    )
                }
            }
        } else {
            Row(
                Modifier.widthIn(max = 360.dp)
                    .defaultMinSize(minHeight = d.minimumTouchTarget)
                    .onSizeChanged { onMeasuredHeight(it.height) }
                    .padding(start = d.spaceMedium, end = d.spaceExtraSmall, top = d.spaceSmall, bottom = d.spaceSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RecordingInfo(
                    state = state,
                    session = session,
                    title = title,
                    status = status,
                    statusColor = statusColor,
                    onDetails = onDetails,
                    compact = false,
                    modifier = Modifier.weight(1f, fill = false),
                )
                RecordingActions(
                    paused = paused,
                    session = session,
                    onPauseOrResume = onPauseOrResume,
                    onContinueInterrupted = onContinueInterrupted,
                    onStartNew = onStartNew,
                    canStartNew = canStartNew,
                    onCollapse = onCollapse,
                )
            }
        }
    }
}

@Composable
private fun RecordingInfo(
    state: RecordingState,
    session: RecordingSession,
    title: String,
    status: String,
    statusColor: Color,
    onDetails: (() -> Unit)?,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = PimTheme.dimensions
    Column(
        modifier.then(
            if (onDetails != null) {
                Modifier.clickable(
                    onClickLabel = "查看本篇录音",
                    onClick = onDetails,
                )
            } else {
                Modifier
            },
        ),
        verticalArrangement = Arrangement.spacedBy(d.spaceExtraSmall),
    ) {
        Text(
            title,
            Modifier.testTag("recording-title"),
            style = MaterialTheme.typography.titleSmall,
            maxLines = if (compact) 2 else 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            RecordingWaveform(
                state = state,
                session = session,
                accessibilityLabel = waveformAccessibilityLabel(session),
                modifier = Modifier.size(d.recordingWaveWidth, d.recordingWaveHeight)
                    .testTag("recording-pill-waveform"),
            )
            Text(
                recordingDuration(session.durationMillis),
                Modifier.testTag("recording-duration"),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
            if (!compact) {
                Text(
                    status,
                    Modifier.testTag("recording-state"),
                    color = statusColor,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (compact) {
            Text(
                status,
                Modifier.testTag("recording-state"),
                color = statusColor,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun RecordingActions(
    paused: Boolean,
    session: RecordingSession,
    onPauseOrResume: () -> Unit,
    onContinueInterrupted: (() -> Unit)?,
    onStartNew: (() -> Unit)?,
    canStartNew: Boolean,
    onCollapse: () -> Unit,
) {
    val d = PimTheme.dimensions
    if (session.active) {
        IconButton(
            onClick = onPauseOrResume,
            modifier = Modifier.size(d.minimumTouchTarget).testTag("recording-pause-resume"),
        ) {
            Icon(
                if (paused) Icons.Default.PlayArrow else Icons.Default.Pause,
                if (paused) "继续录音" else "暂停录音",
            )
        }
    } else if (session.phase == RecordingPhase.Interrupted && session.canContinue && onContinueInterrupted != null) {
        IconButton(
            onClick = onContinueInterrupted,
            modifier = Modifier.size(d.minimumTouchTarget).testTag("recording-continue"),
        ) {
            Icon(Icons.Default.PlayArrow, "继续本次录音")
        }
    }
    if (!session.active && onStartNew != null) {
        IconButton(
            onClick = onStartNew,
            enabled = canStartNew,
            modifier = Modifier.size(d.minimumTouchTarget).testTag("note-start-recording"),
        ) {
            Icon(Icons.Default.MicNone, "开始新录音")
        }
    }
    IconButton(
        onClick = onCollapse,
        modifier = Modifier.size(d.minimumTouchTarget).testTag("recording-collapse"),
    ) {
        Icon(Icons.Default.KeyboardArrowDown, "收起录音控件")
    }
}

@Composable
private fun RecordingWaveform(
    state: RecordingState,
    session: RecordingSession,
    accessibilityLabel: String?,
    modifier: Modifier,
) {
    val borderWidth = PimTheme.dimensions.borderWidth
    val waveformColor = when (session.phase) {
        RecordingPhase.Paused, RecordingPhase.Completed -> MaterialTheme.colorScheme.onSurfaceVariant
        RecordingPhase.Interrupted -> MaterialTheme.colorScheme.error
        RecordingPhase.Recording -> MaterialTheme.colorScheme.primary
    }
    val semanticsModifier = if (accessibilityLabel == null) modifier else modifier.semantics {
        contentDescription = accessibilityLabel
    }
    Canvas(semanticsModifier) {
        val bars = 12
        val peaks = if (session.active) state.peaks.takeLast(bars) else emptyList()
        repeat(bars) { index ->
            val x = size.width * (index + 0.5f) / bars
            val height = maxOf(
                borderWidth.toPx(),
                size.height * (peaks.getOrNull(index) ?: 0f).coerceIn(0f, 1f),
            )
            drawLine(
                waveformColor,
                Offset(x, (size.height - height) / 2),
                Offset(x, (size.height + height) / 2),
                strokeWidth = size.width / (bars * 2),
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun recordingStatusLabel(state: RecordingState, session: RecordingSession): String = when {
    session.phase == RecordingPhase.Paused -> "已暂停"
    session.phase == RecordingPhase.Interrupted && session.canContinue -> "录音已中断 · 可继续"
    session.phase == RecordingPhase.Interrupted -> "录音已中断"
    session.phase == RecordingPhase.Completed -> "录音已保存本机"
    state.autoResumed -> "已自动续接 · 内部第 ${session.currentSegment} 段"
    else -> "录音中 · 内部第 ${session.currentSegment} 段"
}

private fun waveformAccessibilityLabel(session: RecordingSession): String = when (session.phase) {
    RecordingPhase.Paused -> "录音已暂停"
    RecordingPhase.Interrupted -> "录音已中断"
    RecordingPhase.Completed -> "录音已保存"
    RecordingPhase.Recording -> "实际音频输入波形"
}
