package com.pim.app.ui.settings

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.location.PolicyTransitionWriteFailure
import com.pim.app.location.PolicyTransitionWriteFailureSource
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.mobile.sync.MobileSyncScheduler
import com.pim.app.permissions.PermissionStatusRepository
import com.pim.app.settings.TrackingSettings
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.ConnectionProbeOutcome
import com.pim.app.status.ConnectionProbeResult
import com.pim.app.status.ConnectionProbeService
import com.pim.app.status.ConnectionProbeStore
import com.pim.app.status.probeRefreshDelayMillis
import com.pim.app.status.resolveProbeResult
import com.pim.app.mobile.diagnostics.DiagnosticOperations
import com.pim.app.recovery.CollectionState
import com.pim.app.recovery.RunningStateRestorer
import com.pim.app.notes.NoteRepository
import com.pim.app.recording.RecordingRepository
import com.pim.app.schedule.ScheduleCacheStore
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.status.PolicyTransitionHistorySource
import com.pim.app.status.PolicyTransitionSnapshot
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerUrlValidator
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginResult
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import com.pim.app.update.InstallHandoff
import com.pim.app.update.UPDATE_CHECK_INTERVAL_MILLIS
import com.pim.app.update.UpdateCheckClient
import com.pim.app.update.UpdateCheckSchedule
import com.pim.app.update.UpdateDownloader
import com.pim.app.update.UpdateInstaller
import com.pim.app.update.UpdateTask
import com.pim.app.update.UpdateUiState
import com.pim.app.update.isNewerRelease
import com.pim.app.update.releaseVersionProblem
import com.pim.app.update.validateReleaseUrl
import com.pim.app.update.UpdateCheckOutcome
import com.pim.app.update.UpdateDownloadState
import com.pim.app.update.hasAvailableUpdate
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Instant
import timber.log.Timber

enum class DiagnosticClearFeedback {
    Cleared,
    Failed
}

data class SettingsUiState(
    val apiAddress: String = "",
    val apiWarnings: Set<String> = emptySet(),
    val apiError: String? = null,
    val apiStatus: String? = null,
    val isLoggedIn: Boolean = false,
    val loginStatus: String? = null,
    val continuousCollectionEnabled: Boolean = false,
    val collectionStatus: String? = null,
    val isBusy: Boolean = false,
    val trackingProfile: String = TrackingSettings.defaults().profile,
    val normalMinText: String = (TrackingSettings.defaults().normalIntervalMillis / 60_000.0).toDisplayNumber(),
    val scheduleMinText: String = (TrackingSettings.defaults().scheduleLowFrequencyIntervalMillis / 60_000.0).toDisplayNumber(),
    val movementSecText: String = (TrackingSettings.defaults().movementIntervalMillis / 1_000.0).toDisplayNumber(),
    val recoveryMetersText: String = TrackingSettings.defaults().scheduleRecoveryThresholdMeters.toFloat().toDisplayNumber(),
    val altitudeSecText: String = (TrackingSettings.defaults().altitudeWaitTimeoutMillis / 1_000.0).toDisplayNumber(),
    val advancedErrors: Map<String, String> = emptyMap(),
    val syncOnUnmeteredOnly: Boolean = false,
    /** WO-ANDROID-GATE-20260926 REQ-5：高频冲刺开关（默认开，持久化，改后无需重启即生效）。 */
    val sprintEnabled: Boolean = true,
    val verboseLoggingEnabled: Boolean = false,
    val verboseLoggingUntilUtcMillis: Long? = null,
    val logRetentionDays: Int = 7,
    val operationalStatus: String? = null,
    val permissions: PermissionStatusSnapshot = PermissionStatusSnapshot(false, false, false, false, false, false),
    val showClearDiagnosticsConfirmation: Boolean = false,
    val isClearingDiagnostics: Boolean = false,
    val diagnosticClearFeedback: DiagnosticClearFeedback? = null,
    val appVersion: String = "unknown",
    val versionCode: Long = 0,
    val gitSha: String = "unknown",
    val update: UpdateUiState = UpdateUiState(),
    val updateInstallMessage: String? = null,
    val recordingInProgress: Boolean = false,
    /** WO-ANDROID-POLICY-TRANSITION-20260928 REQ-5：30 天窗口内的切换记录（时间倒序）。 */
    val policyHistory: List<PolicyTransitionSnapshot> = emptyList(),
    /** REQ-5：30 天窗口内条数（「30 天内共 N 条」逐字取它，AC-5.4）。 */
    val policyHistoryTotalInWindow: Int = 0,
    /** REQ-5（D-3 / P2）：默认只显示 20 条，展开后在板块内显示全部。 */
    val policyHistoryExpanded: Boolean = false,
    /** REQ-3：写入失败状态（板块顶部提示 + 诊断导出字段）。 */
    val policyTransitionWriteFailure: PolicyTransitionWriteFailure = PolicyTransitionWriteFailure.None
)

private enum class SaveServerUrlResult {
    Success,
    SessionClearFailed,
    CommitFailed
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val serverSettingsStore: ServerSettingsStore,
    private val tokenManager: TokenManager,
    private val serverBoundLoginCoordinator: ServerBoundLoginCoordinator,
    private val trackingSettingsStore: TrackingSettingsStore,
    private val foregroundLocationController: ForegroundLocationController,
    private val permissionStatusRepository: PermissionStatusRepository,
    private val connectionProbeService: ConnectionProbeService,
    private val connectionProbeStore: ConnectionProbeStore,
    private val mobileSyncScheduler: MobileSyncScheduler,
    private val diagnosticOperations: DiagnosticOperations,
    private val runningStateRestorer: RunningStateRestorer,
    private val webViewSiteDataCleaner: WebViewSiteDataCleaner,
    private val scheduleCacheStore: ScheduleCacheStore,
    private val updateCheckClient: UpdateCheckClient,
    private val notes: NoteRepository,
    private val recordings: RecordingRepository,
    private val updateDownloader: UpdateDownloader,
    private val updateInstaller: UpdateInstaller,
    private val policyTransitionHistorySource: PolicyTransitionHistorySource,
    private val policyTransitionWriteFailureSource: PolicyTransitionWriteFailureSource,
    @ApplicationContext private val appContext: Context
) : ViewModel() {
    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()
    private val updatePrefs = appContext.getSharedPreferences("pim_update_check", Context.MODE_PRIVATE)
    private val checking = java.util.concurrent.atomic.AtomicBoolean(false)
    private var updateJob: Job? = null
    private var downloadJob: Job? = null
    private var updateGeneration = 0
    private var downloadGeneration = 0
    private var downloadedFile: File? = null
    private var downloadedVersion: String? = null

    init {
        refresh(runProbe = false)
        viewModelScope.launch { checkUpdateIfDue() }
        viewModelScope.launch {
            recordings.state.collect { snapshot ->
                _state.update {
                    it.copy(recordingInProgress = snapshot.session?.active == true || snapshot.preparing)
                }
            }
        }
        observePolicyTransitionHistory()
    }

    /** REQ-5：历史板块的数据流（30 天窗口 + 窗口内计数），以及 REQ-3 的失败状态。 */
    private fun observePolicyTransitionHistory() {
        viewModelScope.launch {
            // 行与分母来自同一个窗口快照，AC-5.4 的「N 与可见条数一致」不会因窗口漂移而破。
            policyTransitionHistorySource.observeWindow().collect { window ->
                _state.update {
                    it.copy(
                        policyHistory = window.rows,
                        policyHistoryTotalInWindow = window.totalInWindow
                    )
                }
            }
        }
        viewModelScope.launch {
            policyTransitionWriteFailureSource.state.collect { failure ->
                _state.update { it.copy(policyTransitionWriteFailure = failure) }
            }
        }
    }

    /** REQ-5（D-7）：板块内「展开全部」，不新建二级页面。 */
    fun expandPolicyTransitionHistory() {
        _state.update { it.copy(policyHistoryExpanded = true) }
    }

    fun refresh() {
        refresh(runProbe = true)
    }

    private fun refresh(runProbe: Boolean) {
        reloadOperationalState()
        viewModelScope.launch {
            val address = serverSettingsStore.getBaseUrl()
            val validation = ServerUrlValidator.validate(address)
            _state.update {
                it.copy(
                    apiAddress = address,
                    apiWarnings = validation.warnings,
                    apiError = validation.reasonCode?.takeUnless { validation.isValid },
                    isLoggedIn = hasCurrentServerSession(),
                    continuousCollectionEnabled = persistedCollectionEnabled(),
                    permissions = permissionStatusRepository.snapshot()
                )
            }
            if (runProbe) {
                runConnectionProbe(force = false)
            }
        }
    }

    fun updateApiAddress(value: String) {
        val validation = ServerUrlValidator.validate(value)
        _state.update {
            it.copy(
                apiAddress = value,
                apiWarnings = validation.warnings,
                apiError = validation.reasonCode?.takeUnless { validation.isValid },
                apiStatus = null
            )
        }
    }

    fun saveApiAddress(): Boolean {
        val validation = ServerUrlValidator.validate(state.value.apiAddress)
        if (!validation.isValid) {
            _state.update {
                it.copy(
                    apiWarnings = validation.warnings,
                    apiError = validation.reasonCode,
                    apiStatus = "API 地址无效，无法保存。"
                )
            }
            return false
        }

        return when (saveServerUrl(validation.normalizedUrl)) {
            SaveServerUrlResult.Success -> {
                reloadPersistedServerState(
                    apiError = null,
                    apiStatus = "API 地址已保存。"
                )
                true
            }
            SaveServerUrlResult.SessionClearFailed -> {
                reloadPersistedServerState(
                    apiError = "旧会话无法清除，请重试。",
                    apiStatus = "API 地址保存失败，无法清理旧会话。"
                )
                false
            }
            SaveServerUrlResult.CommitFailed -> {
                reloadPersistedServerState(
                    apiError = "API 地址无法写入本地设置，请重试。",
                    apiStatus = "API 地址保存失败。"
                )
                false
            }
        }
    }

    fun testConnection() {
        val validation = ServerUrlValidator.validate(state.value.apiAddress)
        if (!validation.isValid) {
            _state.update { it.copy(apiError = validation.reasonCode, apiStatus = "请先输入有效的 API 地址。") }
            return
        }
        if (!saveApiAddress()) return
        viewModelScope.launch {
            _state.update {
                it.copy(
                    isBusy = true,
                    apiStatus = "正在测试连接…"
                )
            }
            runConnectionProbe(force = true, finishBusyState = true)
        }
    }

    fun login(username: String, password: String) {
        if (username.isBlank() || password.isBlank()) {
            _state.update { it.copy(loginStatus = "请输入用户名和密码。") }
            return
        }
        val validation = ServerUrlValidator.validate(state.value.apiAddress)
        if (!validation.isValid) {
            _state.update { it.copy(apiError = validation.reasonCode, loginStatus = "请先保存有效的 API 地址。") }
            return
        }

        if (!saveApiAddress()) return
        viewModelScope.launch {
            _state.update { it.copy(isBusy = true, loginStatus = "正在登录...") }
            runCatching {
                when (val result = serverBoundLoginCoordinator.login(username, password)) {
                    ServerBoundLoginResult.Success -> Unit
                    ServerBoundLoginResult.StaleServer -> {
                        error("登录期间服务器地址已更改，请重试。")
                    }
                    ServerBoundLoginResult.SessionSaveFailed -> {
                        error("登录凭据无法安全保存，请重试。")
                    }
                    is ServerBoundLoginResult.Failure -> throw result.error
                }
            }.fold(
                onSuccess = {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            isLoggedIn = hasCurrentServerSession(),
                            loginStatus = "登录成功。",
                            continuousCollectionEnabled = persistedCollectionEnabled()
                        )
                    }
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    _state.update {
                        it.copy(
                            isBusy = false,
                            isLoggedIn = hasCurrentServerSession(),
                            loginStatus = "登录失败，请重试"
                        )
                    }
                }
            )
        }
    }

    fun logout() {
        val oldOrigin = extractOrigin(serverSettingsStore.getBaseUrl())
        if (!tokenManager.clear()) {
            _state.update {
                it.copy(
                    isLoggedIn = hasCurrentServerSession(),
                    loginStatus = "退出失败：安全存储暂时不可用。"
                )
            }
            return
        }
        if (oldOrigin != null) {
            runCatching { webViewSiteDataCleaner.clearOrigin(oldOrigin) }
        }
        val collectionIntent = persistedCollectionEnabled()
        _state.update {
            it.copy(
                isLoggedIn = false,
                loginStatus = "已退出登录。",
                continuousCollectionEnabled = collectionIntent,
                collectionStatus = "已退出登录，持续采集设置保持不变。"
            )
        }
        val identity = serverIdentityFor(serverSettingsStore.getBaseUrl())
        if (identity != null) {
            scheduleCacheStore.clear(identity)
        }
    }

    fun setContinuousCollectionEnabled(enabled: Boolean) {
        if (!enabled) {
            trackingSettingsStore.setContinuousCollectionEnabled(false)
            foregroundLocationController.stop()
            _state.update {
                it.copy(
                    continuousCollectionEnabled = false,
                    collectionStatus = "持续采集已关闭。"
                )
            }
            return
        }

        val validation = ServerUrlValidator.validate(state.value.apiAddress)
        if (!validation.isValid) {
            keepCollectionOff("请先保存有效的 API 地址。") {
                it.copy(apiError = validation.reasonCode)
            }
            return
        }

        when (saveServerUrl(validation.normalizedUrl)) {
            SaveServerUrlResult.Success -> {
                val normalized = validation.normalizedUrl
                reloadPersistedServerState(apiError = null, apiStatus = state.value.apiStatus)

                if (!hasCurrentServerSession()) {
                    showCollectionBlocked("请先登录后再开启持续采集。")
                    return
                }

                trackingSettingsStore.setContinuousCollectionEnabled(true)

                val missingPermissions = missingCollectionPermissions()
                if (missingPermissions.isNotEmpty()) {
                    _state.update {
                        it.copy(
                            apiAddress = normalized,
                            apiWarnings = validation.warnings,
                            apiError = null,
                            continuousCollectionEnabled = true,
                            collectionStatus = "缺少权限：${missingPermissions.joinToString("、")}。"
                        )
                    }
                    return
                }

                _state.update {
                    it.copy(
                        apiAddress = normalized,
                        apiWarnings = validation.warnings,
                        apiError = null,
                        continuousCollectionEnabled = true,
                        collectionStatus = "正在启动前台定位服务。"
                    )
                }
                runCatching {
                    foregroundLocationController.start()
                }.onFailure {
                    _state.update {
                        it.copy(
                            continuousCollectionEnabled = true,
                            collectionStatus = "启动失败，请查看状态页"
                        )
                    }
                }
            }
            SaveServerUrlResult.SessionClearFailed -> {
                reloadPersistedServerState(
                    apiError = "旧会话无法清除，请重试。",
                    apiStatus = "API 地址保存失败，已重新载入当前配置。"
                )
                _state.update {
                    it.copy(collectionStatus = "API 地址保存失败，持续采集设置保持不变。")
                }
            }
            SaveServerUrlResult.CommitFailed -> {
                reloadPersistedServerState(
                    apiError = "API 地址无法写入本地设置，请重试。",
                    apiStatus = "API 地址保存失败，已重新载入当前配置。"
                )
                _state.update {
                    it.copy(collectionStatus = "API 地址保存失败，持续采集设置保持不变。")
                }
            }
        }
    }

    fun applyTrackingPreset(profileId: String) {
        trackingSettingsStore.applyPreset(profileId)
        reloadOperationalState()
        reloadForegroundCollectionIfEnabled()
    }

    fun updateNormalMinText(value: String) {
        _state.update { it.copy(normalMinText = value) }
    }

    fun updateScheduleMinText(value: String) {
        _state.update { it.copy(scheduleMinText = value) }
    }

    fun updateMovementSecText(value: String) {
        _state.update { it.copy(movementSecText = value) }
    }

    fun updateRecoveryMetersText(value: String) {
        _state.update { it.copy(recoveryMetersText = value) }
    }

    fun updateAltitudeSecText(value: String) {
        _state.update { it.copy(altitudeSecText = value) }
    }

    fun saveAdvancedSettings(): Boolean {
        val errors = mutableMapOf<String, String>()

        val normalMin = state.value.normalMinText.toDoubleOrNull()
        val scheduleMin = state.value.scheduleMinText.toDoubleOrNull()
        val movementSec = state.value.movementSecText.toDoubleOrNull()
        val recoveryMeters = state.value.recoveryMetersText.toDoubleOrNull()
        val altitudeSec = state.value.altitudeSecText.toDoubleOrNull()

        if (normalMin == null || !normalMin.isFinite() || normalMin < 1.0 || normalMin > 15.0) {
            errors["normalInterval"] = "正常间隔需在 1–15 分钟之间。"
        }
        if (scheduleMin == null || !scheduleMin.isFinite() || scheduleMin < 5.0 || scheduleMin > 60.0) {
            errors["scheduleInterval"] = "调度间隔需在 5–60 分钟之间。"
        }
        if (movementSec == null || !movementSec.isFinite() || movementSec < 30.0 || movementSec > 300.0) {
            errors["movementInterval"] = "移动间隔需在 30–300 秒之间。"
        }
        if (recoveryMeters == null || !recoveryMeters.isFinite() || recoveryMeters < 25.0 || recoveryMeters > 500.0) {
            errors["recoveryThreshold"] = "恢复阈值需在 25–500 米之间。"
        }
        if (altitudeSec == null || !altitudeSec.isFinite() || altitudeSec < 0.0 || altitudeSec > 30.0) {
            errors["altitudeWait"] = "海拔等待需在 0–30 秒之间。"
        }

        if (errors.isNotEmpty()) {
            _state.update { it.copy(advancedErrors = errors) }
            return false
        }

        val current = trackingSettingsStore.read()
        trackingSettingsStore.write(
            current.copy(
                profile = "custom",
                normalIntervalMillis = (normalMin!! * 60_000).toLong(),
                scheduleLowFrequencyIntervalMillis = (scheduleMin!! * 60_000).toLong(),
                movementIntervalMillis = (movementSec!! * 1_000).toLong(),
                scheduleRecoveryThresholdMeters = recoveryMeters!!,
                altitudeWaitTimeoutMillis = (altitudeSec!! * 1_000).toLong()
            )
        )
        reloadOperationalState()
        _state.update { it.copy(advancedErrors = emptyMap()) }
        reloadForegroundCollectionIfEnabled()
        return true
    }

    fun setSyncOnUnmeteredOnly(enabled: Boolean) {
        trackingSettingsStore.write(trackingSettingsStore.read().copy(syncOnUnmeteredOnly = enabled))
        mobileSyncScheduler.ensurePeriodic()
        _state.update { it.copy(syncOnUnmeteredOnly = trackingSettingsStore.read().syncOnUnmeteredOnly) }
    }

    /**
     * 切换高频冲刺开关（REQ-5 / AC-5.5）。
     *
     * **只写设置，不做任何重启动作**：采集循环与手动会话每个周期都重新读这个字段，
     * 因此自下一个周期起生效 —— 这正是 AC-5.5 要求的「无需重启应用或采集服务」。
     * 需求方对「假开关」零容忍（A4），所以这里刻意不附加任何需要重启的副作用。
     */
    fun setSprintEnabled(enabled: Boolean) {
        trackingSettingsStore.setSprintEnabled(enabled)
        _state.update { it.copy(sprintEnabled = trackingSettingsStore.read().sprintEnabled) }
    }

    fun setVerboseLoggingEnabled(enabled: Boolean) {
        val now = System.currentTimeMillis()
        trackingSettingsStore.setVerboseLoggingEnabled(enabled, now)
        val settings = trackingSettingsStore.read()
        _state.update {
            it.copy(
                verboseLoggingEnabled = enabled,
                verboseLoggingUntilUtcMillis = settings.verboseLoggingUntilUtcMillis
            )
        }
    }

    fun setLogRetentionDays(days: Int) {
        if (days !in setOf(1, 7, 14, 30)) return
        trackingSettingsStore.write(trackingSettingsStore.read().copy(logRetentionDays = days))
        _state.update { it.copy(logRetentionDays = trackingSettingsStore.read().logRetentionDays) }
    }

    fun resetOperationalDefaults() {
        trackingSettingsStore.resetOperationalDefaults()
        foregroundLocationController.stop()
        mobileSyncScheduler.ensurePeriodic()
        reloadOperationalState()
        _state.update { it.copy(collectionStatus = "持续采集已关闭。") }
    }

    fun isNewer(current: String?, remote: String?): Boolean = isNewerRelease(current, remote)

    /**
     * Automatic checks advance only after a successful platform lookup. A previous trusted
     * result stays visible when the current lookup fails, with its own timestamp.
     */
    suspend fun checkUpdateIfDue(force: Boolean = false) {
        val identity = serverIdentityFor(serverSettingsStore.getBaseUrl())
        if (identity == null) {
            if (state.value.update.outcome != UpdateCheckOutcome.NotChecked ||
                state.value.update.latestVersion != null
            ) {
                invalidateUpdateForServerChange()
            }
            return
        }
        resetUpdateIfServerChanged(identity)
        val schedule = UpdateCheckSchedule(updatePrefs.getLong(KEY_LAST_SUCCESS, 0L))
        if (!schedule.isDue(System.currentTimeMillis(), force)) {
            val current = appVersionName()
            _state.update { it.copy(update = it.update.copy(currentVersion = current)) }
            // Do not erase a failure that the user just saw merely because the last successful
            // check is still inside the 24-hour window. A fresh UI state can still restore the
            // trusted summary below.
            if (state.value.update.outcome != UpdateCheckOutcome.Failed) {
                restoreTrustedSummary(current)
            }
            return
        }
        checkUpdateInternal()
    }

    suspend fun checkUpdate() {
        checkUpdateInternal()
    }

    fun checkUpdateAsync() {
        if (updateJob?.isActive == true) return
        updateJob = viewModelScope.launch { checkUpdateInternal() }
    }

    fun checkUpdateIfDueAsync() {
        if (updateJob?.isActive == true) return
        updateJob = viewModelScope.launch { checkUpdateIfDue(force = false) }
    }

    suspend fun refreshUpdateForVisibleScreen(): Long {
        checkUpdateIfDue(force = false)
        return UPDATE_CHECK_INTERVAL_MILLIS
    }

    private suspend fun checkUpdateInternal() {
        if (!checking.compareAndSet(false, true)) return
        try {
            checkUpdateInternalLocked()
        } finally {
            checking.set(false)
        }
    }

    private suspend fun checkUpdateInternalLocked() {
        val serverIdentity = serverIdentityFor(serverSettingsStore.getBaseUrl())
        if (serverIdentity == null) {
            invalidateUpdateForServerChange()
            return
        }
        resetUpdateIfServerChanged(serverIdentity)
        val schedule = UpdateCheckSchedule(updatePrefs.getLong(KEY_LAST_SUCCESS, 0L))
        val generation = ++updateGeneration
        val current = appVersionName()
        _state.update {
            it.copy(
                updateInstallMessage = null,
                update = it.update.copy(
                    outcome = UpdateCheckOutcome.Checking,
                    currentVersion = current,
                    error = null,
                )
            )
        }
        try {
            val latest = withTimeout(20_000) { updateCheckClient.getLatest() }
            if (generation != updateGeneration) return
            if (serverIdentityFor(serverSettingsStore.getBaseUrl()) != serverIdentity) {
                invalidateUpdateForServerChange()
                return
            }
            if (!latest.error.isNullOrBlank()) {
                Timber.w("update check failed %s", latest.error)
                applyCheckFailure(latest.error.orEmpty(), trustedAt = latest.checkedAt)
                return
            }
            val remote = latest.androidVersion?.trim()?.takeIf { it.isNotEmpty() }
            val url = validateReleaseUrl(latest.androidUrl)
            val checkedAt = latest.checkedAt ?: Instant.now().toString()
            if (remote == null) {
                cancelUpdateDownload()
                updatePrefs.edit()
                    .remove(KEY_LAST_SUCCESS)
                    .remove(KEY_TRUSTED_VERSION)
                    .remove(KEY_TRUSTED_URL)
                    .remove(KEY_TRUSTED_AT)
                    .remove(KEY_TRUSTED_SERVER)
                    .commit()
                _state.update {
                    it.copy(
                        update = it.update.copy(
                            outcome = UpdateCheckOutcome.NoApplicableRelease,
                            currentVersion = current,
                            latestVersion = null,
                            downloadUrl = null,
                            checkedAt = checkedAt,
                            lastTrustedOutcome = null,
                            lastTrustedCheckedAt = null,
                            lastTrustedLatestVersion = null,
                            error = "暂未获取到适用版本",
                        )
                    )
                }
                return
            }
            val versionProblem = releaseVersionProblem(current, remote)
            if (versionProblem != null) {
                applyCheckFailure("版本信息解析失败：$versionProblem", trustedAt = checkedAt)
                return
            }
            val newer = isNewerRelease(current, remote)
            val outcome = when {
                !newer -> UpdateCheckOutcome.UpToDate
                url == null -> UpdateCheckOutcome.Failed
                else -> UpdateCheckOutcome.UpdateAvailable
            }
            if (outcome != UpdateCheckOutcome.Failed) {
                val nextSchedule = schedule.recordSuccess(System.currentTimeMillis())
                updatePrefs.edit()
                    .putLong(KEY_LAST_SUCCESS, nextSchedule.lastSuccessfulAtMillis)
                    .putString(KEY_TRUSTED_VERSION, remote)
                    .putString(KEY_TRUSTED_URL, url)
                    .putString(KEY_TRUSTED_AT, checkedAt)
                    .putString(KEY_TRUSTED_SERVER, serverIdentity)
                    .commit()
            }
            _state.update {
                it.copy(
                    update = it.update.copy(
                        outcome = outcome,
                        currentVersion = current,
                        latestVersion = remote,
                        downloadUrl = url,
                        checkedAt = checkedAt,
                        lastTrustedOutcome = if (outcome != UpdateCheckOutcome.Failed) {
                            outcome
                        } else {
                            it.update.lastTrustedOutcome
                        },
                        lastTrustedCheckedAt = if (outcome != UpdateCheckOutcome.Failed) {
                            checkedAt
                        } else {
                            it.update.lastTrustedCheckedAt
                        },
                        lastTrustedLatestVersion = if (outcome != UpdateCheckOutcome.Failed) {
                            remote
                        } else {
                            it.update.lastTrustedLatestVersion
                        },
                        error = if (url == null && newer) {
                            "发现新版 $remote，但下载地址不是可接受的 HTTPS 发布来源。"
                        } else null,
                    )
                )
            }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            if (generation != updateGeneration) return
            if (serverIdentityFor(serverSettingsStore.getBaseUrl()) != serverIdentity) {
                invalidateUpdateForServerChange()
                return
            }
            Timber.w(error, "update check exception")
            applyCheckFailure(updateCheckErrorMessage(error), trustedAt = null)
        }
    }

    private fun updateCheckErrorMessage(error: Exception): String = when {
        error is TimeoutCancellationException -> "检查更新超时，请稍后重试。"
        error is java.io.IOException -> "网络不可用或请求失败：${error.message ?: "I/O 错误"}"
        error is kotlinx.serialization.SerializationException -> "版本信息解析失败，请稍后重试。"
        else -> "检查更新失败：${error.message ?: error::class.java.simpleName}"
    }

    private fun applyCheckFailure(message: String, trustedAt: String?) {
        val current = appVersionName()
        restoreTrustedSummary(current)
        val trusted = state.value.update
        _state.update {
            it.copy(
                update = it.update.copy(
                    outcome = UpdateCheckOutcome.Failed,
                    currentVersion = current,
                    checkedAt = trustedAt,
                    lastTrustedOutcome = trusted.outcome.takeIf {
                        it == UpdateCheckOutcome.UpToDate ||
                            it == UpdateCheckOutcome.UpdateAvailable
                    },
                    lastTrustedCheckedAt = trusted.lastTrustedCheckedAt,
                    lastTrustedLatestVersion = trusted.lastTrustedLatestVersion,
                    error = message,
                )
            )
        }
    }

    private fun restoreTrustedSummary(current: String) {
        val identity = serverIdentityFor(serverSettingsStore.getBaseUrl()) ?: return
        resetUpdateIfServerChanged(identity)
        val version = updatePrefs.getString(KEY_TRUSTED_VERSION, null)
        val url = updatePrefs.getString(KEY_TRUSTED_URL, null)
        val at = updatePrefs.getString(KEY_TRUSTED_AT, null)
        if (version == null && at == null) return
        val trustedUrl = validateReleaseUrl(url)
        val newer = version != null && isNewerRelease(current, version)
        val outcome = when {
            version == null -> state.value.update.outcome
            !newer -> UpdateCheckOutcome.UpToDate
            trustedUrl == null -> UpdateCheckOutcome.Failed
            else -> UpdateCheckOutcome.UpdateAvailable
        }
        _state.update {
            it.copy(
                update = it.update.copy(
                    outcome = outcome,
                    currentVersion = current,
                    lastTrustedOutcome = outcome,
                    lastTrustedLatestVersion = version,
                    lastTrustedCheckedAt = at,
                    latestVersion = version,
                    downloadUrl = trustedUrl,
                    error = if (version != null && newer && trustedUrl == null) {
                        "上次可信版本缺少可接受的 HTTPS 下载来源。"
                    } else {
                        it.update.error
                    },
                )
            )
        }
    }

    private fun resetUpdateIfServerChanged(identity: String) {
        if (updatePrefs.getString(KEY_TRUSTED_SERVER, null) == identity) return
        invalidateUpdateForServerChange()
    }

    private fun invalidateUpdateForServerChange() {
        updateGeneration++
        downloadGeneration++
        downloadJob?.cancel()
        downloadJob = null
        updateDownloader.cancel()
        downloadedFile?.let(updateDownloader::delete)
        downloadedFile = null
        downloadedVersion = null
        updatePrefs.edit().clear().commit()
        val current = appVersionName()
        _state.update {
            it.copy(
                update = UpdateUiState(currentVersion = current),
                updateInstallMessage = null,
            )
        }
    }

    /** Downloads are bound to the version and source resolved by this check. */
    fun startUpdateDownload() {
        val update = state.value.update
        val version = update.latestVersion ?: return
        val url = update.downloadUrl ?: return
        if (!update.hasAvailableUpdate()) return
        if (downloadJob?.isActive == true) return
        val serverIdentity = serverIdentityFor(serverSettingsStore.getBaseUrl())
        if (serverIdentity == null) {
            _state.update { it.copy(updateInstallMessage = "当前服务器身份无法确认，无法下载更新。") }
            return
        }
        val generation = ++downloadGeneration
        _state.update {
            it.copy(
                updateInstallMessage = null,
                update = it.update.copy(
                    task = UpdateTask(
                        targetVersion = version,
                        sourceUrl = url,
                        serverIdentity = serverIdentity,
                        state = UpdateDownloadState.Downloading,
                    )
                )
            )
        }
        downloadJob = viewModelScope.launch {
            try {
                val file = updateDownloader.download(url, version) { done, total ->
                    if (generation == downloadGeneration) _state.update {
                        it.copy(update = it.update.copy(
                            task = it.update.task.copy(downloadedBytes = done, totalBytes = total)
                        ))
                    }
                }
                if (generation != downloadGeneration) {
                    updateDownloader.delete(file)
                    return@launch
                }
                if (serverIdentityFor(serverSettingsStore.getBaseUrl()) != serverIdentity) {
                    updateDownloader.delete(file)
                    invalidateUpdateForServerChange()
                    return@launch
                }
                _state.update {
                    it.copy(update = it.update.copy(
                        task = it.update.task.copy(state = UpdateDownloadState.Verifying)
                    ))
                }
                val (digest, packageError) = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    updateDownloader.sha256(file) to updateDownloader.verifyPackage(file, version)
                }
                if (generation != downloadGeneration) {
                    updateDownloader.delete(file)
                    return@launch
                }
                if (serverIdentityFor(serverSettingsStore.getBaseUrl()) != serverIdentity) {
                    updateDownloader.delete(file)
                    invalidateUpdateForServerChange()
                    return@launch
                }
                if (packageError != null) {
                    updateDownloader.delete(file)
                    _state.update {
                        it.copy(update = it.update.copy(
                            task = it.update.task.copy(
                                state = UpdateDownloadState.Failed,
                                error = packageError,
                            )
                        ))
                    }
                    return@launch
                }
                downloadedFile = file
                downloadedVersion = version
                Timber.i("更新包下载完成 version=%s bytes=%d sha256=%s", version, file.length(), digest)
                _state.update {
                    it.copy(update = it.update.copy(
                        task = it.update.task.copy(
                            downloadedBytes = file.length(),
                            totalBytes = file.length(),
                            state = UpdateDownloadState.ReadyToInstall,
                            sha256 = digest,
                        )
                    ))
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (generation != downloadGeneration) return@launch
                Timber.w(error, "update download failed")
                _state.update {
                    it.copy(update = it.update.copy(
                        task = it.update.task.copy(
                            state = UpdateDownloadState.Failed,
                            error = error.message ?: "下载失败",
                        )
                    ))
                }
            }
        }
    }

    fun cancelUpdateDownload() {
        downloadGeneration++
        downloadJob?.cancel()
        downloadJob = null
        updateDownloader.cancel()
        downloadedFile?.let(updateDownloader::delete)
        downloadedFile = null
        downloadedVersion = null
        _state.update {
            it.copy(update = it.update.copy(task = UpdateTask()), updateInstallMessage = null)
        }
    }

    /** Explicit user action only; this never auto-installs or silently restarts the app. */
    fun requestInstallUpdate() = viewModelScope.launch {
        try {
            handoffUpdate()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.w(error, "update install handoff failed")
            _state.update {
                it.copy(
                    updateInstallMessage = "安装准备失败：${error.message ?: "请重试"}",
                )
            }
        }
    }

    private suspend fun handoffUpdate() {
        val apk = downloadedFile
        val version = downloadedVersion
        val task = state.value.update.task
        val serverIdentity = serverIdentityFor(serverSettingsStore.getBaseUrl())
        val generation = updateGeneration
        val installedVersion = appVersionName()
        if (serverIdentity == null) {
            _state.update { it.copy(updateInstallMessage = "当前服务器身份无法确认，未进入安装。") }
            return
        }
        if (task.state != UpdateDownloadState.ReadyToInstall ||
            task.targetVersion != version ||
            task.serverIdentity != serverIdentity ||
            task.sourceUrl == null ||
            validateReleaseUrl(task.sourceUrl) != task.sourceUrl ||
            apk == null || version == null || !apk.isFile
        ) {
            _state.update { it.copy(updateInstallMessage = "没有校验完成的安装包，请重新下载。") }
            return
        }
        if (!isNewerRelease(installedVersion, version)) {
            updateDownloader.delete(apk)
            downloadedFile = null
            downloadedVersion = null
            _state.update {
                it.copy(
                    update = it.update.copy(task = UpdateTask()),
                    updateInstallMessage = "当前安装版本已不低于下载的 v$version，无需安装。",
                )
            }
            return
        }
        if (recordings.state.value.session?.active == true) {
            _state.update { it.copy(updateInstallMessage = "录音结束后可安装") }
            return
        }
        if (recordings.state.value.preparing) {
            _state.update { it.copy(updateInstallMessage = "录音正在准备，请结束后再安装。") }
            return
        }
        val expectedHash = state.value.update.task.sha256
        if (expectedHash.isNullOrBlank()) {
            _state.update { it.copy(updateInstallMessage = "安装包缺少本地校验记录，请重新下载。") }
            return
        }
        val actualHash = withContext(kotlinx.coroutines.Dispatchers.IO) { updateDownloader.sha256(apk) }
        if (actualHash != expectedHash) {
            updateDownloader.delete(apk)
            downloadedFile = null
            downloadedVersion = null
            _state.update {
                it.copy(
                    update = it.update.copy(
                        task = it.update.task.copy(
                            state = UpdateDownloadState.Failed,
                            error = "安装包本地校验失败，已删除，请重新下载。",
                        )
                    )
                )
            }
            return
        }
        val packageProblem = withContext(kotlinx.coroutines.Dispatchers.IO) {
            updateDownloader.verifyPackage(apk, version)
        }
        if (packageProblem != null) {
            updateDownloader.delete(apk)
            downloadedFile = null
            downloadedVersion = null
            _state.update {
                it.copy(
                    update = it.update.copy(
                        task = it.update.task.copy(
                            state = UpdateDownloadState.Failed,
                            error = packageProblem,
                        )
                    )
                )
            }
            return
        }
        val saveFailure = ensureNotesSavedForInstall()
        if (saveFailure != null) {
            _state.update { it.copy(updateInstallMessage = saveFailure) }
            return
        }
        // Recheck at the actual handoff point: a recording may have started while the APK was
        // being hashed or the notebook checkpoint was running. A server switch or a newer check
        // also invalidates this handoff, even if the old file still exists momentarily.
        if (serverIdentityFor(serverSettingsStore.getBaseUrl()) != serverIdentity) {
            invalidateUpdateForServerChange()
            _state.update {
                it.copy(updateInstallMessage = "服务器或更新状态已变化，已取消本次安装，请重新检查更新。")
            }
            return
        }
        if (generation != updateGeneration) {
            _state.update {
                it.copy(updateInstallMessage = "服务器或更新状态已变化，已取消本次安装，请重新检查更新。")
            }
            return
        }
        val currentTask = state.value.update.task
        if (currentTask.state != UpdateDownloadState.ReadyToInstall ||
            currentTask.targetVersion != version ||
            currentTask.serverIdentity != serverIdentity ||
            currentTask.sourceUrl == null ||
            validateReleaseUrl(currentTask.sourceUrl) != currentTask.sourceUrl ||
            currentTask.sha256 != expectedHash
        ) {
            _state.update { it.copy(updateInstallMessage = "安装包状态已变化，请重新下载。") }
            return
        }
        if (!isNewerRelease(appVersionName(), version)) {
            _state.update { it.copy(updateInstallMessage = "当前安装版本已不低于下载的 v$version，无需安装。") }
            return
        }
        if (recordings.state.value.session?.active == true || recordings.state.value.preparing) {
            _state.update { it.copy(updateInstallMessage = "录音结束后可安装") }
            return
        }
        when (updateInstaller.handoff(apk, version)) {
            InstallHandoff.Started -> _state.update {
                it.copy(updateInstallMessage = "已交给系统安装器，请在系统确认页完成更新。")
            }
            InstallHandoff.NeedsUnknownSources -> {
                val opened = runCatching {
                    appContext.startActivity(updateInstaller.unknownSourcesIntent())
                }.isSuccess
                _state.update {
                    it.copy(
                        updateInstallMessage = if (opened) {
                            "请允许 PIM 安装未知来源应用，返回后再次点击安装更新。"
                        } else {
                            "无法打开未知来源授权页，请在系统设置中允许 PIM 安装应用后重试。"
                        }
                    )
                }
            }
            InstallHandoff.Failed -> _state.update {
                it.copy(updateInstallMessage = "安装包无法交给系统安装器，请重新下载。")
            }
        }
    }

    /**
     * The installer replaces the process, so every locally edited document must be durable
     * before the system confirmation is opened. Upload queues are persisted by their own
     * repositories; this check deliberately fails closed when any note cannot be confirmed.
     */
    private suspend fun ensureNotesSavedForInstall(): String? {
        notes.initialize()
        val before = notes.state.value
        if (!before.loaded || before.loadFailed || before.errors.isNotEmpty()) {
            return "笔记尚未完整保存，先不进入安装；队列和当前输入均保留。"
        }
        for ((id, document) in before.documents) {
            if (before.savedRevisions[id] == document.revision) continue
            try {
                notes.checkpoint(id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return "当前输入尚未保存，先不进入安装；笔记与队列均保留。"
            }
        }
        val after = notes.state.value
        if (after.errors.isNotEmpty() ||
            after.documents.any { (id, document) -> after.savedRevisions[id] != document.revision }
        ) {
            return "当前输入尚未保存，先不进入安装；笔记与队列均保留。"
        }
        return null
    }

    private fun appVersionName(): String {
        return try {
            val pm = appContext.packageManager
            val pkg = appContext.packageName
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0)
            }
            info.versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun appVersionInfo(): Pair<String, Long> {
        return try {
            val pm = appContext.packageManager
            val pkg = appContext.packageName
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0)
            }
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
            (info.versionName ?: "unknown") to vc
        } catch (_: Exception) {
            "unknown" to 0L
        }
    }

    private fun resolveGitSha(): String {
        try {
            val clazz = Class.forName("com.pim.app.BuildConfig")
            val field = clazz.getField("GIT_SHA")
            val v = field.get(null) as? String
            if (!v.isNullOrBlank() && v != "unknown") return v
        } catch (_: Exception) {}
        try {
            val env = System.getenv("CI_GIT_SHA")
            if (!env.isNullOrBlank()) return env
        } catch (_: Exception) {}
        try {
            val env2 = System.getenv("GIT_SHA")
            if (!env2.isNullOrBlank()) return env2
        } catch (_: Exception) {}
        return "unknown"
    }

    fun onResume() {
        val snapshot = permissionStatusRepository.snapshot()
        val collectionIntent = persistedCollectionEnabled()
        val (vn, vc) = appVersionInfo()
        val sha = resolveGitSha()
        _state.update {
            it.copy(
                permissions = snapshot,
                continuousCollectionEnabled = collectionIntent,
                appVersion = vn,
                versionCode = vc,
                gitSha = sha,
                update = it.update.copy(currentVersion = vn),
                recordingInProgress = recordings.state.value.session?.active == true ||
                    recordings.state.value.preparing,
            )
        }
        viewModelScope.launch { checkUpdateIfDue() }

        viewModelScope.launch {
            runCatching {
                runningStateRestorer.ensureRunningState()
            }.fold(
                onSuccess = { result ->
                    when (result.collectionState) {
                        CollectionState.Disabled -> {
                            _state.update { it.copy(collectionStatus = null) }
                        }
                        CollectionState.Blocked -> {
                            val missingNames = result.missingPermissions.map { perm ->
                                toDisplayPermissionName(perm)
                            }
                            _state.update {
                                it.copy(
                                    collectionStatus = "缺少权限：${missingNames.joinToString("、")}。",
                                    continuousCollectionEnabled = persistedCollectionEnabled()
                                )
                            }
                        }
                        CollectionState.AlreadyRunning -> {
                            _state.update {
                                it.copy(collectionStatus = "持续采集正在运行。")
                            }
                        }
                        CollectionState.StartRequested -> {
                            _state.update {
                                it.copy(collectionStatus = "已恢复持续采集。")
                            }
                        }
                        CollectionState.Failed -> {
                            _state.update {
                                it.copy(collectionStatus = "恢复失败，请查看状态页。")
                            }
                        }
                    }
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    _state.update {
                        it.copy(collectionStatus = "恢复失败，请查看状态页。")
                    }
                }
            )
        }
    }

    fun requestClearDiagnostics() {
        if (state.value.isBusy) return
        _state.update { it.copy(showClearDiagnosticsConfirmation = true) }
    }

    fun dismissClearDiagnosticsConfirmation() {
        if (state.value.isBusy) return
        _state.update { it.copy(showClearDiagnosticsConfirmation = false) }
    }

    fun confirmClearDiagnostics() {
        if (state.value.isBusy || state.value.isClearingDiagnostics) return
        _state.update {
            it.copy(
                isBusy = true,
                isClearingDiagnostics = true,
                showClearDiagnosticsConfirmation = false,
                diagnosticClearFeedback = null
            )
        }
        viewModelScope.launch {
            runCatching {
                diagnosticOperations.clearDiagnostics()
            }.fold(
                onSuccess = {
                    _state.update {
                        it.copy(
                            diagnosticClearFeedback = DiagnosticClearFeedback.Cleared,
                            isBusy = false,
                            isClearingDiagnostics = false
                        )
                    }
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    _state.update {
                        it.copy(
                            diagnosticClearFeedback = DiagnosticClearFeedback.Failed,
                            isBusy = false,
                            isClearingDiagnostics = false
                        )
                    }
                }
            )
        }
    }

    private fun saveServerUrl(newUrl: String): SaveServerUrlResult {
        val oldOrigin = extractOrigin(serverSettingsStore.getBaseUrl())
        val newOrigin = extractOrigin(newUrl)
        val oldIdentity = serverIdentityFor(serverSettingsStore.getBaseUrl())

        var clearedOldSession = false
        if (newOrigin != oldOrigin && newOrigin != null) {
            val snapshot = tokenManager.snapshot()
            if (snapshot.tokens != null && snapshot.serverIdentity != newOrigin) {
                clearedOldSession = tokenManager.clear()
                if (!clearedOldSession) return SaveServerUrlResult.SessionClearFailed
            }
        }

        val success = runCatching {
            serverSettingsStore.setBaseUrl(newUrl)
        }.isSuccess
        if (success && oldIdentity != serverIdentityFor(newUrl)) {
            invalidateUpdateForServerChange()
        }

        val shouldClearSiteData = oldOrigin != null && newOrigin != oldOrigin
            && (clearedOldSession || success)
        if (shouldClearSiteData) {
            runCatching { webViewSiteDataCleaner.clearOrigin(oldOrigin!!) }
        }

        if (success) {
            val newIdentity = serverIdentityFor(newUrl)
            if (oldIdentity != null && newIdentity != null && oldIdentity != newIdentity) {
                scheduleCacheStore.clear(oldIdentity)
            }
        }

        return if (success) SaveServerUrlResult.Success else SaveServerUrlResult.CommitFailed
    }

    private fun extractOrigin(url: String): String? {
        return runCatching { PimServerEndpoints.from(url).trustedOrigin }.getOrNull()
    }

    private fun missingCollectionPermissions(snapshot: PermissionStatusSnapshot? = null): List<String> {
        val permissions = snapshot ?: permissionStatusRepository.snapshot()
        return buildList {
            if (!permissions.notificationGranted) add("通知")
            if (!permissions.preciseLocationGranted) add("精确定位")
            if (!permissions.backgroundLocationGranted) add("后台定位")
        }
    }

    private fun keepCollectionOff(
        message: String,
        extraState: (SettingsUiState) -> SettingsUiState = { it }
    ) {
        trackingSettingsStore.setContinuousCollectionEnabled(false)
        foregroundLocationController.stop()
        _state.update {
            extraState(
                it.copy(
                    continuousCollectionEnabled = false,
                    collectionStatus = message
                )
            )
        }
    }

    private fun showCollectionBlocked(message: String) {
        _state.update {
            it.copy(
                continuousCollectionEnabled = persistedCollectionEnabled(),
                collectionStatus = message
            )
        }
    }

    suspend fun refreshConnectionForVisibleScreen(): Long {
        val succeeded = runConnectionProbe(force = false)
        return if (succeeded) {
            millisUntilRefresh()
        } else {
            PROBE_RETRY_MILLIS
        }
    }

    private fun reloadOperationalState() {
        val now = System.currentTimeMillis()
        val verboseEnabled = trackingSettingsStore.isVerboseLoggingEnabled(now)
        val settings = trackingSettingsStore.read()
        val (vn, vc) = appVersionInfo()
        val sha = resolveGitSha()
        _state.update {
            it.copy(
                trackingProfile = settings.profile,
                syncOnUnmeteredOnly = settings.syncOnUnmeteredOnly,
                sprintEnabled = settings.sprintEnabled,
                verboseLoggingEnabled = verboseEnabled,
                verboseLoggingUntilUtcMillis = settings.verboseLoggingUntilUtcMillis,
                logRetentionDays = settings.logRetentionDays,
                continuousCollectionEnabled = settings.continuousCollectionEnabled,
                normalMinText = (settings.normalIntervalMillis / 60_000.0).toDisplayNumber(),
                scheduleMinText = (settings.scheduleLowFrequencyIntervalMillis / 60_000.0).toDisplayNumber(),
                movementSecText = (settings.movementIntervalMillis / 1_000.0).toDisplayNumber(),
                recoveryMetersText = settings.scheduleRecoveryThresholdMeters.toFloat().toDisplayNumber(),
                altitudeSecText = (settings.altitudeWaitTimeoutMillis / 1_000.0).toDisplayNumber(),
                appVersion = vn,
                versionCode = vc,
                gitSha = sha
            )
        }
    }

    private fun reloadForegroundCollectionIfEnabled() {
        if (!trackingSettingsStore.read().continuousCollectionEnabled) return
        runCatching {
            foregroundLocationController.start()
        }.onFailure {
            _state.update {
                it.copy(collectionStatus = "设置已保存，但服务启动失败，请查看状态页")
            }
        }
    }

    private suspend fun runConnectionProbe(
        force: Boolean,
        finishBusyState: Boolean = false
    ): Boolean {
        val targetUrl = serverSettingsStore.getBaseUrl()
        val serverIdentity = runCatching {
            PimServerEndpoints.from(targetUrl).apiBaseUrl.toString()
        }.getOrNull()
        return try {
            val probeResult = resolveProbeResult(
                force = force,
                serverIdentity = serverIdentity,
                store = connectionProbeStore,
                probe = { connectionProbeService.probe(targetUrl) },
                save = { r ->
                    if (serverSettingsStore.getBaseUrl() == targetUrl) {
                        connectionProbeStore.save(r)
                    } else false
                },
                nowMillis = System.currentTimeMillis()
            )
            if (finishBusyState) {
                val currentUrl = serverSettingsStore.getBaseUrl()
                if (currentUrl == targetUrl) {
                    _state.update {
                        it.copy(apiStatus = probeResult.statusMessage(), isBusy = false)
                    }
                } else {
                    _state.update { it.copy(isBusy = false) }
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (finishBusyState) {
                val currentUrl = serverSettingsStore.getBaseUrl()
                if (currentUrl == targetUrl) {
                    _state.update {
                        it.copy(apiStatus = "连接测试失败。", isBusy = false)
                    }
                } else {
                    _state.update { it.copy(isBusy = false) }
                }
            }
            false
        }
    }

    private fun millisUntilRefresh(): Long {
        val serverUrl = serverSettingsStore.getBaseUrl()
        val serverIdentity = runCatching {
            com.pim.core.settings.PimServerEndpoints.from(serverUrl).apiBaseUrl.toString()
        }.getOrNull() ?: return ConnectionProbeStore.FRESHNESS_MILLIS
        return probeRefreshDelayMillis(
            result = connectionProbeStore.result.value,
            serverIdentity = serverIdentity,
            nowMillis = System.currentTimeMillis()
        )
    }

    private fun persistedCollectionEnabled(): Boolean {
        return trackingSettingsStore.read().continuousCollectionEnabled
    }

    private fun reloadPersistedServerState(
        apiError: String?,
        apiStatus: String?
    ) {
        val address = serverSettingsStore.getBaseUrl()
        val validation = ServerUrlValidator.validate(address)
        _state.update {
            it.copy(
                apiAddress = address,
                apiWarnings = validation.warnings,
                apiError = apiError ?: validation.reasonCode?.takeUnless { validation.isValid },
                apiStatus = apiStatus,
                isLoggedIn = hasCurrentServerSession(),
                continuousCollectionEnabled = persistedCollectionEnabled()
            )
        }
    }

    private fun hasCurrentServerSession(): Boolean {
        return !tokenManager
            .getAccessTokenForServer(serverSettingsStore.getBaseUrl())
            .isNullOrBlank()
    }

    private fun serverIdentityFor(url: String): String? {
        if (url.isBlank()) return null
        return runCatching {
            PimServerEndpoints.from(url).apiBaseUrl.toString()
        }.getOrNull()
    }

    companion object {
        private const val KEY_LAST_SUCCESS = "last_success_millis"
        private const val KEY_TRUSTED_VERSION = "trusted_version"
        private const val KEY_TRUSTED_URL = "trusted_url"
        private const val KEY_TRUSTED_AT = "trusted_checked_at"
        private const val KEY_TRUSTED_SERVER = "trusted_server"
    }
}

private fun Double.toDisplayNumber(): String =
    if (this == toLong().toDouble()) toLong().toString() else toString()

private fun Float.toDisplayNumber(): String =
    if (this == toLong().toFloat()) toLong().toString() else toString()

internal fun toDisplayPermissionName(code: String): String {
    return when (code) {
        "notification" -> "通知"
        "precise_location" -> "精确定位"
        "background_location" -> "后台定位"
        else -> "必要权限"
    }
}

private const val PROBE_RETRY_MILLIS = 30_000L

private fun ConnectionProbeResult.statusMessage(): String {
    return when (outcome) {
        ConnectionProbeOutcome.Reachable -> "连接成功。"
        ConnectionProbeOutcome.Partial -> safeMessage
            ?: "连接部分可用。"
        ConnectionProbeOutcome.Blocked -> safeMessage
            ?: "无法连接服务器。"
    }
}
