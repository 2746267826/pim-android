package com.pim.app.notes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pim.app.recording.RecordingPlaybackController
import com.pim.app.recording.RecordingPlaybackState
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingWaveform
import com.pim.app.recording.recordingDuration
import com.pim.app.ui.theme.PimTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun RecordingPlaybackPlayer(
    session: RecordingSession,
    playback: RecordingPlaybackState,
    enabled: Boolean,
    audioFiles: List<File>,
    onToggle: () -> Unit,
    onSeek: (RecordingSession, Long) -> Unit,
    onRate: (Float) -> Unit,
) {
    val d = PimTheme.dimensions
    val own = playback.sessionId == session.id
    val totalMillis = session.durationMillis
    val positionMillis = if (own) playback.positionMillis.coerceIn(0L, totalMillis) else 0L
    val playing = own && playback.playing
    val rate = if (own) playback.rate else RecordingPlaybackController.DEFAULT_RATE
    var peaks by remember(session.id, session.chunks, audioFiles) {
        mutableStateOf(emptyList<Float>())
    }
    var scrubMillis by remember(session.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(session.id, session.chunks, audioFiles) {
        peaks = withContext(Dispatchers.IO) {
            RecordingWaveform.peaks(session, audioFiles)
        }
    }
    val seekEnd = totalMillis.coerceAtLeast(1L).toFloat()
    val sliderValue = (scrubMillis ?: positionMillis.toFloat()).coerceIn(0f, seekEnd)
    val progress = if (totalMillis <= 0L) 0f
    else positionMillis.toFloat() / totalMillis.toFloat()
    val playedColor = MaterialTheme.colorScheme.primary
    val remainingColor = MaterialTheme.colorScheme.surfaceVariant

    Column(
        Modifier.fillMaxWidth().testTag("c16-playback-player-${session.id}"),
        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton(
                onClick = onToggle,
                enabled = enabled && totalMillis > 0L,
                modifier = Modifier.testTag("c16-playback-toggle-${session.id}"),
            ) {
                Icon(
                    if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (playing) "暂停回放" else "播放录音",
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                recordingDuration(positionMillis),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("c16-playback-position-${session.id}"),
            )
            Text(" / ", style = MaterialTheme.typography.bodySmall)
            Text(
                recordingDuration(totalMillis),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("c16-playback-duration-${session.id}"),
            )
            Spacer(Modifier.weight(1f))
            var rateMenu by remember { mutableStateOf(false) }
            Box {
                TextButton(
                    onClick = { rateMenu = true },
                    enabled = enabled && own && playback.active,
                    modifier = Modifier.testTag("c16-playback-rate-${session.id}"),
                ) {
                    Text(RecordingPlaybackController.rateLabel(rate))
                }
                DropdownMenu(expanded = rateMenu, onDismissRequest = { rateMenu = false }) {
                    RecordingPlaybackController.SUPPORTED_RATES.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(RecordingPlaybackController.rateLabel(option)) },
                            onClick = {
                                rateMenu = false
                                onRate(option)
                            },
                            modifier = Modifier.testTag("c16-playback-rate-option-$option"),
                        )
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(56.dp)) {
            Canvas(
                Modifier.fillMaxSize().testTag("c16-playback-waveform-${session.id}"),
            ) {
                val bars = peaks.ifEmpty { List(32) { 0.08f } }
                val gap = 2.dp.toPx()
                val width = ((size.width - gap * (bars.size - 1)) / bars.size).coerceAtLeast(1f)
                bars.forEachIndexed { index, peak ->
                    val height = (size.height * (0.12f + 0.88f * peak)).coerceIn(2f, size.height)
                    val x = index * (width + gap)
                    val played = (index + 0.5f) / bars.size <= progress
                    drawRoundRect(
                        color = if (played) playedColor else remainingColor,
                        topLeft = Offset(x, (size.height - height) / 2f),
                        size = Size(width, height),
                        cornerRadius = CornerRadius(width / 2f),
                    )
                }
            }
            Slider(
                value = sliderValue,
                onValueChange = { scrubMillis = it },
                onValueChangeFinished = {
                    scrubMillis?.let {
                        onSeek(session, (it * RecordingPolicy.SAMPLE_RATE / 1000f).toLong())
                    }
                    scrubMillis = null
                },
                valueRange = 0f..seekEnd,
                enabled = enabled && totalMillis > 0L,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = Color.Transparent,
                    inactiveTrackColor = Color.Transparent,
                ),
                modifier = Modifier.fillMaxWidth().align(Alignment.Center)
                    .testTag("c16-playback-progress-${session.id}"),
            )
        }
        if (own) playback.problem?.let { problem ->
            Text(
                problem,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
