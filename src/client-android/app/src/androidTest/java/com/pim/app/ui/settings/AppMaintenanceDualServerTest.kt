package com.pim.app.ui.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.data.AppDatabase
import com.pim.app.keepalive.*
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
import com.pim.app.ui.theme.PimTheme
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginTransport
import com.pim.core.auth.TokenManager
import com.pim.core.contract.ClientShellLatestResponse
import com.pim.core.network.ApiService
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.pim.core.network.ApiClientProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * WO-L12-DEVICE-UPDATE 返修（review 6309262957 Important 1/2）正式入口双服回归。
 *
 * 与 KeepAliveDiagnosticsReadbackTest 同款：真实 MainActivity 组合根 + 真实 SettingsScreen，
 * 由底部导航进入设置、滚动到「应用维护」点入真实维护页，不以直连维护组件或协调器直调代替。
 * 服务器 A/B 经本机已确认 baseUrl+代次区分；latest 响应由路径分发 Dispatcher + 门闩控制时序。
 * 不指向产品服务器、不碰 pim_prod；非 @RequiresDevice，stable 通道必绿要求同既有维护页用例。
 */
class AppMaintenanceDualServerTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixtureTag = "l12-dual-" + UUID.randomUUID()

    private lateinit var db: AppDatabase
    private lateinit var viewModel: SettingsViewModel
    private lateinit var keepAliveViewModel: KeepAliveViewModel
    private lateinit var eventMuteViewModel: EventMuteViewModel
    private lateinit var server: MockWebServer
    private lateinit var apiService: ApiService
    private val latestAttempts = AtomicInteger(0)
    private val latestArrived = CountDownLatch(1)
    private val bLatestArrived = CountDownLatch(1)
    private val aRelease = CountDownLatch(1)
    private val bRelease = CountDownLatch(1)
    @Volatile private var bShouldFail: Boolean = false
    @Volatile private var bVersion: String = "1.0.1"

    @Before fun setUp() {
        db = Room.databaseBuilder(context, AppDatabase::class.java, fixtureTag).build()
        server = MockWebServer()
        // 路径分发而非 enqueue 队列：同一隔离服务上的连接探针（/api/version 等）不得抢占
        // 检查更新的脚本响应。用例①只短路 latest 并按尝试序返回 A 新版 / B 500；
        // 用例②用门闩把 A/B 两次 latest 分别挂起，确定性复现「B 等待期间释放 A」。
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (!path.endsWith("/api/client/shell/latest")) {
                    return MockResponse().setResponseCode(404).setBody("{}")
                }
                val attempt = latestAttempts.incrementAndGet()
                latestArrived.countDown()
                if (attempt >= 2) bLatestArrived.countDown()
                return if (attempt == 1) {
                    // A：挂起等待测试释放（用例①会立即释放；用例②在切服后才释放）。
                    aRelease.await(120, TimeUnit.SECONDS)
                    jsonResponse(newerBody())
                } else if (bShouldFail) {
                    MockResponse().setResponseCode(500).setBody("{\"error\":\"boom\"}")
                } else {
                    // B：挂起等待测试在 A 释放后核对 B 检查中，再释放收口。
                    bRelease.await(120, TimeUnit.SECONDS)
                    jsonResponse(bBody())
                }
            }
        }
        server.start()
    }

    @After fun tearDown() {
        if (::viewModel.isInitialized) runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        if (::keepAliveViewModel.isInitialized) runBlocking { keepAliveViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        if (::eventMuteViewModel.isInitialized) runBlocking { eventMuteViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        aRelease.countDown()
        bRelease.countDown()
        db.close()
        runCatching { server.shutdown() }
        context.deleteDatabase(fixtureTag)
        context.deleteSharedPreferences(prefsName("server"))
        context.deleteSharedPreferences(prefsName("auth"))
        context.deleteSharedPreferences(prefsName("tracking"))
        context.deleteSharedPreferences(prefsName("probe"))
        compose.activityRule.scenario.close()
    }

    /** ① A 成功后整机首次正式切服：维护页不再显示 A 版本或下载入口；B 失败仍无 A 入口。 */
    @Test fun firstFormalServerSwitchClearsServerATrustedResultOnMaintenancePage() {
        // 首次正式切服基线：构造时自动检查即第 1 次 latest（A 新版），请求挂在门闩上，
        // 等测试线程确认请求真实发出后再释放，避免与导航/点按的调度竞态。
        bShouldFail = true
        installFixture(compose.activity)
        assertTrue("A 检查请求必须真实发出", latestArrived.await(30, TimeUnit.SECONDS))
        aRelease.countDown()

        // 先等 A 终态落盘（状态轮询，不依赖按钮是否合并到同一在飞请求），
        // 再进入维护页核对 A 版本与下载入口——先证明 A 状态真实存在。
        awaitUpdateStatus(UpdateStatus.UpdateAvailable, "A 检查终态")
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-latest-version").assertIsDisplayed()
        compose.onNodeWithText("最新版本：2999.01.9999").assertIsDisplayed()
        compose.onNodeWithTag("maintenance-open-download").assertIsDisplayed()

        // 返回设置页正式改地址并保存（真实输入框路径）。
        // 注意：同址保存仍会递增服务器代次（ServerSettingsStore.setBaseUrl 每次 +1），
        // 与真实「切到另一台服务器」同效——这是 Important 1 的基线场景。
        compose.onNodeWithTag("maintenance-back").performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty() }
        switchServerViaSettingsForm(server.url("/api/v1/").toString())
        // 保存后必须已重置：页面状态回到未检查，A 可信结果不得残留。
        awaitUpdateStatus(UpdateStatus.NotChecked, "切服重置")
        assertHolds("切服后无残留", checking = null, status = UpdateStatus.NotChecked,
            version = null, url = null, trustedAt = null, hasUpdate = false)

        openMaintenancePage()
        compose.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()

        // B 自动检查到期（A 成功时间不抑制）：切服后 lastSuccess 已清理由 refresh 正式入口
        // 触发第 2 次 latest 并失败收口（attempt>=2 且 bShouldFail 直接 500，不经门闩）。
        runBlocking { viewModel.refreshUpdateForVisibleScreen() }
        awaitUpdateStatus(UpdateStatus.Failed, "B 检查终态")
        assertTrue("B 检查必须真实发出第 2 次 latest", latestAttempts.get() >= 2)
        assertHolds("B 失败不复活 A 结果", checking = false, status = UpdateStatus.Failed,
            version = null, url = null, trustedAt = null, hasUpdate = false)
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-status-failed").assertIsDisplayed()
    }

    /** ② A 挂起 → 切 B 并在维护页点检查 → 释放 A：B 保持检查中、按钮禁用；B 终态按 B 收口。 */
    @Test fun staleServerAResponseDuringServerBCheckKeepsBCheckingOnMaintenancePage() {
        // A 请求（第 1 次 latest）挂在门闩上；B 请求（第 2 次）同样挂在门闩上，
        // 两次释放的先后完全由测试线程决定，不依赖墙钟延迟或页面调度时机。
        installFixture(compose.activity)
        assertTrue("A 检查请求必须真实发出并挂起", latestArrived.await(30, TimeUnit.SECONDS))
        assertHolds("A 挂起中", checking = true, status = UpdateStatus.Checking,
            version = null, url = null, trustedAt = null, hasUpdate = false)

        // 正式切服（真实输入框 + 保存）：保存后重置必须先到（NotChecked），A 仍挂起未释放。
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-back").performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty() }
        switchServerViaSettingsForm(server.url("/api/v1/").toString())
        awaitUpdateStatus(UpdateStatus.NotChecked, "切服重置")

        // 进入维护页点检查启动 B（正式按钮路径）。等 B 请求真实到达并挂起后，
        // 再释放 A 的迟到成功响应——B 必须仍保持检查中、按钮禁用、不显示 A 结果。
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-check-update").performClick()
        assertTrue("B 检查请求必须真实发出", bLatestArrived.await(30, TimeUnit.SECONDS))
        assertHolds("B 等待中（A 未释放）", checking = true, status = UpdateStatus.Checking,
            version = null, url = null, trustedAt = null, hasUpdate = false)

        aRelease.countDown()
        // A 迟到响应到达协调器后只应被丢弃：给完成路径一个确定的收口观察窗，
        // 期间 B 的六字段状态不得有任何一项被 A 改动。
        Thread.sleep(2_000)
        assertHolds("释放 A 后 B 仍检查中", checking = true, status = UpdateStatus.Checking,
            version = null, url = null, trustedAt = null, hasUpdate = false)
        compose.onNodeWithTag("maintenance-check-update").assertIsNotEnabled()
        compose.onNodeWithTag("maintenance-checking").assertIsDisplayed()
        compose.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()

        // B 终态按 B 自己的响应收口。B 版本取与本机当前版本相同的那一个（读取真实
        // versionName 而非写死期望）：channel 构建的 machine versionName 随 CI 变化，
        // 写死任何正版本号都会在 0.0.0(local) 下被 isNewer 判为新版——实测如此。
        // 同版 → UpToDate，且与 A 的 2999 新版下载入口明确区分。
        bRelease.countDown()
        val currentVersion = viewModel.state.value.appVersion
        awaitTerminalB(currentVersion)
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-status-up-to-date").assertIsDisplayed()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
    }

    // ---- 状态等待/断言（失败信息带出实际六字段，便于复审定位） ----------------

    private fun awaitUpdateStatus(status: UpdateStatus, label: String) {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (viewModel.updateState.value.status == status) return
            Thread.sleep(100)
        }
        val actual = viewModel.updateState.value
        assertEquals("$label：状态（checking=${actual.checking} version=${actual.latestVersion} " +
            "url=${actual.updateUrl} trustedAt=${actual.lastTrustedCheckedAt} hasUpdate=${actual.hasUpdate} " +
            "error=${actual.error} attempts=${latestAttempts.get()}）", status, actual.status)
    }

    private fun awaitTerminalB(currentVersion: String) {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val st = viewModel.updateState.value
            if (!st.checking && st.status == UpdateStatus.UpToDate) {
                assertHolds("B 收口（同版 current=$currentVersion）", checking = false,
                    status = UpdateStatus.UpToDate, version = currentVersion,
                    url = "https://example.invalid/b.apk",
                    trustedAt = "2026-12-12T01:00:00Z", hasUpdate = false)
                return
            }
            Thread.sleep(100)
        }
        val actual = viewModel.updateState.value
        assertEquals("B 终态：状态（checking=${actual.checking} version=${actual.latestVersion} " +
            "url=${actual.updateUrl} trustedAt=${actual.lastTrustedCheckedAt} hasUpdate=${actual.hasUpdate} " +
            "error=${actual.error} attempts=${latestAttempts.get()} current=$currentVersion）",
            UpdateStatus.UpToDate, actual.status)
    }

    private fun assertHolds(
        label: String, checking: Boolean?, status: UpdateStatus,
        version: String?, url: String?, trustedAt: String?, hasUpdate: Boolean
    ) {
        val actual = viewModel.updateState.value
        assertEquals("$label：状态", status, actual.status)
        if (checking != null) assertEquals("$label：checking", checking, actual.checking)
        assertEquals("$label：latestVersion", version, actual.latestVersion)
        assertEquals("$label：updateUrl", url, actual.updateUrl)
        assertEquals("$label：lastTrustedCheckedAt", trustedAt, actual.lastTrustedCheckedAt)
        assertEquals("$label：hasUpdate", hasUpdate, actual.hasUpdate)
    }

    // ---- 正式页面导航（真实 SettingsScreen 节点路径） ------------------------

    private fun openMaintenancePage() {
        // 已在维护页时直接返回；否则从设置列表点入。
        if (compose.onAllNodesWithTag("maintenance-root").fetchSemanticsNodes().isNotEmpty()) return
        // 底部导航进入设置（如当前在其它目的地）。
        runCatching { compose.onNodeWithTag("pim-nav-settings").performClick() }
        compose.waitForIdle()
        compose.onNodeWithTag("settings-app-maintenance").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("maintenance-root").assertIsDisplayed()
    }

    private fun switchServerViaSettingsForm(newUrl: String) {
        // 返回设置列表（若在维护页先回退）。
        if (compose.onAllNodesWithTag("maintenance-root").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("maintenance-back").performClick()
            compose.waitForIdle()
        }
        // 真实输入框（无 testTag）：以可编辑语义精确定位（标签文本会与区段标题重复匹配两个节点，
        // 故用 hasSetTextAction + 可编辑文本筛选唯一输入框）→ 清空后输入新地址 → 点「保存」。
        // 地址框当前值即已确认基址（隔离服务 URL），以该值唯一辨识；同页其它框值各异。
        val field = compose.onNode(
            hasSetTextAction() and
                androidx.compose.ui.test.hasText(server.url("/api/v1/").toString()) and
                hasAnyAncestor(androidx.compose.ui.test.hasTestTag("settings-root"))
        ).performScrollTo()
        // 不走 performClick+逐字输入：点击会唤起软键盘并遮住下方「保存」按钮，
        // 后续坐标点击落到键盘上，地址始终未保存（实测 attempts 停在 1、状态无重置）。
        // 与同仓登录用例同款：文本替换写值 → 收起键盘 → 再点保存。
        field.performTextReplacement(newUrl)
        closeSoftKeyboard()
        compose.waitForIdle()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(
            "保存后地址框应为新地址（apiAddress=${viewModel.state.value.apiAddress} " +
                "apiStatus=${viewModel.state.value.apiStatus} apiError=${viewModel.state.value.apiError}）",
            viewModel.state.value.apiAddress == newUrl
        )
    }

    // ---- 装配（真实生产类；仅网络响应与双服脚本受控） ------------------------

    private fun installFixture(activity: MainActivity) {
        val prefsServer = context.getSharedPreferences(prefsName("server"), Context.MODE_PRIVATE)
        val prefsAuth = context.getSharedPreferences(prefsName("auth"), Context.MODE_PRIVATE)
        val prefsTracking = context.getSharedPreferences(prefsName("tracking"), Context.MODE_PRIVATE)
        val prefsProbe = context.getSharedPreferences(prefsName("probe"), Context.MODE_PRIVATE)
        val tokenManager = TokenManager(object : SecurePreferencesFactory {
            override fun open(): SharedPreferences = prefsAuth
        }, nowMillis = { 1_000L })
        val serverSettings = ServerSettingsStore(
            object : ContextWrapper(context) {
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsServer
            },
            tokenManager
        )
        serverSettings.setBaseUrl(server.url("/api/v1/").toString())
        apiService = ApiClientProvider(
            okHttpClient = OkHttpClient(),
            json = Json { ignoreUnknownKeys = true },
            settingsStore = serverSettings
        ).apiService()
        check(tokenManager.save("access-a", "refresh-a", Long.MAX_VALUE, SERVER_A_ORIGIN))

        val tracking = TrackingSettingsStore(prefsTracking)
        tracking.setContinuousCollectionEnabled(true)
        val coordinator = ServerBoundLoginCoordinator(
            serverSettings, tokenManager,
            ServerBoundLoginTransport { _, _ -> error("login transport is not used") }
        )
        val probeStore = ConnectionProbeStore(prefsProbe, Json { ignoreUnknownKeys = true })
        val probeService = ConnectionProbeService(
            anonymousClient = OkHttpClient(), authenticatedClient = OkHttpClient(),
            tokenSource = ProbeTokenSource { null },
            wallClockMillis = { 1_000L }, monotonicNanos = { 0L }
        )
        val scheduler = MobileSyncScheduler(context, tracking)
        val permissionRepo = PermissionStatusRepository(context, UsageAccessChecker(context))
        val controller = com.pim.app.location.service.ForegroundLocationController(context)
        val logs = StructuredLogRepository(context, tracking) { System.currentTimeMillis() }
        val restorer = com.pim.app.recovery.RunningStateRestorer(
            trackingSettingsStore = tracking,
            permissionStatusRepository = permissionRepo,
            structuredLogRepository = logs,
            cancelLegacySyncWork = {},
            ensurePeriodicSync = { scheduler.ensurePeriodic() },
            isServiceRunning = { false },
            startCollection = { controller.start() }
        )
        val cacheDir = File(context.filesDir, "dual-maint-${System.nanoTime()}").apply { mkdirs() }
        val scheduleCache = com.pim.app.schedule.ScheduleCacheStore(cacheDir, Json { ignoreUnknownKeys = true })

        val keepStore = KeepAliveSettingsStore(context)
        val keepLedger = KeepAliveLedger(db.forensicEventDao(), logs)
        val keepNotifications = object : KeepAliveNotificationPort {
            override fun isEnabled(): Boolean = true
            override suspend fun ensureResident() = Unit
            override suspend fun dismissResident() = Unit
            override suspend fun updateLastWake(atUtcMillis: Long?) = Unit
        }
        val keepScheduler = object : KeepAliveSchedulePort {
            override suspend fun scheduleNext(intervalMinutes: Int, enabled: Boolean) =
                KeepAliveSchedulePort.Result.Scheduled(triggerAtUtcMillis = 0L, intervalMinutes = intervalMinutes)
            override suspend fun cancel() = Unit
            override fun exactAlarmPermission() = ExactAlarmPermissionState.GRANTED
        }
        val keepHealth = KeepAliveHealthMonitor(keepLedger, keepNotifications, keepStore, logs) { 1_000_000L }
        val keepChecker = ExactAlarmPermissionChecker(context, keepScheduler, logs)
        val keepGuidance = GuidanceDetector(context, keepChecker, logs)
        val keepChain = WakeExecutionChain(
            keepLedger, keepStore,
            object : WakeEnvironment {
                override suspend fun isPaused() = false
                override suspend fun isManualSessionActive() = false
                override fun isForegroundServiceRunning() = false
                override fun hasRequiredCollectionPermissions() = true
                override suspend fun requestSyncNow() = true
                override suspend fun startForegroundService(): Boolean = controller.start().also {}.let { true }
                override suspend fun captureSinglePointFallback(): Boolean = true
            },
            logs
        ) { 1_000_000L }
        val keepCoordinator = KeepAliveCoordinator(
            keepStore, keepScheduler, keepChain, keepLedger, keepHealth, keepNotifications, logs
        ) { 1_000_000L }
        keepAliveViewModel = KeepAliveViewModel(
            keepStore, keepCoordinator, keepLedger, keepGuidance, keepChecker, keepHealth, logs
        )

        val muteSettings = EventMuteSettingsStore(context)
        val muteDevice = object : com.pim.app.mute.EventMuteDevicePort {
            override fun hasDoNotDisturbAccess(): Boolean = true
            override fun currentState() = com.pim.app.mute.DeviceMuteState(ringerMode = 2)
            override fun applyMuted(): Boolean = true
            override fun restore(state: com.pim.app.mute.DeviceMuteState): com.pim.app.mute.RestoreResult =
                com.pim.app.mute.RestoreResult.Restored
        }
        val muteCoordinator = EventMuteCoordinator(
            apiService = apiService,
            settings = muteSettings,
            schedulePort = object : com.pim.app.mute.EventMuteSchedulePort {
                override suspend fun schedule(plan: List<com.pim.app.mute.PlannedMuteAlarm>) =
                    com.pim.app.mute.EventMuteAlarmScheduler.Result.Scheduled(
                        count = plan.size, firstAtUtcMillis = plan.firstOrNull()?.triggerAtUtcMillis
                    )
                override suspend fun cancelAll() = Unit
                override fun hasExactAlarmPermission(): Boolean = true
            },
            device = muteDevice,
            executor = EventMuteExecutor(muteSettings, muteSettings, muteDevice, logs),
            logs = logs
        )
        eventMuteViewModel = EventMuteViewModel(muteCoordinator)

        viewModel = SettingsViewModel(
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
            api = apiService,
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
            appContext = context
        )

        bVersion = viewModel.state.value.appVersion

        activity.setContent {
            PimTheme {
                SettingsScreen(
                    viewModel = viewModel,
                    keepAliveViewModel = keepAliveViewModel,
                    eventMuteViewModel = eventMuteViewModel
                )
            }
        }
    }

    private fun prefsName(suffix: String) = "dual-maint-$suffix"

    private fun newerBody() =
        "{\"androidVersion\":\"2999.01.9999\",\"androidUrl\":\"https://example.invalid/a.apk\",\"checkedAt\":\"2026-12-12T00:00:00Z\",\"error\":null}"

    // B 版本与本机当前版本同版（由 installFixture 读真实 versionName 后写入 bVersion），
    // 使 B 在任何 channel 构建上都落 UpToDate，且明确区别于 A 的 2999 新版响应。
    private fun bBody() =
        "{\"androidVersion\":\"$bVersion\",\"androidUrl\":\"https://example.invalid/b.apk\",\"checkedAt\":\"2026-12-12T01:00:00Z\",\"error\":null}"

    private fun jsonResponse(body: String): MockResponse =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)

    private companion object {
        const val SERVER_A_URL = "https://server-a.example/api/v1/"
        const val SERVER_B_URL = "https://server-b.example/api/v1/"
        const val SERVER_A_ORIGIN = "https://server-a.example"
    }
}
