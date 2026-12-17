package com.pim.app.keepalive.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.data.AppDatabase
import com.pim.app.data.ForensicEventEntity
import com.pim.app.keepalive.*
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.ui.settings.SettingsScreen
import com.pim.app.ui.theme.PimTheme
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Production Settings, recovery callbacks and Room reads; only the device inputs and wake actions are controlled. */
class KeepAliveDiagnosticsReadbackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture = "p04-diagnostic-" + UUID.randomUUID()
    private lateinit var writer: AppDatabase
    private lateinit var reader: AppDatabase
    private lateinit var store: KeepAliveSettingsStore
    private lateinit var ledger: KeepAliveLedger
    private lateinit var readLedger: KeepAliveLedger
    private lateinit var coordinator: KeepAliveCoordinator
    private lateinit var model: KeepAliveViewModel
    private var delivery: Long = 0L
    private var starts = 0
    private var fallbacks = 0
    private var notifiedAt: Long? = null
    @Volatile private var alarmServiceAvailable = true
    @Volatile private var alarmGrant: () -> Boolean = { true }

    @Before fun setUp() {
        writer = Room.databaseBuilder(context, AppDatabase::class.java, fixture).build()
        reader = Room.databaseBuilder(context, AppDatabase::class.java, fixture).build()
        val prefs = context.getSharedPreferences(fixture, Context.MODE_PRIVATE)
        store = KeepAliveSettingsStore(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        })
        val logs = StructuredLogRepository(context, TrackingSettingsStore(prefs))
        ledger = KeepAliveLedger(writer.forensicEventDao(), logs)
        readLedger = KeepAliveLedger(reader.forensicEventDao(), logs)
        val alarmContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.ALARM_SERVICE && !alarmServiceAvailable) null else super.getSystemService(name)
        }
        val scheduler = KeepAliveAlarmScheduler(
            appContext = alarmContext, logs = logs, nowUtcMillis = { delivery },
            canScheduleExactAlarms = { alarmGrant() }, platformSdkInt = android.os.Build.VERSION.SDK_INT,
        )
        // Keep the coordinator's reschedule from changing the application's real registered alarm.
        val registration = object : KeepAliveSchedulePort by scheduler {
            override suspend fun scheduleNext(intervalMinutes: Int, enabled: Boolean) =
                KeepAliveSchedulePort.Result.Scheduled(delivery + intervalMinutes * 60_000L, intervalMinutes)
        }
        val notifications = object : KeepAliveNotificationPort {
            override fun isEnabled() = false
            override suspend fun ensureResident() = Unit
            override suspend fun dismissResident() = Unit
            override suspend fun updateLastWake(atUtcMillis: Long?) { notifiedAt = atUtcMillis }
        }
        val environment = object : WakeEnvironment {
            override suspend fun isPaused() = false
            override suspend fun isManualSessionActive() = false
            override fun isForegroundServiceRunning() = false
            override fun hasRequiredCollectionPermissions() = false
            override suspend fun requestSyncNow() = true
            override suspend fun startForegroundService(): Boolean { starts++; return true }
            override suspend fun captureSinglePointFallback(): Boolean { fallbacks++; return true }
        }
        val chain = WakeExecutionChain(ledger, store, environment, logs) { delivery }
        val health = KeepAliveHealthMonitor(ledger, notifications, store, logs) { delivery }
        coordinator = KeepAliveCoordinator(store, registration, chain, ledger, health, notifications, logs) { delivery }
        val checker = ExactAlarmPermissionChecker(context, scheduler, logs)
        val guidance = GuidanceDetector(context, checker, logs)
        compose.activityRule.scenario.onActivity { activity ->
            model = KeepAliveViewModel(store, coordinator, readLedger,
                guidance, checker, health, logs)
            activity.setContent { PimTheme { SettingsScreen(keepAliveViewModel = model) } }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("settings-entry-background-running")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("settings-entry-background-running").performScrollTo().performClick()
    }

    @After fun tearDown() {
        compose.activityRule.scenario.close()
        if (::model.isInitialized) runBlocking { model.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        reader.close()
        writer.close()
        context.deleteDatabase(fixture)
        context.deleteSharedPreferences(fixture)
    }

    @Test fun exactAlarmQueryFailureReplacesGrantAndRetryRereadsOnTheSameSettingsPage() {
        val tag = "keepalive-status-permission"
        compose.waitUntil(10_000) { model.sectionState.value.exactAlarmGranted == true }
        assertEquals("已授权", displayed(tag))
        alarmGrant = { throw SecurityException("private exact alarm query detail") }
        resumeSettings()
        compose.waitUntil(10_000) { model.sectionState.value.exactAlarmGranted != true }
        val permission = displayed(tag)
        val schedule = displayed("keepalive-status-schedule")
        Log.i("P04Review", "exact alarm before=已授权 failedRead=$permission registration=$schedule")
        assertEquals("无法读取", permission)
        assertEquals("无法读取", schedule)
        compose.onNodeWithText("保活状态暂时无法读取，请稍后重试").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("private exact alarm query detail", substring = true).assertDoesNotExist()

        alarmGrant = { true }
        compose.onNodeWithText("重试").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { model.sectionState.value.exactAlarmGranted == true }
        assertEquals("已授权", displayed(tag))
        compose.onNodeWithText("保活状态暂时无法读取，请稍后重试").assertDoesNotExist()
        Log.i("P04Review", "exact alarm same Settings after retry=已授权")

        alarmServiceAvailable = false
        resumeSettings()
        compose.waitUntil(10_000) { model.sectionState.value.readState == KeepAliveSectionReadState.Failed }
        assertEquals("无法读取", displayed(tag))
        alarmServiceAvailable = true
        compose.onNodeWithText("重试").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { model.sectionState.value.exactAlarmGranted == true }
        assertEquals("已授权", displayed(tag))
        Log.i("P04Review", "missing AlarmManager same Settings=无法读取 after retry=已授权")

        alarmGrant = { false }
        resumeSettings()
        compose.waitUntil(10_000) { model.sectionState.value.exactAlarmGranted == false }
        assertEquals("未授权", displayed(tag))
        assertTrue(displayed("keepalive-status-schedule").contains("缺少"))
        compose.onNodeWithText("重试").assertDoesNotExist()
        Log.i("P04Review", "confirmed denial on Settings=未授权")
    }

    @Test fun delayedDeliveryBlockedByPermissionsShowsItsObservedWakeWithoutCountingAnExecution() {
        // Relative to the emulator clock: 09:00 confirmed, 10:00 planned, 10:20 delivered.
        delivery = System.currentTimeMillis()
        val nine = delivery - 80 * 60_000L
        val ten = delivery - 20 * 60_000L
        store.write(store.read().copy(enabled = true, pendingScheduledAtUtcMillis = ten))
        runBlocking { assertTrue(ledger.recordFulfillment(AlarmFulfillmentRecord(nine, nine, AlarmOutcomes.EXECUTED))) }
        resumeSettings()
        compose.waitUntil(10_000) { model.sectionState.value.lastWakeAtUtcMillis == nine }
        assertEquals("距今 1 小时", displayed("keepalive-status-last-wake"))

        val result = runBlocking { coordinator.onAlarmFired() }
        assertEquals(AlarmOutcomes.NOT_EXECUTED, result.outcome)
        assertEquals(ten, result.scheduledAtUtcMillis)
        assertNull(result.actualAtUtcMillis)
        assertEquals(0, starts)
        assertEquals(0, fallbacks)
        val events = runBlocking { reader.forensicEventDao().recentByType(KeepAliveEventTypes.ALARM_FULFILLMENT, 4) }
        val skipped = events.single { JSONObject(it.payloadJson).getString("outcome") == AlarmOutcomes.NOT_EXECUTED }
        assertEquals(ten, JSONObject(skipped.payloadJson).getLong("scheduledAtUtcMillis"))
        assertEquals(delivery, JSONObject(skipped.payloadJson).getLong("deliveredAtUtcMillis"))
        assertTrue(JSONObject(skipped.payloadJson).isNull("actualAtUtcMillis"))
        assertTrue(JSONObject(skipped.payloadJson).isNull("delayMillis"))
        val history = runBlocking { readLedger.recentFulfillments() }
        assertEquals(delivery, history.single { it.outcome == AlarmOutcomes.STARTED }.deliveredAtUtcMillis)
        assertEquals(1, FulfillmentRate.compute(history).considered)

        resumeSettings()
        compose.waitUntil(10_000) { model.sectionState.value.lastWakeAtUtcMillis != nine }
        val row = displayed("keepalive-status-last-wake")
        val readback = model.sectionState.value.lastWakeAtUtcMillis
        Log.i("P04Review", "wake previous=$nine planned=$ten delivered=$delivery event=${skipped.occurredAtUtc} " +
            "executed=null starts=$starts fallbacks=$fallbacks readback=$readback row=$row notification=$notifiedAt")
        assertEquals("settings must use delivery evidence", delivery, readback)
        assertEquals("event occurrence must be the observed delivery", delivery, skipped.occurredAtUtc)
        assertEquals("notification must agree with Settings", delivery, notifiedAt)
        assertEquals("距今 不到 1 分钟", row)
    }

    @Test fun legacyRowsWithoutActualTimeNeverDisplaceAnEarlierConfirmedWake() {
        val now = System.currentTimeMillis()
        val confirmed = now - 80 * 60_000L
        val planned = now - 20 * 60_000L
        val dao = writer.forensicEventDao()
        runBlocking {
            // Raw pre-repair rows: even a matching occurrence + schedule is not proof of delivery.
            // Multiple pages with identical timestamps exercise the (time, id) cursor.
            repeat(40) { index ->
                val outcome = if (index % 2 == 0) AlarmOutcomes.STARTED else AlarmOutcomes.NOT_EXECUTED
                val payload = JSONObject().put("scheduledAtUtcMillis", planned).put("actualAtUtcMillis", JSONObject.NULL)
                    .put("delayMillis", JSONObject.NULL).put("outcome", outcome)
                dao.insertIgnore(ForensicEventEntity(eventType = KeepAliveEventTypes.ALARM_FULFILLMENT,
                    occurredAtUtc = planned, clientItemKey = "legacy-$index", payloadJson = payload.toString()))
            }
        }
        val unknown = runBlocking { readLedger.lastFulfillmentAtUtc() }
        Log.i("P04Review", "legacy null-only readback=$unknown planned=$planned")
        assertNull("unverifiable legacy schedule", unknown)
        resumeSettings()
        compose.waitUntil(10_000) { model.sectionState.value.readState == KeepAliveSectionReadState.Loaded }
        assertEquals("暂无可确认的叫醒时间", displayed("keepalive-status-last-wake"))
        runBlocking { assertTrue(ledger.recordFulfillment(AlarmFulfillmentRecord(confirmed, confirmed, AlarmOutcomes.EXECUTED))) }
        resumeSettings()
        compose.waitUntil(10_000) { model.sectionState.value.lastWakeAtUtcMillis != null }
        val row = displayed("keepalive-status-last-wake")
        Log.i("P04Review", "legacy previous=$confirmed newerUnconfirmed=$planned readback=${model.sectionState.value.lastWakeAtUtcMillis} row=$row")
        assertEquals(confirmed, model.sectionState.value.lastWakeAtUtcMillis)
        assertEquals("距今 1 小时", row)
    }

    private fun resumeSettings() {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    private fun displayed(tag: String): String {
        val text = compose.onNodeWithTag(tag, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        return text.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
    }
}
