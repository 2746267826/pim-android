package com.pim.app.keepalive.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.keepalive.AlarmSuppressionPolicy
import com.pim.app.keepalive.ColorOsGuidanceCatalog
import com.pim.app.keepalive.ExactAlarmPermissionChecker
import com.pim.app.keepalive.ExactAlarmPermissionState
import com.pim.app.keepalive.GuidanceDetector
import com.pim.app.keepalive.KeepAliveCoordinator
import com.pim.app.keepalive.KeepAliveHealthMonitor
import com.pim.app.keepalive.KeepAliveLedger
import com.pim.app.keepalive.KeepAliveSettings
import com.pim.app.keepalive.KeepAliveSettingsStore
import com.pim.app.mobile.logs.StructuredLogRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 「保活与诊断」分区与引导页的取数（REQ-22 / REQ-23）。
 *
 * 只读本地状态并转发用户操作；每个异步动作都自行处理失败并给出可见出口（REQ-28），
 * 不让异常冒到 UI 层变成崩溃或静默无反应。
 */
@HiltViewModel
class KeepAliveViewModel @Inject constructor(
    private val settingsStore: KeepAliveSettingsStore,
    private val coordinator: KeepAliveCoordinator,
    private val ledger: KeepAliveLedger,
    private val guidanceDetector: GuidanceDetector,
    private val permissionChecker: ExactAlarmPermissionChecker,
    private val health: KeepAliveHealthMonitor,
    private val logs: StructuredLogRepository
) : ViewModel() {

    private val _sectionState = MutableStateFlow(emptyKeepAliveSectionState())
    val sectionState: StateFlow<KeepAliveSectionState> = _sectionState.asStateFlow()

    private var refreshJob: Job? = null

    private val _guidanceState = MutableStateFlow(
        GuidanceScreenState(detectable = emptyList(), manual = emptyList(), jumpFailed = false)
    )
    val guidanceState: StateFlow<GuidanceScreenState> = _guidanceState.asStateFlow()

    init {
        refresh()
    }

    /** 重新读取全部状态（进入页面 / 返回前台时调用）。 */
    fun refresh() {
        refreshJob?.cancel()
        if (_sectionState.value.readState == KeepAliveSectionReadState.Failed) {
            _sectionState.value = emptyKeepAliveSectionState()
        }
        refreshJob = viewModelScope.launch {
            try {
                val exactAlarm = permissionChecker.state()
                if (exactAlarm == ExactAlarmPermissionState.CHECK_FAILED) {
                    publishReadFailure()
                    return@launch
                }
                val settings = settingsStore.read()
                val lastWake = ledger.lastFulfillmentAtUtc()
                val configured = settings.configuredIntervalMinutes
                val effective = settings.effectiveIntervalMinutes

                val section = KeepAliveSectionState(
                    enabled = settings.enabled,
                    configuredIntervalMinutes = configured,
                    effectiveIntervalMinutes = effective,
                    backoffHint = if (AlarmSuppressionPolicy.isBackedOff(configured, effective)) {
                        AlarmSuppressionPolicy.backoffHint(configured, effective)
                    } else {
                        null
                    },
                    exactAlarmGranted = exactAlarm.granted,
                    standbyBucketLabel = guidanceDetector.standbyBucketLabel(),
                    ignoresBatteryOptimizations = guidanceDetector.ignoresBatteryOptimizations(),
                    lastWakeAtUtcMillis = lastWake,
                    healthAlert = health.summaryText(),
                    scheduleStatusText = scheduleStatusText(settings, exactAlarm),
                    readState = KeepAliveSectionReadState.Loaded,
                )

                val guidance = GuidanceScreenState(
                    detectable = guidanceDetector.detectableStates(settings.completedGuidanceKeys, exactAlarm),
                    manual = guidanceDetector.manualStates(settings.completedGuidanceKeys),
                    jumpFailed = _guidanceState.value.jumpFailed,
                    jumpFailedKey = _guidanceState.value.jumpFailedKey
                )
                ensureActive()
                _guidanceState.value = guidance
                _sectionState.value = section
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                publishReadFailure()
            }
        }
    }

    private suspend fun publishReadFailure() {
        _sectionState.value = failedKeepAliveSectionState()
        _guidanceState.value = GuidanceScreenState(detectable = emptyList(), manual = emptyList(), jumpFailed = false)
        logs.error("keepalive", "读取保活状态失败")
    }

    /**
     * 切换总开关（AC-22.2 / AC-22.3）。
     * 打开后立即恢复登记，关闭后不登记任何闹钟。
     */
    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch {
            try {
                settingsStore.setEnabled(enabled)
                val outcome = if (enabled) {
                    coordinator.reconcile("user-toggle-on")
                } else {
                    coordinator.scheduleNext("user-toggle-off")
                }
                logs.info("keepalive", "保活总开关${if (enabled) "打开" else "关闭"}，结果：$outcome")
                refresh()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.error("keepalive", "切换保活总开关失败")
                refresh()
            }
        }
    }

    /** 调整节奏（AC-15.1）。改动后按新值重新登记，使下一个周期立即生效。 */
    fun setIntervalMinutes(minutes: Int) {
        viewModelScope.launch {
            try {
                settingsStore.setConfiguredInterval(minutes)
                coordinator.scheduleNext("user-interval-change")
                refresh()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.error("keepalive", "调整保活节奏失败")
                refresh()
            }
        }
    }

    /** 打开某个引导项对应的系统设置页；失败时置 jumpFailed，页面回退文字路径（AC-23.4）。 */
    fun openSettingsFor(key: String) {
        viewModelScope.launch {
            val opened = try {
                when (key) {
                    // 只有闹钟权限有专用 Intent；其余项目前只能给文字路径。
                    ColorOsGuidanceCatalog.EXACT_ALARM -> permissionChecker.openSettings()
                    else -> false
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.warn("keepalive", "打开引导项设置失败")
                false
            }

            if (!opened) {
                // AC-23.4：跳转失败时页面不崩溃，回退显示文字路径。
                _guidanceState.value = _guidanceState.value.copy(jumpFailed = true, jumpFailedKey = key)
            }
        }
    }

    /** 手动勾选「我已完成」（AC-23.3：记住状态）。 */
    fun setManualCompleted(key: String, completed: Boolean) {
        viewModelScope.launch {
            try {
                if (completed) {
                    settingsStore.markGuidanceCompleted(key)
                } else {
                    settingsStore.clearGuidanceCompleted(key)
                }
                refresh()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.error("keepalive", "记录引导完成状态失败")
            }
        }
    }

    /**
     * 登记状态文案（AC-22.2：关闭时界面显示「已关闭」）。
     *
     * **必须同时看权限与「是否真的登记过」**：原先只看权限位就显示「已登记」，
     * 会在「有权限但闹钟其实没登记上」时谎报健康（独立 review 指出）。
     * 现在依据持久化的预定时刻判断是否真的登记过；已过期则提示会重建。
     */
    private fun scheduleStatusText(settings: KeepAliveSettings, exactAlarm: ExactAlarmPermissionState): String = when {
        !settings.enabled -> "已关闭"
        exactAlarm == ExactAlarmPermissionState.DENIED ->
            "未登记（缺少「闹钟和提醒」权限）"
        settings.pendingScheduledAtUtcMillis == null ->
            "尚未登记（打开后会立即登记）"
        else -> "已登记（下次叫醒 ${formatWakeTime(settings.pendingScheduledAtUtcMillis)}）"
    }

    /** 把预定叫醒时刻格式化成「HH:mm」。 */
    private fun formatWakeTime(atUtcMillis: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).apply {
            timeZone = java.util.TimeZone.getDefault()
        }.format(java.util.Date(atUtcMillis))
}

/** 空态（用于首帧，避免闪烁出错误数值）。 */
private fun emptyKeepAliveSectionState(): KeepAliveSectionState = KeepAliveSectionState(
    enabled = false,
    configuredIntervalMinutes = AlarmSuppressionPolicy.DEFAULT_INTERVAL_MINUTES,
    effectiveIntervalMinutes = AlarmSuppressionPolicy.DEFAULT_INTERVAL_MINUTES,
    backoffHint = null,
    exactAlarmGranted = null,
    standbyBucketLabel = "读取中…",
    ignoresBatteryOptimizations = null,
    lastWakeAtUtcMillis = null,
    healthAlert = null,
    scheduleStatusText = "读取中…",
    readState = KeepAliveSectionReadState.Loading,
)

private fun failedKeepAliveSectionState(): KeepAliveSectionState = emptyKeepAliveSectionState().copy(
    standbyBucketLabel = "无法读取",
    healthAlert = keepAliveReadFailureText(),
    scheduleStatusText = "无法读取",
    readState = KeepAliveSectionReadState.Failed,
)

/** 保活取数失败的用户可见文案；不拼接异常信息，避免泄露路径或内部字段。 */
internal fun keepAliveReadFailureText(): String = "保活状态暂时无法读取，请稍后重试"
