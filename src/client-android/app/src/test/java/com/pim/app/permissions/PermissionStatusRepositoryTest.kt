package com.pim.app.permissions

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.mobile.usage.UsageAccessChecker
import com.pim.app.status.CollectionPermissionAccess
import com.pim.app.status.CollectionPermissionKind
import com.pim.app.status.accessOf
import com.pim.app.status.blockingCollectionPermissions
import com.pim.app.status.collectionPermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplicationPackageManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class PermissionStatusRepositoryTest {
    @Test
    @Config(sdk = [28])
    fun olderAndroidChecksNotificationSwitchAndInheritsLocationAccess() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(notifications).setNotificationsEnabled(false)
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val snapshot = PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot()
        assertEquals(CollectionPermissionAccess.RESTRICTED, snapshot.accessOf(CollectionPermissionKind.NOTIFICATION))
        assertEquals(CollectionPermissionAccess.RESTRICTED, snapshot.accessOf(CollectionPermissionKind.BACKGROUND_LOCATION))
        assertEquals(CollectionPermissionAccess.GRANTED, snapshot.accessOf(CollectionPermissionKind.ACTIVITY_RECOGNITION))
    }

    @Test
    fun foregroundOnlyUsageAppOpIsRestrictedEvenWhenCheckingFromTheForeground() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(ops).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName, AppOpsManager.MODE_FOREGROUND)
        val snapshot = PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot()
        assertEquals(CollectionPermissionAccess.RESTRICTED, snapshot.accessOf(CollectionPermissionKind.USAGE_ACCESS))
        assertFalse(snapshot.usageAccessGranted)
    }

    @Test
    @Config(shadows = [ManagedDevicePolicy::class])
    fun missingMotionPermissionRevokedByPolicyHasARestrictionReason() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        val snapshot = PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot()
        assertEquals(CollectionPermissionAccess.RESTRICTED, snapshot.accessOf(CollectionPermissionKind.ACTIVITY_RECOGNITION))
        assertEquals("系统策略限制", snapshot.restrictedPermissions[CollectionPermissionKind.ACTIVITY_RECOGNITION])
    }

    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    class ManagedDevicePolicy : ShadowApplicationPackageManager() {
        @Implementation
        override fun isPermissionRevokedByPolicy(permission: String, packageName: String): Boolean =
            permission == Manifest.permission.ACTIVITY_RECOGNITION
    }

    @Test
    fun batteryOptimizationIsFalseWhenNotExempted() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val repo = PermissionStatusRepository(context, UsageAccessChecker(context))
        val snapshot = repo.snapshot()

        assertFalse(snapshot.batteryOptimizationGranted)
    }

    @Test
    fun batteryOptimizationIsTrueWhenExempted() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
        val repo = PermissionStatusRepository(context, UsageAccessChecker(context))
        val snapshot = repo.snapshot()

        assertTrue(snapshot.batteryOptimizationGranted)
    }

    @Test
    fun batteryOptimizationCheckFailureIsNotReportedAsDenied() {
        val base = ApplicationProvider.getApplicationContext<Application>()
        val context = object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.POWER_SERVICE) {
                    throw SecurityException("power service restricted")
                } else {
                    super.getSystemService(name)
                }
        }

        val snapshot = PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot()

        assertEquals(
            CollectionPermissionAccess.CHECK_FAILED,
            snapshot.accessOf(CollectionPermissionKind.BATTERY_OPTIMIZATION),
        )
        assertTrue(CollectionPermissionKind.BATTERY_OPTIMIZATION in snapshot.failedPermissionChecks)
    }

    @Test
    fun missingPowerManagerIsACheckFailure() {
        val base = ApplicationProvider.getApplicationContext<Application>()
        val context = object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.POWER_SERVICE) null else super.getSystemService(name)
        }

        val snapshot = PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot()

        assertEquals(
            CollectionPermissionAccess.CHECK_FAILED,
            snapshot.accessOf(CollectionPermissionKind.BATTERY_OPTIMIZATION),
        )
    }

    @Test
    fun notificationMasterSwitchOffMarksGrantedPermissionAsRestricted() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(notificationManager).setNotificationsEnabled(false)

        val snapshot = PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot()

        assertTrue("runtime permission itself is still granted", snapshot.notificationGranted)
        assertEquals(
            CollectionPermissionAccess.RESTRICTED,
            snapshot.accessOf(CollectionPermissionKind.NOTIFICATION),
        )
        assertEquals("系统通知已关闭", snapshot.restrictedPermissions[CollectionPermissionKind.NOTIFICATION])
        assertTrue(
            snapshot.blockingCollectionPermissions()
                .any { it.kind == CollectionPermissionKind.NOTIFICATION }
        )
    }

    @Test
    fun notificationStateReadFailureIsARequiredPermissionCheckFailure() {
        val base = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(base).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val context = object : ContextWrapper(base) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
        }

        val snapshot = PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot()

        assertEquals(
            CollectionPermissionAccess.CHECK_FAILED,
            snapshot.accessOf(CollectionPermissionKind.NOTIFICATION),
        )
        assertTrue(CollectionPermissionKind.NOTIFICATION in snapshot.failedPermissionChecks)
        assertTrue(
            snapshot.blockingCollectionPermissions()
                .any { it.kind == CollectionPermissionKind.NOTIFICATION }
        )
    }

    @Test
    fun preciseLocationIsRestrictedWhenOnlyCoarseIsGranted() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val repo = PermissionStatusRepository(context, UsageAccessChecker(context))

        val snapshot = repo.snapshot()

        assertFalse(snapshot.preciseLocationGranted)
        assertTrue(CollectionPermissionKind.PRECISE_LOCATION in snapshot.restrictedPermissions)
        assertTrue(
            snapshot.collectionPermissions()
                .single { it.kind == CollectionPermissionKind.PRECISE_LOCATION }
                .statusText
                .contains("仅允许大致位置")
        )
        assertTrue(CollectionPermissionKind.PRECISE_LOCATION in snapshot.unreadyKinds())
    }

    @Test
    fun permissionCheckFailuresAreReportedWithoutCrashing() {
        val base = ApplicationProvider.getApplicationContext<Application>()
        val context = object : ContextWrapper(base) {
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
                if (permission == Manifest.permission.ACCESS_FINE_LOCATION) {
                    throw SecurityException("permission check restricted")
                }
                return super.checkPermission(permission, pid, uid)
            }

            override fun checkSelfPermission(permission: String): Int {
                if (permission == Manifest.permission.ACCESS_FINE_LOCATION) {
                    throw SecurityException("permission check restricted")
                }
                return super.checkSelfPermission(permission)
            }
        }
        val repo = PermissionStatusRepository(context, UsageAccessChecker(context))

        val snapshot = repo.snapshot()

        assertTrue(CollectionPermissionKind.PRECISE_LOCATION in snapshot.failedPermissionChecks)
        assertTrue(
            snapshot.collectionPermissions()
                .single { it.kind == CollectionPermissionKind.PRECISE_LOCATION }
                .access == CollectionPermissionAccess.CHECK_FAILED
        )
    }

    @Test
    fun snapshotRefreshesAfterPermissionGrant() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val repo = PermissionStatusRepository(context, UsageAccessChecker(context))
        assertFalse(repo.snapshot().preciseLocationGranted)

        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)

        assertTrue(repo.snapshot().preciseLocationGranted)
    }

    @Test
    fun snapshotIncludesTheIndependentRecordingGateState() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        shadowOf(notificationManager).setNotificationsEnabled(false)
        notificationManager.createNotificationChannel(
            android.app.NotificationChannel(
                "pim_recording_v1",
                "录音状态",
                NotificationManager.IMPORTANCE_NONE,
            )
        )

        val recording = requireNotNull(PermissionStatusRepository(context, UsageAccessChecker(context)).snapshot().recordingPermissions)

        assertTrue(recording.microphoneGranted)
        assertFalse(recording.notificationPermissionGranted)
        assertFalse(recording.notificationsEnabled)
        assertFalse(recording.channelEnabled)
        assertFalse(recording.canStart)
    }

    private fun com.pim.app.status.PermissionStatusSnapshot.unreadyKinds(): Set<CollectionPermissionKind> =
        collectionPermissions()
            .filter { it.access != CollectionPermissionAccess.GRANTED }
            .map { it.kind }
            .toSet()
}
