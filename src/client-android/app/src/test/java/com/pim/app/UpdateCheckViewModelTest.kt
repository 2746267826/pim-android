package com.pim.app

import android.Manifest
import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.pim.app.testing.WorkManagerTestRule
import com.pim.app.data.AppDatabase
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.mobile.sync.MobileSyncScheduler
import com.pim.app.permissions.PermissionStatusRepository
import com.pim.app.mobile.usage.UsageAccessChecker
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.ConnectionProbeService
import com.pim.app.status.ConnectionProbeStore
import com.pim.app.status.ProbeTokenSource
import com.pim.app.ui.settings.SettingsViewModel
import com.pim.app.ui.settings.WebViewSiteDataCleaner
import com.pim.app.schedule.ScheduleCacheStore
import com.pim.app.mobile.diagnostics.DiagnosticOperations
import com.pim.app.mobile.diagnostics.DiagnosticExportResult
import com.pim.app.recovery.RunningStateRestorer
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginTransport
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiService
import com.pim.core.settings.ServerSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import okhttp3.RequestBody

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class UpdateCheckViewModelTest {
    @get:org.junit.Rule
    val workManagerRule = WorkManagerTestRule()

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        context = ApplicationProvider.getApplicationContext()
        workManagerRule.initialize(context)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `hasUpdate only compares N`() {
        val vm = createViewModel()
        try {
            assertTrue(vm.isNewer("2026.08.9", "2026.08.10"))
            assertFalse(vm.isNewer("2026.08.10", "2026.08.9"))
            assertFalse(vm.isNewer("2026.08.12+android.1", "2026.08.12-pr.5"))
        } finally {
            runBlocking {
                withTimeout(10_000L) { vm.viewModelScope.coroutineContext.job.cancelAndJoin() }
            }
        }
    }

    private fun createViewModel(): SettingsViewModel {
        val serverPrefs = context.getSharedPreferences("uc_server", Context.MODE_PRIVATE)
        val authPrefs = context.getSharedPreferences("uc_auth", Context.MODE_PRIVATE)
        serverPrefs.edit().clear().commit()
        authPrefs.edit().clear().commit()
        val tokenManager = TokenManager(context)
        val serverSettings = ServerSettingsStore(context, tokenManager)
        val trackingSettings = TrackingSettingsStore(context.getSharedPreferences("uc_tracking", Context.MODE_PRIVATE))
        val coordinator = ServerBoundLoginCoordinator(serverSettings, tokenManager, ServerBoundLoginTransport { _, _ -> error("not used") })
        val probeStore = ConnectionProbeStore(context.getSharedPreferences("uc_probe", Context.MODE_PRIVATE), Json { ignoreUnknownKeys = true })
        val probeService = ConnectionProbeService(OkHttpClient(), OkHttpClient(), ProbeTokenSource { null })
        val scheduler = MobileSyncScheduler(context, trackingSettings)
        val permissionRepo = PermissionStatusRepository(context, UsageAccessChecker(context))
        val controller = ForegroundLocationController(context)
        val diagOps = object : DiagnosticOperations {
            override suspend fun export(includeRecentLocations: Boolean): DiagnosticExportResult = DiagnosticExportResult(File(context.cacheDir, "dummy"), 0)
            override suspend fun clearDiagnostics() {}
        }
        val restorer = RunningStateRestorer(trackingSettings, permissionRepo, com.pim.app.mobile.logs.StructuredLogRepository(context, trackingSettings) { 0L }, {}, { scheduler.ensurePeriodic() }, { false }, { controller.start() })
        val cleaner = object : WebViewSiteDataCleaner { override fun clearOrigin(origin: String) {} }
        val cacheStore = ScheduleCacheStore(Json { ignoreUnknownKeys = true }, File(context.filesDir, "uc-cache-${System.nanoTime()}"))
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
            override suspend fun getClientLatest() = com.pim.core.contract.ClientShellLatestResponse(androidVersion = null, androidUrl = null, windowsVersion = null, windowsUrl = null, checkedAt = null, error = null)
        }
        return SettingsViewModel(
            serverSettingsStore = serverSettings,
            tokenManager = tokenManager,
            serverBoundLoginCoordinator = coordinator,
            trackingSettingsStore = trackingSettings,
            foregroundLocationController = controller,
            permissionStatusRepository = permissionRepo,
            connectionProbeService = probeService,
            connectionProbeStore = probeStore,
            mobileSyncScheduler = scheduler,
            diagnosticOperations = diagOps,
            runningStateRestorer = restorer,
            webViewSiteDataCleaner = cleaner,
            scheduleCacheStore = cacheStore,
            api = fakeApi,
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
    }
}
