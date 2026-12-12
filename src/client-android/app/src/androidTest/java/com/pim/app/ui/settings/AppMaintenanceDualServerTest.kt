package com.pim.app.ui.settings

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import com.pim.app.TestPimApp
import com.pim.app.data.AppDatabase
import com.pim.app.keepalive.KeepAliveSettingsStore
import com.pim.app.keepalive.KeepAliveTestDoubles
import com.pim.app.keepalive.WakeEnvironment
import com.pim.app.keepalive.WakeExecutionChain
import com.pim.app.keepalive.ui.KeepAliveViewModel
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.mobile.sync.MobileSyncScheduler
import com.pim.app.mobile.usage.UsageAccessChecker
import com.pim.app.mute.EventMuteCoordinator
import com.pim.app.mute.EventMuteExecutor
import com.pim.app.mute.EventMuteSettingsStore
import com.pim.app.mute.ui.EventMuteViewModel
import com.pim.app.permissions.PermissionStatusRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.ConnectionProbeService
import com.pim.app.status.ConnectionProbeStore
import com.pim.app.status.ProbeTokenSource
import com.pim.app.ui.theme.PimAppTheme
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginTransport
import com.pim.core.auth.TokenManager
import com.pim.core.contract.ClientShellLatestResponse
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * WO-L12-DEVICE-UPDATE 返修（review 6309262957 Important 1/2）正式入口双服回归：
 * 从正式设置页（真实 SettingsScreen + 真实 SettingsViewModel）点入「应用维护」，
 * 在真实页面节点上断言服务器切换后的版本/下载入口/加载状态，不以协调器直调代替。
 *
 * 数据平面：Robolectric 进程内真实 ApiService 替身（按服务器返回脚本化响应）+
 * 本地 Mock 隔离风格的脚本化响应门闩，不指向产品服务器、不碰 pim_prod。
 * 服务器 A/B 以 SharedPreferences 中已确认的 baseUrl+代次区分（与生产 ServerSettingsStore 同源）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class AppMaintenanceDualServerTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val mainDispatcher = UnconfinedTestDispatcher()
    private val jobs = mutableListOf<kotlinx.coroutines.Job>()
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        shadowOf(app).grantPermissions(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACTIVITY_RECOGNITION
        )
        listOf(PREFS_SERVER, PREFS_AUTH, PREFS_TRACKING, PREFS_PROBE).forEach { name ->
            check(app.getSharedPreferences(name, android.content.Context.MODE_PRIVATE).edit().clear().commit())
        }
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        runCatching { db.close() }
        Dispatchers.resetMain()
    }

    /**
     * ① A 成功后整机首次正式切服：维护页不再显示 A 版本或下载入口；
     * B 检查失败仍无 A 入口，且 A 成功时间不抑制 B 自动检查（B 自动检查真正发起）。
     */
    @Test
    fun firstFormalServerSwitchClearsServerATrustedResultOnMaintenancePage() {
        val scripted = ScriptedApi(
            onLatest = { call ->
                if (call == 1) {
                    ClientShellLatestResponse(
                        androidVersion = "2999.01.9999",
                        androidUrl = "https://example.invalid/a.apk",
                        checkedAt = "2026-12-12T00:00:00Z"
                    )
                } else {
                    error("B 检查失败（回归用）")
                }
            }
        )
        val fixture = fixture(scripted)
        composeShowMaintenancePage(fixture)
        // A 自动检查已落盘：维护页可见 A 版本与下载入口（先证明 A 状态真实存在）。
        composeRule.onNodeWithTag("maintenance-latest-version").assertIsDisplayed()
        composeRule.onNodeWithText("最新版本：2999.01.9999").assertIsDisplayed()
        composeRule.onNodeWithTag("maintenance-open-download").assertIsDisplayed()

        // 返回设置页正式切服：updateApiAddress + saveApiAddress（正式保存路径）。
        composeRule.onNodeWithTag("maintenance-back").performClick()
        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        assertTrue(fixture.viewModel.saveApiAddress())
        awaitState { fixture.viewModel.updateState.value.status == UpdateStatus.NotChecked }

        composeShowMaintenancePage(fixture)
        composeRule.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        composeRule.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
        assertNull(fixture.viewModel.updateState.value.latestVersion)
        assertNull(fixture.viewModel.updateState.value.updateUrl)
        assertNull(fixture.viewModel.updateState.value.lastTrustedCheckedAt)

        // B 自动检查到期（A 成功时间不得抑制）：正式入口触发后应真正发起第 2 次调用并失败收口。
        kotlinx.coroutines.runBlocking { fixture.viewModel.refreshUpdateForVisibleScreen() }
        assertEquals("B 自动检查必须真正发起", 2, scripted.latestCalls)
        assertEquals(UpdateStatus.Failed, fixture.viewModel.updateState.value.status)
        composeShowMaintenancePage(fixture)
        composeRule.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
        composeRule.onNodeWithTag("maintenance-status-failed").assertIsDisplayed()
        assertNull(fixture.viewModel.updateState.value.updateUrl)
    }

    /**
     * ② A 请求挂起 → 正式切 B 并在维护页点「检查更新」启动 B 检查 →
     * B 等待期间释放 A 成功响应：B 保持检查中、按钮禁用、不显示 A 结果；B 终态按 B 收口。
     */
    @Test
    fun staleServerAResponseDuringServerBCheckKeepsBCheckingOnMaintenancePage() {
        val aGate = CompletableDeferred<ClientShellLatestResponse>()
        val bGate = CompletableDeferred<ClientShellLatestResponse>()
        val scripted = ScriptedApi(
            onLatest = { call -> if (call == 1) aGate.await() else bGate.await() }
        )
        val fixture = fixture(scripted)
        awaitState { scripted.latestCalls >= 1 }

        // 正式切服（saveApiAddress 正式路径）。
        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        assertTrue(fixture.viewModel.saveApiAddress())
        assertEquals(UpdateStatus.NotChecked, fixture.viewModel.updateState.value.status)

        // 打开维护页并在真实按钮上点按启动 B 检查。
        composeShowMaintenancePage(fixture)
        composeRule.onNodeWithTag("maintenance-check-update").performClick()
        awaitState { scripted.latestCalls >= 2 && fixture.viewModel.updateState.value.checking }
        assertTrue(fixture.viewModel.updateState.value.checking)

        // B 等待期间释放 A 的迟到成功响应。
        aGate.complete(
            ClientShellLatestResponse(
                androidVersion = "2999.01.9999",
                androidUrl = "https://example.invalid/a.apk",
                checkedAt = "2026-12-12T00:00:00Z"
            )
        )
        composeRule.waitForIdle()
        val duringB = fixture.viewModel.updateState.value
        assertTrue("释放 A 后 B 仍须保持检查中", duringB.checking)
        assertEquals(UpdateStatus.Checking, duringB.status)
        assertNull("不得显示 A 版本号", duringB.latestVersion)
        assertNull("不得显示 A 下载入口", duringB.updateUrl)
        composeRule.onNodeWithTag("maintenance-check-update").assertIsNotEnabled()
        composeRule.onNodeWithTag("maintenance-checking").assertIsDisplayed()
        composeRule.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        composeRule.onNodeWithTag("maintenance-open-download").assertDoesNotExist()

        // B 终态到达：按 B 结果收口（同版本 → 已是最新）。
        bGate.complete(
            ClientShellLatestResponse(
                androidVersion = "2026.12.1200",
                androidUrl = "https://example.invalid/b.apk",
                checkedAt = "2026-12-12T01:00:00Z"
            )
        )
        awaitState { !fixture.viewModel.updateState.value.checking }
        assertEquals(UpdateStatus.UpToDate, fixture.viewModel.updateState.value.status)
        assertEquals("2026.12.1200", fixture.viewModel.updateState.value.latestVersion)
        composeShowMaintenancePage(fixture)
        composeRule.onNodeWithTag("maintenance-status-up-to-date").assertIsDisplayed()
        composeRule.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
    }

    // ---- 脚手架 -----------------------------------------------------------

    private fun composeShowMaintenancePage(fixture: DualFixture) {
        composeRule.setContent {
            PimAppTheme {
                SettingsScreen(
                    viewModel = fixture.viewModel,
                    keepAliveViewModel = fixture.keepAliveViewModel,
                    eventMuteViewModel = fixture.eventMuteViewModel
                )
            }
        }
        composeRule.waitForIdle()
        // 正式导航：设置列表「应用维护」行 → 二级维护页（真实入口节点路径）。
        composeRule.onNodeWithTag("settings-app-maintenance").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("maintenance-root").assertIsDisplayed()
    }

    private fun awaitState(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            shadowOf(android.os.Looper.getMainLooper()).idle()
            mainDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(5)
        }
        assertTrue("等待双服状态超时", condition())
    }

    private fun fixture(scripted: ScriptedApi): DualFixture {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        fun prefs(name: String) = app.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
        val tokenManager = TokenManager(object : SecurePreferencesFactory {
            override fun open() = prefs(PREFS_AUTH)
        }, nowMillis = { 1_000L })
        val serverSettings = ServerSettingsStore(
            object : android.content.ContextWrapper(app) {
                override fun getSharedPreferences(name: String?, mode: Int) = prefs(PREFS_SERVER)
            },
            tokenManager
        )
        serverSettings.setBaseUrl(SERVER_A_URL)
        check(tokenManager.save("access-a", "refresh-a", Long.MAX_VALUE, SERVER_A_ORIGIN))

        val tracking = TrackingSettingsStore(prefs(PREFS_TRACKING))
        tracking.setContinuousCollectionEnabled(true)
        val coordinator = ServerBoundLoginCoordinator(
            serverSettings, tokenManager,
            ServerBoundLoginTransport { _, _ -> error("login transport is not used") }
        )
        val probeStore = ConnectionProbeStore(prefs(PREFS_PROBE), Json { ignoreUnknownKeys = true })
        val probeService = ConnectionProbeService(
            anonymousClient = OkHttpClient(), authenticatedClient = OkHttpClient(),
            tokenSource = ProbeTokenSource { null },
            wallClockMillis = { 1_000L }, monotonicNanos = { 0L }
        )
        val scheduler = MobileSyncScheduler(app, tracking)
        val permissionRepo = PermissionStatusRepository(app, UsageAccessChecker(app))
        val controller = com.pim.app.location.service.ForegroundLocationController(app)
        val logs = StructuredLogRepository(app, tracking) { System.currentTimeMillis() }
        val restorer = com.pim.app.recovery.RunningStateRestorer(
            trackingSettingsStore = tracking,
            permissionStatusRepository = permissionRepo,
            structuredLogRepository = logs,
            cancelLegacySyncWork = {},
            ensurePeriodicSync = { scheduler.ensurePeriodic() },
            isServiceRunning = { false },
            startCollection = { controller.start() }
        )
        val cacheDir = File(app.filesDir, "dual-maint-${System.nanoTime()}").apply { mkdirs() }
        val scheduleCache = com.pim.app.schedule.ScheduleCacheStore(cacheDir, Json { ignoreUnknownKeys = true })

        val keepStore = KeepAliveSettingsStore(app)
        val keepLedger = com.pim.app.keepalive.KeepAliveLedger(db.forensicEventDao(), logs)
        val keepNotifications = KeepAliveTestDoubles.notifications()
        val keepScheduler = KeepAliveTestDoubles.scheduler()
        val keepHealth = com.pim.app.keepalive.KeepAliveHealthMonitor(
            ledger = keepLedger, notifications = keepNotifications,
            settings = keepStore, logs = logs, nowUtcMillis = { 1_000_000L }
        )
        val keepChecker = com.pim.app.keepalive.ExactAlarmPermissionChecker(app, keepScheduler, logs)
        val keepGuidance = com.pim.app.keepalive.GuidanceDetector(app, keepChecker, logs)
        val keepChain = WakeExecutionChain(
            ledger = keepLedger, settingsStore = keepStore,
            environment = object : WakeEnvironment {
                override fun hasRequiredCollectionPermissions() = true
                override suspend fun isPaused(): Boolean = false
                override suspend fun isManualSessionActive(): Boolean = false
                override fun isForegroundServiceRunning(): Boolean = false
                override suspend fun requestSyncNow(): Boolean = true
                override suspend fun startForegroundService(): Boolean = true
                override suspend fun captureSinglePointFallback(): Boolean = true
            },
            logs = logs, nowUtcMillis = { 1_000_000L }
        )
        val keepCoordinator = com.pim.app.keepalive.KeepAliveCoordinator(
            settingsStore = keepStore, scheduler = keepScheduler, executionChain = keepChain,
            ledger = keepLedger, health = keepHealth, notifications = keepNotifications,
            logs = logs, nowUtcMillis = { 1_000_000L }
        )
        val keepAliveVm = KeepAliveViewModel(
            settingsStore = keepStore, coordinator = keepCoordinator, ledger = keepLedger,
            guidanceDetector = keepGuidance, permissionChecker = keepChecker, health = keepHealth, logs = logs
        )
        jobs += requireNotNull(keepAliveVm.viewModelScope.coroutineContext[kotlinx.coroutines.Job])

        val muteSettings = EventMuteSettingsStore(app)
        val muteDevice = object : com.pim.app.mute.EventMuteDevicePort {
            override fun hasDoNotDisturbAccess(): Boolean = true
            override fun currentState() = com.pim.app.mute.DeviceMuteState(ringerMode = 2)
            override fun applyMuted(): Boolean = true
            override fun restore(state: com.pim.app.mute.DeviceMuteState): com.pim.app.mute.RestoreResult =
                com.pim.app.mute.RestoreResult.Restored
        }
        val muteCoordinator = EventMuteCoordinator(
            apiService = scripted.api,
            settings = muteSettings,
            schedulePort = object : com.pim.app.mute.EventMuteSchedulePort {
                override suspend fun schedule(plan: List<com.pim.app.mute.PlannedMuteAlarm>) =
                    com.pim.app.mute.EventMuteAlarmScheduler.Result.Scheduled(
                        count = plan.size, firstAtUtcMillis = plan.firstOrNull()?.startUtcMillis
                    )
                override suspend fun cancelAll() = Unit
                override fun hasExactAlarmPermission(): Boolean = true
            },
            device = muteDevice,
            executor = EventMuteExecutor(
                settings = muteSettings, sessions = muteSettings, device = muteDevice, logs = logs
            ),
            logs = logs
        )
        val eventMuteVm = EventMuteViewModel(muteCoordinator)
        jobs += requireNotNull(eventMuteVm.viewModelScope.coroutineContext[kotlinx.coroutines.Job])

        val viewModel = SettingsViewModel(
            serverSettingsStore = serverSettings,
            tokenManager = tokenManager,
            serverBoundLoginCoordinator = coordinator,
            trackingSettingsStore = tracking,
            foregroundLocationController = controller,
            permissionStatusRepository = permissionRepo,
            connectionProbeService = probeService,
            connectionProbeStore = probeStore,
            mobileSyncScheduler = scheduler,
            diagnosticOperations = object : com.pim.app.mobile.diagnostics.DiagnosticOperations {
                override suspend fun export(includeRecentLocations: Boolean) =
                    com.pim.app.mobile.diagnostics.DiagnosticExportResult(File(""), 0)

                override suspend fun clearDiagnostics() {}
            },
            runningStateRestorer = restorer,
            webViewSiteDataCleaner = object : WebViewSiteDataCleaner {
                override fun clearOrigin(origin: String) {}
            },
            scheduleCacheStore = scheduleCache,
            api = scripted.api,
            policyTransitionHistorySource = object : com.pim.app.status.PolicyTransitionHistorySource {
                override fun observeLatest() =
                    kotlinx.coroutines.flow.flowOf(null as com.pim.app.status.PolicyTransitionSnapshot?)

                override fun observeWindow() =
                    kotlinx.coroutines.flow.flowOf(com.pim.app.status.PolicyTransitionWindow())
            },
            policyTransitionWriteFailureSource = object : com.pim.app.location.PolicyTransitionWriteFailureSource {
                override val state =
                    kotlinx.coroutines.flow.MutableStateFlow(com.pim.app.location.PolicyTransitionWriteFailure.None)
            },
            appContext = app
        )
        jobs += requireNotNull(viewModel.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        return DualFixture(viewModel, keepAliveVm, eventMuteVm)
    }

    private data class DualFixture(
        val viewModel: SettingsViewModel,
        val keepAliveViewModel: KeepAliveViewModel,
        val eventMuteViewModel: EventMuteViewModel
    )

    /** 脚本化 ApiService：仅 getClientLatest 被双服用例驱动，其余按接口默认诚实报错。 */
    private class ScriptedApi(
        private val onLatest: suspend (call: Int) -> ClientShellLatestResponse
    ) {
        var latestCalls: Int = 0
            private set

        val api: com.pim.core.network.ApiService = object : com.pim.app.testing.UnusedNoteOperations {
            override suspend fun getClientLatest(): ClientShellLatestResponse {
                latestCalls++
                return onLatest(latestCalls)
            }
        }
    }

    private companion object {
        const val PREFS_SERVER = "dual_maint_server"
        const val PREFS_AUTH = "dual_maint_auth"
        const val PREFS_TRACKING = "dual_maint_tracking"
        const val PREFS_PROBE = "dual_maint_probe"
        const val SERVER_A_URL = "https://server-a.example/api/v1/"
        const val SERVER_B_URL = "https://server-b.example/api/v1/"
        const val SERVER_A_ORIGIN = "https://server-a.example"
    }
}

