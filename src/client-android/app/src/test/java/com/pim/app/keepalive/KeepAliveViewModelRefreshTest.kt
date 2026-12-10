package com.pim.app.keepalive

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.room.Room
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.data.AppDatabase
import com.pim.app.data.ForensicEventDao
import com.pim.app.data.ForensicEventEntity
import com.pim.app.keepalive.ui.KeepAliveSectionReadState
import com.pim.app.keepalive.ui.KeepAliveViewModel
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.settings.TrackingSettingsStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class KeepAliveViewModelRefreshTest {
    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Application
    private lateinit var database: AppDatabase
    private lateinit var logs: StructuredLogRepository
    private lateinit var viewModelJob: Job

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logs = StructuredLogRepository(
            context,
            TrackingSettingsStore(
                context.getSharedPreferences("keepalive-viewmodel-tracking", Context.MODE_PRIVATE)
            ),
        ) { 1_000_000L }
        File(context.filesDir, "logs").deleteRecursively()
    }

    @After
    fun tearDown() {
        try {
            if (::viewModelJob.isInitialized) {
                viewModelJob.cancel()
                await { viewModelJob.isCompleted }
            }
            database.close()
            File(context.filesDir, "logs").deleteRecursively()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun refreshFailureReplacesOldStateWithSafeFixedText() {
        val realPreferences = context.getSharedPreferences("pim_keepalive", Context.MODE_PRIVATE).apply {
            edit()
                .putBoolean("keepalive.enabled", true)
                .putStringSet("keepalive.active_health_reasons", setOf(KeepAliveHealthReasons.ALARM_CLEARED))
                .putInt("keepalive.configured_interval_minutes", 60)
                .putInt("keepalive.effective_interval_minutes", 120)
                .commit()
        }
        val scriptedPreferences = FailingReadPreferences(realPreferences)
        val storeContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == "pim_keepalive") scriptedPreferences else super.getSharedPreferences(name, mode)
        }
        val ledger = KeepAliveLedger(database.forensicEventDao(), logs)
        runBlocking { assertTrue(ledger.recordFulfillment(AlarmFulfillmentRecord(1_000L, 2_000L, AlarmOutcomes.EXECUTED))) }
        val viewModel = createViewModel(KeepAliveSettingsStore(storeContext), ledger)

        await { viewModel.sectionState.value.enabled }
        assertEquals("系统清空了保活闹钟", viewModel.sectionState.value.healthAlert)
        assertNotNull(viewModel.sectionState.value.backoffHint)
        assertEquals(2_000L, viewModel.sectionState.value.lastWakeAtUtcMillis)

        scriptedPreferences.failReads = true
        viewModel.refresh()
        await { viewModel.sectionState.value.readState == KeepAliveSectionReadState.Failed }

        val state = viewModel.sectionState.value
        val expectedText = "保活状态暂时无法读取，请稍后重试"
        assertEquals(KeepAliveSectionReadState.Failed, state.readState)
        assertFalse("failure state must not retain the old enabled state", state.enabled)
        assertNull(state.lastWakeAtUtcMillis)
        assertNull(state.backoffHint)
        assertEquals("无法读取", state.scheduleStatusText)
        assertEquals(expectedText, state.healthAlert)
        assertFalse(state.healthAlert.orEmpty().contains("sensitive"))
        assertFalse(state.healthAlert.orEmpty().contains("token", ignoreCase = true))
        await { runBlocking { logs.recent() }.any { it.tag == "keepalive" && it.level == "error" } }
        val entries = runBlocking { logs.recent() }
        assertTrue(entries.none { it.message.contains("sensitive") || it.throwable.orEmpty().contains("sensitive") })

        realPreferences.edit().remove("keepalive.active_health_reasons").commit()
        scriptedPreferences.failReads = false
        viewModel.refresh()
        await { viewModel.sectionState.value.enabled && viewModel.sectionState.value.healthAlert == null }
        assertEquals(60, viewModel.sectionState.value.configuredIntervalMinutes)
        assertEquals(2_000L, viewModel.sectionState.value.lastWakeAtUtcMillis)
        assertEquals(KeepAliveSectionReadState.Loaded, viewModel.sectionState.value.readState)
    }

    @Test
    fun unreadableWakeLedgerDoesNotBecomeAnEmptySuccessfulRead() {
        val realDao = database.forensicEventDao()
        var unavailable = true
        val dao = object : ForensicEventDao by realDao {
            override suspend fun recentByType(
                eventType: String, limit: Int, beforeUtc: Long, beforeId: Long,
            ): List<ForensicEventEntity> {
                if (unavailable) throw IllegalStateException("ledger fault")
                return realDao.recentByType(eventType, limit, beforeUtc, beforeId)
            }
        }
        val viewModel = createViewModel(KeepAliveSettingsStore(context), KeepAliveLedger(dao, logs))
        await { viewModel.sectionState.value.readState == KeepAliveSectionReadState.Failed }
        assertEquals("保活状态暂时无法读取，请稍后重试", viewModel.sectionState.value.healthAlert)
        unavailable = false
        viewModel.refresh()
        await { viewModel.sectionState.value.readState == KeepAliveSectionReadState.Loaded }
        assertNull(viewModel.sectionState.value.lastWakeAtUtcMillis)
        assertNull(viewModel.sectionState.value.healthAlert)
    }

    private fun createViewModel(settingsStore: KeepAliveSettingsStore, ledger: KeepAliveLedger): KeepAliveViewModel {
        val notifications = KeepAliveTestDoubles.notifications()
        val scheduler = KeepAliveTestDoubles.scheduler()
        val health = KeepAliveHealthMonitor(
            ledger = ledger,
            notifications = notifications,
            settings = settingsStore,
            logs = logs,
            nowUtcMillis = { 1_000_000L },
        )
        val chain = WakeExecutionChain(
            ledger = ledger,
            settingsStore = settingsStore,
            environment = FakeWakeEnvironment(),
            logs = logs,
            nowUtcMillis = { 1_000_000L },
        )
        val coordinator = KeepAliveCoordinator(
            settingsStore = settingsStore,
            scheduler = scheduler,
            executionChain = chain,
            ledger = ledger,
            health = health,
            notifications = notifications,
            logs = logs,
            nowUtcMillis = { 1_000_000L },
        )
        val permissionChecker = ExactAlarmPermissionChecker(context, scheduler, logs)
        val guidanceDetector = GuidanceDetector(context, permissionChecker, logs)
        return KeepAliveViewModel(
            settingsStore = settingsStore,
            coordinator = coordinator,
            ledger = ledger,
            guidanceDetector = guidanceDetector,
            permissionChecker = permissionChecker,
            health = health,
            logs = logs,
        ).also { viewModelJob = requireNotNull(it.viewModelScope.coroutineContext[Job]) }
    }

    private fun await(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            shadowOf(Looper.getMainLooper()).idle()
            mainDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(5)
        }
        assertTrue("Expected keepalive read outcome", condition())
    }

    private class FailingReadPreferences(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        @Volatile
        var failReads: Boolean = false

        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            if (failReads) throw IllegalStateException("sensitive token path")
            return delegate.getBoolean(key, defValue)
        }
    }

    private class FakeWakeEnvironment : WakeEnvironment {
        override fun hasRequiredCollectionPermissions() = true
        override suspend fun isPaused(): Boolean = false
        override suspend fun isManualSessionActive(): Boolean = false
        override fun isForegroundServiceRunning(): Boolean = false
        override suspend fun requestSyncNow(): Boolean = true
        override suspend fun startForegroundService(): Boolean = true
        override suspend fun captureSinglePointFallback(): Boolean = true
    }

}
