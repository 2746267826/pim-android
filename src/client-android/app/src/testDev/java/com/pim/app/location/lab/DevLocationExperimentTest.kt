package com.pim.app.location.lab

import android.Manifest
import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.location.LocationManager
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.locationtest.DemoRuntime
import com.pim.locationtest.LocationSample
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class DevLocationExperimentTest {
    private lateinit var context: Application
    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("local-location-lab", 0).edit().clear().commit()
        LocationLabStore(context).csvFile.delete()
    }

    @Test fun blockedLocationStillAcknowledgesForegroundStartBeforeStopping() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(context.getSystemService(LocationManager::class.java)).setLocationEnabled(false)
        val host = Robolectric.buildService(ExperimentHost::class.java).create().get()
        val store = LocationLabStore(context)
        val experiment = DevLocationExperiment(context, store)
        val result = experiment.onStartCommand(host, Intent(DevLocationExperiment.ACTION_START), 1)
        assertEquals(Service.START_NOT_STICKY, result)
        assertNotNull("启动被前置条件阻断时也必须确认 Android 的前台服务启动请求，避免超时杀进程", shadowOf(host).lastForegroundNotification)
        assertFalse(store.requested)
        assertTrue(store.latestStatus.contains("无法开始"))
        assertFalse(store.csvFile.exists())
    }

    @Test fun expiredSessionAcknowledgesForegroundStartBeforeRejectingOldClock() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val host = Robolectric.buildService(ExperimentHost::class.java).create().get()
        val store = LocationLabStore(context)
        store.begin(android.os.SystemClock.elapsedRealtime() - LocationLabStore.MAX_SESSION_MILLIS)
        val result = DevLocationExperiment(context, store).onStartCommand(host, Intent(DevLocationExperiment.ACTION_START), 1)
        assertEquals(Service.START_NOT_STICKY, result)
        assertNotNull(shadowOf(host).lastForegroundNotification)
        assertFalse(store.requested)
    }

    @Test fun rejectedNewRoundAfterStopKeepsPreviousCsvIntact() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = context.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        val store = LocationLabStore(context)
        val now = SystemClock.elapsedRealtime()
        store.begin(now)
        store.attach(now + 10)
        DemoRuntime.begin("fixture", true)
        DemoRuntime.accept(LocationSample(now + 1_000, 37.1, 127.2, 5f, 20f, 1.5f))
        store.record(now + 1_100, "location", emptyMap(), "accel:registered", now + 1_000)
        store.stop(now + 2_000, "用户停止")
        val previous = store.csvFile.readText()
        assertTrue(previous.contains("\"location\""))

        shadowOf(manager).setLocationEnabled(false)
        val host = Robolectric.buildService(ExperimentHost::class.java).create().get()
        val result = DevLocationExperiment(context, store).onStartCommand(host, Intent(DevLocationExperiment.ACTION_START), 1)

        assertEquals(Service.START_NOT_STICKY, result)
        assertNotNull(shadowOf(host).lastForegroundNotification)
        assertEquals("前置条件拒绝不得截断上一轮 CSV", previous, store.csvFile.readText())
        assertFalse(store.requested)
        assertTrue(store.latestStatus.contains("系统定位未开启"))
    }

    @Test
    @Config(sdk = [26, 27])
    fun api26And27PreflightAcceptsEnabledLocationWithoutApi28Method() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = context.getSystemService(LocationManager::class.java)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)

        val experiment = DevLocationExperiment(context, LocationLabStore(context))

        assertNull(experiment.prerequisiteIssue(playServicesAvailable = true))
    }

    @Test
    @Config(sdk = [26, 27])
    fun api26And27PreflightRejectsDisabledLocationWithoutApi28Method() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = context.getSystemService(LocationManager::class.java)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)

        val experiment = DevLocationExperiment(context, LocationLabStore(context))

        assertEquals("系统定位未开启", experiment.prerequisiteIssue(playServicesAvailable = true))
    }

    @Test
    @Config(sdk = [26, 27])
    fun api26And27DisabledLocationStartRejectsBeforeCreatingCsv() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = context.getSystemService(LocationManager::class.java)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        val host = Robolectric.buildService(ExperimentHost::class.java).create().get()
        val store = LocationLabStore(context)

        val result = DevLocationExperiment(context, store).onStartCommand(host, Intent(DevLocationExperiment.ACTION_START), 1)

        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(store.latestStatus.contains("系统定位未开启"))
        assertFalse(store.requested)
        assertFalse(store.csvFile.exists())
    }

    class ExperimentHost : Service() {
        override fun onBind(intent: Intent?): IBinder? = null
    }
}
