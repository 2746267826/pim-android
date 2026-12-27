package com.pim.app.recording

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class RecordingBoundaryTest {
    @Test fun serviceIsPrivateMicrophoneOnlyAndDoesNotReplaceLocationService() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS)
        val services = info.services.orEmpty()
        val permissions = info.requestedPermissions.orEmpty()
        val microphone = services.single { it.name == RecordingService::class.java.name }
        assertFalse(microphone.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, microphone.foregroundServiceType)
        assertTrue(services.any { it.name.endsWith("ForegroundLocationService") })
        assertTrue(permissions.contains(Manifest.permission.RECORD_AUDIO))
        assertTrue(permissions.contains(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE))
        assertFalse(permissions.contains(Manifest.permission.SYSTEM_ALERT_WINDOW))
    }

    @Test fun permissionDenialDoesNotLaunchAnyRecordingService() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        shadowOf(activity.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(RecordingProblem.Permission, RecordingController.start(activity))
        assertNull(shadowOf(activity.application).nextStartedService)
    }

    @Test fun globalNotificationSwitchBlocksRecordingService() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = activity.application
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(false)

        assertEquals(RecordingProblem.Notifications, RecordingController.start(activity))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun notificationPermissionDenialBlocksRecordingService() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = activity.application
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        assertEquals(RecordingProblem.Notifications, RecordingController.start(activity))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun manualContinueUsesTheSameRecordingGateWithoutLaunchingANewRecording() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = activity.application
        val id = "00000000-0000-4000-8000-000000000001"
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)

        assertEquals(RecordingProblem.Permission, RecordingController.continueInterrupted(activity, id))
        assertNull(shadowOf(app).nextStartedService)

        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        RecordingNotifications.createChannel(app)
        assertEquals(
            RecordingProblem.Storage,
            RecordingController.continueInterrupted(activity, id, availableBytes = RecordingStoragePolicy.MIN_CONTINUE_BYTES - 1),
        )
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun globalNotificationSwitchBlocksContinuationBeforeLaunchingTheService() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = activity.application
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        RecordingNotifications.createChannel(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(false)

        assertEquals(
            RecordingProblem.Notifications,
            RecordingController.continueInterrupted(activity, "00000000-0000-4000-8000-000000000002"),
        )
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun notificationPermissionDenialBlocksContinuationBeforeLaunchingTheService() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = activity.application
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RecordingNotifications.createChannel(app)

        assertEquals(
            RecordingProblem.Notifications,
            RecordingController.continueInterrupted(activity, "00000000-0000-4000-8000-000000000003"),
        )
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun disabledRecordingChannelBlocksContinuationBeforeLaunchingTheService() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = activity.application
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        RecordingNotifications.createChannel(app)
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            android.app.NotificationChannel(
                RecordingNotifications.CHANNEL,
                "录音状态",
                NotificationManager.IMPORTANCE_NONE,
            )
        )

        assertEquals(
            RecordingProblem.NotificationChannel,
            RecordingController.continueInterrupted(activity, "00000000-0000-4000-8000-000000000004"),
        )
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun disabledRecordingChannelBlocksRecordingService() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = activity.application
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        RecordingNotifications.createChannel(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                RecordingNotifications.CHANNEL,
                "录音状态",
                NotificationManager.IMPORTANCE_NONE,
            )
        )

        val permissions = RecordingPermissionsInspector.inspect(app)
        assertFalse(permissions.channelEnabled)
        assertEquals(RecordingProblem.NotificationChannel, RecordingController.start(activity))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun onResumeStyleInspectionReadsCurrentNotificationState() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        RecordingNotifications.createChannel(app)
        val manager = app.getSystemService(NotificationManager::class.java)

        assertTrue(RecordingPermissionsInspector.inspect(app).canStart)
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(RecordingPermissionsInspector.inspect(app).canStart)
        shadowOf(manager).setNotificationsEnabled(true)
        assertTrue(RecordingPermissionsInspector.inspect(app).canStart)
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                RecordingNotifications.CHANNEL,
                "录音状态",
                NotificationManager.IMPORTANCE_NONE,
            )
        )
        assertFalse(RecordingPermissionsInspector.inspect(app).canStart)
    }

    @Test
    @Config(sdk = [32])
    fun preAndroid13DoesNotReportAMissingRuntimeNotificationPermission() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RecordingNotifications.createChannel(app)

        val permissions = RecordingPermissionsInspector.inspect(app)

        assertFalse(permissions.notificationPermissionRequired)
        assertTrue(permissions.notificationPermissionGranted)
        assertTrue(permissions.canStart)
        assertEquals(
            emptyList<String>(),
            permissions.runtimePermissionsToRequest(32).toList(),
        )
    }

    @Test fun missingPrerequisitesAreNamedInUserFacingOrder() {
        val permissions = RecordingPermissions(
            microphoneGranted = false,
            notificationPermissionGranted = false,
            channelEnabled = false,
        )

        assertEquals(listOf("麦克风权限", "通知权限", "录音状态通知渠道"), permissions.missingLabels)
        assertFalse(permissions.canStart)
        assertTrue(permissions.canRequest)
    }

    @Test fun everyIndependentNotificationConditionIsNamedWhenSeveralAreMissing() {
        val permissions = RecordingPermissions(
            microphoneGranted = false,
            notificationPermissionGranted = false,
            notificationsEnabled = false,
            channelEnabled = false,
        )

        assertEquals(
            listOf("麦克风权限", "通知权限", "系统通知总开关", "录音状态通知渠道"),
            permissions.missingLabels,
        )
        assertTrue(permissions.message.contains("系统通知总开关"))
    }

    @Test fun notificationContainsTruthfulPauseStateAndNoSessionIdentityInVisibleText() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        RecordingNotifications.createChannel(app)
        val session = RecordingSession("private-session-identity", 1, phase = RecordingPhase.Paused,
            chunks = listOf(RecordingChunk(1, 1, 16_000)))
        val notification = RecordingNotifications.build(app, RecordingState(session))
        assertEquals("录音已暂停", notification.extras.getString("android.title"))
        val text = notification.extras.getString("android.text")!!
        assertTrue(text.contains("00:00:01"))
        assertFalse(text.contains(session.id))
        assertEquals("继续", notification.actions[0].title)
        assertEquals("结束录音", notification.actions[1].title)
        assertEquals("录音已暂停", notification.publicVersion.extras.getString("android.title"))
        val channel = app.getSystemService(NotificationManager::class.java).getNotificationChannel("pim_recording_v1")
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
    }

    @Test fun lockScreenPublicVersionShowsDurationAndSegmentWithoutNoteIdentity() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        RecordingNotifications.createChannel(app)
        val session = RecordingSession(
            "private-session-identity", 1, currentSegment = 2,
            chunks = listOf(RecordingChunk(1, 1, 16_000 * 60), RecordingChunk(2, 1, 16_000 * 30)),
            noteId = "private-note-secret"
        )
        val public = RecordingNotifications.build(app, RecordingState(session)).publicVersion!!
        assertEquals("正在录音", public.extras.getString("android.title"))
        assertEquals("00:01:30 · 内部第 2 段", public.extras.getString("android.text"))
        assertFalse(public.extras.toString().contains(session.id))
        assertFalse(public.extras.toString().contains("private-note-secret"))
        assertTrue(public.actions.orEmpty().isEmpty())
    }

    @Test fun automaticRecoveryNoticeDoesNotExposeNoteOrSessionIdentity() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        RecordingNotifications.createChannel(app)
        val session = RecordingSession(
            "private-session-identity", 1, currentSegment = 2,
            chunks = listOf(RecordingChunk(1, 1, 16_000), RecordingChunk(2, 1, 16_000)),
            noteId = "private-note-secret",
        )
        val notification = RecordingNotifications.build(app, RecordingState(session), resumed = true)
        assertEquals("已自动续接", notification.extras.getString("android.title"))
        assertFalse(notification.extras.toString().contains(session.id))
        assertFalse(notification.extras.toString().contains("private-note-secret"))
        val public = notification.publicVersion!!
        assertEquals("已自动续接", public.extras.getString("android.title"))
        assertTrue(public.extras.getString("android.text")!!.contains("第 2 段"))
        assertFalse(public.extras.toString().contains(session.id))
        assertFalse(public.extras.toString().contains("private-note-secret"))

        val persisted = RecordingNotifications.build(app, RecordingState(session, autoResumed = true))
        assertEquals("已自动续接", persisted.extras.getString("android.title"))
        assertEquals("已自动续接", persisted.publicVersion!!.extras.getString("android.title"))
    }

    @Test fun durationDoesNotWrapAfterOneDayOrBecomeNegative() {
        assertEquals("25:00:00", recordingDuration(25 * 60 * 60 * 1000L))
        assertEquals("00:00:00", recordingDuration(-1))
    }

    @Test fun interruptedNotificationOffersContinueBoundToTheSameSessionWithoutExposingIdentity() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        RecordingNotifications.createChannel(app)
        val session = RecordingSession(
            "private-session-identity", 1,
            phase = RecordingPhase.Interrupted, currentSegment = 2,
            chunks = listOf(RecordingChunk(1, 1, 16_000), RecordingChunk(2, 1, 8_000)),
            problem = RecordingProblem.Input,
            noteId = "private-note-secret",
        )
        val notification = RecordingNotifications.build(
            app,
            RecordingState(session, problem = RecordingProblem.Input),
            interrupted = true,
        )

        assertEquals("录音已中断", notification.extras.getString("android.title"))
        assertTrue(notification.extras.getString("android.text")!!.contains("可继续本次录音"))
        val action = notification.actions.single()
        assertEquals("继续本次录音", action.title)
        val intent = shadowOf(action.actionIntent).savedIntent
        assertEquals(RecordingController.CONTINUE, intent.action)
        assertEquals(session.id, intent.getStringExtra(RecordingController.SESSION))
        assertEquals(session.noteId, intent.getStringExtra(RecordingController.NOTE))
        assertTrue((notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        assertFalse(notification.extras.toString().contains(session.id))
        assertFalse(notification.extras.toString().contains("private-note-secret"))
        val public = notification.publicVersion!!
        assertEquals("录音已中断", public.extras.getString("android.title"))
        assertTrue(public.extras.getString("android.text")!!.contains("第 2 段"))
        assertFalse(public.extras.toString().contains(session.id))
        assertFalse(public.extras.toString().contains("private-note-secret"))
    }

    @Test fun interruptedSessionIsRecognizedWithoutTheCallerFlagAndNeverLooksPausable() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val session = RecordingSession(
            "private-session-identity", 1,
            phase = RecordingPhase.Interrupted,
            chunks = listOf(RecordingChunk(1, 1, 16_000)),
            problem = RecordingProblem.Input,
        )

        val notification = RecordingNotifications.build(app, RecordingState(session, problem = RecordingProblem.Input))

        assertEquals("录音已中断", notification.extras.getString("android.title"))
        assertEquals("继续本次录音", notification.actions.single().title)
        assertTrue((notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        assertFalse(notification.extras.getString("android.title")!!.contains("暂停"))
    }

    @Test fun damagedInterruptedRecordingHasNoUnsafeContinuePauseOrFinishAction() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val session = RecordingSession(
            "private-session-identity", 1,
            phase = RecordingPhase.Interrupted,
            chunks = listOf(RecordingChunk(1, 1, 16_000)),
            problem = RecordingProblem.Damaged,
        )

        val notification = RecordingNotifications.build(app, RecordingState(session, problem = RecordingProblem.Damaged))

        assertEquals("录音无法继续", notification.extras.getString("android.title"))
        assertTrue(notification.actions.orEmpty().isEmpty())
        assertEquals("录音无法继续", notification.publicVersion!!.extras.getString("android.title"))
        assertTrue(notification.extras.getString("android.text")!!.contains("原始文件已保留"))
        assertFalse(notification.extras.getString("android.title")!!.contains("已暂停"))
    }

    @Test fun activeNotificationMenuCoversResumePauseAndFinishAndPublicVersionHasNoActions() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recording = RecordingSession("private-session-identity", 1, chunks = listOf(RecordingChunk(1, 1, 16_000)))
        val paused = recording.copy(phase = RecordingPhase.Paused)

        val recordingNotification = RecordingNotifications.build(app, RecordingState(recording))
        assertEquals(listOf("暂停", "结束录音"), recordingNotification.actions.map { it.title.toString() })
        val pausedNotification = RecordingNotifications.build(app, RecordingState(paused))
        assertEquals(listOf("继续", "结束录音"), pausedNotification.actions.map { it.title.toString() })
        assertTrue(recordingNotification.publicVersion!!.actions.orEmpty().isEmpty())
        assertTrue(pausedNotification.publicVersion!!.actions.orEmpty().isEmpty())
    }

    @Test fun promotedBuildRuntimeAndLinkageFailuresFallBackToTheStandardNotification() {
        assertEquals("fallback", RecordingNotifications.promotedOrFallback<String>(
            promoted = { throw IllegalStateException("promoted runtime failure") },
            fallback = { "fallback" },
        ))
        assertEquals("fallback", RecordingNotifications.promotedOrFallback<String>(
            promoted = { throw NoSuchMethodError("missing promoted API") },
            fallback = { "fallback" },
        ))
    }

    @Test fun oldInterruptedNotificationCannotRetargetItsContinueAction() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val first = RecordingSession("first-interrupted-session", 1, phase = RecordingPhase.Interrupted, problem = RecordingProblem.Input)
        val oldContinue = RecordingNotifications.build(app, RecordingState(first), interrupted = true).actions.single().actionIntent
        val second = RecordingSession("second-interrupted-session", 2, phase = RecordingPhase.Interrupted, problem = RecordingProblem.Input)

        RecordingNotifications.build(app, RecordingState(second), interrupted = true)

        assertEquals(first.id, shadowOf(oldContinue).savedIntent.getStringExtra(RecordingController.SESSION))
    }

    @Test fun newNotificationCannotRetargetPreviouslyIssuedPendingIntentToNewSession() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        RecordingNotifications.createChannel(app)
        val first = RecordingNotifications.build(app, RecordingState(RecordingSession("first-session", 1)))
        val oldStop = first.actions.last().actionIntent
        RecordingNotifications.build(app, RecordingState(RecordingSession("second-session", 2)))
        assertEquals("first-session", shadowOf(oldStop).savedIntent.getStringExtra(RecordingController.SESSION))
    }
}
