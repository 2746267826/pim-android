package com.pim.app

import android.app.Application
import androidx.work.Configuration
import com.pim.app.di.PimWorkerFactory
import com.pim.app.forensics.StartupForensics
import com.pim.app.location.liveupdate.LocationLiveUpdatePublisher
import com.pim.app.recovery.RunningStateRestorer
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class PimApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: PimWorkerFactory

    @Inject
    lateinit var runningStateRestorer: RunningStateRestorer

    @Inject
    lateinit var liveUpdatePublisher: LocationLiveUpdatePublisher

    @Inject
    lateinit var startupForensics: StartupForensics

    @Inject
    lateinit var crashForensics: com.pim.app.forensics.CrashForensics

    @Inject
    lateinit var usageTerminalLifecycle: com.pim.app.mobile.diagnostics.UsageTerminalLifecycleRepository

    @Inject
    lateinit var keepAliveCoordinator: com.pim.app.keepalive.KeepAliveCoordinator

    @Inject
    lateinit var eventMuteExecutor: com.pim.app.mute.EventMuteExecutor

    @Inject
    lateinit var logs: com.pim.app.mobile.logs.StructuredLogRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        // FCM can start this process directly from a service delivery while no Activity exists.
        // Empty build configuration is a supported state and leaves push explicitly unavailable.
        com.pim.app.notifications.NotificationFirebaseBootstrap.ensureInitialized(this)
        com.pim.app.ui.theme.AppearancePreference.applyAtStartup(this)
        try {
            crashForensics.install()
        } catch (ex: Exception) {
            android.util.Log.e(
                "PimCrashForensics",
                "安装崩溃堆栈捕获失败，继续使用系统默认处理器。",
                ex
            )
        }
        liveUpdatePublisher.cancelStaleNotification()
        liveUpdatePublisher.start(scope)
        // 启动取证（REQ-1 ~ REQ-4）：读退出原因、判强停/重启、写存活心跳。
        // 独立于采集恢复，任一步失败都不阻断采集与同步（AC-1.4 / AC-3.3）。
        scope.launch {
            // AC-28.1：启动取证失败必须有可见出口，不能被 runCatching 静默吞掉。
            //
            // 取证结论（含是否被强停）要交给保活对账使用：强停是 AC-21.1 的四类红点原因之一，
            // 且强停会清空闹钟（平台依据 §4）。因此这里把 verdict 传下去，而不是各自判断一遍。
            var forceStopped = false
            try {
                val result = startupForensics.recordOnStartup()
                forceStopped = result.verdict ==
                    com.pim.app.forensics.ForceStopVerdict.ForceStop
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.error("forensics", "启动取证失败：${ex.message ?: ex::class.java.simpleName}", ex)
            }

            // REQ-15 / REQ-21 / AC-15.4 / AC-22.3：启动时对账保活闹钟。
            try {
                val outcome = keepAliveCoordinator.reconcile("app-start", forceStopped = forceStopped)
                logs.info("keepalive", "启动时保活对账：$outcome")
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.error("keepalive", "启动时保活对账失败：${ex.message ?: ex::class.java.simpleName}", ex)
            }

            // Issue #25：应用冷启动同样离线对账静音会话（只按真实 end 判定），
            // 覆盖「打开 App 而不是等开机广播」的路径；失败只记录，不阻断启动。
            try {
                eventMuteExecutor.reconcileExpiredSession()
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.error(
                    "eventmute",
                    "启动时对账静音会话失败：${ex.message ?: ex::class.java.simpleName}",
                    ex
                )
            }

            // #59：死信只做有界归档回收，不能抢在启动取证/强停判定之前。
            try {
                usageTerminalLifecycle.refreshAndReclaim()
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logs.warn(
                    "diagnostics-lifecycle",
                    "启动时清理 usage 死信失败：${ex.message ?: ex::class.java.simpleName}"
                )
            }
        }
        scope.launch {
            runningStateRestorer.ensureRunningState()
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}
