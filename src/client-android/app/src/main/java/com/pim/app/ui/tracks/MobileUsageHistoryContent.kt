package com.pim.app.ui.tracks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.pim.core.contract.DeviceListDto
import com.pim.core.contract.MobileAppUsageSummaryDto
import com.pim.core.contract.MobileTimelineItemDto
import com.pim.core.contract.MobileTimelineResponse
import com.pim.core.contract.MobileUsageSummaryResponse
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class MobileFallbackApp(
    val packageName: String,
    val displayName: String,
    val seconds: Long,
    val source: String,
)

internal data class MobileUsageDaySections(
    val eventSessions: List<MobileTimelineItemDto>,
    val fallbackApps: List<MobileFallbackApp>,
    val fallbackSeconds: Long,
    val fallbackOnly: Boolean,
    val hasFallback: Boolean,
)

internal fun mobileUsageDaySections(
    summary: MobileUsageSummaryResponse,
    timeline: MobileTimelineResponse,
): MobileUsageDaySections {
    val candidateItems = timeline.items.ifEmpty { timeline.sessions }
    val eventSessions = candidateItems
        .filter { it.kind == "session" }
        .distinctBy { it.id }
    val fallbackItems = timeline.items
        .filter { it.kind == "fallback" }
        .ifEmpty { timeline.fallbackSummaries }
    val summaryApps = summary.appRanking.filter { it.foregroundSeconds > 0 }
    val fallbackSummaryApps = summaryApps.filter { it.isFallbackSource() }
    val fallbackApps = if (fallbackSummaryApps.isNotEmpty()) {
        fallbackSummaryApps.map {
            MobileFallbackApp(
                packageName = it.packageName,
                displayName = it.displayName,
                seconds = it.foregroundSeconds,
                source = it.source,
            )
        }
    } else {
        fallbackItems
            .groupBy { it.packageName }
            .map { (packageName, rows) ->
                MobileFallbackApp(
                    packageName = packageName,
                    displayName = rows.first().displayName,
                    seconds = rows.sumOf { it.durationSeconds },
                    source = "fallback",
                )
            }
            .sortedByDescending { it.seconds }
    }
    val fallbackSeconds = summary.fallbackForegroundSeconds.takeIf { it > 0 }
        ?: fallbackItems.sumOf { it.durationSeconds }.takeIf { it > 0 }
        ?: summary.totalForegroundSeconds.takeIf { fallbackSummaryApps.isNotEmpty() }
        ?: 0L
    val hasFallback = summary.fallbackForegroundSeconds > 0 ||
        fallbackItems.isNotEmpty() ||
        fallbackApps.isNotEmpty()
    val hasKnownEvents = eventSessions.isNotEmpty() ||
        timeline.sessions.any { it.kind == "session" }
    return MobileUsageDaySections(
        eventSessions = eventSessions,
        fallbackApps = fallbackApps,
        fallbackSeconds = fallbackSeconds,
        fallbackOnly = !hasKnownEvents &&
            (timeline.sessionTotalCount ?: 0) <= 0 &&
            hasFallback,
        hasFallback = hasFallback,
    )
}

@Composable
internal fun MobileUsageHistoryContent(
    modifier: Modifier = Modifier,
    state: MobileUsageHistoryUiState,
    onStartDateChange: (String) -> Unit,
    onEndDateChange: (String) -> Unit,
    onDeviceChange: (String?) -> Unit,
    onSearch: () -> Unit,
    onLoadMore: (java.time.LocalDate) -> Unit,
    onRetryDevice: (java.time.LocalDate, String) -> Unit,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = state.startDate,
                onValueChange = onStartDateChange,
                label = { Text("开始日期") },
                placeholder = { Text("YYYY-MM-DD") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("mobile-usage-start-date"),
            )
            OutlinedTextField(
                value = state.endDate,
                onValueChange = onEndDateChange,
                label = { Text("结束日期") },
                placeholder = { Text("YYYY-MM-DD") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("mobile-usage-end-date"),
            )
        }
        DeviceFilter(
            selectedDeviceId = state.selectedDeviceId,
            devices = state.devices,
            onSelect = onDeviceChange,
        )
        Text(
            if (state.selectedDeviceId == null) {
                "范围：全部设备 · 各设备分别累计，未跨设备去重"
            } else {
                val name = state.devices.firstOrNull { it.deviceId == state.selectedDeviceId }?.displayName
                    ?: "所选设备"
                "范围：$name（单设备）"
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("mobile-usage-scope"),
        )
        Button(onClick = onSearch, enabled = !state.loading, modifier = Modifier.testTag("mobile-usage-search")) {
            Text("查询手机使用（最多 7 天）")
        }
        state.error?.let { error ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("mobile-usage-refresh-error"),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onSearch,
                    enabled = !state.loading,
                    modifier = Modifier.testTag("mobile-usage-refresh-retry"),
                ) {
                    Text("重试")
                }
            }
        }
        state.message?.let { Text(it, modifier = Modifier.padding(vertical = 8.dp)) }
        if (state.loading) CircularProgressIndicator(Modifier.padding(12.dp))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.days, key = { it.date.toString() }) { day ->
                MobileUsageDayCard(
                    day = day,
                    allDevices = state.selectedDeviceId == null,
                    devices = state.devices,
                    onLoadMore = onLoadMore,
                    onRetryDevice = onRetryDevice,
                )
            }
        }
    }
}

@Composable
private fun MobileUsageDayCard(
    day: MobileUsageHistoryDay,
    allDevices: Boolean,
    devices: List<DeviceListDto>,
    onLoadMore: (java.time.LocalDate) -> Unit,
    onRetryDevice: (java.time.LocalDate, String) -> Unit,
) {
    Card(Modifier.fillMaxWidth().testTag("mobile-usage-day-${day.date}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(day.date.toString(), fontWeight = FontWeight.SemiBold)
            day.error?.let { error ->
                SummaryErrorBlock(
                    message = error,
                    date = day.date,
                    retryEnabled = !day.loadingMore,
                    onRetry = onLoadMore,
                )
            }
            if (allDevices) {
                AllDevicesDay(day, onLoadMore, onRetryDevice)
            } else {
                SingleDeviceDay(day, devices, onLoadMore)
            }
        }
    }
}

@Composable
private fun AllDevicesDay(
    day: MobileUsageHistoryDay,
    onLoadMore: (java.time.LocalDate) -> Unit,
    onRetryDevice: (java.time.LocalDate, String) -> Unit,
) {
    Text(
        "全部设备 · 各设备分别累计",
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.testTag("mobile-usage-all-device-scope"),
    )
    if (day.deviceTotals.isEmpty() && day.error == null) {
        Text("未返回设备使用记录。", style = MaterialTheme.typography.bodySmall)
    }
    day.deviceTotals.forEach { total ->
        Column(
            Modifier.fillMaxWidth().padding(vertical = 3.dp)
                .testTag("mobile-usage-device-total-${total.deviceId}"),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                if (total.hasUsage) {
                    "${total.displayName} · 累计 ${formatUsageDuration(total.totalSeconds)}"
                } else {
                    "${total.displayName} · 暂无使用记录"
                },
            )
            val detail = buildList {
                if (total.fallbackOnly) add("仅有时长汇总")
                if (total.eventSessionCount > 0) add("事件会话 ${total.eventSessionCount} 个")
                else if (total.timelineSessionTotalCount > 0) {
                    add("服务端确认事件 ${total.timelineSessionTotalCount} 个")
                }
                if (total.fallbackSeconds > 0) add("时长汇总 ${formatUsageDuration(total.fallbackSeconds)}")
            }.joinToString(" · ")
            if (detail.isNotEmpty()) {
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
            if (total.truncated) {
                Text(
                    if (total.reportedTotalSeconds != null) {
                        "时间线明细超过客户端单日上限，事件明细可能不完整。"
                    } else {
                        "记录超过客户端单日上限，累计可能不完整。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            total.error?.let {
                Text(
                    "读取失败：$it",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                DeviceRetryButton(day, total.deviceId, onRetryDevice)
            }
            total.detailError?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                DeviceRetryButton(day, total.deviceId, onRetryDevice)
            }
        }
    }
    if (day.error == null && day.deviceTotals.any { it.error != null || it.detailError != null }) {
        TextButton(
            onClick = { onLoadMore(day.date) },
            enabled = !day.loadingMore,
            modifier = Modifier.testTag("mobile-usage-retry-${day.date}"),
        ) {
            Text(if (day.loadingMore) "正在重试…" else "重试")
        }
    }
    Text(
        "选择单台设备后查看真实事件时段与会话下钻。",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("mobile-usage-all-device-hint"),
    )
}

@Composable
private fun DeviceRetryButton(
    day: MobileUsageHistoryDay,
    deviceId: String,
    onRetryDevice: (java.time.LocalDate, String) -> Unit,
) {
    TextButton(
        onClick = { onRetryDevice(day.date, deviceId) },
        enabled = !day.loadingMore,
        modifier = Modifier.testTag("mobile-usage-device-retry-$deviceId"),
    ) {
        Text(if (day.loadingMore) "正在重试…" else "重试此设备")
    }
}

@Composable
private fun SingleDeviceDay(
    day: MobileUsageHistoryDay,
    devices: List<DeviceListDto>,
    onLoadMore: (java.time.LocalDate) -> Unit,
) {
    val summary = day.summary
    val timeline = day.timeline
    if (summary == null || timeline == null) {
        if (day.error == null) {
            Text("该日没有可显示的手机使用记录。", style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    val sections = mobileUsageDaySections(summary, timeline)
    Text(
        "汇总应用 ${summary.appsUsed} 个 · 事件会话 ${sections.eventSessions.size} 个 · " +
            "汇总切换 ${summary.appSwitchCount} 次 · " +
            "完整度 ${(summary.completeness * 100).toInt()}%",
        style = MaterialTheme.typography.bodySmall,
    )
    if (sections.hasFallback) {
        Text(
            if (sections.fallbackOnly) "仅有时长汇总" else "含时长汇总（与事件时段分开）",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.testTag("mobile-usage-fallback-notice"),
        )
        Text(
            "汇总累计时长（约）${formatUsageDuration(sections.fallbackSeconds)}",
            modifier = Modifier.testTag("mobile-usage-fallback-total"),
        )
        sections.fallbackApps.take(MOBILE_USAGE_HISTORY_MAX_APPS_PER_DAY).forEach { app ->
            Text(
                "${app.displayName} · 累计 约${formatUsageDuration(app.seconds)}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (sections.fallbackOnly) {
            Text(
                "系统只返回窗口累计时长，没有可确认的具体使用时段。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (sections.eventSessions.isNotEmpty()) {
        Text(
            "使用时段（真实事件）",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.testTag("mobile-usage-session-section"),
        )
        sections.eventSessions.forEach { item ->
            SessionRow(item, devices)
        }
    } else if (sections.hasFallback) {
        Text(
            if ((timeline.sessionTotalCount ?: 0) > 0) {
                "当前页没有真实事件时段，可读取更多记录。"
            } else {
                "没有可确认的具体使用时段。"
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("mobile-usage-session-empty"),
        )
    } else {
        Text(
            "该日没有可确认的手机使用记录。",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    val page = timeline.page ?: 1
    if (timeline.hasMore == true && page < MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY) {
        TextButton(
            onClick = { onLoadMore(day.date) },
            enabled = !day.loadingMore,
            modifier = Modifier.testTag("mobile-usage-load-more-${day.date}"),
        ) {
            Text(if (day.loadingMore) "正在读取…" else "读取更多记录")
        }
    } else if (timeline.hasMore == true) {
        Text(
            "客户端单日最多加载 ${MOBILE_USAGE_HISTORY_MAX_PAGES_PER_DAY * MOBILE_USAGE_HISTORY_PAGE_SIZE} 条；" +
                "服务端仍有更多记录，请缩小日期或设备范围。",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun SessionRow(
    item: MobileTimelineItemDto,
    devices: List<DeviceListDto>,
) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .padding(vertical = 3.dp)
            .testTag("mobile-usage-session-${item.id}"),
    ) {
        Text(
            "${item.displayName.ifBlank { item.packageName }} · " +
                "${formatUsageTimeRange(item.start, item.end)} · ${formatUsageDuration(item.durationSeconds)}",
            modifier = Modifier.testTag("mobile-usage-session-time-${item.id}"),
        )
        Text("来源：事件", style = MaterialTheme.typography.bodySmall)
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.testTag("mobile-usage-details-${item.id}"),
        ) {
            Text(if (expanded) "收起会话" else "查看会话")
        }
        if (expanded) {
            Text("开始：${formatUsageTimestamp(item.start)}", style = MaterialTheme.typography.bodySmall)
            Text(
                "结束：${item.end?.let(::formatUsageTimestamp) ?: "进行中"}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("应用包：${item.packageName}", style = MaterialTheme.typography.bodySmall)
            Text(
                "设备：${devices.firstOrNull { it.deviceId == item.deviceId }?.displayName ?: "所选设备"}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "来源：${item.source} · 置信度 ${(item.confidence * 100).toInt()}%",
                style = MaterialTheme.typography.bodySmall,
            )
            if (item.reason.isNotBlank()) {
                Text("说明：${item.reason}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SummaryErrorBlock(
    message: String,
    date: java.time.LocalDate,
    retryEnabled: Boolean,
    onRetry: (java.time.LocalDate) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("mobile-usage-day-error-$date"),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            message,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = { onRetry(date) },
            enabled = retryEnabled,
            modifier = Modifier.testTag("mobile-usage-day-retry-$date"),
        ) {
            Text("重试")
        }
    }
}

@Composable
private fun DeviceFilter(
    selectedDeviceId: String?,
    devices: List<DeviceListDto>,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedName = devices.firstOrNull { it.deviceId == selectedDeviceId }?.displayName ?: "全部设备"
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        TextButton(onClick = { expanded = true }, modifier = Modifier.testTag("mobile-usage-device-filter")) {
            Text("设备：$selectedName")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("全部设备") }, onClick = { onSelect(null); expanded = false })
            devices.forEach { device ->
                DropdownMenuItem(
                    text = { Text(device.displayName.ifBlank { device.model }) },
                    onClick = { onSelect(device.deviceId); expanded = false },
                )
            }
        }
    }
}

private fun MobileAppUsageSummaryDto.isFallbackSource(): Boolean {
    val normalized = source.lowercase(Locale.ROOT)
    return "fallback" in normalized || "summary" in normalized
}

private fun formatUsageDuration(seconds: Long): String {
    val duration = seconds.coerceAtLeast(0)
    val hours = duration / 3600
    val minutes = duration % 3600 / 60
    val remainingSeconds = duration % 60
    return when {
        hours > 0 -> "${hours}小时${minutes}分"
        minutes > 0 -> "${minutes}分${remainingSeconds}秒"
        else -> "${remainingSeconds}秒"
    }
}

private fun formatUsageTimestamp(value: String): String = runCatching {
    DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)
        .withZone(ZoneId.systemDefault())
        .format(Instant.parse(value))
}.getOrDefault(value)

private fun formatUsageTimeRange(start: String, end: String?): String {
    val startText = formatUsageTimestamp(start)
    val endText = end?.let(::formatUsageTimestamp) ?: return "$startText–进行中"
    return if (startText.length > 5 && endText.length > 5 && startText.take(5) == endText.take(5)) {
        "$startText–${endText.substring(5).trimStart()}"
    } else {
        "$startText–$endText"
    }
}
