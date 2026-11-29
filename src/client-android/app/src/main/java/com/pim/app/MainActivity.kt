package com.pim.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.mobile.sync.MobileSyncScheduler
import com.pim.app.notes.ExternalNoteCreationStore
import com.pim.app.notes.QuickNoteEntry
import com.pim.app.recovery.ForegroundRecoveryObserver
import com.pim.app.recovery.RunningStateRestorer
import com.pim.app.ui.root.PimDestination
import com.pim.app.ui.root.PimRootScreen
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.AppearancePreference
import com.pim.app.ui.settings.SettingsViewModel
import com.pim.app.update.hasAvailableUpdate
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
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
    lateinit var quickNoteEntries: ExternalNoteCreationStore

    @Inject
    lateinit var tokenManager: TokenManager

    @Inject
    lateinit var serverSettings: ServerSettingsStore

    @Inject
    lateinit var appearancePreference: AppearancePreference

    private val activeDestination = mutableStateOf(PimDestination.Today)
    private val appearanceSaveError = mutableStateOf<String?>(null)
    private val settingsViewModel: SettingsViewModel by viewModels()
    private var resumingQuickNote = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeDestination.value = resolveDestination(intent)
        setContent {
            DisposableEffect(appearancePreference) {
                appearancePreference.setSaveErrorHandler {
                    appearanceSaveError.value =
                        "外观偏好无法写入本机设置。当前显示已保留，请重试。"
                }
                onDispose { appearancePreference.setSaveErrorHandler(null) }
            }
            val appearance by appearancePreference.mode.collectAsStateWithLifecycle()
            val settings by settingsViewModel.state.collectAsStateWithLifecycle()
            PimRootScreen(
                initialDestination = activeDestination.value,
                onSessionAvailable = ::resumePendingQuickNoteIfPossible,
                appearance = appearance,
                appearanceSaveError = appearanceSaveError.value,
                onAppearanceChange = { mode: AppearanceMode ->
                    if (appearancePreference.select(mode)) appearanceSaveError.value = null
                },
                updateAvailableVersion = settings.update.latestVersion
                    ?.takeIf { settings.update.hasAvailableUpdate() },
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
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        activeDestination.value = resolveDestination(intent)
    }

    override fun onResume() {
        super.onResume()
        resumePendingQuickNoteIfPossible()
        settingsViewModel.checkUpdateIfDueAsync()
    }

    private fun resolveDestination(intent: Intent?): PimDestination {
        return when (intent?.getStringExtra(ForegroundLocationController.EXTRA_OPEN_DESTINATION)) {
            "location" -> PimDestination.Location
            "status" -> PimDestination.Status
            "settings" -> PimDestination.Settings
            else -> PimDestination.Today
        }
    }

    /**
     * A system entry can fire before the user has configured/logged in. The request token is
     * kept locally and resumes through the same QuickNoteEntryActivity after login, so the
     * result is still one note identity rather than a second or orphaned blank note.
     */
    private fun resumePendingQuickNoteIfPossible() {
        if (resumingQuickNote) return
        val token = quickNoteEntries.pendingLoginToken() ?: return
        val baseUrl = serverSettings.getBaseUrl()
        if (baseUrl.isBlank() || tokenManager.getAccessTokenForServer(baseUrl).isNullOrBlank()) return
        resumingQuickNote = true
        try {
            startActivity(QuickNoteEntry.intent(this, token))
        } finally {
            resumingQuickNote = false
        }
    }

    companion object {
        fun intentForPendingQuickNote(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(ForegroundLocationController.EXTRA_OPEN_DESTINATION, "settings")
    }
}
