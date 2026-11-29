package com.pim.app

import android.Manifest
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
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
import com.pim.app.notes.NoteRepository
import com.pim.app.recording.RecordingRepository
import com.pim.app.update.UpdateDownloader
import com.pim.app.update.UpdateInstaller
import com.pim.app.update.UpdateCheckClient
import com.pim.app.mobile.diagnostics.DiagnosticOperations
import com.pim.app.mobile.diagnostics.DiagnosticExportResult
import com.pim.app.recovery.RunningStateRestorer
import com.pim.core.auth.ServerBoundLoginCoordinator
import com.pim.core.auth.ServerBoundLoginTransport
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class UpdateCheckViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `hasUpdate only compares N`() {
        val vm = createViewModel()
        assertTrue(vm.isNewer("2026.08.9", "2026.08.10"))
        assertFalse(vm.isNewer("2026.08.10", "2026.08.9"))
        assertFalse(vm.isNewer("2026.08.12+android.1", "2026.08.12-pr.5"))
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
            updateCheckClient = NoNetworkUpdateCheckClient(serverSettings),
            notes = NoteRepository(context),
            recordings = RecordingRepository(context),
            updateDownloader = UpdateDownloader(context),
            updateInstaller = UpdateInstaller(context),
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

private class NoNetworkUpdateCheckClient(
    serverSettings: ServerSettingsStore,
) : UpdateCheckClient(
    OkHttpClient(),
    Json { ignoreUnknownKeys = true },
    serverSettings,
) {
    override suspend fun getLatest() = com.pim.core.contract.ClientShellLatestResponse(
        checkedAt = "2026-11-29T00:00:00Z",
    )
}
