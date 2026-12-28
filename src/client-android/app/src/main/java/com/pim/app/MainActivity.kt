package com.pim.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.pim.app.location.service.ForegroundLocationController
import com.pim.app.mobile.sync.MobileSyncScheduler
import com.pim.app.recovery.ForegroundRecoveryObserver
import com.pim.app.recovery.RunningStateRestorer
import com.pim.app.ui.root.PimDestination
import com.pim.app.ui.root.PimRootScreen
import com.pim.app.ui.theme.AppearancePreference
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

    private val activeDestination = mutableStateOf(PimDestination.Today)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeDestination.value = resolveDestination(intent)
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

    private fun resolveDestination(intent: Intent?): PimDestination {
        return when (intent?.getStringExtra(ForegroundLocationController.EXTRA_OPEN_DESTINATION)) {
            "location" -> PimDestination.Location
            "status" -> PimDestination.Status
            else -> PimDestination.Today
        }
    }

    companion object {
        const val EXTRA_SKIP_ACCOUNT_GATE_FOR_TESTS = "com.pim.app.test.SKIP_ACCOUNT_GATE"
    }
}
