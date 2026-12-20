package com.pim.app.ui.tracks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pim.core.contract.MobileLocationAnalyticsOverviewResponse
import com.pim.core.contract.MobileLocationPathPointDto
import com.pim.core.contract.MobileLocationPointDto
import com.pim.core.contract.MobileLocationSegmentDto
import com.pim.core.contract.MobileLocationTrackDto
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun LocationHistoryContent(
    state: LocationHistoryUiState,
    onStartDateChange: (String) -> Unit,
    onEndDateChange: (String) -> Unit,
    onDeviceChange: (String?) -> Unit,
    onSearch: () -> Unit,
    onOpenSegment: (MobileLocationTrackDto, MobileLocationSegmentDto) -> Unit,
    onLoadMore: () -> Unit,
    onOpenLegacy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val deviceNames = remember(state.devices, state.points, state.tracks) {
        buildMap<String, String> {
            // Older points and tracks can outlive their entry in the managed device list.
            state.devices.forEach { device ->
                put(device.deviceId, device.displayName.ifBlank { device.model.ifBlank { device.deviceId } })
            }
            state.points.forEach { point -> getOrPut(point.deviceId) { point.deviceId } }
            state.tracks.forEach { track -> getOrPut(track.deviceId) { track.deviceId } }
        }
    }
    var preferTracks by remember { mutableStateOf(false) }
    val showTracks = state.tracks.isNotEmpty() && (preferTracks || state.points.isEmpty())
    LazyColumn(
        modifier = modifier.fillMaxWidth().testTag("location-history"),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "filters") {
            Column {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.startDate,
                        onValueChange = onStartDateChange,
                        label = { Text("开始日期") },
                        placeholder = { Text("YYYY-MM-DD") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("location-history-start-date"),
                    )
                    OutlinedTextField(
                        value = state.endDate,
                        onValueChange = onEndDateChange,
                        label = { Text("结束日期") },
                        placeholder = { Text("YYYY-MM-DD") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("location-history-end-date"),
                    )
                }
                DeviceFilter(state.selectedDeviceId, deviceNames, onDeviceChange)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Button(onClick = onSearch, modifier = Modifier.testTag("location-history-search")) {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                        Text("查询（最多 7 天）")
                    }
                    TextButton(onClick = onOpenLegacy) { Text("旧版轨迹页") }
                }
            }
        }
        state.error?.let { error ->
            item { Text(error, color = MaterialTheme.colorScheme.error) }
        }
        state.message?.let { message -> item { Text(message) } }
        if (state.loading) item { CircularProgressIndicator() }
        state.overview?.let { overview ->
            item(key = "overview") { LocationOverview(overview) }
        }
        if (state.points.isNotEmpty() && state.tracks.isNotEmpty()) {
            item(key = "tabs") {
                TabRow(selectedTabIndex = if (showTracks) 1 else 0) {
                    Tab(
                        selected = !showTracks,
                        onClick = { preferTracks = false },
                        text = { Text("定位点") },
                    )
                    Tab(
                        selected = showTracks,
                        onClick = { preferTracks = true },
                        text = { Text("轨迹（${state.totalTrackCount}）") },
                        modifier = Modifier.testTag("location-history-tracks"),
                    )
                }
            }
        }
        if (showTracks) {
            trackResults(state, deviceNames, onOpenSegment, onLoadMore)
        } else {
            if (state.points.size == LOCATION_HISTORY_RECENT_POINTS_LIMIT) {
                item {
                    Text(
                        "显示最近 $LOCATION_HISTORY_RECENT_POINTS_LIMIT 个定位点，可缩小日期范围或筛选设备。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            items(state.points, key = { "history-${it.id}" }) { point ->
                LocationPoint(point, deviceNames[point.deviceId] ?: point.deviceId)
            }
        }
    }
}

@Composable
private fun DeviceFilter(
    selectedDeviceId: String?,
    deviceNames: Map<String, String>,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember(deviceNames) { mutableStateOf(false) }
    val selectedName = selectedDeviceId?.let { deviceNames[it] ?: it } ?: "全部设备"
    Column {
        TextButton(onClick = { expanded = true }, modifier = Modifier.testTag("location-history-device-filter")) {
            Text("设备：$selectedName")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("全部设备") },
                onClick = {
                    expanded = false
                    onSelect(null)
                },
            )
            deviceNames.forEach { (id, name) ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        expanded = false
                        onSelect(id)
                    },
                )
            }
        }
    }
}

@Composable
private fun LocationOverview(overview: MobileLocationAnalyticsOverviewResponse) {
    Card(Modifier.fillMaxWidth().testTag("location-history-overview")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("区间统计", style = MaterialTheme.typography.titleMedium)
            Text("里程 ${formatDistance(overview.distanceMeters)} · 停留 ${overview.stayCount} 次")
            Text(
                "可用定位点 ${overview.usablePointCount} / ${overview.pointCount} · 质量问题 ${overview.qualityIssueCount} 项",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun LocationPoint(point: MobileLocationPointDto, deviceName: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("${formatUtc(point.recordedAtUtc)} · $deviceName", fontWeight = FontWeight.SemiBold)
        Text(
            "当前采用坐标：%.7f, %.7f".format(Locale.ROOT, point.latitude, point.longitude),
            style = MaterialTheme.typography.bodyMedium,
        )
        val source = when {
            point.quality == "suspected-drift" -> "疑似漂移，未计入主轨迹"
            point.sourceKind == "manual-fill" -> "手动补点"
            else -> point.provider
        }
        Text(
            "水平精度 %.1f 米 · %s".format(Locale.ROOT, point.horizontalAccuracyMeters, source),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun LazyListScope.trackResults(
    state: LocationHistoryUiState,
    deviceNames: Map<String, String>,
    onOpenSegment: (MobileLocationTrackDto, MobileLocationSegmentDto) -> Unit,
    onLoadMore: () -> Unit,
) {
    if (state.totalTrackCount > state.tracks.size) {
        item {
            Text("共 ${state.totalTrackCount} 条轨迹，显示前 ${state.tracks.size} 条。", style = MaterialTheme.typography.bodySmall)
        }
    }
    state.tracks.forEach { track ->
        val deviceName = deviceNames[track.deviceId] ?: track.deviceId
        item(key = "track-${track.id}") {
            TrackCard(track, deviceName, state.selectedSegment?.id, onOpenSegment)
        }
        val segment = state.selectedSegment
        if (segment != null && state.selectedTrack?.id == track.id) {
            item(key = "segment-${segment.id}") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("轨迹段详情", style = MaterialTheme.typography.titleMedium)
                    Text("${formatUtc(segment.startUtc)} – ${formatUtc(segment.endUtc)} · ${formatDistance(segment.distanceMeters)}")
                    Text("轨迹示意：${coordinateSummary(segment.path)}", style = MaterialTheme.typography.bodySmall)
                }
            }
            items(state.detailPoints, key = { "detail-${it.id}" }) { point ->
                LocationPoint(point, deviceName)
            }
            item(key = "pagination-${segment.id}") {
                when {
                    state.detailLoading -> CircularProgressIndicator()
                    state.detailError != null -> Column {
                        Text(state.detailError, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = {
                            if (state.detailHasMore) onLoadMore() else onOpenSegment(track, segment)
                        }) { Text("重试读取轨迹点") }
                    }
                    state.detailHasMore -> Button(onClick = onLoadMore) {
                        Text("加载下一页坐标（每页 $LOCATION_HISTORY_POINTS_PAGE_SIZE 点）")
                    }
                    state.detailPoints.isEmpty() -> Text("该轨迹段暂无定位点，请重新查询最新轨迹。")
                    state.detailPoints.size == LOCATION_HISTORY_MAX_DETAIL_POINTS ->
                        Text("单段最多显示 $LOCATION_HISTORY_MAX_DETAIL_POINTS 个定位点。")
                    else -> Text("已显示 ${state.detailPoints.size} 个定位点。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun TrackCard(
    track: MobileLocationTrackDto,
    deviceName: String,
    selectedSegmentId: String?,
    onOpenSegment: (MobileLocationTrackDto, MobileLocationSegmentDto) -> Unit,
) {
    Card(Modifier.fillMaxWidth().testTag("location-track-${track.id}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(deviceName, fontWeight = FontWeight.SemiBold)
            Text("${formatUtc(track.startUtc)} – ${formatUtc(track.endUtc)}")
            Text("距离 ${formatDistance(track.distanceMeters)} · ${track.durationSeconds / 60} 分钟 · ${track.pointCount} 点")
            track.segments.forEach { segment ->
                val kind = when (segment.kind) {
                    "move" -> "移动"
                    "stay" -> "停留"
                    else -> segment.kind
                }
                TextButton(onClick = { onOpenSegment(track, segment) }) {
                    val action = if (segment.id == selectedSegmentId) "当前轨迹段" else "查看轨迹段"
                    Text("$action · $kind · ${formatUtc(segment.startUtc)}")
                }
            }
        }
    }
}

private fun coordinateSummary(path: List<MobileLocationPathPointDto>): String =
    if (path.isEmpty()) "服务端未提供轨迹简化点"
    else path.take(8).joinToString(" → ") {
        "%.4f,%.4f".format(Locale.ROOT, it.latitude, it.longitude)
    } + if (path.size > 8) " …（共 ${path.size} 点）" else ""

private val locationTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

private fun formatUtc(value: String): String = runCatching {
    locationTimeFormatter.withZone(ZoneId.systemDefault()).format(Instant.parse(value))
}.getOrDefault(value)

private fun formatDistance(meters: Double): String =
    if (meters >= 1000) "%.2f 公里".format(Locale.ROOT, meters / 1000) else "${meters.toInt()} 米"
