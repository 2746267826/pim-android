package com.pim.app.ui.settings

import com.pim.app.BuildConfig

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.ExperimentalMaterial3Api
import com.pim.app.settings.TrackingPresetCatalog
import com.pim.app.status.StatusDisplayText
import com.pim.app.status.CollectionPermissionAccess
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.status.PolicyTransitionDisplay
import com.pim.app.status.StatusPermissionNavigator
import com.pim.app.ui.permissions.DND_ACCESS_ISSUE_CODE
import com.pim.app.ui.status.formatPolicyTransition
import com.pim.app.keepalive.ui.ColorOsGuidanceScreen
import com.pim.app.keepalive.ui.KeepAliveSection
import com.pim.app.mute.ui.EventMuteSection
import com.pim.app.mute.ui.EventMuteViewModel
import com.pim.app.keepalive.ui.KeepAliveViewModel
import com.pim.app.ui.components.PimSection
import com.pim.app.ui.permissions.permissionSettingRows
import com.pim.app.ui.status.repeatConnectionProbePolling
import com.pim.app.ui.theme.AppearanceMode
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    /**
     * WO-ANDROID-POLICY-TRANSITION-20260928 REQ-3（D-10）：状态页写入失败告警的动作入口
     * 会带着这个标记进入设置页，页面把它滚到「策略切换历史」板块（不新建二级页面）。
     */
    scrollToPolicyTransitionHistory: Boolean = false,
    onPolicyTransitionHistoryScrolled: () -> Unit = {},
    appearance: AppearanceMode = AppearanceMode.FollowSystem,
    appearanceSaveError: String? = null,
    onAppearanceChange: (AppearanceMode) -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
    keepAliveViewModel: KeepAliveViewModel = hiltViewModel(),
    eventMuteViewModel: EventMuteViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val keepAliveState by keepAliveViewModel.sectionState.collectAsStateWithLifecycle()
    val guidanceState by keepAliveViewModel.guidanceState.collectAsStateWithLifecycle()
    val eventMuteState by eventMuteViewModel.sectionState.collectAsStateWithLifecycle()
    var failedPermissionIssue by rememberSaveable { mutableStateOf<String?>(null) }
    var showGuidance by rememberSaveable { mutableStateOf(false) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showResetDialog by rememberSaveable { mutableStateOf(false) }
    var showAppearance by rememberSaveable { mutableStateOf(false) }
    // WO-L12-DEVICE-UPDATE：设置列表进入「应用维护」二级页（与外观同款页面模式）；
    // 检查任务挂在 ViewModel 上，离开维护页后继续，返回恢复同一结果。
    var showMaintenance by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scrollState = rememberScrollState()
    val policyHistoryRequester = remember { BringIntoViewRequester() }

    BackHandler(enabled = showAppearance) { showAppearance = false }
    BackHandler(enabled = showMaintenance) { showMaintenance = false }

    // REQ-3（D-10）：从状态页告警的动作按钮进来时，把「策略切换历史」板块滚进视野。
    LaunchedEffect(scrollToPolicyTransitionHistory) {
        if (scrollToPolicyTransitionHistory) {
            // 等首帧：requester 要挂到节点上之后才能 bringIntoView。
            withFrameNanos { }
            withFrameNanos { }
            runCatching { policyHistoryRequester.bringIntoView() }
            onPolicyTransitionHistoryScrolled()
        }
    }

    // AC-23.2：每次进入引导页都重新读一次系统状态，避免显示上次进入时的旧读数。
    LaunchedEffect(showGuidance, lifecycleOwner) {
        if (showGuidance) keepAliveViewModel.refresh()
    }

    LaunchedEffect(lifecycleOwner, viewModel) {
        lifecycleOwner.lifecycle.repeatConnectionProbePolling {
            viewModel.refreshConnectionForVisibleScreen()
        }
    }
    LaunchedEffect(lifecycleOwner, viewModel) {
        while (true) {
            val delayMs = try {
                viewModel.refreshUpdateForVisibleScreen()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.w(e, "update poll failed")
                // 兜底：检查本身异常时按协调器的失败重试间隔再试，不再固定六小时。
                UpdateCoordinator.AUTO_RETRY_DELAY_MS
            }
            kotlinx.coroutines.delay(delayMs)
        }
    }

    DisposableEffect(lifecycleOwner, viewModel, keepAliveViewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onResume()
                keepAliveViewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showGuidance) {
        ColorOsGuidanceScreen(
            state = guidanceState,
            readState = keepAliveState.readState,
            onRetry = keepAliveViewModel::refresh,
            onOpenSettings = keepAliveViewModel::openSettingsFor,
            onToggleManual = keepAliveViewModel::setManualCompleted,
            onBack = { showGuidance = false },
            modifier = modifier
        )
        return
    }

    if (showAppearance) {
        AppearanceScreen(
            appearance = appearance,
            saveError = appearanceSaveError,
            onSelect = onAppearanceChange,
            onBack = { showAppearance = false },
            modifier = modifier,
        )
        return
    }

    if (showMaintenance) {
        AppMaintenanceScreen(
            viewModel = viewModel,
            onBack = { showMaintenance = false },
            modifier = modifier,
        )
        return
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("恢复默认设置") },
            text = { Text("确定恢复采集、网络和日志的默认设置吗？服务器地址和登录状态将保留。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.resetOperationalDefaults()
                    showResetDialog = false
                }) {
                    Text("确定")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text("取消")
                }
            }
        )
    }

    if (state.showClearDiagnosticsConfirmation) {
        AlertDialog(
            onDismissRequest = {
                if (!state.isBusy) viewModel.dismissClearDiagnosticsConfirmation()
            },
            modifier = Modifier.testTag("settings-diagnostics-confirm"),
            title = { Text("确认清除诊断数据？") },
            text = {
                Text(
                    "将清除本地诊断日志、诊断状态和导出文件，并一并清除策略切换历史。" +
                        "业务队列、服务器地址和登录状态不受影响。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = viewModel::confirmClearDiagnostics,
                    modifier = Modifier.testTag("settings-diagnostics-confirm-accept")
                ) {
                    Text("确认清除")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        if (!state.isBusy) viewModel.dismissClearDiagnosticsConfirmation()
                    },
                    modifier = Modifier.testTag("settings-diagnostics-confirm-cancel")
                ) {
                    Text("取消")
                }
            }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("settings-root")
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("设置", style = MaterialTheme.typography.titleLarge)

        PimSection("外观") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showAppearance = true }
                    .testTag("settings-appearance")
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("外观")
                    Text(
                        text = appearance.appearanceLabel(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        PimSection("API 地址") {
            OutlinedTextField(
                value = state.apiAddress,
                onValueChange = viewModel::updateApiAddress,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("API 地址") },
                placeholder = { Text("https://pim.example.com/api/v1/") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None)
            )
            if (state.apiWarnings.contains("real-device-localhost")) {
                Text(
                    text = "真机上的 127.0.0.1 指向手机本机，通常无法连接你的服务器。",
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
            if (state.apiWarnings.contains("cleartext-http")) {
                Text(
                    text = "当前使用本机或模拟器开发地址的 HTTP 连接；正式服务器必须使用 HTTPS。",
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
            state.apiError?.let { reason ->
                Text("地址问题：${StatusDisplayText.apiReason(reason)}", color = MaterialTheme.colorScheme.error)
            }
            state.apiStatus?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = { viewModel.saveApiAddress() }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Save, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("保存")
                }
                OutlinedButton(onClick = viewModel::testConnection, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Sync, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("测试连接")
                }
            }
        }

        PimSection("账号") {
            if (state.isLoggedIn) {
                Text("当前状态：已登录", color = MaterialTheme.colorScheme.primary)
                OutlinedButton(onClick = viewModel::logout, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Logout, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("退出登录")
                }
            } else {
                Text("当前状态：未登录")
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("用户名") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None)
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None)
                )
                Button(
                    onClick = { viewModel.login(username, password) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.isBusy && username.isNotBlank() && password.isNotBlank()
                ) {
                    Icon(Icons.Default.Login, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(if (state.isBusy) "登录中" else "登录")
                }
            }
            state.loginStatus?.let { Text(it) }
        }

        PimSection("持续采集") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("持续采集")
                Switch(
                    checked = state.continuousCollectionEnabled,
                    onCheckedChange = viewModel::setContinuousCollectionEnabled
                )
            }
            Text(
                text = if (state.continuousCollectionEnabled) "当前：已开启" else "当前：已关闭",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            state.collectionStatus?.let { Text(it) }
        }

        PimSection("高频冲刺") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("定位冲刺")
                Switch(
                    checked = state.sprintEnabled,
                    onCheckedChange = viewModel::setSprintEnabled
                )
            }
            Text(
                text = if (state.sprintEnabled) {
                    "当前：已开启。每个采集周期会做一次最长 30 秒的高频取点。"
                } else {
                    "当前：已关闭。不会再发起任何冲刺。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "开关切换后立即生效，不需要重启应用或采集服务。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        PimSection("采集预设") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TrackingPresetCatalog.presets.forEach { preset ->
                    FilterChip(
                        selected = state.trackingProfile == preset.id,
                        onClick = { viewModel.applyTrackingPreset(preset.id) },
                        label = { Text(preset.displayName) }
                    )
                }
            }
        }

        PimSection("高级参数") {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { advancedExpanded = !advancedExpanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("高级参数", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.weight(1f))
                Icon(
                    if (advancedExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (advancedExpanded) "收起" else "展开"
                )
            }
            if (advancedExpanded) {
                OutlinedTextField(
                    value = state.normalMinText,
                    onValueChange = viewModel::updateNormalMinText,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("正常间隔（分钟）") },
                    singleLine = true,
                    isError = state.advancedErrors.containsKey("normalInterval"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = state.advancedErrors["normalInterval"]?.let { { Text(it) } }
                )
                OutlinedTextField(
                    value = state.scheduleMinText,
                    onValueChange = viewModel::updateScheduleMinText,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("日程低频间隔（分钟）") },
                    singleLine = true,
                    isError = state.advancedErrors.containsKey("scheduleInterval"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = state.advancedErrors["scheduleInterval"]?.let { { Text(it) } }
                )
                OutlinedTextField(
                    value = state.movementSecText,
                    onValueChange = viewModel::updateMovementSecText,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("运动观察间隔（秒）") },
                    singleLine = true,
                    isError = state.advancedErrors.containsKey("movementInterval"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = state.advancedErrors["movementInterval"]?.let { { Text(it) } }
                )
                OutlinedTextField(
                    value = state.recoveryMetersText,
                    onValueChange = viewModel::updateRecoveryMetersText,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("恢复阈值（米）") },
                    singleLine = true,
                    isError = state.advancedErrors.containsKey("recoveryThreshold"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = state.advancedErrors["recoveryThreshold"]?.let { { Text(it) } }
                )
                OutlinedTextField(
                    value = state.altitudeSecText,
                    onValueChange = viewModel::updateAltitudeSecText,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("高度等待（秒）") },
                    singleLine = true,
                    isError = state.advancedErrors.containsKey("altitudeWait"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = state.advancedErrors["altitudeWait"]?.let { { Text(it) } }
                )
                Button(
                    onClick = viewModel::saveAdvancedSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Save, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("保存高级参数")
                }
            }
        }

        PimSection("网络") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("自动同步仅限非流量网络")
                Switch(
                    checked = state.syncOnUnmeteredOnly,
                    onCheckedChange = viewModel::setSyncOnUnmeteredOnly
                )
            }
        }

        PimSection("日志") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("详细日志")
                Switch(
                    checked = state.verboseLoggingEnabled,
                    onCheckedChange = viewModel::setVerboseLoggingEnabled
                )
            }
            if (state.verboseLoggingEnabled && state.verboseLoggingUntilUtcMillis != null) {
                val localTime = Instant.ofEpochMilli(state.verboseLoggingUntilUtcMillis!!)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                Text("自动关闭时间：$localTime")
            }
            Text("保留天数")
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(1, 7, 14, 30).forEach { days ->
                    FilterChip(
                        selected = state.logRetentionDays == days,
                        onClick = { viewModel.setLogRetentionDays(days) },
                        label = { Text("${days}天") }
                    )
                }
            }
        }

        PimSection("诊断") {
            if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                OutlinedButton(onClick = {
                    context.startActivity(Intent().setClassName(context.packageName, "com.pim.app.recording.RecordingProbeActivity"))
                }, modifier = Modifier.fillMaxWidth().testTag("settings-recording-probe")) {
                    Text("录音可靠性验证（开发中）")
                }
            }
            OutlinedButton(
                onClick = { viewModel.requestClearDiagnostics() },
                modifier = Modifier.fillMaxWidth().testTag("settings-diagnostics-clear"),
                enabled = !state.isBusy
            ) {
                if (state.isClearingDiagnostics) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在清理")
                } else {
                    Icon(Icons.Default.Delete, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("清除诊断数据")
                }
            }
            // REQ-5（D-6）：一并清空行为保持不变，但必须让用户看得见。
            Text(
                text = "将一并清除策略切换历史",
                modifier = Modifier.testTag("settings-diagnostics-clear-note"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            state.diagnosticClearFeedback?.let { feedback ->
                Text(
                    modifier = Modifier.testTag("settings-diagnostics-feedback"),
                    text = when (feedback) {
                        DiagnosticClearFeedback.Cleared -> "诊断数据已清除"
                        DiagnosticClearFeedback.Failed -> "清理失败，请重试"
                    },
                    color = when (feedback) {
                        DiagnosticClearFeedback.Cleared -> MaterialTheme.colorScheme.primary
                        DiagnosticClearFeedback.Failed -> MaterialTheme.colorScheme.error
                    }
                )
            }
        }

        // WO-ANDROID-POLICY-TRANSITION-20260928 REQ-5：位置在「诊断」板块**之后**（D-3 / AC-5.6）。
        PolicyTransitionHistorySection(
            state = state,
            onExpandPolicyHistory = viewModel::expandPolicyTransitionHistory,
            modifier = Modifier.bringIntoViewRequester(policyHistoryRequester)
        )

        KeepAliveSection(
            state = keepAliveState,
            onRetry = keepAliveViewModel::refresh,
            onToggleEnabled = keepAliveViewModel::setEnabled,
            onIntervalChange = keepAliveViewModel::setIntervalMinutes,
            onOpenGuidance = { showGuidance = true },
            onOpenExactAlarmSettings = {
                keepAliveViewModel.openSettingsFor(
                    com.pim.app.keepalive.ColorOsGuidanceCatalog.EXACT_ALARM
                )
            }
        )

        // 工单 04（E3.4）：日程静音的设备级开关与权限状态，紧跟在保活分区之后。
        // 与保活分区的关系：保活负责「进程活着 + 闹钟准时」，本分区负责「要不要按日程静音」，
        // 两个开关互不联动（关闭本分区不影响保活，反之亦然）。
        EventMuteSection(
            state = eventMuteState,
            onToggleFollowRule = eventMuteViewModel::setFollowRuleEnabled,
            onOpenDoNotDisturbSettings = {
                StatusPermissionNavigator.open(context, DND_ACCESS_ISSUE_CODE)
            },
            onOpenExactAlarmSettings = {
                keepAliveViewModel.openSettingsFor(
                    com.pim.app.keepalive.ColorOsGuidanceCatalog.EXACT_ALARM
                )
            },
            onRefreshPlan = eventMuteViewModel::refreshPlan
        )

        SettingsPermissionSection(
            permissions = state.permissions,
            failedIssueCode = failedPermissionIssue,
            onOpenPermission = { issueCode, access ->
                failedPermissionIssue = if (StatusPermissionNavigator.open(context, issueCode, access)) null else issueCode
            }
        )

        PimSection("恢复默认") {
            OutlinedButton(
                onClick = { showResetDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Restore, contentDescription = null)
                Spacer(Modifier.width(4.dp))
                Text("恢复默认设置")
            }
        }

        PimSection("关于 PIM") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("关于 PIM")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${BuildConfig.DISPLAY_VERSION} (${state.appVersion})")
                    IconButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("PIM version", "PIM ${BuildConfig.DISPLAY_VERSION} / ${state.appVersion} sha=${state.gitSha}"))
                    }) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "复制版本信息")
                    }
                }
            }
            // WO-L12-DEVICE-UPDATE：检查更新收敛到「应用维护」页（保留当前版本与上次
            // 可信结果、可合并重复请求）；这里只放入口并显示紧凑终态，失败不打断当前操作。
            val updateState by viewModel.updateState.collectAsStateWithLifecycle()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showMaintenance = true }
                    .testTag("settings-app-maintenance")
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("应用维护")
                    Text(
                        text = when (updateState.status) {
                            UpdateStatus.Checking -> "正在检查更新…"
                            UpdateStatus.UpToDate -> "已是最新版本"
                            UpdateStatus.UpdateAvailable -> "发现新版 v${updateState.latestVersion}"
                            UpdateStatus.NoApplicableRelease -> "暂未获取到适用版本"
                            UpdateStatus.Failed -> "检查失败，可进入查看上次可信结果"
                            UpdateStatus.NotChecked -> "查看版本与检查更新"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("settings-maintenance-subtitle"),
                    )
                }
                Icon(
                    Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.latestVersion?.let {
                Text(
                    text = "最新版本：$it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            state.updateCheckedAt?.let {
                Text(
                    text = "检查时间：$it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            state.updateError?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            // 终态文案只认显式状态：无适用发布（latestVersion 为空）不得显示成「已是最新」。
            if (updateState.status == UpdateStatus.UpToDate) {
                Text(
                    text = "已是最新版本",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        // 原「发现新版」Snackbar 下载入口已收敛到应用维护页：下载动作只在维护页
        // 显式点击后发起，避免设置页后台自动检查结果直接跳浏览器；失败/检查中同样
        // 不打断设置页的其他操作（自动检查失败不打断当前操作）。
    }
}

@Composable
internal fun SettingsPermissionSection(
    permissions: PermissionStatusSnapshot,
    failedIssueCode: String? = null,
    onOpenPermission: (String, CollectionPermissionAccess?) -> Unit,
) {
    PimSection("权限") {
        val rows = permissionSettingRows(permissions)
        rows.forEachIndexed { index, row ->
            val collectionState = row.collectionState
            val statusText = collectionState?.statusText
                ?: if (row.granted) "已授权" else "未授权"
            val statusColor = when (collectionState?.access) {
                CollectionPermissionAccess.GRANTED -> MaterialTheme.colorScheme.primary
                CollectionPermissionAccess.RESTRICTED -> MaterialTheme.colorScheme.tertiary
                CollectionPermissionAccess.MISSING,
                CollectionPermissionAccess.CHECK_FAILED -> MaterialTheme.colorScheme.error
                null -> if (row.granted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenPermission(row.issueCode, collectionState?.access) }
                    .padding(vertical = 10.dp)
                    .testTag("settings-permission-row-${row.issueCode}"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(row.title)
                    Text(
                        text = if (row.isHardBlock) "采集必需" else "建议",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = statusText,
                    modifier = Modifier.testTag("settings-permission-status-${row.issueCode}"),
                    color = statusColor
                )
                Icon(
                    Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (failedIssueCode == row.issueCode) {
                Text(StatusPermissionNavigator.UNAVAILABLE_MESSAGE, color = MaterialTheme.colorScheme.error)
            }
            if (index < rows.lastIndex) {
                Divider()
            }
        }
    }
}

/** REQ-5（P2）：板块默认展示最近 20 条。 */
internal const val POLICY_HISTORY_PAGE_SIZE = 20

/**
 * WO-ANDROID-POLICY-TRANSITION-20260928 REQ-5：「策略切换历史」板块。
 *
 * - 内容：最近 **30 天**内全部切换记录，**时间倒序**（DAO 侧排序）；
 * - 行格式：`MM-dd HH:mm · 旧模式 → 新模式 · 原因`（与状态页共用 `formatPolicyTransition`）；
 * - 默认 20 条 + 底部 `仅显示最近 20 条 · 30 天内共 N 条` + `展开全部`（板块内展开，D-7）；
 * - 空态：`暂无记录（修复后的新版本开始记录）`（D-8）；
 * - 说明：`本地保留 30 天`（**不**写"与日志清理窗口一致"——日志窗口默认 7 天且可改）；
 * - 顶部：REQ-3 的写入失败提示（与状态页告警区同一文案）。
 */
@Composable
internal fun PolicyTransitionHistorySection(
    state: SettingsUiState,
    onExpandPolicyHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    PimSection("策略切换历史", modifier = modifier.testTag("settings-policy-history")) {
        val failure = state.policyTransitionWriteFailure
        if (failure.hasFailure) {
            Text(
                text = PolicyTransitionDisplay.writeFailureText(
                    consecutiveFailures = failure.consecutiveFailures,
                    lastFailureAtMillis = failure.lastFailureAtUtcMillis
                ),
                modifier = Modifier.testTag("settings-policy-history-failure"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }

        val withinWindow = state.policyHistory
        val visibleRows = if (state.policyHistoryExpanded) {
            withinWindow
        } else {
            withinWindow.take(POLICY_HISTORY_PAGE_SIZE)
        }

        if (withinWindow.isEmpty()) {
            Text(
                text = "暂无记录（修复后的新版本开始记录）",
                modifier = Modifier.testTag("settings-policy-history-empty"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            visibleRows.forEachIndexed { index, transition ->
                Text(
                    text = formatPolicyTransition(transition),
                    modifier = Modifier.testTag("settings-policy-history-row-$index"),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        if (withinWindow.size > POLICY_HISTORY_PAGE_SIZE && !state.policyHistoryExpanded) {
            Text(
                text = "仅显示最近 $POLICY_HISTORY_PAGE_SIZE 条 · " +
                    "30 天内共 ${state.policyHistoryTotalInWindow} 条",
                modifier = Modifier.testTag("settings-policy-history-more"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = onExpandPolicyHistory,
                modifier = Modifier.testTag("settings-policy-history-expand")
            ) {
                Text("展开全部")
            }
        }

        Text(
            text = "本地保留 30 天",
            modifier = Modifier.testTag("settings-policy-history-note"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

