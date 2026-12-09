package com.pim.app.keepalive

import android.app.AlarmManager
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.settings.TrackingSettingsStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class ExactAlarmReadbackTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val logs = StructuredLogRepository(base, TrackingSettingsStore(base.getSharedPreferences("alarm-read", Context.MODE_PRIVATE)))

    @Test fun missingAlarmServiceBlocksRegistrationButCanRecoverOnTheSameScheduler() = runTest {
        var available = false
        val ctx = object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (!available && name == Context.ALARM_SERVICE) null else super.getSystemService(name)
        }
        val scheduler = KeepAliveAlarmScheduler(ctx, logs)
        val checker = ExactAlarmPermissionChecker(ctx, scheduler, logs)
        val manager = base.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val failure = scheduler.scheduleNext(30)
        assertTrue(failure is KeepAliveSchedulePort.Result.Failed)
        assertNull(shadowOf(manager).nextScheduledAlarm)
        assertEquals("missing service is an unknown reading", "CHECK_FAILED", checker.state().name)
        available = true
        assertEquals(ExactAlarmPermissionState.GRANTED, checker.state())
        assertTrue(scheduler.scheduleNext(30) is KeepAliveSchedulePort.Result.Scheduled)
        assertTrue(shadowOf(manager).scheduledAlarms.isNotEmpty())
    }

    @Test fun aThrowingPermissionQueryIsNeitherDenialNorAScheduledAlarm() = runTest {
        val manager = base.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val scheduler = KeepAliveAlarmScheduler(manager, base, logs, { 1_000L },
            { throw SecurityException("private query detail") }, 34)
        val checker = ExactAlarmPermissionChecker(base, scheduler, logs)
        assertEquals("CHECK_FAILED", checker.state().name)
        val failure = scheduler.scheduleNext(30)
        assertTrue("an unknown grant must stop before setExactAndAllowWhileIdle", failure is KeepAliveSchedulePort.Result.Failed)
        assertNull(shadowOf(manager).nextScheduledAlarm)
        assertTrue(!(failure as KeepAliveSchedulePort.Result.Failed).message.contains("private"))
    }

    @Test fun knownDenialBlocksRegistrationAndRemainsActionable() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val scheduler = KeepAliveAlarmScheduler(base, logs)
        val checker = ExactAlarmPermissionChecker(base, scheduler, logs)
        assertEquals(ExactAlarmPermissionState.DENIED, checker.state())
        assertEquals(KeepAliveSchedulePort.Result.PermissionMissing, scheduler.scheduleNext(30))
        val manager = base.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertNull(shadowOf(manager).nextScheduledAlarm)
    }

    @Test @Config(sdk = [30])
    fun beforeAndroid12PermissionIsNotApplicableAndAlarmsCanStillBeRegistered() = runTest {
        val scheduler = KeepAliveAlarmScheduler(base, logs)
        val checker = ExactAlarmPermissionChecker(base, scheduler, logs)
        assertEquals(ExactAlarmPermissionState.NOT_APPLICABLE, checker.state())
        assertNull(checker.settingsIntent())
        assertTrue(scheduler.scheduleNext(30) is KeepAliveSchedulePort.Result.Scheduled)
    }
}
