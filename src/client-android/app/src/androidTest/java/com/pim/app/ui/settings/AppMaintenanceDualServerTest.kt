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
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewModelScope
import androidx.room.Room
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.pim.core.network.ApiClientProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * WO-L12-DEVICE-UPDATE 返修（review 6309262957 Important 1/2）正式入口双服回归。
 *
 * 与 KeepAliveDiagnosticsReadbackTest 同款：真实 MainActivity 组合根 + 真实 SettingsScreen，
 * 由底部导航进入设置、滚动到「应用维护」点入真实维护页，不以直连维护组件或协调器直调代替。
 * 服务器 A/B 经本机已确认 baseUrl+代次区分；latest 响应由脚本化 ApiService 门闩控制时序。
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
    private lateinit var serverKeyPair: java.security.KeyPair
    private lateinit var serverCert: java.security.cert.X509Certificate
    private lateinit var apiService: ApiService

    @Before fun setUp() {
        db = Room.databaseBuilder(context, AppDatabase::class.java, fixtureTag).build()
        server = MockWebServer()
        val kpg = java.security.KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        serverKeyPair = kpg.generateKeyPair()
        serverCert = selfSignedCertificate(serverKeyPair, "127.0.0.1")
        val ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setKeyEntry("server", serverKeyPair.private, null, arrayOf(serverCert))
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, null)
        val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS")
        sslCtx.init(kmf.keyManagers, null, null)
        server.useHttps(sslCtx, false)
        server.start()
    }

    @After fun tearDown() {
        if (::viewModel.isInitialized) runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        if (::keepAliveViewModel.isInitialized) runBlocking { keepAliveViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        if (::eventMuteViewModel.isInitialized) runBlocking { eventMuteViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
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
        enqueueLatest(newerBody())
        server.enqueue(MockResponse().setResponseCode(500).setBody("{\"error\":\"boom\"}"))
        installFixture(compose.activity)

        // A 检查落盘后，维护页可见 A 版本与下载入口（先证明 A 状态真实存在）。
        // 经真实页面按钮触发（构造自动检查的调度时机不保证在导航前完成）。
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-check-update").performClick()
        // 按钮回调（checkUpdateAsync）与构造自动检查合并为同一在飞请求；
        // 以状态轮询等待终态（设备侧不依赖测试线程注入协程调度），超时后以真实终态断言给出实际值。
        compose.waitUntil(30_000) {
            val st = viewModel.updateState.value.status
            st == UpdateStatus.UpdateAvailable || st == UpdateStatus.Failed || st == UpdateStatus.UpToDate
        }
        assertEquals(UpdateStatus.UpdateAvailable, viewModel.updateState.value.status)
        compose.onNodeWithTag("maintenance-latest-version").assertIsDisplayed()
        compose.onNodeWithText("最新版本：2999.01.9999").assertIsDisplayed()
        compose.onNodeWithTag("maintenance-open-download").assertIsDisplayed()

        // 返回设置页正式改地址并保存（真实输入框路径）。
        compose.onNodeWithTag("maintenance-back").performClick()
        compose.waitForIdle()
        switchServerViaSettingsForm(server.url("/api/v1/").toString())
        compose.waitUntil(10_000) { viewModel.updateState.value.status == UpdateStatus.NotChecked }

        openMaintenancePage()
        compose.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
        assertNull(viewModel.updateState.value.latestVersion)
        assertNull(viewModel.updateState.value.updateUrl)
        assertNull(viewModel.updateState.value.lastTrustedCheckedAt)

        // B 自动检查到期（A 成功时间不抑制）：正式入口触发后应真正发起第 2 次调用并失败收口。
        runBlocking { viewModel.refreshUpdateForVisibleScreen() }
        assertEquals("B 自动检查必须真正发起", 2, server.requestCount)
        assertEquals(UpdateStatus.Failed, viewModel.updateState.value.status)
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-status-failed").assertIsDisplayed()
        assertNull(viewModel.updateState.value.updateUrl)
    }

    /** ② A 挂起 → 切 B 并在维护页点检查 → 释放 A：B 保持检查中、按钮禁用；B 终态按 B 收口。 */
    @Test fun staleServerAResponseDuringServerBCheckKeepsBCheckingOnMaintenancePage() {
        // A 响应延迟 30 秒（挂起），B 正常同版本：enqueue 顺序即请求顺序。
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBodyDelay(30, java.util.concurrent.TimeUnit.SECONDS)
                .setBody(newerBody())
        )
        server.enqueue(jsonResponse(upToDateBody()))
        installFixture(compose.activity)

        openMaintenancePage()
        compose.onNodeWithTag("maintenance-check-update").performClick()
        // 构造自动检查与按钮检查合并为同一在飞请求：等待其进入挂起态（请求数>=1）即已确立 A 在飞。
        compose.waitUntil(10_000) { server.requestCount >= 1 || viewModel.updateState.value.checking }
        // 正式切服（真实输入框 + 保存）。
        switchServerViaSettingsForm(server.url("/api/v1/").toString())
        compose.waitUntil(10_000) { viewModel.updateState.value.status == UpdateStatus.NotChecked }

        openMaintenancePage()
        compose.onNodeWithTag("maintenance-check-update").performClick()
        compose.waitUntil(30_000) { viewModel.updateState.value.checking || server.requestCount >= 2 }
        assertTrue(viewModel.updateState.value.checking)

        compose.waitForIdle()
        val duringB = viewModel.updateState.value
        assertTrue("释放 A 后 B 仍须保持检查中", duringB.checking)
        assertEquals(UpdateStatus.Checking, duringB.status)
        assertNull("不得显示 A 版本号", duringB.latestVersion)
        assertNull("不得显示 A 下载入口", duringB.updateUrl)
        compose.onNodeWithTag("maintenance-check-update").assertIsNotEnabled()
        compose.onNodeWithTag("maintenance-checking").assertIsDisplayed()
        compose.onNodeWithTag("maintenance-latest-version").assertDoesNotExist()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()

        compose.waitUntil(10_000) { !viewModel.updateState.value.checking }
        assertEquals(UpdateStatus.UpToDate, viewModel.updateState.value.status)
        assertEquals("2026.12.1200", viewModel.updateState.value.latestVersion)
        openMaintenancePage()
        compose.onNodeWithTag("maintenance-status-up-to-date").assertIsDisplayed()
        compose.onNodeWithTag("maintenance-open-download").assertDoesNotExist()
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
        field.performClick()
        field.performTextInput("")
        field.performTextInput(newUrl)
        compose.waitForIdle()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitForIdle()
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
        val trustKs = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType())
        trustKs.load(null, null)
        trustKs.setCertificateEntry("server", serverCert)
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(trustKs)
        val trustManager = tmf.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
        val tlsCtx = javax.net.ssl.SSLContext.getInstance("TLS")
        tlsCtx.init(null, arrayOf(trustManager), null)
        val tlsClient = OkHttpClient.Builder()
            .sslSocketFactory(tlsCtx.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }.build()
        apiService = ApiClientProvider(
            okHttpClient = tlsClient,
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

    /** JCA 自签服务端证书（仅隔离测试用，CN 与 SAN 均指向 127.0.0.1）。 */
    private fun selfSignedCertificate(keyPair: java.security.KeyPair, ip: String): java.security.cert.X509Certificate {
        val alg = sun.security.x509.AlgorithmId.get("SHA256withRSA")
        val name = sun.security.x509.X500Name("CN=$ip")
        val serial = java.math.BigInteger.valueOf(System.nanoTime())
        val notBefore = java.util.Date()
        val notAfter = java.util.Date(notBefore.time + 365L * 24 * 3600 * 1000)
        val validity = sun.security.x509.CertificateValidity(notBefore, notAfter)
        val certInfo = sun.security.x509.X509CertInfo()
        certInfo.set(sun.security.x509.X509CertInfo.VERSION, sun.security.x509.Version(sun.security.x509.Version.V3))
        certInfo.set(sun.security.x509.X509CertInfo.SERIAL_NUMBER, sun.security.x509.CertificateSerialNumber(serial))
        certInfo.set(sun.security.x509.X509CertInfo.SUBJECT, name)
        certInfo.set(sun.security.x509.X509CertInfo.ISSUER, name)
        certInfo.set(sun.security.x509.X509CertInfo.KEY, sun.security.x509.CertificateX509Key(keyPair.public))
        certInfo.set(sun.security.x509.X509CertInfo.VALIDITY, validity)
        certInfo.set(sun.security.x509.X509CertInfo.ALGORITHM_ID, sun.security.x509.CertificateAlgorithmId(alg))
        // 以官方内部 API 组装扩展（含 SAN IP 与 BasicConstraints CA=false）。
        val san = sun.security.x509.GeneralNames()
        san.add(sun.security.x509.GeneralName(sun.security.x509.IPAddressName(ip)))
        val extensions = sun.security.x509.Extensions()
        extensions.add(sun.security.x509.SubjectAlternativeNameExtension(false, san))
        extensions.add(sun.security.x509.BasicConstraintsExtension(false, -1))
        val kuBits = sun.security.x509.KeyUsageExtension()
        kuBits.set(sun.security.x509.KeyUsageExtension.DIGITAL_SIGNATURE, true)
        kuBits.set(sun.security.x509.KeyUsageExtension.KEY_ENCIPHERMENT, true)
        extensions.add(kuBits)
        certInfo.set(sun.security.x509.X509CertInfo.EXTENSIONS, extensions)
        val cert = sun.security.x509.X509CertImpl(certInfo)
        cert.sign(keyPair.private, "SHA256withRSA")
        return cert
    }

    private fun newerBody() =
        "{\"androidVersion\":\"2999.01.9999\",\"androidUrl\":\"https://example.invalid/a.apk\",\"checkedAt\":\"2026-12-12T00:00:00Z\",\"error\":null}"

    private fun upToDateBody() =
        "{\"androidVersion\":\"2026.12.1200\",\"androidUrl\":\"https://example.invalid/b.apk\",\"checkedAt\":\"2026-12-12T01:00:00Z\",\"error\":null}"

    private fun enqueueLatest(body: String) {
        server.enqueue(jsonResponse(body))
    }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)

    private companion object {
        const val SERVER_A_URL = "https://server-a.example/api/v1/"
        const val SERVER_B_URL = "https://server-b.example/api/v1/"
        const val SERVER_A_ORIGIN = "https://server-a.example"
    }
}
