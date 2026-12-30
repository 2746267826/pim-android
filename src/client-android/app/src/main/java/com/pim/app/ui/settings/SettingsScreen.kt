package com.pim.app.ui.settings

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.material3.ExperimentalMaterial3Api
import com.pim.app.keepalive.ui.ColorOsGuidanceScreen
import com.pim.app.keepalive.ui.KeepAliveSection
import com.pim.app.keepalive.ui.KeepAliveSectionReadState
import com.pim.app.keepalive.ui.KeepAliveSectionState
import com.pim.app.keepalive.ui.KeepAliveViewModel
import com.pim.app.mute.ui.EventMuteSection
import com.pim.app.mute.ui.EventMuteSectionState
import com.pim.app.mute.ui.EventMuteViewModel
import com.pim.app.recycle.RecycleBinScreen
import com.pim.app.settings.TrackingPresetCatalog
import com.pim.app.status.CollectionPermissionAccess
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.status.PolicyTransitionDisplay
import com.pim.app.status.StatusDisplayText
import com.pim.app.status.StatusPermissionNavigator
import com.pim.app.ui.components.PimSection
import com.pim.app.ui.permissions.DND_ACCESS_ISSUE_CODE
import com.pim.app.ui.permissions.permissionSettingRows
import com.pim.app.ui.status.StatusCenterScreen
import com.pim.app.ui.status.formatPolicyTransition
import com.pim.app.ui.status.repeatConnectionProbePolling
import com.pim.app.ui.theme.AppearanceMode
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class SettingsPage(val key: String, val title: String) {
    Home("home", "设置"),
    RuntimeStatus("runtime-status", "运行状态"),
    LocationCollection("location-collection", "位置采集"),
    SyncNetwork("sync-network", "同步与网络"),
    BackgroundRunning("background-running", "后台运行"),
    EventMute("event-mute", "日程静音"),
    Notifications("notifications", "通知"),
    Permissions("permissions", "权限"),
    LogsDiagnostics("logs-diagnostics", "日志与诊断"),
    AccountServer("account-server", "账号与服务器"),
    AiAsr("ai-asr", "AI 与 ASR"),
    DataSources("data-sources", "数据来源"),
    LocalModels("local-models", "本机模型与处理"),
    Appearance("appearance", "外观"),
    StorageCache("storage-cache", "存储与缓存"),
    RecycleBin("recycle-bin", "回收站"),
    Maintenance("maintenance", "应用维护");

    val entryTag: String
        get() = when (this) {
            Appearance -> "settings-appearance"
            Maintenance -> "settings-app-maintenance"
            Home -> "settings-root"
            else -> "settings-entry-" + key
        }

    val detailTag: String
        get() = "settings-detail-" + key

    companion object {
        fun fromKey(key: String): SettingsPage = entries.firstOrNull { it.key == key } ?: Home
        val homeEntries = entries.filter { it != Home }
    }
}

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
    initialNotificationId: String? = null,
    initialNotificationOpenToken: String? = null,
    initialNotificationOpenAttempt: Int = 0,
    onOpenNotification: (com.pim.core.contract.NotificationDto) -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
    keepAliveViewModel: KeepAliveViewModel = hiltViewModel(),
    eventMuteViewModel: EventMuteViewModel = hiltViewModel(),
    storageViewModel: NoteStorageViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val keepAliveState by keepAliveViewModel.sectionState.collectAsStateWithLifecycle()
    val guidanceState by keepAliveViewModel.guidanceState.collectAsStateWithLifecycle()
    val eventMuteState by eventMuteViewModel.sectionState.collectAsStateWithLifecycle()
    var failedPermissionIssue by rememberSaveable { mutableStateOf<String?>(null) }
    var showGuidance by rememberSaveable { mutableStateOf(false) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showResetDialog by rememberSaveable { mutableStateOf(false) }
    var openPolicyHistoryOnDiagnostics by rememberSaveable { mutableStateOf(false) }
    var pageKey by rememberSaveable { mutableStateOf(SettingsPage.Home.key) }
    val page = SettingsPage.fromKey(pageKey)
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val detailScrollState = rememberSaveable(
        pageKey,
        saver = ScrollState.Saver,
    ) {
        ScrollState(0)
    }
    val homeScrollState = rememberScrollState()
    val policyHistoryRequester = remember { BringIntoViewRequester() }

    LaunchedEffect(initialNotificationId) {
        if (!initialNotificationId.isNullOrBlank()) pageKey = SettingsPage.Notifications.key
    }

    BackHandler(
        enabled = page != SettingsPage.Home ||
            showGuidance ||
            showResetDialog ||
            state.showClearDiagnosticsConfirmation,
    ) {
        when {
            showGuidance -> showGuidance = false
            showResetDialog -> showResetDialog = false
            state.showClearDiagnosticsConfirmation -> {
                if (!state.isBusy) viewModel.dismissClearDiagnosticsConfirmation()
            }
            page != SettingsPage.Home -> pageKey = SettingsPage.Home.key
        }
    }

    // REQ-3（D-10）：从状态页告警的动作按钮进来时，把「策略切换历史」板块滚进视野。
    LaunchedEffect(scrollToPolicyTransitionHistory, openPolicyHistoryOnDiagnostics) {
        if (scrollToPolicyTransitionHistory || openPolicyHistoryOnDiagnostics) {
            pageKey = SettingsPage.LogsDiagnostics.key
        }
    }
    LaunchedEffect(scrollToPolicyTransitionHistory, openPolicyHistoryOnDiagnostics, page) {
        if ((scrollToPolicyTransitionHistory || openPolicyHistoryOnDiagnostics) &&
            page == SettingsPage.LogsDiagnostics
        ) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { policyHistoryRequester.bringIntoView() }
            if (scrollToPolicyTransitionHistory) onPolicyTransitionHistoryScrolled()
            if (openPolicyHistoryOnDiagnostics) openPolicyHistoryOnDiagnostics = false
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

    if (page == SettingsPage.Notifications) {
        com.pim.app.notifications.NotificationCenterScreen(
            modifier = modifier,
            initialNotificationId = initialNotificationId,
            initialNotificationOpenToken = initialNotificationOpenToken,
            initialNotificationOpenAttempt = initialNotificationOpenAttempt,
            onBack = { pageKey = SettingsPage.Home.key },
            onOpenNotification = onOpenNotification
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

    if (page == SettingsPage.Appearance) {
        AppearanceScreen(
            appearance = appearance,
            saveError = appearanceSaveError,
            onSelect = onAppearanceChange,
            onBack = { pageKey = SettingsPage.Home.key },
            modifier = modifier,
        )
        return
    }

    if (page == SettingsPage.Maintenance) {
        AppMaintenanceScreen(
            viewModel = viewModel,
            onBack = { pageKey = SettingsPage.Home.key },
            modifier = modifier,
            onResetDefaults = { showResetDialog = true },
        )
        return
    }

    if (page == SettingsPage.StorageCache) {
        StorageCacheScreen(
            viewModel = storageViewModel,
            onBack = { pageKey = SettingsPage.Home.key },
            modifier = modifier,
        )
        return
    }

    if (page == SettingsPage.RuntimeStatus) {
        RuntimeStatusSettingsPage(
            onBack = { pageKey = SettingsPage.Home.key },
            onOpenDiagnostics = {
                openPolicyHistoryOnDiagnostics = true
                pageKey = SettingsPage.LogsDiagnostics.key
            },
            modifier = modifier,
        )
        return
    }

    if (page == SettingsPage.RecycleBin) {
        RecycleBinScreen(
            modifier = modifier,
            onBack = { pageKey = SettingsPage.Home.key },
            onOpenSettings = { pageKey = SettingsPage.AccountServer.key },
        )
        return
    }

    if (page == SettingsPage.Home) {
        SettingsHomeList(
            state = state,
            appearance = appearance,
            keepAliveState = keepAliveState,
            eventMuteState = eventMuteState,
            updateState = updateState,
            scrollState = homeScrollState,
            onOpen = { pageKey = it.key },
            modifier = modifier,
        )
        return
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
            .testTag(page.detailTag)
            .verticalScroll(detailScrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(
            onClick = { pageKey = SettingsPage.Home.key },
            modifier = Modifier.testTag("settings-detail-back"),
        ) {
            Text("返回设置")
        }
        Text(
            text = page.title,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.testTag("settings-detail-title"),
        )

        if (page == SettingsPage.AccountServer) PimSection("API 地址") {
            OutlinedTextField(
                value = state.apiAddress,
                onValueChange = viewModel::updateApiAddress,
                modifier = Modifier.fillMaxWidth().testTag("settings-api-address-field"),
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

        if (page == SettingsPage.AccountServer) PimSection("账号") {
            if (state.isLoggedIn) {
                Text("当前状态：已登录", color = MaterialTheme.colorScheme.primary)
                OutlinedButton(
                    onClick = viewModel::logout,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.isBusy
                ) {
                    Icon(Icons.Default.Logout, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(if (state.isBusy) "正在退出..." else "退出登录")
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

        if (page == SettingsPage.LocationCollection) PimSection("持续采集") {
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

        if (page == SettingsPage.LocationCollection) PimSection("高频冲刺") {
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

        if (page == SettingsPage.LocationCollection) PimSection("采集预设") {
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

        if (page == SettingsPage.LocationCollection) PimSection("高级参数") {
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

        if (page == SettingsPage.SyncNetwork) PimSection("网络") {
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
            Text(
                text = "此开关只作用于位置和使用情况采集上传。笔记与文件在有网络时自动同步，录音材料保留在本机并在有网络时上传。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (page == SettingsPage.LogsDiagnostics) PimSection("日志") {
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

        if (page == SettingsPage.LogsDiagnostics) PimSection("诊断") {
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
        if (page == SettingsPage.LogsDiagnostics) PolicyTransitionHistorySection(
            state = state,
            onExpandPolicyHistory = viewModel::expandPolicyTransitionHistory,
            modifier = Modifier.bringIntoViewRequester(policyHistoryRequester)
        )

        if (page == SettingsPage.BackgroundRunning) KeepAliveSection(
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
        if (page == SettingsPage.EventMute) EventMuteSection(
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

        if (page == SettingsPage.Permissions) SettingsPermissionSection(
            permissions = state.permissions,
            failedIssueCode = failedPermissionIssue,
            onOpenPermission = { issueCode, access ->
                failedPermissionIssue = if (StatusPermissionNavigator.open(context, issueCode, access)) null else issueCode
            }
        )


        if (page == SettingsPage.DataSources) {
            DataSourcesSettingsPage(apiAddress = state.apiAddress)
        }

        if (page == SettingsPage.AiAsr || page == SettingsPage.LocalModels) {
            PimSection("当前状态") {
                Text(
                    when (page) {
                        SettingsPage.AiAsr -> "当前 Android 原生设置尚未接入服务器共享模型、个人处理偏好和 ASR 路由配置。"
                        else -> "当前 Android 原生设置尚未接入本机模型、ASR 运行时和处理状态管理。"
                    }
                )
            }
        }

    }
}

@Composable
private fun SettingsHomeList(
    state: SettingsUiState,
    appearance: AppearanceMode,
    keepAliveState: KeepAliveSectionState,
    eventMuteState: EventMuteSectionState,
    updateState: UpdateUiState,
    scrollState: ScrollState,
    onOpen: (SettingsPage) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(scrollState)
            .padding(16.dp)
            .testTag("settings-root"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("设置", style = MaterialTheme.typography.titleLarge)
        SettingsPage.homeEntries.forEachIndexed { index, page ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpen(page) }
                    .padding(vertical = 12.dp)
                    .testTag(page.entryTag),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(page.settingsIcon(), contentDescription = page.title, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(page.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        settingsEntrySummary(page, state, appearance, keepAliveState, eventMuteState, updateState),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(Icons.Default.KeyboardArrowRight, contentDescription = null)
            }
            if (index < SettingsPage.homeEntries.lastIndex) Divider()
        }
    }
}

private fun SettingsPage.settingsIcon(): ImageVector = when (this) {
    SettingsPage.RuntimeStatus, SettingsPage.LogsDiagnostics, SettingsPage.AiAsr -> Icons.Default.Info
    SettingsPage.LocationCollection -> Icons.Default.LocationOn
    SettingsPage.SyncNetwork, SettingsPage.DataSources -> Icons.Default.CloudSync
    SettingsPage.EventMute -> Icons.Default.Notifications
    SettingsPage.Permissions -> Icons.Default.Security
    SettingsPage.StorageCache -> Icons.Default.Delete
    else -> Icons.Default.Settings
}

@Composable
private fun RuntimeStatusSettingsPage(
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag(SettingsPage.RuntimeStatus.detailTag),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("settings-runtime-back")) {
            Text("返回设置")
        }
        Text(
            text = SettingsPage.RuntimeStatus.title,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("settings-detail-title"),
        )
        StatusCenterScreen(
            modifier = Modifier.weight(1f),
            onOpenSettings = onBack,
            onOpenPolicyTransitionHistory = onOpenDiagnostics,
        )
    }
}

private fun settingsEntrySummary(
    page: SettingsPage,
    state: SettingsUiState,
    appearance: AppearanceMode,
    keepAliveState: KeepAliveSectionState,
    eventMuteState: EventMuteSectionState,
    updateState: UpdateUiState,
): String = when (page) {
    SettingsPage.RuntimeStatus -> "查看服务连接、采集与同步状态"
    SettingsPage.LocationCollection -> if (state.continuousCollectionEnabled) "持续采集已开启" else "持续采集已关闭"
    SettingsPage.SyncNetwork -> if (state.syncOnUnmeteredOnly) "采集上传仅限非流量网络" else "采集上传使用可用网络"
    SettingsPage.BackgroundRunning -> when (keepAliveState.readState) {
        KeepAliveSectionReadState.Loading -> "正在读取后台运行状态"
        KeepAliveSectionReadState.Failed -> "后台运行状态暂时无法读取"
        KeepAliveSectionReadState.Loaded -> if (keepAliveState.enabled) "保活已开启" else "保活已关闭"
    }
    SettingsPage.EventMute -> if (eventMuteState.followRuleEnabled) "按日程自动静音已开启" else "按日程自动静音已关闭"
    SettingsPage.Notifications -> "本 Android 设备的推送权限、功能类别和通知收件箱"
    SettingsPage.Permissions -> {
        val rows = permissionSettingRows(state.permissions)
        val granted = rows.count { it.granted }
        if (rows.isEmpty()) "查看采集所需权限" else granted.toString() + "/" + rows.size + " 项已授权"
    }
    SettingsPage.LogsDiagnostics -> if (state.verboseLoggingEnabled) "详细日志已开启" else "日志、诊断和策略历史"
    SettingsPage.AccountServer -> if (state.isLoggedIn) "已登录 · " + state.apiAddress else state.apiAddress
    SettingsPage.AiAsr -> "当前版本尚未接入 Android 原生配置"
    SettingsPage.DataSources -> "查看 OneDrive 与 Google Drive 账号连接状态"
    SettingsPage.LocalModels -> "当前版本尚未接入本机模型与处理状态管理"
    SettingsPage.Appearance -> appearance.appearanceLabel()
    SettingsPage.StorageCache -> "本机材料与播放器、缩略图、页面恢复缓存"
    SettingsPage.RecycleBin -> "笔记、文件、任务和日历的统一回收项"
    SettingsPage.Maintenance -> when (updateState.status) {
        UpdateStatus.Checking -> "正在检查更新…"
        UpdateStatus.UpToDate -> "已是最新版本"
        UpdateStatus.UpdateAvailable -> "发现新版 v" + updateState.latestVersion
        UpdateStatus.NoApplicableRelease -> "暂未获取到适用版本"
        UpdateStatus.Failed -> "检查失败，可进入查看上次可信结果"
        UpdateStatus.NotChecked -> "查看版本与检查更新"
    }
    SettingsPage.Home -> ""
}

@Composable
internal fun SettingsPermissionSection(
    permissions: PermissionStatusSnapshot,
    failedIssueCode: String? = null,
    onOpenPermission: (String, CollectionPermissionAccess?) -> Unit,
) {
    PimSection("权限") {
        val rows = permissionSettingRows(permissions)
        var visibleSection: String? = null
        rows.forEachIndexed { index, row ->
            if (row.sectionTitle != visibleSection) {
                Text(
                    text = row.sectionTitle,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.testTag("settings-permission-section-${row.sectionTitle}"),
                )
                visibleSection = row.sectionTitle
            }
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
                        text = row.requirementLabel ?: if (row.isHardBlock) "采集必需" else "建议",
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

