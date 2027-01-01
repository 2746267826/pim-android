package com.pim.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.notifications.NotificationPushManager
import com.pim.app.notifications.NotificationSubscriptionSyncWorker
import com.pim.app.notes.NativeNotesActivity
import com.pim.app.mobile.sync.MobileSyncScheduler
import com.pim.app.recovery.ForegroundRecoveryObserver
import com.pim.app.recovery.RunningStateRestorer
import com.pim.app.ui.root.PimDestination
import com.pim.app.ui.root.PimRootScreen
import com.pim.app.notifications.NotificationNavigationTarget
import com.pim.app.notifications.NotificationNavigationTargetResolver
import com.pim.app.notifications.NotificationOpenTokenStore
import com.pim.app.ui.theme.AppearancePreference
import com.pim.core.auth.TokenManager
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject
    lateinit var mobileSyncScheduler: MobileSyncScheduler

    @Inject
    lateinit var runningStateRestorer: RunningStateRestorer

    @Inject
    lateinit var appearancePreference: AppearancePreference

    @Inject
    lateinit var notificationPushManager: NotificationPushManager

    @Inject
    lateinit var tokenManager: TokenManager

    @Inject
    lateinit var notificationOpenTokenStore: NotificationOpenTokenStore

    private val activeDestination = mutableStateOf(PimDestination.Today)
    private val activeNotificationId = mutableStateOf<String?>(null)
    private val activeNotificationOpenToken = mutableStateOf<String?>(null)
    private val notificationOpenAttempt = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val notificationOpen = resolveNotificationOpenToken(intent)
        activeDestination.value = if (notificationOpen == null) resolveDestination(intent) else PimDestination.Settings
        activeNotificationId.value = notificationOpen?.notificationId
        activeNotificationOpenToken.value = notificationOpen?.token
        setContent {
            val appearance by appearancePreference.mode.collectAsStateWithLifecycle()
            val appearanceSaveError by appearancePreference.saveError.collectAsStateWithLifecycle()
            PimRootScreen(
                initialDestination = activeDestination.value,
                appearance = appearance,
                appearanceSaveError = appearanceSaveError,
                onAppearanceChange = { mode -> appearancePreference.select(mode) },
                skipAccountGate = BuildConfig.DEBUG &&
                    intent.getBooleanExtra(EXTRA_SKIP_ACCOUNT_GATE_FOR_TESTS, false),
                initialNotificationId = activeNotificationId.value,
                initialNotificationOpenToken = activeNotificationOpenToken.value,
                initialNotificationOpenAttempt = notificationOpenAttempt.value,
                onOpenNotification = { notification ->
                    when (val target = NotificationNavigationTargetResolver.resolve(notification)) {
                        is NotificationNavigationTarget.Note -> startActivity(
                            NativeNotesActivity.intent(
                                context = this,
                                id = target.noteId,
                                fromLibrary = true,
                                initialAsr = target.initialAsr,
                                initialAsrTaskId = target.initialAsrTaskId
                            )
                        )
                        NotificationNavigationTarget.UploadHistory -> startActivity(
                            NativeNotesActivity.intent(this, openUploadHistory = true)
                        )
                        NotificationNavigationTarget.Schedule -> activeDestination.value = PimDestination.Schedule
                        NotificationNavigationTarget.NotificationCenter -> Unit
                    }
                    activeNotificationId.value = null
                    activeNotificationOpenToken.value = null
                    val clearedIntent = Intent(this@MainActivity.intent).apply {
                        removeExtra(EXTRA_NOTIFICATION_OPEN_TOKEN)
                    }
                    setIntent(clearedIntent)
                },
            )
        }
        lifecycle.addObserver(
            ForegroundRecoveryObserver(
                scope = lifecycleScope,
                enqueueImmediateSync = { mobileSyncScheduler.enqueueNow() },
                reportSyncFailure = { Timber.e(it, "前台即时同步调度失败") },
                recover = { runningStateRestorer.ensureRunningState() }
            )
        )
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                tokenManager.sessionIdentityChanges.collect {
                    if (tokenManager.snapshot().tokens == null) {
                        notificationPushManager.cancelAllLocalNotifications()
                    } else {
                        NotificationSubscriptionSyncWorker.enqueue(this@MainActivity)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent == null) return
        setIntent(intent)
        val notificationOpen = resolveNotificationOpenToken(intent)
        activeDestination.value = if (notificationOpen == null) resolveDestination(intent) else PimDestination.Settings
        activeNotificationId.value = notificationOpen?.notificationId
        activeNotificationOpenToken.value = notificationOpen?.token
        if (notificationOpen != null) notificationOpenAttempt.value += 1
    }

    override fun onStart() {
        super.onStart()
        NotificationSubscriptionSyncWorker.enqueue(this)
        lifecycleScope.launch {
            try {
                notificationPushManager.reconcileVisibleNotifications()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Timber.w(failure, "通知状态核对暂不可用")
            }
        }
    }

    private fun resolveDestination(intent: Intent?): PimDestination {
        return when (intent?.getStringExtra(ForegroundLocationController.EXTRA_OPEN_DESTINATION)) {
            "location" -> PimDestination.Location
            "status" -> PimDestination.Status
            else -> PimDestination.Today
        }
    }

    private fun resolveNotificationOpenToken(intent: Intent?): NotificationOpenLaunch? {
        val token = intent?.getStringExtra(EXTRA_NOTIFICATION_OPEN_TOKEN)
            ?.takeIf(String::isNotBlank)
            ?: return null
        val notificationId = notificationOpenTokenStore.resolve(token) ?: return null
        return NotificationOpenLaunch(notificationId, token)
    }

    private data class NotificationOpenLaunch(val notificationId: String, val token: String)

    companion object {
        const val EXTRA_SKIP_ACCOUNT_GATE_FOR_TESTS = "com.pim.app.test.SKIP_ACCOUNT_GATE"
        const val EXTRA_NOTIFICATION_OPEN_TOKEN = "com.pim.app.extra.NOTIFICATION_OPEN_TOKEN"
    }
}
