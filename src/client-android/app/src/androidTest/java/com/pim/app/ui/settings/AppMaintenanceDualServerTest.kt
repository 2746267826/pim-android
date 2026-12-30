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
import com.pim.app.ui.account.AccountAccessViewModel
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginTransport
import com.pim.core.auth.TokenManager
import com.pim.core.contract.ClientShellLatestResponse
import com.pim.core.network.ApiService
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.pim.core.network.ApiClientProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * WO-L12-DEVICE-UPDATE 返修正式入口双服回归（review 6309262957 Important 1/2 +
 * 6313022914 Important 1 夹具有效性）。
 *
 * 与 KeepAliveDiagnosticsReadbackTest 同款：真实 MainActivity 组合根 + 真实 SettingsScreen，
 * 由底部导航进入设置、滚动到「应用维护」点入真实维护页，不以直连维护组件或协调器直调代替。
 * A、B 为两个相互独立的隔离 MockWebServer（不同端口/完整地址）：页面初始化绑定 A 完整地址，
 * 正式设置表单保存后改为 B 完整地址；客户端注入生产同款 dynamicApiService()，按当前已确认
 * baseUrl 实时路由，故 B 检查必达 B 服务。两案结束前分别读回 A/B 各自实收的
 * /api/client/shell/latest 请求数/路径作为证据。latest 时序由各服务门闩控制。
 * 不指向产品服务器、不碰 pim_prod；非 @RequiresDevice，stable 通道必绿要求同既有维护页用例。
 */
class AppMaintenanceDualServerTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixtureTag = "l12-dual-" + UUID.randomUUID()

    private lateinit var db: AppDatabase
    private lateinit var viewModel: SettingsViewModel
    private lateinit var accountAccessViewModel: AccountAccessViewModel
    private lateinit var serverSettingsStore: ServerSettingsStore
    private lateinit var keepAliveViewModel: KeepAliveViewModel
    private lateinit var eventMuteViewModel: EventMuteViewModel
    private lateinit var serverA: MockWebServer
    private lateinit var serverB: MockWebServer
    private lateinit var apiService: ApiService
    private val aLatestCount = AtomicInteger(0)
    private val bLatestCount = AtomicInteger(0)
    private val aLatestArrived = CountDownLatch(1)
    private val bLatestArrived = CountDownLatch(1)
    private val aRelease = CountDownLatch(1)
    private val bRelease = CountDownLatch(1)
    private val aClientResultHandled = CountDownLatch(1)
    private val aClientStaleDropped = AtomicBoolean(false)
    private val bVersionRequests = AtomicInteger(0)
    @Volatile private var serverConnectFailure: Throwable? = null
    @Volatile private var bShouldFail: Boolean = false
    @Volatile private var bVersion: String = "1.0.1"

    @Before fun setUp() {
        db = Room.databaseBuilder(context, AppDatabase::class.java, fixtureTag).build()
        // 两台相互独立的隔离服务：各自端口、各自完整地址、各自按路径分发与计数。
        // 原生连接探针通过 /api/version，其余非 latest 路径由各用例按需响应。
        serverA = MockWebServer()
        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/version") return versionResponse()
                if (!request.path.orEmpty().endsWith("/api/client/shell/latest")) {
                    return MockResponse().setResponseCode(404).setBody("{}")
                }
                aLatestCount.incrementAndGet()
                aLatestArrived.countDown()
                // A：挂起等待测试释放（用例①建立可信结果后即释放；用例②切服后才释放迟到响应）。
                aRelease.await(120, TimeUnit.SECONDS)
                return jsonResponse(newerBody())
            }
        }
        serverA.start(InetAddress.getByName("127.0.0.1"), 0)
        serverB = MockWebServer()
        serverB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/version") {
                    bVersionRequests.incrementAndGet()
                    return versionResponse()
                }
                if (!request.path.orEmpty().endsWith("/api/client/shell/latest")) {
                    return MockResponse().setResponseCode(404).setBody("{}")
                }
                bLatestCount.incrementAndGet()
                bLatestArrived.countDown()
                return if (bShouldFail) {
                    MockResponse().setResponseCode(500).setBody("{\"error\":\"boom\"}")
                } else {
                    // B：挂起等待测试确认 B 已实收后，再释放收口。
                    bRelease.await(120, TimeUnit.SECONDS)
                    jsonResponse(bBody())
                }
            }
        }
        serverB.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After fun tearDown() {
        if (::viewModel.isInitialized) runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        if (::accountAccessViewModel.isInitialized) {
            runBlocking { accountAccessViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        if (::keepAliveViewModel.isInitialized) runBlocking { keepAliveViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        if (::eventMuteViewModel.isInitialized) runBlocking { eventMuteViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        aRelease.countDown()
        bRelease.countDown()
        db.close()
        runCatching { serverA.shutdown() }
        runCatching { serverB.shutdown() }
        context.deleteDatabase(fixtureTag)
        context.deleteSharedPreferences(prefsName("server"))
        context.deleteSharedPreferences(prefsName("auth"))
        context.deleteSharedPreferences(prefsName("tracking"))
        context.deleteSharedPreferences(prefsName("probe"))
        compose.activityRule.scenario.close()
    }

    /** ① A 成功后整机首次正式切服：维护页不再显示 A 版本或下载入口；B 失败仍无 A 入口。 */
    @Test fun firstFormalServerSwitchClearsServerATrustedResultOnMaintenancePage() {
        // 首次正式切服基线：构造自动检查打向 A 服务（第 1 次 latest），挂门闩等实收确认后释放。
        bShouldFail = true
        installFixture(compose.activity)
        // 客户端处理确认接缝对两条双服用例同源启用：第一条先建立 A 可信结果，必须等回调后落盘。
        viewModel.observeUpdateResultHandledForTest { staleDropped ->
            aClientStaleDropped.set(staleDropped)
            aClientResultHandled.countDown()
        }
        assertTrue("A 服务必须实收检查请求", aLatestArrived.await(30, TimeUnit.SECONDS))
        aRelease.countDown()
        assertTrue("客户端必须完成 A 首次成功结果处理", aClientResultHandled.await(30, TimeUnit.SECONDS))
        assertFalse("A 首次成功不应按迟到丢弃", aClientStaleDropped.get())
        viewModel.observeUpdateResultHandledForTest(null)

        // 先等 A 终态落盘（状态轮询，不依赖按钮是否合并到同一在飞请求），
        // 再进入维护页核对 A 版本与下载入口——先证明 A 状态真实存在。
        awaitUpdateStatus(UpdateStatus.UpdateAvailable, "A 检查终态")
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-latest-version").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("最新版本：2999.01.9999").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("maintenance-open-download").performScrollTo().assertIsDisplayed()

        // 返回设置页正式改地址并保存（真实输入框路径）：A 完整地址 → B 完整地址（不同端口）。
        compose.onNodeWithTag("maintenance-back").performScrollTo().performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty() }
        switchServerViaSettingsForm(loopbackUrl(serverB, "/api/v1/"))
        // 保存后必须已重置：页面状态回到未检查，A 可信结果不得残留。
        awaitUpdateStatus(UpdateStatus.NotChecked, "切服重置")
        assertHolds("切服后无残留", checking = null, status = UpdateStatus.NotChecked,
            version = null, url = null, trustedAt = null, hasUpdate = false)

        openMaintenancePage()
        compose.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()

        // B 自动检查到期（A 成功时间不抑制）：切服后 lastSuccess 已清理由 refresh 正式入口
        // 触发并必须打到 B 服务（bShouldFail 直接 500，不经门闩）。
        runBlocking { viewModel.refreshUpdateForVisibleScreen() }
        awaitUpdateStatus(UpdateStatus.Failed, "B 检查终态")
        assertHolds("B 失败不复活 A 结果", checking = false, status = UpdateStatus.Failed,
            version = null, url = null, trustedAt = null, hasUpdate = false)
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-status-failed").performScrollTo().assertIsDisplayed()

        // 实收证据：A 恰好收到建立可信结果的那 1 次、B 收到失败检查至少 1 次，
        // 且两台都是真实的 /api/client/shell/latest（计数在各自 Dispatcher 内累加）。
        assertEquals("A 服务实收 latest 次数", 1, aLatestCount.get())
        assertTrue("B 服务必须实收自动检查", bLatestCount.get() >= 1)
        assertEquals("A 实收路径", "/api/client/shell/latest", takeLatestPath(serverA))
        assertTrue("B 实收路径", takeLatestPath(serverB).endsWith("/api/client/shell/latest"))
    }

    /** ② A 挂起 → 切 B 并在维护页点检查 → 释放 A：B 保持检查中、按钮禁用；B 终态按 B 收口。 */
    @Test fun staleServerAResponseDuringServerBCheckKeepsBCheckingOnMaintenancePage() {
        // A 服务实收第 1 次 latest 并挂门闩；B 服务同样挂门闩。两次释放先后由测试线程决定，
        // 不依赖墙钟延迟或页面调度时机。先确认 B 已实收，再释放 A。
        installFixture(compose.activity)
        // 观察客户端处理完成：回调在 applyResult() 全部状态处理（含迟到丢弃）之后触发，
        // 携带该响应是否按旧服务器代次丢弃；不是服务端写回信号。
        viewModel.observeUpdateResultHandledForTest { staleDropped ->
            aClientStaleDropped.set(staleDropped)
            aClientResultHandled.countDown()
        }
        assertTrue("A 服务必须实收检查请求并挂起", aLatestArrived.await(30, TimeUnit.SECONDS))
        assertHolds("A 挂起中", checking = true, status = UpdateStatus.Checking,
            version = null, url = null, trustedAt = null, hasUpdate = false)

        // 正式切服（真实输入框 + 保存）：A 完整地址 → B 完整地址（不同端口）。
        // 保存后重置必须先到（NotChecked），A 仍挂起未释放。
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-back").performScrollTo().performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty() }
        switchServerViaSettingsForm(loopbackUrl(serverB, "/api/v1/"))
        awaitUpdateStatus(UpdateStatus.NotChecked, "切服重置")

        // 进入维护页点检查启动 B（正式按钮路径）。先等 B 服务实收并挂起，
        // 再释放 A 的迟到成功响应——B 必须仍保持检查中、按钮禁用、不显示 A 结果。
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-check-update").performClick()
        assertTrue("B 服务必须实收检查请求", bLatestArrived.await(30, TimeUnit.SECONDS))
        assertHolds("B 等待中（A 未释放）", checking = true, status = UpdateStatus.Checking,
            version = null, url = null, trustedAt = null, hasUpdate = false)

        aRelease.countDown()
        // 等客户端完成 A 迟到响应的结果处理后再核对 B：回调在 applyResult() 内、
        // 所有状态处理之后触发，不使用服务端写回门闩、固定 sleep 或 B 实收计数替代。
        assertTrue("客户端必须完成 A 迟到响应处理", aClientResultHandled.await(30, TimeUnit.SECONDS))
        assertTrue("A 迟到响应必须按旧服务器丢弃处理", aClientStaleDropped.get())
        assertHolds("释放 A 后 B 仍检查中", checking = true, status = UpdateStatus.Checking,
            version = null, url = null, trustedAt = null, hasUpdate = false)
        assertNull("释放 A 后不得残留 A 错误", viewModel.updateState.value.error)
        compose.onNodeWithTag("maintenance-check-update").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("maintenance-checking").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
        viewModel.observeUpdateResultHandledForTest(null)

        // B 终态按 B 自己的响应收口。B 版本取与本机当前版本相同的那一个（读取真实
        // versionName 而非写死期望）：channel 构建的 machine versionName 随 CI 变化，
        // 写死任何正版本号都会在 0.0.0(local) 下被 isNewer 判为新版——实测如此。
        // 同版 → UpToDate，且与 A 的 2999 新版下载入口明确区分。
        bRelease.countDown()
        val currentVersion = viewModel.state.value.appVersion
        awaitTerminalB(currentVersion)
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-status-up-to-date").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()

        // 实收证据：A 恰好 1 次、B 至少 1 次，路径均为真实的 /api/client/shell/latest。
        assertEquals("A 服务实收 latest 次数", 1, aLatestCount.get())
        assertTrue("B 服务必须实收检查", bLatestCount.get() >= 1)
        assertEquals("A 实收路径", "/api/client/shell/latest", takeLatestPath(serverA))
        assertTrue("B 实收路径", takeLatestPath(serverB).endsWith("/api/client/shell/latest"))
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
            "error=${actual.error} aLatest=${aLatestCount.get()} bLatest=${bLatestCount.get()}）", status, actual.status)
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
            "error=${actual.error} aLatest=${aLatestCount.get()} bLatest=${bLatestCount.get()} current=$currentVersion）",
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
        if (compose.onAllNodesWithTag("settings-detail-back").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("settings-detail-back").performClick()
            compose.waitForIdle()
        }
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
            compose.onNodeWithTag("maintenance-back").performScrollTo().performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithTag("settings-entry-account-server").performScrollTo().performClick()
        val field = compose.onNodeWithTag("settings-api-address-field").performScrollTo()
        // 地址编辑、连接探测和保存由同一个账号表单完成。
        field.performTextReplacement(newUrl)
        closeSoftKeyboard()
        compose.waitForIdle()
        accountAccessViewModel.observeServerConnectFailureForTest { failure ->
            serverConnectFailure = failure
        }
        compose.onNodeWithTag("account-connect-server").performScrollTo().performClick()
        val connected = runCatching {
            compose.waitUntil(10_000) {
                accountAccessViewModel.state.value.serverAddress == newUrl &&
                    !accountAccessViewModel.state.value.isBusy
            }
        }.isSuccess
        val state = accountAccessViewModel.state.value
        assertTrue(
            "服务器切换等待未完成：地址=${state.serverAddress}，busy=${state.isBusy}，" +
                "状态=${state.status}，已保存地址=${serverSettingsStore.getBaseUrl()}，" +
                "B version requests=${bVersionRequests.get()}，连接异常=${serverConnectFailure?.let {
                    it.javaClass.name + " cause=" + it.cause?.javaClass?.name + " message=" + it.message
                } ?: "none"}",
            connected
        )
        accountAccessViewModel.observeServerConnectFailureForTest(null)
        compose.waitForIdle()
        assertTrue(viewModel.state.value.apiAddress == newUrl)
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
        serverSettingsStore = serverSettings
        // 初始化绑定 A 的完整地址（独立端口）；保存切服时表单改为 B 的完整地址。
        serverSettings.setBaseUrl(loopbackUrl(serverA, "/api/v1/"))
        // 生产同款装配：Hilt 提供的 ApiService 即 dynamicApiService() 代理，每次调用按当前
        // 已确认 baseUrl 实时路由，故切到 B 后检查必达 B 服务——不得用固定单地址 apiService() 冒充双服。
        val apiProvider = ApiClientProvider(
            okHttpClient = OkHttpClient(),
            json = Json { ignoreUnknownKeys = true },
            settingsStore = serverSettings
        )
        apiService = apiProvider.dynamicApiService()
        // 会话绑定到 A 的真实 origin（保存切 B 时按生产路径自动清理旧会话）。
        check(tokenManager.save("access-a", "refresh-a", Long.MAX_VALUE, loopbackUrl(serverA, "/").trimEnd('/')))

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
        accountAccessViewModel = AccountAccessViewModel(
            serverSettingsStore = serverSettings,
            tokenManager = tokenManager,
            loginCoordinator = coordinator,
            connectionProbeService = probeService,
            api = apiService,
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
                    accountAccessViewModel = accountAccessViewModel,
                    keepAliveViewModel = keepAliveViewModel,
                    eventMuteViewModel = eventMuteViewModel
                )
            }
        }
    }

    private fun prefsName(suffix: String) = "dual-maint-$suffix"

    private fun loopbackUrl(target: MockWebServer, path: String): String =
        target.url(path).newBuilder().host("127.0.0.1").build().toString()

    private fun newerBody() =
        "{\"androidVersion\":\"2999.01.9999\",\"androidUrl\":\"https://example.invalid/a.apk\",\"checkedAt\":\"2026-12-12T00:00:00Z\",\"error\":null}"

    // B 版本与本机当前版本同版（由 installFixture 读真实 versionName 后写入 bVersion），
    // 使 B 在任何 channel 构建上都落 UpToDate，且明确区别于 A 的 2999 新版响应。
    private fun bBody() =
        "{\"androidVersion\":\"$bVersion\",\"androidUrl\":\"https://example.invalid/b.apk\",\"checkedAt\":\"2026-12-12T01:00:00Z\",\"error\":null}"

    /** 从指定服务回读队列取下一条请求并核对其路径（实收证据；两台各读各的队列）。 */
    private fun takeLatestPath(target: MockWebServer): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val remainingNanos = deadline - System.nanoTime()
            val recorded = target.takeRequest(remainingNanos, TimeUnit.NANOSECONDS) ?: break
            val path = recorded.path.orEmpty()
            if (path.substringBefore('?').endsWith("/api/client/shell/latest")) {
                return path.substringBefore('?')
            }
        }

        return "<missing /api/client/shell/latest>"
    }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)

    private fun versionResponse() = jsonResponse("""{"version":"test","capabilities":["mobileItemResultsV1"]}""")

    private companion object {
    }
}
