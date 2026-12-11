@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.pim.app.nativework

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.pim.app.notes.NativeNotesActivity
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

internal class NativeReminderLink(val name: String?, val open: () -> Unit)

private enum class ReminderScope(val label: String) {
    Current("当前"), History("历史"), Other("其他"),
}

private val localMinute = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
private val localSecond = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
private val timeOrder = compareBy<NativeReminderAction, Instant?>(nullsLast()) { it.scheduledInstant }.thenBy { it.id }

private enum class ReminderRisk(val label: String, val detailsFirst: Boolean) {
    Low("低风险", false), Medium("中风险", true), High("高风险", true),
    Automatic("自动生成", false), LowRiskAction("低风险操作", false),
    FactChange("将更改 PIM 数据", true), External("涉及外部来源或写回", true),
    Destructive("涉及批量操作或删除", true), Unknown("风险级别未知", true),
}

private val NativeReminderAction.risk: ReminderRisk
    get() = when (riskLevel.lowercase(Locale.ROOT)) {
        "low" -> ReminderRisk.Low
        "medium" -> ReminderRisk.Medium
        "high" -> ReminderRisk.High
        "l0automaticartifact" -> ReminderRisk.Automatic
        "l1lowriskaction" -> ReminderRisk.LowRiskAction
        "l2pimfactchange" -> ReminderRisk.FactChange
        "l3externalsourceorwriteback" -> ReminderRisk.External
        "l4batchordestructivegovernance" -> ReminderRisk.Destructive
        else -> ReminderRisk.Unknown
    }

private val NativeReminderAction.objectLabel: String
    get() = when (relatedObjectType.lowercase(Locale.ROOT)) {
        "task" -> "任务"
        "event" -> "日程"
        "note" -> "笔记"
        "quicknote", "quick-note" -> "快速记录"
        "confirmation" -> "操作确认"
        else -> "对象"
    }

private fun NativeReminderAction.scheduledLabel(zone: ZoneId): String {
    val time = scheduledInstant?.atZone(zone)?.format(localMinute) ?: "时间未知"
    return when {
        reminderStatus == NativeReminderStatus.Dismissed -> "原定提醒时间：$time"
        isMissed -> "原定提醒时间（已错过）：$time"
        else -> "下一次提醒时间：$time"
    }
}

private const val REMINDER_NET_INTERNET = 1
private const val REMINDER_NET_VALIDATED = 2
private const val REMINDER_NET_NOT_SUSPENDED = 4
private const val REMINDER_NET_CAPTIVE_PORTAL = 8

private data class ReminderNetworkSample(val network: Network?, val reachability: Int)

private fun NetworkCapabilities?.reminderReachability(): Int {
    if (this == null) return 0
    var mask = 0
    if (hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) mask = mask or REMINDER_NET_INTERNET
    if (hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) mask = mask or REMINDER_NET_VALIDATED
    if (hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)) mask = mask or REMINDER_NET_NOT_SUSPENDED
    if (hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) mask = mask or REMINDER_NET_CAPTIVE_PORTAL
    return mask
}

private fun Int.reminderMoreReachableThan(previous: Int): Boolean {
    if (this == 0 || previous == 0) return false
    val gainedInternet = (this and REMINDER_NET_INTERNET) != 0 && (previous and REMINDER_NET_INTERNET) == 0
    val gainedValidation = (this and REMINDER_NET_VALIDATED) != 0 && (previous and REMINDER_NET_VALIDATED) == 0
    val resumed = (this and REMINDER_NET_NOT_SUSPENDED) != 0 && (previous and REMINDER_NET_NOT_SUSPENDED) == 0
    val leftCaptivePortal = (this and REMINDER_NET_CAPTIVE_PORTAL) == 0 &&
        (previous and REMINDER_NET_CAPTIVE_PORTAL) != 0
    return gainedInternet || gainedValidation || resumed || leftCaptivePortal
}

private fun reminderNetworks(context: Context) = callbackFlow<ReminderNetworkSample> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    if (manager == null) {
        trySend(ReminderNetworkSample(null, 0))
        close()
        return@callbackFlow
    }
    // The initial sample and callbacks run on the main thread. Android can still
    // return the departed network from activeNetwork inside onLost.
    var current: Network? = null
    fun sample(network: Network?): ReminderNetworkSample {
        val capabilities = network?.let(manager::getNetworkCapabilities)
        return ReminderNetworkSample(network, capabilities.reminderReachability())
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            current = network
            trySend(sample(network))
        }

        override fun onLost(network: Network) {
            if (current == network) {
                current = null
                trySend(ReminderNetworkSample(null, 0))
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (current == network) {
                val reachability = networkCapabilities.reminderReachability()
                trySend(ReminderNetworkSample(network, reachability))
            }
        }
    }
    var registered = false
    try {
        manager.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        registered = true
        current = manager.activeNetwork
        trySend(sample(current))
        awaitClose()
    } catch (_: SecurityException) {
        trySend(ReminderNetworkSample(null, 0))
        close()
    } finally {
        if (registered) manager.unregisterNetworkCallback(callback)
    }
}.distinctUntilChanged()

@Composable
internal fun RemindersNativeContent(
    state: NativeWorkbenchUiState,
    viewModel: NativeWorkbenchViewModel,
    relatedLink: (NativeReminderAction) -> NativeReminderLink?,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val offline = state.reminderOffline
    LaunchedEffect(viewModel, lifecycle, context) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Selecting the section already starts a read. Re-entering the same workbench
            // or returning from the background must also see changes made on another device.
            var first = true
            var previous: ReminderNetworkSample? = null
            reminderNetworks(context.applicationContext).collectLatest { sample ->
                val disconnected = sample.network == null
                val current = viewModel.state.value
                val recoveredNetwork = previous?.network == null && sample.network != null
                val switchedNetwork = previous?.network != null && sample.network != null &&
                    previous?.network != sample.network
                val sameNetwork = previous?.network != null && previous?.network == sample.network
                val reachabilityImproved = sameNetwork &&
                    sample.reachability.reminderMoreReachableThan(previous?.reachability ?: 0)
                val needsRead = !disconnected && (
                    first || current.reminderOffline || !current.loading ||
                        recoveredNetwork || switchedNetwork || reachabilityImproved
                    )
                previous = sample
                first = false
                viewModel.setReminderOffline(disconnected)
                if (needsRead) {
                    viewModel.state.first { it.busyAction == null }
                    if (viewModel.state.value.section == NativeWorkbenchSection.Reminders) viewModel.refresh()
                }
            }
        }
    }
    val session = viewModel.currentEditorSession()
    key(session) {
        var scope by rememberSaveable { mutableStateOf(ReminderScope.Current) }
        var grouped by rememberSaveable { mutableStateOf(true) }
        var detailId by rememberSaveable { mutableStateOf<String?>(null) }
        val zone = ZoneId.systemDefault()
        val rows = if (session == null) emptyList() else state.reminders.orEmpty()
        val noteIds = remember(rows) {
            rows.filter { it.relatedObjectType.equals("note", ignoreCase = true) }.map { it.relatedObjectId }.toSet()
        }
        var noteNames by remember(noteIds) { mutableStateOf(emptyMap<String, String>()) }
        LaunchedEffect(noteIds, session) {
            if (noteIds.isNotEmpty() && session != null) noteNames = viewModel.reminderNoteNames(noteIds, session)
        }
        fun linkFor(row: NativeReminderAction): NativeReminderLink? {
            if (!row.relatedObjectType.equals("note", ignoreCase = true)) return relatedLink(row)
            val title = noteNames[row.relatedObjectId] ?: return null
            return NativeReminderLink(title) {
                context.startActivity(NativeNotesActivity.intent(context, row.relatedObjectId, fromLibrary = true))
            }
        }
        val visible = remember(rows, scope, grouped) {
            val filtered = rows.filter { row ->
                when (scope) {
                    ReminderScope.Current -> row.reminderStatus.actionable
                    ReminderScope.History -> row.reminderStatus == NativeReminderStatus.Dismissed
                    ReminderScope.Other -> row.reminderStatus == NativeReminderStatus.Unknown
                }
            }
            val order = if (grouped) compareBy<NativeReminderAction> { it.reminderStatus }.then(timeOrder) else timeOrder
            filtered.sortedWith(order)
        }
        val canWrite = !offline && session != null && state.busyAction == null && !state.loading && state.reminderReadError == null
        val snooze: (NativeReminderAction) -> Unit = { row ->
            detailId = null
            viewModel.openReminderSnooze(row, session)
        }
        val dismiss: (NativeReminderAction) -> Unit = { row ->
            detailId = null
            viewModel.dismissReminder(row, session)
        }
        val restore: (NativeReminderAction) -> Unit = { row ->
            detailId = null
            viewModel.restoreReminder(row, session)
        }
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (choice in ReminderScope.entries) {
                    if (choice == ReminderScope.Other && scope != choice && rows.none { it.reminderStatus == NativeReminderStatus.Unknown }) continue
                    FilterChip(selected = scope == choice, onClick = { scope = choice }, label = { Text(choice.label) })
                }
                FilterChip(selected = grouped, onClick = { grouped = true }, label = { Text("按状态") })
                FilterChip(selected = !grouped, onClick = { grouped = false }, label = { Text("按时间") })
            }
            if (offline) {
                val message = if (state.reminders == null) "当前离线，尚未读取到提醒。" else "当前离线，显示上次读取的提醒。"
                Text(message, Modifier.padding(horizontal = 16.dp))
            }
            state.reminderReadError?.let { reason ->
                Text("列表读取失败：$reason", Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = viewModel::refresh, enabled = !offline && !state.loading && state.busyAction == null) { Text("重试读取") }
            }
            val pending = state.reminderPendingWrite
            if (pending != null && state.reminderSnoozeId != pending.id) {
                Text(
                    "上次写请求结果未知，尚未重复提交。",
                    Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(
                    onClick = { viewModel.retryPendingReminder(session) },
                    enabled = !offline && !state.loading && state.busyAction == null && session != null,
                ) { Text("核对并重试") }
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    val count = if (state.reminders == null) "" else " · ${visible.size} 条"
                    Text("服务端提醒$count", style = MaterialTheme.typography.titleMedium)
                }
                if (visible.isEmpty() && state.reminders != null) {
                    item { Text(if (scope == ReminderScope.History) "暂无已忽略提醒" else "暂无提醒") }
                }
                // Each card keeps its server id in both orders. Group headers are separate
                // list items so they remain accessible without changing a card's identity.
                val groups = if (grouped) visible.groupBy { it.reminderStatus }.values else listOf(visible)
                for (group in groups) {
                    if (grouped && group.isNotEmpty()) {
                        val status = group.first().reminderStatus
                        item(key = "group-${status.name}") { Text(status.label, style = MaterialTheme.typography.titleSmall) }
                    }
                    items(group, key = { it.id }) { row ->
                        val link = linkFor(row)
                        OutlinedCard(Modifier.fillMaxWidth().testTag("native-reminder-${row.id}")) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(row.title, style = MaterialTheme.typography.titleMedium)
                                if (row.body.isNotBlank()) Text(row.body)
                                Text(
                                    "${row.reminderStatus.label}" +
                                        (if (row.isMissed) " · 已错过" else "") +
                                        " · ${row.risk.label}",
                                )
                                Text(row.scheduledLabel(zone))
                                if (row.triggerReason.isNotBlank()) Text("触发原因：${row.triggerReason}")
                                Text("关联${row.objectLabel}" + (link?.name?.let { "：$it" } ?: ""))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = { detailId = row.id }) { Text("详情") }
                                    if (row.reminderStatus == NativeReminderStatus.Dismissed) {
                                        TextButton(onClick = { restore(row) }, enabled = canWrite) { Text("恢复") }
                                    }
                                    if (row.reminderStatus.actionable && !row.risk.detailsFirst) {
                                        ReminderActions(row, canWrite, snooze, dismiss)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        rows.find { it.id == detailId }?.let { row ->
            val link = linkFor(row)
            AlertDialog(
                onDismissRequest = { detailId = null },
                title = { Text(row.title) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (row.body.isNotBlank()) Text(row.body)
                        Text(row.scheduledLabel(zone))
                        Text(
                            "状态：${row.reminderStatus.label}（${row.status}）" +
                                (if (row.isMissed) " · 已错过" else ""),
                        )
                        Text("风险：${row.risk.label}（${row.riskLevel}）")
                        if (row.risk.detailsFirst && row.reminderStatus.actionable) Text("延后或忽略只更改本条提醒。")
                        if (row.triggerReason.isNotBlank()) Text("触发原因：${row.triggerReason}")
                        Text("关联类型：${row.objectLabel}（${row.relatedObjectType}）")
                        // Only the PIM object's GUID belongs here, never a provider identifier.
                        val objectId = runCatching { UUID.fromString(row.relatedObjectId).toString() }.getOrNull()
                        if (objectId != null) Text("关联对象 ID：$objectId")
                        if (link == null) {
                            Text("当前工作台没有可定位的关联${row.objectLabel}，服务端提醒也未提供对象名称。")
                        } else {
                            TextButton(onClick = {
                                if (session != null && viewModel.isCurrentEditorSession(session)) {
                                    detailId = null
                                    link.open()
                                } else viewModel.refresh()
                            }) { Text("打开关联${row.objectLabel}") }
                        }
                        if (row.reminderStatus.actionable && row.risk.detailsFirst) {
                            Row { ReminderActions(row, canWrite, snooze, dismiss) }
                        }
                        if (row.reminderStatus == NativeReminderStatus.Dismissed) {
                            TextButton(onClick = { restore(row) }, enabled = canWrite) { Text("恢复") }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { detailId = null }) { Text("关闭") } },
            )
        }
        rows.find { it.id == state.reminderSnoozeId }?.let { row ->
            ReminderSnoozeDialog(
                row, zone, canWrite, state.busyAction != null,
                state.reminderPendingWrite?.id == row.id,
                state.error ?: state.reminderReadError ?: if (offline) "当前离线，联网后可提交。" else null,
                onRetryRead = if (state.reminderReadError != null && !offline && !state.loading) viewModel::refresh else null,
                onDismiss = viewModel::closeReminderSnooze,
                onSave = { viewModel.snoozeReminder(row, session, it.toString()) },
            )
        }
    }
}

@Composable
private fun ReminderActions(
    row: NativeReminderAction,
    enabled: Boolean,
    snooze: (NativeReminderAction) -> Unit,
    dismiss: (NativeReminderAction) -> Unit,
) {
    TextButton(onClick = { snooze(row) }, enabled = enabled) { Text("延后") }
    TextButton(onClick = { dismiss(row) }, enabled = enabled) { Text("忽略") }
}

@Composable
private fun ReminderSnoozeDialog(
    row: NativeReminderAction,
    zone: ZoneId,
    canWrite: Boolean,
    busy: Boolean,
    pendingRetry: Boolean,
    error: String?,
    onRetryRead: (() -> Unit)?,
    onDismiss: () -> Unit,
    onSave: (Instant) -> Unit,
) {
    var minutes by rememberSaveable(row.id) { mutableStateOf("10") }
    var tomorrow by rememberSaveable(row.id) { mutableStateOf(false) }
    var baseSecond by rememberSaveable(row.id) { mutableStateOf(Instant.now().epochSecond) }
    fun select(value: String, nextDay: Boolean = false) {
        baseSecond = Instant.now().epochSecond
        minutes = value
        tomorrow = nextDay
    }
    val target = remember(baseSecond, minutes, tomorrow, zone) {
        val base = Instant.ofEpochSecond(baseSecond)
        if (tomorrow) base.atZone(zone).plusDays(1).toInstant()
        else minutes.toIntOrNull()?.takeIf { it in 1..10_080 }?.let { base.plusSeconds(it * 60L) }
    }
    var expired by remember(target) { mutableStateOf(target != null && !target.isAfter(Instant.now())) }
    LaunchedEffect(target) {
        if (target != null) {
            delay(Duration.between(Instant.now(), target).toMillis().coerceAtLeast(0L) + 1)
            expired = true
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("延后提醒") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(row.title)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for ((value, label) in listOf("10" to "10 分钟", "30" to "30 分钟", "60" to "1 小时")) {
                        FilterChip(selected = !tomorrow && minutes == value, enabled = !busy,
                            onClick = { select(value) }, label = { Text(label) })
                    }
                    FilterChip(selected = tomorrow, enabled = !busy, onClick = { select("", true) }, label = { Text("明天") })
                }
                OutlinedTextField(
                    value = minutes,
                    onValueChange = { select(it) },
                    label = { Text("自定义分钟数（1–10080）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    enabled = !busy, singleLine = true, isError = target == null || expired,
                )
                if (target != null) {
                    Text("设备时间（$zone）：${target.atZone(zone).format(localSecond)}")
                    Text("服务端时间（UTC）：$target")
                } else Text("请输入 1 至 10080 之间的整数。")
                if (expired) Text("预览时间已过，请重新选择延后时间。")
                if (pendingRetry) Text("上次请求结果未知；确认时会先读取同一条提醒核对。")
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
                if (onRetryRead != null) TextButton(onClick = onRetryRead) { Text("重试读取") }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canWrite && target != null && !expired,
                onClick = {
                    if (target != null && target.isAfter(Instant.now())) onSave(target) else expired = true
                },
            ) { Text(if (pendingRetry) "核对并重试" else "确认") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}
