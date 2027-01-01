package com.pim.app.ui.settings

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.room.Room
import com.pim.app.TestPimApp
import com.pim.app.data.AppDatabase
import com.pim.app.testing.WorkManagerTestRule
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.schedule.ScheduleCacheStore
import com.pim.app.schedule.ScheduleCacheWindow
import com.pim.app.schedule.ScheduleCacheDocument
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.status.CollectionPermissionAccess
import com.pim.app.status.CollectionPermissionKind
import com.pim.app.status.collectionPermissions
import com.pim.app.mobile.sync.MobileSyncScheduler
import com.pim.app.mobile.usage.UsageAccessChecker
import com.pim.app.permissions.PermissionStatusRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.ConnectionProbeOutcome
import com.pim.app.status.ConnectionProbeResult
import com.pim.app.status.ConnectionProbeService
import com.pim.app.status.ConnectionProbeStage
import com.pim.app.status.ConnectionProbeStore
import com.pim.app.status.ProbeTokenSource
import com.pim.app.status.ServerCapabilities
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginTransport
import com.pim.core.auth.TokenManager
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.util.ArrayDeque
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import com.pim.core.network.ApiClientProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import com.pim.app.location.service.ForegroundLocationService
import com.pim.app.mobile.diagnostics.DiagnosticExportResult
import com.pim.app.mobile.diagnostics.DiagnosticOperations
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.recovery.RunningStateRestorer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import androidx.lifecycle.viewModelScope
import okhttp3.RequestBody

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class SettingsServerMutationTest {
    @get:org.junit.Rule
    val workManagerRule = WorkManagerTestRule()

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private val cacheDirs = mutableListOf<File>()
    private val keepAliveDatabases = mutableListOf<AppDatabase>()
    private val viewModelJobs = mutableListOf<Job>()
    // 双服夹具（仅双服两条用例使用）：两台独立 MockWebServer 提供真实完整地址 A/B。
    private var dualServerA: MockWebServer? = null
    private var dualServerB: MockWebServer? = null
    private val dualACount = AtomicInteger(0)
    private val dualBCount = AtomicInteger(0)
    private val dualAArrived = CountDownLatch(1)
    private val dualBArrived = CountDownLatch(1)
    private val dualARelease = CountDownLatch(1)
    private val dualBRelease = CountDownLatch(1)
    private val dualAClientResultHandled = CountDownLatch(1)
    private val dualAClientStaleDropped = AtomicBoolean(false)
    @Volatile private var dualBShouldFail: Boolean = false
    @Volatile private var dualBVersion: String = ""

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        val application = ApplicationProvider.getApplicationContext<Application>()
        context = application
        workManagerRule.initialize(context)
        shadowOf(application).grantPermissions(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACTIVITY_RECOGNITION
        )
        listOf(SERVER_PREFS, AUTH_PREFS, TRACKING_PREFS, PROBE_PREFS).forEach { name ->
            check(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
        }
        drainStartedServices(application)
    }

    @After
    fun tearDown() {
        try {
            viewModelJobs.forEach { it.cancel() }
            await(10_000) { viewModelJobs.all { it.isCompleted } }
            assertTrue("Settings work must finish before resetting its dispatcher", viewModelJobs.all { it.isCompleted })
        } finally {
            dualARelease.countDown()
            dualBRelease.countDown()
            runCatching { dualServerA?.shutdown() }
            runCatching { dualServerB?.shutdown() }
            dualServerA = null
            dualServerB = null
            Dispatchers.resetMain()
            keepAliveDatabases.forEach { it.close() }
            cacheDirs.forEach { it.deleteRecursively() }
            cacheDirs.clear()
        }
    }

    @Test
    fun saveCommitFailureAfterTokenClearReloadsServerAWithoutSession() {
        val fixture = fixture()
        fixture.serverPreferences.enqueueCommitResult(false)
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        assertFalse(fixture.viewModel.saveApiAddress())

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_A_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertTrue(state.continuousCollectionEnabled)
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
        assertEquals("API 地址无法写入本地设置，请重试。", state.apiError)
        assertEquals("API 地址保存失败。", state.apiStatus)
    }

    @Test
    fun sessionBoundToDestinationSurvivesUrlSwitch() {
        val fixture = fixture(startWithSession = false)
        check(fixture.tokenManager.save("access-b", "refresh-b", Long.MAX_VALUE, SERVER_B_ORIGIN))
        assertEquals(SERVER_A_URL, fixture.viewModel.state.value.apiAddress)
        assertFalse("token bound to B must not match server A", fixture.viewModel.state.value.isLoggedIn)

        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        assertTrue(fixture.viewModel.saveApiAddress())

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_B_URL, state.apiAddress)
        assertTrue("session bound to destination must survive", state.isLoggedIn)
        assertEquals(
            listOf(SERVER_A_ORIGIN),
            fixture.webViewSiteDataCleaner.clearedOrigins
        )
        assertEquals(
            "access-b",
            fixture.tokenManager.getAccessTokenForServer(SERVER_B_URL)
        )
    }

    @Test
    fun successfulServerSwitchReloadsServerBAndClearedSessionWithoutChangingCollectionIntent() {
        val fixture = fixture()
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        assertTrue(fixture.viewModel.saveApiAddress())

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_B_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertTrue(state.continuousCollectionEnabled)
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
    }

    @Test
    fun failedSessionClearAbortsUrlSwitch() {
        val fixture = fixture(failSessionClear = true)
        fixture.serverPreferences.enqueueCommitResult(true)
        fixture.serverPreferences.enqueueCommitResult(false)
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        assertFalse(fixture.viewModel.saveApiAddress())
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())

        val actualServerUrl = fixture.serverSettings.getBaseUrl()
        val state = fixture.viewModel.state.value
        assertEquals(actualServerUrl, state.apiAddress)
        assertEquals(
            !fixture.tokenManager.getAccessTokenForServer(actualServerUrl).isNullOrBlank(),
            state.isLoggedIn
        )
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
        assertEquals("旧会话无法清除，请重试。", state.apiError)
        assertEquals("API 地址保存失败，无法清理旧会话。", state.apiStatus)
    }

    @Test
    fun noSessionServerSwitchSucceedsEvenWhenTokenClearWouldFail() {
        val fixture = fixture(startWithSession = false, failSessionClear = true)
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        assertTrue(fixture.viewModel.saveApiAddress())

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_B_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertEquals(listOf(SERVER_A_ORIGIN), fixture.webViewSiteDataCleaner.clearedOrigins)
    }

    @Test
    fun saveApiAddressToDifferentServerClearsOldOrigin() {
        val fixture = fixture()
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())

        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        assertTrue(fixture.viewModel.saveApiAddress())

        assertEquals(listOf(SERVER_A_ORIGIN), fixture.webViewSiteDataCleaner.clearedOrigins)
    }

    @Test
    fun remoteCleartextAddressIsRejectedBeforeSave() {
        val fixture = fixture()
        fixture.viewModel.updateApiAddress("http://203.0.113.8:5858/api/v1/")

        assertFalse(fixture.viewModel.saveApiAddress())

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_A_URL, fixture.serverSettings.getBaseUrl())
        assertEquals("insecure-http", state.apiError)
        assertEquals("API 地址无效，无法保存。", state.apiStatus)
    }

    @Test
    fun saveApiAddressToSameOriginDoesNotClearWebViewData() {
        val fixture = fixture()
        fixture.viewModel.updateApiAddress(SERVER_A_URL)

        assertTrue(fixture.viewModel.saveApiAddress())

        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())
    }

    @Test
    fun saveCommitFailureAfterTokenClearClearsOldOrigin() {
        val fixture = fixture()
        fixture.serverPreferences.enqueueCommitResult(false)
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        assertFalse(fixture.viewModel.saveApiAddress())

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_A_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertEquals(listOf(SERVER_A_ORIGIN), fixture.webViewSiteDataCleaner.clearedOrigins)
    }

    @Test
    fun logoutClearsCurrentOrigin() {
        val fixture = fixture()
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())

        fixture.viewModel.logout()

        assertFalse(fixture.viewModel.state.value.isLoggedIn)
        assertEquals(listOf(SERVER_A_ORIGIN), fixture.webViewSiteDataCleaner.clearedOrigins)
    }

    @Test
    fun logoutWhenTokenClearFailsDoesNotClearOrigin() {
        val fixture = fixture(failSessionClear = true)
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())

        fixture.viewModel.logout()

        assertEquals("退出失败：安全存储暂时不可用。", fixture.viewModel.state.value.loginStatus)
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())
    }

    @Test
    fun logoutWithThrowingCleanerStillSucceeds() {
        val fixture = fixture(cleanerThrows = true)
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())

        fixture.viewModel.logout()

        assertFalse(fixture.viewModel.state.value.isLoggedIn)
        assertTrue(fixture.viewModel.state.value.continuousCollectionEnabled)
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
    }

    @Test
    fun serverSwitchWithThrowingCleanerStillSucceeds() {
        val fixture = fixture(cleanerThrows = true)
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())

        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        assertTrue(fixture.viewModel.saveApiAddress())

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_B_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
    }

    @Test
    fun collectionServerSwitchToDifferentOriginClearsOldOrigin() {
        val fixture = fixture()
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_B_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertEquals(listOf(SERVER_A_ORIGIN), fixture.webViewSiteDataCleaner.clearedOrigins)
    }

    @Test
    fun collectionServerSwitchToSameOriginDoesNotClearWebViewData() {
        val fixture = fixture()
        fixture.viewModel.updateApiAddress(SERVER_A_URL)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        assertEquals(SERVER_A_URL, fixture.viewModel.state.value.apiAddress)
        assertTrue(fixture.webViewSiteDataCleaner.clearedOrigins.isEmpty())
    }

    @Test
    fun collectionServerSaveFailureAfterTokenClearClearsOldOrigin() {
        val fixture = fixture()
        fixture.serverPreferences.enqueueCommitResult(false)
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_A_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertEquals(listOf(SERVER_A_ORIGIN), fixture.webViewSiteDataCleaner.clearedOrigins)
    }

    @Test
    fun collectionServerSaveFailureAfterTokenClearReloadsServerAWithoutSession() {
        val fixture = fixture()
        fixture.serverPreferences.enqueueCommitResult(false)
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_A_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertTrue(state.continuousCollectionEnabled)
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
    }

    @Test
    fun successfulCollectionServerSwitchKeepsIntentWhileNewServerSessionIsMissing() {
        val fixture = fixture()
        fixture.viewModel.updateApiAddress(SERVER_B_URL)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        assertEquals(SERVER_B_URL, state.apiAddress)
        assertFalse(state.isLoggedIn)
        assertTrue(state.continuousCollectionEnabled)
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
    }

    @Test
    fun logoutClearsSessionWithoutChangingCollectionIntent() {
        val fixture = fixture()

        fixture.viewModel.logout()

        assertFalse(fixture.viewModel.state.value.isLoggedIn)
        assertTrue(fixture.viewModel.state.value.continuousCollectionEnabled)
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
    }

    @Test
    fun applyTrackingPresetUpdatesStateAndPersists() {
        val fixture = fixture()
        assertEquals("power-saving", fixture.viewModel.state.value.trackingProfile)

        fixture.viewModel.applyTrackingPreset("standard")

        val state = fixture.viewModel.state.value
        assertEquals("standard", state.trackingProfile)
        val stored = fixture.trackingSettings.read()
        assertEquals("standard", stored.profile)
        assertEquals(120_000L, stored.normalIntervalMillis)
        assertEquals(600_000L, stored.scheduleLowFrequencyIntervalMillis)
        assertEquals(45_000L, stored.movementIntervalMillis)
    }

    @Test
    fun invalidAdvancedInputDoesNotPersist() {
        val fixture = fixture()
        val before = fixture.trackingSettings.read()
        fixture.viewModel.updateNormalMinText(Long.MAX_VALUE.toString())
        fixture.viewModel.updateScheduleMinText("61")
        fixture.viewModel.updateMovementSecText("29")
        fixture.viewModel.updateRecoveryMetersText("NaN")
        fixture.viewModel.updateAltitudeSecText("31")

        assertFalse(fixture.viewModel.saveAdvancedSettings())

        val state = fixture.viewModel.state.value
        assertTrue(state.advancedErrors.containsKey("normalInterval"))
        assertTrue(state.advancedErrors.containsKey("scheduleInterval"))
        assertTrue(state.advancedErrors.containsKey("movementInterval"))
        assertTrue(state.advancedErrors.containsKey("recoveryThreshold"))
        assertTrue(state.advancedErrors.containsKey("altitudeWait"))
        assertEquals(Long.MAX_VALUE.toString(), state.normalMinText)
        assertEquals("61", state.scheduleMinText)
        assertEquals("NaN", state.recoveryMetersText)
        assertEquals(before, fixture.trackingSettings.read())
    }

    @Test
    fun validAdvancedValuesSaveCustomProfile() {
        val fixture = fixture()
        fixture.viewModel.updateNormalMinText("2")
        fixture.viewModel.updateScheduleMinText("30")
        fixture.viewModel.updateMovementSecText("45")
        fixture.viewModel.updateRecoveryMetersText("75.5")
        fixture.viewModel.updateAltitudeSecText("20")

        assertTrue(fixture.viewModel.saveAdvancedSettings())

        val stored = fixture.trackingSettings.read()
        assertEquals("custom", stored.profile)
        assertEquals(120_000L, stored.normalIntervalMillis)
        assertEquals(1_800_000L, stored.scheduleLowFrequencyIntervalMillis)
        assertEquals(45_000L, stored.movementIntervalMillis)
        assertEquals(75.5, stored.scheduleRecoveryThresholdMeters, 0.001)
        assertEquals(20_000L, stored.altitudeWaitTimeoutMillis)
        val state = fixture.viewModel.state.value
        assertEquals("custom", state.trackingProfile)
        assertTrue(state.advancedErrors.isEmpty())
    }

    @Test
    fun networkPreferencePersistsAndUpdatesPeriodicWork() {
        val fixture = fixture()
        assertFalse(fixture.viewModel.state.value.syncOnUnmeteredOnly)

        fixture.viewModel.setSyncOnUnmeteredOnly(true)

        assertTrue(fixture.viewModel.state.value.syncOnUnmeteredOnly)
        assertTrue(fixture.trackingSettings.read().syncOnUnmeteredOnly)

        val workInfos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(MobileSyncScheduler.PERIODIC_NAME).get()
        val enqueued = workInfos.filter { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(1, enqueued.size)
    }

    @Test
    fun verboseLoggingPersists() {
        val fixture = fixture()
        assertFalse(fixture.viewModel.state.value.verboseLoggingEnabled)
        assertNull(fixture.viewModel.state.value.verboseLoggingUntilUtcMillis)
        val before = System.currentTimeMillis()

        fixture.viewModel.setVerboseLoggingEnabled(true)

        assertTrue(fixture.viewModel.state.value.verboseLoggingEnabled)
        val deadline = fixture.viewModel.state.value.verboseLoggingUntilUtcMillis
        assertNotNull(deadline)
        assertTrue(deadline!! > before)
        assertEquals(deadline, fixture.trackingSettings.read().verboseLoggingUntilUtcMillis)
    }

    @Test
    fun logRetentionPersists() {
        val fixture = fixture()
        assertEquals(7, fixture.viewModel.state.value.logRetentionDays)

        fixture.viewModel.setLogRetentionDays(14)

        assertEquals(14, fixture.viewModel.state.value.logRetentionDays)
        assertEquals(14, fixture.trackingSettings.read().logRetentionDays)
    }

    @Test
    fun invalidLogRetentionDayIsIgnored() {
        val fixture = fixture()

        fixture.viewModel.setLogRetentionDays(99)

        assertEquals(7, fixture.viewModel.state.value.logRetentionDays)
    }

    @Test
    fun resetOperationalDefaultsPreservesServerAndAuth() {
        val fixture = fixture(isServiceRunning = { true })
        fixture.viewModel.onResume()
        await(1000) {
            fixture.viewModel.state.value.collectionStatus == "持续采集正在运行。"
        }
        fixture.trackingSettings.setContinuousCollectionEnabled(true)
        fixture.trackingSettings.write(
            fixture.trackingSettings.read().copy(
                profile = "custom",
                normalIntervalMillis = 120_000L,
                syncOnUnmeteredOnly = true,
                logRetentionDays = 30
            )
        )

        fixture.viewModel.resetOperationalDefaults()

        assertEquals(SERVER_A_URL, fixture.serverSettings.getBaseUrl())
        assertNotNull(fixture.tokenManager.getAccessTokenForServer(SERVER_A_URL))

        val stored = fixture.trackingSettings.read()
        assertEquals("power-saving", stored.profile)
        assertEquals(180_000L, stored.normalIntervalMillis)
        assertEquals(false, stored.syncOnUnmeteredOnly)
        assertEquals(7, stored.logRetentionDays)
        assertEquals(false, stored.continuousCollectionEnabled)
        assertFalse(fixture.viewModel.state.value.continuousCollectionEnabled)
        assertEquals("持续采集已关闭。", fixture.viewModel.state.value.collectionStatus)
    }

    @Test
    fun `saveApiAddress success clears old server cache when identity changes`() {
        val fixture = fixture()
        fixture.scheduleCacheStore.write(
            SERVER_A_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("1", "a", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )
        fixture.scheduleCacheStore.write(
            SERVER_B_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("2", "b", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )
        assertNotNull(fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))

        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        assertTrue(fixture.viewModel.saveApiAddress())

        assertNull("old server cache must be cleared", fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))
        assertNotNull("new server cache must remain", fixture.scheduleCacheStore.read(SERVER_B_CACHE_IDENTITY))
    }

    @Test
    fun `saveApiAddress validation failure does not clear cache`() {
        val fixture = fixture()
        fixture.scheduleCacheStore.write(
            SERVER_A_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("1", "a", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )

        fixture.viewModel.updateApiAddress("not-a-valid-url")
        assertFalse(fixture.viewModel.saveApiAddress())

        assertNotNull("cache must not be cleared on validation failure", fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))
    }

    @Test
    fun `saveApiAddress commit failure does not clear cache`() {
        val fixture = fixture()
        fixture.scheduleCacheStore.write(
            SERVER_A_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("1", "a", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )
        fixture.serverPreferences.enqueueCommitResult(false)

        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        assertFalse(fixture.viewModel.saveApiAddress())

        assertNotNull("cache must not be cleared when save fails", fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))
    }

    @Test
    fun `setContinuousCollectionEnabled success switch clears old server cache`() {
        val fixture = fixture()
        fixture.scheduleCacheStore.write(
            SERVER_A_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("1", "a", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )
        fixture.scheduleCacheStore.write(
            SERVER_B_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("2", "b", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )

        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        fixture.viewModel.setContinuousCollectionEnabled(true)

        assertNull("old server cache must be cleared", fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))
        assertNotNull("new server cache must remain", fixture.scheduleCacheStore.read(SERVER_B_CACHE_IDENTITY))
    }

    @Test
    fun `setContinuousCollectionEnabled commit failure does not clear cache`() {
        val fixture = fixture()
        fixture.scheduleCacheStore.write(
            SERVER_A_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("1", "a", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )
        fixture.serverPreferences.enqueueCommitResult(false)

        fixture.viewModel.updateApiAddress(SERVER_B_URL)
        fixture.viewModel.setContinuousCollectionEnabled(true)

        assertNotNull("cache must not be cleared when save fails", fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))
    }

    /**
     * 正式入口双服回归①：A 成功后首次正式 saveApiAddress() 切到 B（不同完整地址），
     * 维护页不再显示 A 版本或下载入口；B 检查失败时仍无 A 下载入口，
     * 且 A 成功时间不抑制 B 自动检查。
     * 入口链：SettingsViewModel.updateApiAddress/saveApiAddress（正式保存路径）+ refreshUpdateForVisibleScreen/checkUpdate（页面恢复与按钮同函数）；
     * 客户端走生产同款 dynamicApiService()，A/B 为两台独立 MockWebServer，按实收计数/路径读回证据；
     * 真实页面节点在 androidTest 侧双服用例中从 SettingsScreen 点入断言。
     */
    @Test
    fun `first formal server switch clears A trusted result on maintenance page`() {
        dualBShouldFail = true
        val (urlA, urlB) = dualServerUrls()
        val fixture = fixture(serverBaseUrl = urlA)
        // 等 A 服务实收构造自动检查并释放门闩，A 可信结果落盘。
        assertTrue("A 服务必须实收检查请求", dualAArrived.await(10, TimeUnit.SECONDS))
        // 先等客户端完成 A 首次成功处理，再确认可信结果已进入同一状态机。
        fixture.viewModel.observeUpdateResultHandledForTest { staleDropped ->
            dualAClientStaleDropped.set(staleDropped)
            dualAClientResultHandled.countDown()
        }
        dualARelease.countDown()
        assertTrue("客户端必须完成 A 首次成功结果处理", dualAClientResultHandled.await(10, TimeUnit.SECONDS))
        assertFalse("A 首次成功不应按迟到丢弃", dualAClientStaleDropped.get())
        fixture.viewModel.observeUpdateResultHandledForTest(null)
        await(10_000) { fixture.viewModel.updateState.value.status == UpdateStatus.UpdateAvailable }
        assertEquals("2999.01.9999", fixture.viewModel.updateState.value.latestVersion)
        assertEquals("https://example.invalid/a.apk", fixture.viewModel.updateState.value.updateUrl)

        // 正式切服链：输入 B 完整地址并点保存（与 SettingsScreen 的 onValueChange+保存按钮等价）。
        fixture.viewModel.updateApiAddress(urlB)
        assertTrue(fixture.viewModel.saveApiAddress())

        // 切服立即清除 A：版本、下载入口、成功时间全部清空（状态回到未检查）。
        val afterSwitch = fixture.viewModel.updateState.value
        assertNull("切到 B 后不得保留 A 版本号", afterSwitch.latestVersion)
        assertNull("切到 B 后不得保留 A 下载入口", afterSwitch.updateUrl)
        assertNull("切到 B 后不得保留 A 成功时间", afterSwitch.lastTrustedCheckedAt)
        assertFalse(afterSwitch.hasUpdate)
        assertEquals(UpdateStatus.NotChecked, afterSwitch.status)

        // A 的成功时间不得抑制 B 自动检查：切服后协调器无成功记录，自动检查到期。
        // 以正式入口 refreshUpdateForVisibleScreen() 触发一次，并断言 B 服务已实收（而非被 24 小时窗口挡住）。
        registerViewModelJobForCleanup(fixture.viewModel)
        runSync { fixture.viewModel.refreshUpdateForVisibleScreen() }
        assertEquals(UpdateStatus.Failed, fixture.viewModel.updateState.value.status)
        assertTrue("B 服务必须实收自动检查", dualBArrived.await(10, TimeUnit.SECONDS))

        // 正式页面节点断言（维护页不显示 A 版本/下载入口）由 androidTest 正式入口用例覆盖，
        // 见 AppMaintenanceDualServerTest（testDebugUnitTest 类路径无 Compose 测试 API，故页面节点断言必须在 androidTest 侧）；此处以 ViewModel 正式状态断言同一数据源。

        // B 手动检查失败：仍无 A 下载入口，且不保留 A 成功时间。
        registerViewModelJobForCleanup(fixture.viewModel)
        runSync { fixture.viewModel.checkUpdate() }
        val afterBFail = fixture.viewModel.updateState.value
        assertEquals(UpdateStatus.Failed, afterBFail.status)
        assertNull("B 失败不得保留 A 版本号", afterBFail.latestVersion)
        assertNull("B 失败不得保留 A 下载入口", afterBFail.updateUrl)
        assertFalse(afterBFail.hasUpdate)
        assertNull(fixture.viewModel.state.value.updateUrl)
        assertNull(fixture.viewModel.state.value.latestVersion)

        // 实收证据：A 恰好 1 次、B 至少 1 次（自动+手动可叠加），路径均为真实 latest。
        assertEquals("A 服务实收 latest 次数", 1, dualACount.get())
        assertTrue("B 服务必须实收检查", dualBCount.get() >= 1)
        assertEquals("A 实收路径", "/api/client/shell/latest", dualTakePath(dualServerA!!))
        assertTrue("B 实收路径", dualTakePath(dualServerB!!).endsWith("/api/client/shell/latest"))
    }

    /**
     * 正式入口双服回归②：A 请求挂起后正式切到 B 并启动 B 检查，
     * 先确认 B 服务已实收，再释放 A 迟到成功响应：B 保持检查中、按钮禁用（页面节点侧断言）、不显示 A 结果；
     * B 终态出现后再按 B 结果收口。
     * 入口链同上：正式 saveApiAddress() 后调 checkUpdateAsync()（=维护页按钮回调）；页面节点断言见 androidTest 双服用例的真实点按；
     * 客户端走 dynamicApiService()，A/B 实收各读各的服务队列。
     */
    @Test
    fun `stale A response during B check keeps B checking on maintenance page`() {
        val (urlA, urlB) = dualServerUrls()
        val fixture = fixture(serverBaseUrl = urlA)
        // 构造自动检查 = A 请求，已挂起（A 服务已实收）。切到 B（正式路径）：reset 作废 A、清理状态。
        assertTrue("A 服务必须实收检查请求", dualAArrived.await(10, TimeUnit.SECONDS))
        // 观察客户端处理完成：回调在 applyResult() 全部状态处理（含迟到丢弃）之后触发，
        // 携带该响应是否按旧服务器代次丢弃；不是服务端写回信号。
        fixture.viewModel.observeUpdateResultHandledForTest { staleDropped ->
            dualAClientStaleDropped.set(staleDropped)
            dualAClientResultHandled.countDown()
        }
        await(10_000) { fixture.viewModel.updateState.value.checking }
        fixture.viewModel.updateApiAddress(urlB)
        assertTrue(fixture.viewModel.saveApiAddress())
        assertEquals(UpdateStatus.NotChecked, fixture.viewModel.updateState.value.status)

        // 启动 B 检查：维护页按钮 onCheckUpdate 即 viewModel.checkUpdateAsync（正式入口同函数）。
        // 先确认 B 服务已实收并挂起，再释放 A。
        dualBVersion = fixture.viewModel.state.value.appVersion
        fixture.viewModel.checkUpdateAsync()
        assertTrue("B 服务必须实收检查请求", dualBArrived.await(10, TimeUnit.SECONDS))
        assertTrue(fixture.viewModel.updateState.value.checking)

        // B 等待期间释放 A 的迟到成功响应：等客户端完成结果处理后再核对零改动。
        dualARelease.countDown()
        // 回调在 applyResult() 内、所有状态处理之后触发；不使用服务端写回门闩、
        // 固定 sleep 或只查已满足的 B 实收计数替代。
        assertTrue("客户端必须完成 A 迟到响应处理", dualAClientResultHandled.await(10, TimeUnit.SECONDS))
        assertTrue("A 迟到响应必须按旧服务器丢弃处理", dualAClientStaleDropped.get())
        val duringB = fixture.viewModel.updateState.value
        assertTrue("释放 A 后 B 仍须保持检查中", duringB.checking)
        assertEquals(UpdateStatus.Checking, duringB.status)
        assertNull("不得显示 A 版本号", duringB.latestVersion)
        assertNull("不得显示 A 下载入口", duringB.updateUrl)
        assertNull("不得保留 A 成功时间", duringB.lastTrustedCheckedAt)
        assertFalse("不得残留 A 更新标记", duringB.hasUpdate)
        assertNull("不得残留 A 错误", duringB.error)
        assertNull("设置页不得显示 A 版本号", fixture.viewModel.state.value.latestVersion)
        assertNull("设置页不得显示 A 下载入口", fixture.viewModel.state.value.updateUrl)
        assertNull("设置页不得保留 A 成功时间", fixture.viewModel.state.value.updateCheckedAt)
        assertFalse("设置页不得残留 A 更新标记", fixture.viewModel.state.value.hasUpdate)
        fixture.viewModel.observeUpdateResultHandledForTest(null)
        // 按钮禁用/检查中指示由 androidTest 正式入口用例在真实页面节点上断言。

        // B 响应到达后按 B 结果收口。B 版本与本机当前版本同版（读真实 appVersion，
        // 不写死期望——channel 构建的 machine versionName 随构建变化）。
        val currentVersion = dualBVersion
        dualBRelease.countDown()
        await(10_000) { !fixture.viewModel.updateState.value.checking }
        val finalState = fixture.viewModel.updateState.value
        assertEquals(UpdateStatus.UpToDate, finalState.status)
        assertEquals(currentVersion, finalState.latestVersion)
        assertEquals("https://example.invalid/b.apk", finalState.updateUrl)

        // 实收证据：A 恰好 1 次、B 至少 1 次，路径均为真实 latest。
        assertEquals("A 服务实收 latest 次数", 1, dualACount.get())
        assertTrue("B 服务必须实收检查", dualBCount.get() >= 1)
        assertEquals("A 实收路径", "/api/client/shell/latest", dualTakePath(dualServerA!!))
        assertTrue("B 实收路径", dualTakePath(dualServerB!!).endsWith("/api/client/shell/latest"))
    }

    @Test
    fun `logout success clears current server cache`() {
        val fixture = fixture()
        fixture.scheduleCacheStore.write(
            SERVER_A_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("1", "a", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )

        fixture.viewModel.logout()

        assertNull("current server cache must be cleared on logout", fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))
    }

    @Test
    fun `logout token clear failure does not clear cache`() {
        val fixture = fixture(failSessionClear = true)
        fixture.scheduleCacheStore.write(
            SERVER_A_CACHE_IDENTITY,
            ScheduleCacheDocument(windows = listOf(ScheduleCacheWindow("1", "a", "", 100L, 200L)), rangeStartMillis = 100L, rangeEndMillis = 200L)
        )

        fixture.viewModel.logout()

        assertNotNull("cache must not be cleared when token clear fails", fixture.scheduleCacheStore.read(SERVER_A_CACHE_IDENTITY))
    }

    @Test
    fun initialStateDraftsMatchTrackingDefaults() {
        val fixture = fixture()
        val state = fixture.viewModel.state.value
        assertEquals("power-saving", state.trackingProfile)
        assertEquals("3", state.normalMinText)
        assertEquals("15", state.scheduleMinText)
        assertEquals("60", state.movementSecText)
        assertEquals("100", state.recoveryMetersText)
        assertEquals("15", state.altitudeSecText)
    }

    @Test
    fun uiStateDefaultsMatchTrackingDefaults() {
        val state = SettingsUiState()
        assertEquals("power-saving", state.trackingProfile)
        assertEquals("3", state.normalMinText)
        assertEquals("15", state.scheduleMinText)
        assertEquals("60", state.movementSecText)
        assertEquals("100", state.recoveryMetersText)
        assertEquals("15", state.altitudeSecText)
    }

    @Test
    fun fractionalAdvancedValuesPersistCorrectly() {
        val fixture = fixture()
        fixture.viewModel.updateNormalMinText("2.5")
        fixture.viewModel.updateScheduleMinText("30.5")
        fixture.viewModel.updateMovementSecText("45.5")
        fixture.viewModel.updateRecoveryMetersText("75.3")
        fixture.viewModel.updateAltitudeSecText("20.5")

        assertTrue(fixture.viewModel.saveAdvancedSettings())

        val stored = fixture.trackingSettings.read()
        assertEquals(150_000L, stored.normalIntervalMillis)
        assertEquals(1_830_000L, stored.scheduleLowFrequencyIntervalMillis)
        assertEquals(45_500L, stored.movementIntervalMillis)
        assertEquals(75.3, stored.scheduleRecoveryThresholdMeters, 0.001)
        assertEquals(20_500L, stored.altitudeWaitTimeoutMillis)

        val state = fixture.viewModel.state.value
        assertEquals("2.5", state.normalMinText)
        assertEquals("30.5", state.scheduleMinText)
        assertEquals("45.5", state.movementSecText)
        assertEquals("75.3", state.recoveryMetersText)
        assertEquals("20.5", state.altitudeSecText)
    }

    @Test
    fun applyTrackingPresetUpdatesPersistedAndDisplayDrafts() {
        val fixture = fixture()
        fixture.viewModel.applyTrackingPreset("standard")
        val state = fixture.viewModel.state.value
        assertEquals("standard", state.trackingProfile)
        assertEquals("2", state.normalMinText)
        assertEquals("10", state.scheduleMinText)
        assertEquals("45", state.movementSecText)
        assertEquals("75", state.recoveryMetersText)
        assertEquals("20", state.altitudeSecText)
    }

    @Test
    fun nanTimeFieldValuesAreRejected() {
        val fixture = fixture()
        val before = fixture.trackingSettings.read()
        fixture.viewModel.updateNormalMinText("NaN")
        fixture.viewModel.updateScheduleMinText("NaN")
        fixture.viewModel.updateMovementSecText("NaN")
        fixture.viewModel.updateRecoveryMetersText("100")
        fixture.viewModel.updateAltitudeSecText("NaN")

        assertFalse(fixture.viewModel.saveAdvancedSettings())

        val state = fixture.viewModel.state.value
        assertTrue(state.advancedErrors.containsKey("normalInterval"))
        assertTrue(state.advancedErrors.containsKey("scheduleInterval"))
        assertTrue(state.advancedErrors.containsKey("movementInterval"))
        assertFalse(state.advancedErrors.containsKey("recoveryThreshold"))
        assertTrue(state.advancedErrors.containsKey("altitudeWait"))
        assertEquals("NaN", state.normalMinText)
        assertEquals("NaN", state.scheduleMinText)
        assertEquals("NaN", state.movementSecText)
        assertEquals("100", state.recoveryMetersText)
        assertEquals("NaN", state.altitudeSecText)
        assertEquals(before, fixture.trackingSettings.read())
    }

    @Test
    fun saveAdvancedSettingsReloadsForegroundServiceWhenCollectionActive() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        drainStartedServices(application)
        fixture.viewModel.setContinuousCollectionEnabled(true)

        val startIntent = shadowOf(application).nextStartedService
        assertNotNull("service must be started after enabling collection", startIntent)
        assertEquals(
            ForegroundLocationController.ACTION_START_COLLECTION,
            startIntent!!.action
        )

        fixture.viewModel.updateNormalMinText("2")
        fixture.viewModel.updateMovementSecText("45")
        fixture.viewModel.updateAltitudeSecText("20")
        fixture.viewModel.saveAdvancedSettings()

        val reloadIntent = shadowOf(application).nextStartedService
        assertNotNull(
            "saveAdvancedSettings must reload foreground service when collection is active",
            reloadIntent
        )
        assertEquals(
            ForegroundLocationController.ACTION_START_COLLECTION,
            reloadIntent!!.action
        )
    }

    @Test
    fun applyTrackingPresetReloadsForegroundServiceWhenCollectionActive() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        drainStartedServices(application)
        fixture.viewModel.setContinuousCollectionEnabled(true)

        val startIntent = shadowOf(application).nextStartedService
        assertNotNull("service must be started after enabling collection", startIntent)
        assertEquals(
            ForegroundLocationController.ACTION_START_COLLECTION,
            startIntent!!.action
        )

        fixture.viewModel.applyTrackingPreset("standard")

        val reloadIntent = shadowOf(application).nextStartedService
        assertNotNull(
            "applyTrackingPreset must reload foreground service when collection is active",
            reloadIntent
        )
        assertEquals(
            ForegroundLocationController.ACTION_START_COLLECTION,
            reloadIntent!!.action
        )
    }

    @Test
    fun saveAdvancedSettingsDoesNotStartServiceWhenCollectionIsDisabled() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        fixture.trackingSettings.setContinuousCollectionEnabled(false)
        drainStartedServices(application)
        fixture.viewModel.updateNormalMinText("2")

        fixture.viewModel.saveAdvancedSettings()

        assertNull(shadowOf(application).nextStartedService)
    }

    @Test
    fun applyTrackingPresetDoesNotStartServiceWhenCollectionIsDisabled() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        fixture.trackingSettings.setContinuousCollectionEnabled(false)
        drainStartedServices(application)

        fixture.viewModel.applyTrackingPreset("standard")

        assertNull(shadowOf(application).nextStartedService)
    }

    @Test
    fun missingPermissionPreservesTrueCollectionIntent() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        fixture.viewModel.setContinuousCollectionEnabled(false)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        assertTrue("collection intent must remain true when permission missing", state.continuousCollectionEnabled)
        assertNotNull("blocker message must be shown", state.collectionStatus)
        assertTrue(state.collectionStatus!!.contains("缺少权限"))
        assertTrue(fixture.trackingSettings.read().continuousCollectionEnabled)
    }

    @Test
    fun notificationMasterSwitchOffBlocksContinuousCollectionStart() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        fixture.viewModel.setContinuousCollectionEnabled(false)
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager =
            application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(notificationManager).setNotificationsEnabled(false)
        drainStartedServices(application)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        val notification = state.permissions.collectionPermissions()
            .single { it.kind == CollectionPermissionKind.NOTIFICATION }
        assertEquals(CollectionPermissionAccess.RESTRICTED, notification.access)
        assertTrue(state.collectionStatus.orEmpty().contains("通知"))
        assertTrue(state.collectionStatus.orEmpty().contains("受限"))
        assertNull("notification master off must block service start", shadowOf(application).nextStartedService)
    }

    @Test
    fun notificationMasterSwitchOffBlocksPresetReloadOfRunningCollection() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        val notificationManager =
            application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(notificationManager).setNotificationsEnabled(false)
        drainStartedServices(application)

        fixture.viewModel.applyTrackingPreset("standard")

        val state = fixture.viewModel.state.value
        val notification = state.permissions.collectionPermissions()
            .single { it.kind == CollectionPermissionKind.NOTIFICATION }
        assertEquals(CollectionPermissionAccess.RESTRICTED, notification.access)
        assertTrue(state.collectionStatus.orEmpty().contains("受限"))
        assertNull("preset reload must not bypass notification restriction", shadowOf(application).nextStartedService)
    }

    @Test
    fun notificationCheckFailureBlocksContinuousCollectionStart() {
        val base = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(base).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val failingContext = object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
        }
        val permissionRepository = PermissionStatusRepository(
            failingContext,
            UsageAccessChecker(failingContext),
        )
        val fixture = fixture(permissionStatusRepository = permissionRepository)
        fixture.viewModel.setContinuousCollectionEnabled(false)
        drainStartedServices(base)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        val notification = state.permissions.collectionPermissions()
            .single { it.kind == CollectionPermissionKind.NOTIFICATION }
        assertEquals(CollectionPermissionAccess.CHECK_FAILED, notification.access)
        assertTrue(state.collectionStatus.orEmpty().contains("检查失败"))
        assertNull("check failure must block service start", shadowOf(base).nextStartedService)
    }

    @Test
    fun missingRecommendedPermissionDoesNotBlockCollection() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(application).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        drainStartedServices(application)
        fixture.viewModel.setContinuousCollectionEnabled(false)
        drainStartedServices(application)

        fixture.viewModel.setContinuousCollectionEnabled(true)

        val state = fixture.viewModel.state.value
        assertTrue(state.continuousCollectionEnabled)
        val intent = shadowOf(application).nextStartedService
        assertNotNull("service must start when only recommended permission is missing", intent)
        assertEquals(ForegroundLocationController.ACTION_START_COLLECTION, intent?.action)
    }

    @Test
    fun resumeShowsThePermissionSnapshotThatActuallyBlockedOrStartedRecovery() {
        val base = ApplicationProvider.getApplicationContext<Application>()
        var failNotificationRead = false
        var nextDecisionFails = true
        val system = object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (failNotificationRead && name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
        }
        val repo = PermissionStatusRepository(system, UsageAccessChecker(system))
        val fixture = fixture(
            permissionStatusRepository = repo,
            onEnsureRunningState = { failNotificationRead = nextDecisionFails },
        )
        fixture.trackingSettings.setContinuousCollectionEnabled(true)
        drainStartedServices(base)
        fixture.viewModel.onResume()
        await(5_000) { fixture.viewModel.state.value.collectionStatus.orEmpty().contains("权限") }

        val blocked = fixture.viewModel.state.value
        val notification = blocked.permissions.collectionPermissions().single { it.kind == CollectionPermissionKind.NOTIFICATION }
        assertEquals(CollectionPermissionAccess.CHECK_FAILED, notification.access)
        assertTrue(blocked.collectionStatus.orEmpty().contains("检查失败"))
        assertTrue(blocked.continuousCollectionEnabled)
        assertNull(shadowOf(base).nextStartedService)

        nextDecisionFails = false
        fixture.viewModel.onResume()
        await(5_000) { fixture.viewModel.state.value.collectionStatus == "已请求恢复持续采集。" }
        val restored = fixture.viewModel.state.value.permissions.collectionPermissions().single { it.kind == CollectionPermissionKind.NOTIFICATION }
        assertEquals(CollectionPermissionAccess.GRANTED, restored.access)
        assertEquals(ForegroundLocationController.ACTION_START_COLLECTION, shadowOf(base).nextStartedService?.action)
    }

    @Test
    fun onResumeRestartsCollectionWhenHardPermissionsRestored() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        drainStartedServices(application)

        shadowOf(application).denyPermissions(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION
        )
        fixture.viewModel.onResume()
        await(1000) { fixture.viewModel.state.value.collectionStatus != null }

        val afterDeny = fixture.viewModel.state.value
        assertTrue("collection intent must persist", afterDeny.continuousCollectionEnabled)
        assertNull("service must not start when hard permissions missing", shadowOf(application).nextStartedService)
        val denySnapshot = fixture.permissionStatusRepository.snapshot()
        assertEquals(denySnapshot, afterDeny.permissions)
        assertFalse(denySnapshot.notificationGranted)
        assertFalse(denySnapshot.preciseLocationGranted)
        assertFalse(denySnapshot.backgroundLocationGranted)
        assertNotNull("blocker message must be shown", afterDeny.collectionStatus)
        assertTrue(afterDeny.collectionStatus!!.contains("通知"))
        assertTrue(afterDeny.collectionStatus!!.contains("精确定位"))
        assertTrue(afterDeny.collectionStatus!!.contains("后台定位"))

        shadowOf(application).grantPermissions(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION
        )
        fixture.viewModel.onResume()
        await(1000) { fixture.viewModel.state.value.collectionStatus != null }

        val afterGrant = fixture.viewModel.state.value
        val grantSnapshot = fixture.permissionStatusRepository.snapshot()
        assertEquals(grantSnapshot, afterGrant.permissions)
        val intent = shadowOf(application).nextStartedService
        assertNotNull("service must restart after hard permissions restored", intent)
        assertEquals(ForegroundLocationController.ACTION_START_COLLECTION, intent?.action)
    }

    @Test
    fun onResumeDoesNotStartWhenHardPermissionStillMissing() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        drainStartedServices(application)

        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        fixture.viewModel.onResume()
        await(1000) { fixture.viewModel.state.value.collectionStatus != null }

        val state = fixture.viewModel.state.value
        assertTrue("collection intent must persist", state.continuousCollectionEnabled)
        assertNull("service must not start when hard permissions missing", shadowOf(application).nextStartedService)
        val snapshot = fixture.permissionStatusRepository.snapshot()
        assertEquals(snapshot, state.permissions)
        assertFalse(snapshot.notificationGranted)
        assertNotNull("blocker message must be shown", state.collectionStatus)
        assertTrue(state.collectionStatus!!.contains("通知"))
    }

    @Test
    fun onResumePopulatesPermissionsSnapshot() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        fixture.viewModel.onResume()

        val snapshot = fixture.permissionStatusRepository.snapshot()
        val state = fixture.viewModel.state.value
        assertEquals(snapshot, state.permissions)
        assertFalse(snapshot.notificationGranted)
    }

    @Test
    fun onResumeStartsServiceWhenOnlyActivityRecognitionMissing() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        drainStartedServices(application)

        shadowOf(application).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        fixture.viewModel.onResume()

        val state = fixture.viewModel.state.value
        assertTrue(state.continuousCollectionEnabled)
        val intent = shadowOf(application).nextStartedService
        assertNotNull("service must start when only activity recognition is missing", intent)
        assertEquals(ForegroundLocationController.ACTION_START_COLLECTION, intent?.action)
    }

    @Test
    fun automaticSettingsProbeIsSilentOnSuccess() {
        val now = System.currentTimeMillis()
        val fixture = fixture()
        val fresh = successfulProbe(SERVER_A_URL).copy(checkedAtUtcMillis = now)
        fixture.probeStore.save(fresh)

        fixture.viewModel.refresh()

        val state = fixture.viewModel.state.value
        assertNull("auto probe must not set apiStatus on success", state.apiStatus)
    }

    @Test
    fun automaticSettingsProbeIsSilentOnFailure() {
        val fixture = fixture(probeFailure = IllegalStateException("SECRET_URL_OR_PATH"))
        fixture.viewModel.refresh()
        mainDispatcher.scheduler.advanceUntilIdle()
        val state = fixture.viewModel.state.value
        assertNull("auto probe must not set apiStatus on failure", state.apiStatus)
    }

    @Test
    fun `login failure does not leak raw exception message`() {
        val fixture = fixture(
            loginTransport = { _, _ -> throw IllegalStateException("SECRET_URL_OR_PATH") }
        )
        fixture.viewModel.login("valid_user", "valid_pass")
        mainDispatcher.scheduler.advanceUntilIdle()

        val state = fixture.viewModel.state.value
        assertNotNull(state.loginStatus)
        assertFalse(
            "loginStatus must not contain raw exception message",
            state.loginStatus!!.contains("SECRET_URL_OR_PATH")
        )
        assertEquals("登录失败，请重试", state.loginStatus)
    }

    @Test
    fun initializationDoesNotDuplicateVisibleScreenProbe() {
        val probeAttempts = AtomicInteger(0)
        val probeStarted = CountDownLatch(1)
        val fixture = fixture(
            probeFailure = IllegalStateException("stop after counting"),
            onProbeStarted = {
                probeAttempts.incrementAndGet()
                probeStarted.countDown()
            }
        )

        assertEquals(0, probeAttempts.get())

        fixture.viewModel.refresh()

        assertTrue(
            "explicit settings refresh should start its connection probe",
            probeStarted.await(10, TimeUnit.SECONDS)
        )
        assertEquals(1, probeAttempts.get())
    }

    @Test
    fun onResumeRefreshesPermissionsOnlyWhenIntentFalse() {
        val fixture = fixture()
        val application = ApplicationProvider.getApplicationContext<Application>()
        fixture.trackingSettings.setContinuousCollectionEnabled(false)
        drainStartedServices(application)

        fixture.viewModel.onResume()

        val snapshot = fixture.permissionStatusRepository.snapshot()
        val state = fixture.viewModel.state.value
        assertEquals(snapshot, state.permissions)
        assertFalse(state.continuousCollectionEnabled)
        assertNull(shadowOf(application).nextStartedService)
    }

    @Test
    fun requestClearDiagnosticsShowsConfirmation() {
        val fixture = fixture()
        fixture.viewModel.requestClearDiagnostics()
        assertTrue(fixture.viewModel.state.value.showClearDiagnosticsConfirmation)
    }

    @Test
    fun dismissClearDiagnosticsConfirmationHidesDialog() {
        val fixture = fixture()
        fixture.viewModel.requestClearDiagnostics()
        assertTrue(fixture.viewModel.state.value.showClearDiagnosticsConfirmation)
        fixture.viewModel.dismissClearDiagnosticsConfirmation()
        assertFalse(fixture.viewModel.state.value.showClearDiagnosticsConfirmation)
    }

    @Test
    fun confirmClearDiagnosticsOnSuccessClearsAndSetsFeedback() {
        val fixture = fixture()
        fixture.viewModel.requestClearDiagnostics()
        fixture.viewModel.confirmClearDiagnostics()
        val state = fixture.viewModel.state.value
        assertFalse(state.showClearDiagnosticsConfirmation)
        assertFalse(state.isBusy)
        assertFalse(state.isClearingDiagnostics)
        assertEquals(DiagnosticClearFeedback.Cleared, state.diagnosticClearFeedback)
        assertEquals(1, fixture.diagnosticOperations.clearCallCount)
    }

    @Test
    fun confirmClearDiagnosticsOnExceptionSetsFailedFeedback() {
        val fixture = fixture(diagnosticClearFails = true)
        fixture.viewModel.requestClearDiagnostics()
        fixture.viewModel.confirmClearDiagnostics()
        val state = fixture.viewModel.state.value
        assertFalse(state.showClearDiagnosticsConfirmation)
        assertFalse(state.isBusy)
        assertFalse(state.isClearingDiagnostics)
        assertEquals(DiagnosticClearFeedback.Failed, state.diagnosticClearFeedback)
        assertEquals(1, fixture.diagnosticOperations.clearCallCount)
    }

    @Test
    fun confirmClearDiagnosticsWhenAlreadyBusyDoesNotDuplicateCall() {
        val fixture = fixture()
        fixture.diagnosticOperations.clearContinue = CompletableDeferred()
        fixture.viewModel.requestClearDiagnostics()
        fixture.viewModel.confirmClearDiagnostics()
        assertTrue(fixture.viewModel.state.value.isBusy)
        assertTrue(fixture.viewModel.state.value.isClearingDiagnostics)
        fixture.viewModel.confirmClearDiagnostics()
        assertEquals(1, fixture.diagnosticOperations.clearCallCount)
        fixture.diagnosticOperations.clearContinue?.complete(Unit)
    }

    @Test
    fun onResumeCallsEnsureRunningStateEvenWhenIntentFalse() {
        var ensureCalled = false
        val fixture = fixture(onEnsureRunningState = { ensureCalled = true })
        fixture.trackingSettings.setContinuousCollectionEnabled(false)
        fixture.viewModel.onResume()
        mainDispatcher.scheduler.advanceUntilIdle()
        assertTrue("ensureRunningState must be called even when intent is false", ensureCalled)
    }

    @Test
    fun toDisplayPermissionNameMapsUnknownCodeToSafeFallback() {
        assertEquals("必要权限", toDisplayPermissionName("some_unknown_code"))
    }

    private fun drainStartedServices(application: Application) {
        while (shadowOf(application).nextStartedService != null) {
            // Drain intents left by earlier actions in the shared Robolectric application.
        }
    }

    private fun await(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            shadowOf(Looper.getMainLooper()).idle()
            mainDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(5)
        }
    }

    /** 在 Robolectric 单测内以真实挂起方式执行一段 suspend（非 runBlocking，避免主线程死锁误报）。 */
    private fun runSync(block: suspend () -> Unit) {
        kotlinx.coroutines.runBlocking { block() }
    }


    /** 启动两台独立隔离服务并返回完整地址 A/B（仅双服两条用例调用）。 */
    private fun dualServerUrls(): Pair<String, String> {
        fun latestJson(version: String, url: String, checkedAt: String) =
            "{\"androidVersion\":\"$version\",\"androidUrl\":\"$url\",\"checkedAt\":\"$checkedAt\",\"error\":null}"
        val a = MockWebServer()
        a.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.path.orEmpty().endsWith("/api/client/shell/latest")) {
                    return MockResponse().setResponseCode(404).setBody("{}")
                }
                dualACount.incrementAndGet()
                dualAArrived.countDown()
                dualARelease.await(120, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(latestJson("2999.01.9999", "https://example.invalid/a.apk", "2026-12-12T00:00:00Z"))
            }
        }
        a.start()
        val b = MockWebServer()
        b.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.path.orEmpty().endsWith("/api/client/shell/latest")) {
                    return MockResponse().setResponseCode(404).setBody("{}")
                }
                dualBCount.incrementAndGet()
                dualBArrived.countDown()
                return if (dualBShouldFail) {
                    MockResponse().setResponseCode(500).setBody("{\"error\":\"boom\"}")
                } else {
                    dualBRelease.await(120, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(latestJson(dualBVersion, "https://example.invalid/b.apk", "2026-12-12T01:00:00Z"))
                }
            }
        }
        b.start()
        dualServerA = a
        dualServerB = b
        return a.url("/api/v1/").toString() to b.url("/api/v1/").toString()
    }

    /** 从指定服务回读队列取下一条请求并核对其路径（实收证据）。 */
    private fun dualTakePath(target: MockWebServer): String {
        val recorded = target.takeRequest(10, TimeUnit.SECONDS)
        assertTrue("服务必须实收至少一条请求", recorded != null)
        return recorded!!.path.orEmpty()
    }

    private fun registerViewModelJobForCleanup(vm: SettingsViewModel) {
        val job = requireNotNull(vm.viewModelScope.coroutineContext[Job])
        if (job !in viewModelJobs) viewModelJobs += job
    }

    private fun fixture(
        serverBaseUrl: String = SERVER_A_URL,
        startWithSession: Boolean = true,
        failSessionClear: Boolean = false,
        probeFailure: Throwable? = null,
        onProbeStarted: () -> Unit = {},
        onGetClientLatest: suspend () -> com.pim.core.contract.ClientShellLatestResponse = {
            com.pim.core.contract.ClientShellLatestResponse()
        },
        diagnosticClearFails: Boolean = false,
        onEnsureRunningState: () -> Unit = {},
        isServiceRunning: () -> Boolean = { ForegroundLocationService.isRunning() },
        cleanerThrows: Boolean = false,
        loginTransport: ServerBoundLoginTransport? = null,
        permissionStatusRepository: PermissionStatusRepository? = null,
    ): Fixture {
        val cacheDir = File(context.filesDir, "settings-cache-test-" + System.nanoTime())
        cacheDir.mkdirs()
        cacheDirs.add(cacheDir)
        val serverPreferences = ScriptedCommitSharedPreferences(
            context.getSharedPreferences(SERVER_PREFS, Context.MODE_PRIVATE)
        )
        val authPreferences = ScriptedCommitSharedPreferences(
            context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE)
        )
        val securePreferencesFactory = TestSecurePreferencesFactory(preferences = authPreferences)
        val tokenManager = TokenManager(securePreferencesFactory, nowMillis = { 1_000L })
        val serverSettings = ServerSettingsStore(
            SharedPreferencesContext(context, serverPreferences),
            tokenManager
        )
        serverSettings.setBaseUrl(serverBaseUrl)
        if (startWithSession) {
            // 会话绑定到该地址的真实 origin（双服用例为隔离服务 A 的 origin，保存切 B 时自动清理）。
            val sessionIdentity = PimServerEndpoints.from(serverBaseUrl).trustedOrigin
            check(tokenManager.save("access-a", "refresh-a", Long.MAX_VALUE, sessionIdentity))
        }
        if (failSessionClear) authPreferences.enqueueCommitResult(false)

        val trackingSettings = TrackingSettingsStore(
            context.getSharedPreferences(TRACKING_PREFS, Context.MODE_PRIVATE)
        )
        trackingSettings.setContinuousCollectionEnabled(true)
        val transport = loginTransport ?: ServerBoundLoginTransport { _, _ -> error("login transport is not used") }
        val coordinator = ServerBoundLoginCoordinator(
            serverSettings,
            tokenManager,
            transport
        )
        val probeStore = ConnectionProbeStore(
            context.getSharedPreferences(PROBE_PREFS, Context.MODE_PRIVATE),
            Json { ignoreUnknownKeys = true }
        )
        val probeService = ConnectionProbeService(
            anonymousClient = OkHttpClient(),
            authenticatedClient = OkHttpClient(),
            tokenSource = ProbeTokenSource { null },
            wallClockMillis = {
                onProbeStarted()
                if (probeFailure != null) throw probeFailure else 1_000L
            },
            monotonicNanos = { 0L }
        )
        val mobileSyncScheduler = MobileSyncScheduler(context, trackingSettings)
        val permissionRepository = permissionStatusRepository ?: PermissionStatusRepository(
            context,
            UsageAccessChecker(context)
        )
        val foregroundLocationController = ForegroundLocationController(context)
        val diagnosticOperations = FakeDiagnosticOperations().also { ops ->
            ops.shouldFail = diagnosticClearFails
        }
        val structuredLogRepository = StructuredLogRepository(
            context,
            trackingSettings
        ) { System.currentTimeMillis() }
        val runningStateRestorer = RunningStateRestorer(
            trackingSettingsStore = trackingSettings,
            permissionStatusRepository = permissionRepository,
            structuredLogRepository = structuredLogRepository,
            cancelLegacySyncWork = {},
            ensurePeriodicSync = {
                mobileSyncScheduler.ensurePeriodic()
                onEnsureRunningState()
            },
            isServiceRunning = isServiceRunning,
            startCollection = { foregroundLocationController.start() }
        )
        val siteDataCleaner = FakeWebViewSiteDataCleaner(throwOnClear = cleanerThrows)
        val scheduleCacheStore = ScheduleCacheStore(cacheDir, Json { ignoreUnknownKeys = true })
        val fakeApi = object : com.pim.app.testing.UnusedNoteOperations {
            override suspend fun listNativeNoteTags() = error("Unexpected native-note tag list")
            override suspend fun listNativeNotesByTag(
                tagId: String,
                offset: Int,
                limit: Int,
                sort: String?,
                cursor: String?,
            ) = error("Unexpected native-note tag browse")
            override suspend fun getTaskSegments(id: String) = error("not mocked: 任务计时由内嵌 web 工作台使用")
            override suspend fun getTaskTimer(id: String) = error("not mocked: 任务计时由内嵌 web 工作台使用")
            override suspend fun startTaskTimer(id: String) = error("not mocked: 任务计时由内嵌 web 工作台使用")
            override suspend fun pauseTaskTimer(id: String) = error("not mocked: 任务计时由内嵌 web 工作台使用")
            override suspend fun stopTaskTimer(id: String) = error("not mocked: 任务计时由内嵌 web 工作台使用")
            override suspend fun login(request: com.pim.core.contract.LoginRequest) = error("not used")
            override suspend fun refresh(request: com.pim.core.contract.RefreshRequest) = error("not used")
            override suspend fun getCalendars() = error("not used")
            override suspend fun createCalendar(request: com.pim.core.contract.CreateCalendarRequest) = error("not used")
            override suspend fun getEvents(start: String, end: String, page: Int?, pageSize: Int?) = error("not used")
            override suspend fun createEvent(request: com.pim.core.contract.CreateEventRequest) = error("not used")
            override suspend fun updateEvent(id: String, request: com.pim.core.contract.UpdateEventRequest) = error("not used")
            override suspend fun deleteEvent(id: String) = error("not used")
            override suspend fun getTasks(inbox: Boolean?) = error("not used")
            override suspend fun createTask(request: com.pim.core.contract.CreateTaskRequest) = error("not used")
            override suspend fun updateTask(id: String, request: com.pim.core.contract.UpdateTaskRequest) = error("not used")
            override suspend fun deleteTask(id: String) = error("not used")
            override suspend fun search(query: String, type: String?, scope: String?, match: String?, sort: String?, page: Int?, pageSize: Int?) = error("not used")
            override suspend fun importIcs(body: RequestBody) = error("not used")
            override suspend fun exportIcs(start: String, end: String) = error("not used")
            override suspend fun syncOutlook(request: com.pim.core.contract.OutlookSyncRequest) = error("not used")
            override suspend fun registerMobileDevice(request: com.pim.core.contract.MobileDeviceRegisterRequest) = error("not used")
            override suspend fun getMobileGaps(request: com.pim.core.contract.MobileGapRequest) = error("not used")
            override suspend fun uploadMobileUsage(request: com.pim.core.contract.MobileUsageEventsUploadRequest) = error("not used")
            override suspend fun uploadMobileForensics(request: com.pim.core.contract.MobileForensicsUploadRequest) = error("not used")
            override suspend fun uploadMobileLocation(request: com.pim.core.contract.MobileLocationPointRequest) = error("not used")
            override suspend fun uploadMobileLocationsBatch(request: com.pim.core.contract.MobileLocationPointsUploadRequest) = error("not used")
            override suspend fun getMobileSummary(date: String?, deviceId: String?) = error("not used")
            override suspend fun getMobileTimeline(date: String?, deviceId: String?, page: Int?, pageSize: Int?) = error("not used")
            override suspend fun getMobileQuality(date: String?, deviceId: String?, rangeStartUtc: String?, rangeEndUtc: String?) = error("not used")
            override suspend fun getMobileLocationHistory(rangeStartUtc: String?, rangeEndUtc: String?, deviceId: String?, maxAccuracyMeters: Double) = error("not used")
            override suspend fun getMobileLocationOverview(rangeStartUtc: String, rangeEndUtc: String, deviceId: String?, maxAccuracyMeters: Double) = error("not used")
            override suspend fun getMobileLocationTracks(rangeStartUtc: String, rangeEndUtc: String, deviceId: String?, maxAccuracyMeters: Double) = error("not used")
            override suspend fun getMobileLocationSegmentPoints(segmentId: String, rangeStartUtc: String?, rangeEndUtc: String?, timezone: String?, deviceId: String?, maxAccuracyMeters: Double, includeRejected: Boolean, cursor: String?, pageSize: Int?) = error("not used")
            override suspend fun sendHeartbeat(request: com.pim.core.contract.DaemonHeartbeatRequest) = error("not used")
            override suspend fun sendEndpointNotificationAction(deviceId: String, request: com.pim.core.contract.EndpointNotificationActionRequest) = error("not used")
            override suspend fun sendEndpointHeartbeat(deviceId: String, request: com.pim.core.contract.EndpointHeartbeatRequest) = error("not used")
            override suspend fun getClientLatest() = onGetClientLatest()
        }
        // SettingsScreen 正式入口另需 KeepAlive/EventMute 两个 ViewModel：
        // 用真实类 + 本地替身装配（只读本地状态），不经 Hilt，保证 Robolectric 下可渲染。
        val keepAliveStore = com.pim.app.keepalive.KeepAliveSettingsStore(context)
        val keepDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        keepAliveDatabases += keepDb
        cacheDirs.add(File(context.cacheDir, "keepalive-duald-test"))
        val keepLedger = com.pim.app.keepalive.KeepAliveLedger(keepDb.forensicEventDao(), structuredLogRepository)
        val keepNotifications = com.pim.app.keepalive.KeepAliveTestDoubles.notifications()
        val keepScheduler = com.pim.app.keepalive.KeepAliveTestDoubles.scheduler()
        val keepHealth = com.pim.app.keepalive.KeepAliveHealthMonitor(
            ledger = keepLedger, notifications = keepNotifications,
            settings = keepAliveStore, logs = structuredLogRepository, nowUtcMillis = { 1_000_000L }
        )
        val keepChecker = com.pim.app.keepalive.ExactAlarmPermissionChecker(context, keepScheduler, structuredLogRepository)
        val keepGuidance = com.pim.app.keepalive.GuidanceDetector(context, keepChecker, structuredLogRepository)
        val keepChain = com.pim.app.keepalive.WakeExecutionChain(
            ledger = keepLedger, settingsStore = keepAliveStore,
            environment = object : com.pim.app.keepalive.WakeEnvironment {
                override fun hasRequiredCollectionPermissions() = true
                override suspend fun isPaused(): Boolean = false
                override suspend fun isManualSessionActive(): Boolean = false
                override fun isForegroundServiceRunning(): Boolean = false
                override suspend fun requestSyncNow(): Boolean = true
                override suspend fun startForegroundService(): Boolean = true
                override suspend fun captureSinglePointFallback(): Boolean = true
            },
            logs = structuredLogRepository, nowUtcMillis = { 1_000_000L }
        )
        val keepCoordinator = com.pim.app.keepalive.KeepAliveCoordinator(
            settingsStore = keepAliveStore, scheduler = keepScheduler, executionChain = keepChain,
            ledger = keepLedger, health = keepHealth, notifications = keepNotifications,
            logs = structuredLogRepository, nowUtcMillis = { 1_000_000L }
        )
        val keepAliveViewModel = com.pim.app.keepalive.ui.KeepAliveViewModel(
            settingsStore = keepAliveStore, coordinator = keepCoordinator, ledger = keepLedger,
            guidanceDetector = keepGuidance, permissionChecker = keepChecker, health = keepHealth,
            logs = structuredLogRepository
        )
        viewModelJobs += requireNotNull(keepAliveViewModel.viewModelScope.coroutineContext[Job])

        val muteSettings = com.pim.app.mute.EventMuteSettingsStore(context)
        val muteCoordinator = com.pim.app.mute.EventMuteCoordinator(
            apiService = fakeApi,
            settings = muteSettings,
            schedulePort = object : com.pim.app.mute.EventMuteSchedulePort {
                override suspend fun schedule(plan: List<com.pim.app.mute.PlannedMuteAlarm>) =
                    com.pim.app.mute.EventMuteAlarmScheduler.Result.Scheduled(count = plan.size, firstAtUtcMillis = plan.firstOrNull()?.triggerAtUtcMillis)
                override suspend fun cancelAll() = Unit
                override fun hasExactAlarmPermission(): Boolean = true
            },
            device = object : com.pim.app.mute.EventMuteDevicePort {
                override fun hasDoNotDisturbAccess(): Boolean = true
                override fun currentState() = com.pim.app.mute.DeviceMuteState(ringerMode = 2)
                override fun applyMuted(): Boolean = true
                override fun restore(state: com.pim.app.mute.DeviceMuteState): com.pim.app.mute.RestoreResult =
                    com.pim.app.mute.RestoreResult.Restored
            },
            executor = com.pim.app.mute.EventMuteExecutor(
                settings = muteSettings,
                sessions = muteSettings,
                device = object : com.pim.app.mute.EventMuteDevicePort {
                    override fun hasDoNotDisturbAccess(): Boolean = true
                    override fun currentState() = com.pim.app.mute.DeviceMuteState(ringerMode = 2)
                    override fun applyMuted(): Boolean = true
                    override fun restore(state: com.pim.app.mute.DeviceMuteState): com.pim.app.mute.RestoreResult =
                        com.pim.app.mute.RestoreResult.Restored
                },
                logs = structuredLogRepository
            ),
            logs = structuredLogRepository
        )
        val eventMuteViewModel = com.pim.app.mute.ui.EventMuteViewModel(muteCoordinator)
        viewModelJobs += requireNotNull(eventMuteViewModel.viewModelScope.coroutineContext[Job])

        val viewModel = SettingsViewModel(
            serverSettingsStore = serverSettings,
            tokenManager = tokenManager,
            serverBoundLoginCoordinator = coordinator,
            trackingSettingsStore = trackingSettings,
            foregroundLocationController = foregroundLocationController,
            permissionStatusRepository = permissionRepository,
            connectionProbeService = probeService,
            connectionProbeStore = probeStore,
            mobileSyncScheduler = mobileSyncScheduler,
            diagnosticOperations = diagnosticOperations,
            runningStateRestorer = runningStateRestorer,
            webViewSiteDataCleaner = siteDataCleaner,
            scheduleCacheStore = scheduleCacheStore,
            api = if (dualServerA != null) ApiClientProvider(
                okHttpClient = OkHttpClient(),
                json = Json { ignoreUnknownKeys = true },
                settingsStore = serverSettings
            ).dynamicApiService() else fakeApi,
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
        viewModelJobs += requireNotNull(viewModel.viewModelScope.coroutineContext[Job])
        return Fixture(
            viewModel = viewModel,
            keepAliveViewModel = keepAliveViewModel,
            eventMuteViewModel = eventMuteViewModel,
            serverSettings = serverSettings,
            tokenManager = tokenManager,
            trackingSettings = trackingSettings,
            serverPreferences = serverPreferences,
            mobileSyncScheduler = mobileSyncScheduler,
            permissionStatusRepository = permissionRepository,
            probeStore = probeStore,
            diagnosticOperations = diagnosticOperations,
            webViewSiteDataCleaner = siteDataCleaner,
            scheduleCacheStore = scheduleCacheStore
        )
    }

    private fun successfulProbe(serverUrl: String): ConnectionProbeResult {
        return ConnectionProbeResult(
            outcome = ConnectionProbeOutcome.Reachable,
            checkedAtUtcMillis = 1_000L,
            serverIdentity = PimServerEndpoints.from(serverUrl).apiBaseUrl.toString(),
            lastCompletedStage = ConnectionProbeStage.WebRoot,
            latencyMillisByStage = emptyMap(),
            capabilities = ServerCapabilities(
                mobileItemResultsV1 = true,
                androidEmbedV1 = true
            )
        )
    }

    private data class Fixture(
        val viewModel: SettingsViewModel,
        val keepAliveViewModel: com.pim.app.keepalive.ui.KeepAliveViewModel,
        val eventMuteViewModel: com.pim.app.mute.ui.EventMuteViewModel,
        val serverSettings: ServerSettingsStore,
        val tokenManager: TokenManager,
        val trackingSettings: TrackingSettingsStore,
        val serverPreferences: ScriptedCommitSharedPreferences,
        val mobileSyncScheduler: MobileSyncScheduler,
        val permissionStatusRepository: PermissionStatusRepository,
        val probeStore: ConnectionProbeStore,
        val diagnosticOperations: FakeDiagnosticOperations,
        val webViewSiteDataCleaner: FakeWebViewSiteDataCleaner,
        val scheduleCacheStore: ScheduleCacheStore
    )

    private companion object {
        const val SERVER_PREFS = "settings_server_mutation_server"
        const val AUTH_PREFS = "settings_server_mutation_auth"
        const val TRACKING_PREFS = "settings_server_mutation_tracking"
        const val PROBE_PREFS = "settings_server_mutation_probe"
        const val SERVER_A_URL = "https://server-a.example/api/v1/"
        const val SERVER_B_URL = "https://server-b.example/api/v1/"
        const val SERVER_A_IDENTITY = "https://server-a.example"
        const val SERVER_A_ORIGIN = "https://server-a.example"
        const val SERVER_B_ORIGIN = "https://server-b.example"
        val SERVER_A_CACHE_IDENTITY = PimServerEndpoints.from(SERVER_A_URL).apiBaseUrl.toString()
        val SERVER_B_CACHE_IDENTITY = PimServerEndpoints.from(SERVER_B_URL).apiBaseUrl.toString()
    }
}

private class FakeDiagnosticOperations : DiagnosticOperations {
    var clearCallCount = 0
    var shouldFail = false
    var clearContinue: CompletableDeferred<Unit>? = null

    override suspend fun export(includeRecentLocations: Boolean): DiagnosticExportResult {
        return DiagnosticExportResult(File(""), 0)
    }

    override suspend fun clearDiagnostics() {
        clearCallCount++
        clearContinue?.await()
        if (shouldFail) throw RuntimeException("simulated clear error")
    }
}

private class SharedPreferencesContext(
    base: Context,
    private val preferences: SharedPreferences
) : ContextWrapper(base) {
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences
}

private class TestSecurePreferencesFactory(
    private val preferences: SharedPreferences
) : SecurePreferencesFactory {
    override fun open(): SharedPreferences = preferences
}

private class FakeWebViewSiteDataCleaner(
    private val throwOnClear: Boolean = false
) : WebViewSiteDataCleaner {
    val clearedOrigins = mutableListOf<String>()

    override fun clearOrigin(origin: String) {
        if (throwOnClear) throw RuntimeException("simulated cleaner failure")
        clearedOrigins.add(origin)
    }
}

private class ScriptedCommitSharedPreferences(
    private val delegate: SharedPreferences
) : SharedPreferences {
    private val commitResults = ArrayDeque<Boolean>()

    fun enqueueCommitResult(result: Boolean) {
        commitResults.addLast(result)
    }

    override fun getAll() = delegate.getAll()
    override fun getString(key: String, defValue: String?) = delegate.getString(key, defValue)
    override fun getStringSet(key: String, defValues: MutableSet<String>?) = delegate.getStringSet(key, defValues)
    override fun getInt(key: String, defValue: Int) = delegate.getInt(key, defValue)
    override fun getLong(key: String, defValue: Long) = delegate.getLong(key, defValue)
    override fun getFloat(key: String, defValue: Float) = delegate.getFloat(key, defValue)
    override fun getBoolean(key: String, defValue: Boolean) = delegate.getBoolean(key, defValue)
    override fun contains(key: String) = delegate.contains(key)
    override fun edit(): SharedPreferences.Editor = ScriptedEditor(delegate.edit())
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) =
        delegate.registerOnSharedPreferenceChangeListener(listener)
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) =
        delegate.unregisterOnSharedPreferenceChangeListener(listener)

    private inner class ScriptedEditor(
        private val delegate: SharedPreferences.Editor
    ) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
            delegate.putString(key, value)
        }

        override fun putStringSet(
            key: String,
            values: MutableSet<String>?
        ): SharedPreferences.Editor = apply {
            delegate.putStringSet(key, values)
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply {
            delegate.putInt(key, value)
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply {
            delegate.putLong(key, value)
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply {
            delegate.putFloat(key, value)
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply {
            delegate.putBoolean(key, value)
        }

        override fun remove(key: String): SharedPreferences.Editor = apply {
            delegate.remove(key)
        }

        override fun clear(): SharedPreferences.Editor = apply {
            delegate.clear()
        }

        override fun commit(): Boolean {
            val shouldCommit = if (commitResults.isEmpty()) true else commitResults.removeFirst()
            if (!shouldCommit) return false
            return delegate.commit()
        }

        override fun apply() {
            delegate.apply()
        }
    }
}
