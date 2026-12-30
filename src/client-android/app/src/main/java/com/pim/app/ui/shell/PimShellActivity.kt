package com.pim.app.ui.shell

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.pim.app.recovery.ForegroundRecoveryObserver
import com.pim.app.recovery.RunningStateRestorer
import com.pim.app.notifications.NotificationPushManager
import com.pim.app.ui.permissions.PermissionCenterScreen
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.AppearancePreference
import com.pim.app.ui.theme.PimAppTheme
import com.pim.core.auth.AuthSessionStore
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.AndroidEntryPoint
import okhttp3.OkHttpClient
import javax.inject.Inject

@AndroidEntryPoint
class PimShellActivity : AppCompatActivity() {

    @Inject
    lateinit var runningStateRestorer: RunningStateRestorer

    @Inject
    lateinit var authSessionStore: AuthSessionStore

    @Inject
    lateinit var serverSettingsStore: ServerSettingsStore

    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var authRefreshCoordinator: AuthRefreshCoordinator

    @Inject
    lateinit var appearancePreference: AppearancePreference

    @Inject
    lateinit var notificationPushManager: NotificationPushManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val initialRoute = intent.getStringExtra(EXTRA_ROUTE) ?: "/today"
        val bridge = AndroidWebMessageBridge(
            serverSettingsStore = serverSettingsStore,
            scope = lifecycleScope,
            authSessionStore = authSessionStore,
            authRefreshCoordinator = authRefreshCoordinator,
            beforeLogout = {
                if (!notificationPushManager.revokeCurrentSubscription()) {
                    timber.log.Timber.i("Web 页面退出时服务端推送订阅撤销未确认")
                }
            },
        )
        setContent {
            val appearance by appearancePreference.mode.collectAsStateWithLifecycle()
            PimShellScreen(
                initialRoute = initialRoute,
                serverSettingsStore = serverSettingsStore,
                bridge = bridge,
                okHttpClient = okHttpClient,
                authSessionStore = authSessionStore,
                appearance = appearance,
            )
        }
        lifecycle.addObserver(
            ForegroundRecoveryObserver(
                scope = lifecycleScope,
                recover = { runningStateRestorer.ensureRunningState() }
            )
        )
    }

    companion object {
        const val EXTRA_ROUTE = "com.pim.app.extra.ROUTE"

        fun intentFor(context: Context, route: String): Intent {
            return Intent(context, PimShellActivity::class.java).putExtra(EXTRA_ROUTE, route)
        }
    }
}

@Composable
fun PimShellScreen(
    initialRoute: String = "/today",
    serverSettingsStore: ServerSettingsStore? = null,
    bridge: AndroidWebMessageBridge? = null,
    okHttpClient: OkHttpClient? = null,
    authSessionStore: AuthSessionStore? = null,
    appearance: AppearanceMode = AppearanceMode.FollowSystem,
) {
    var route by rememberSaveable { mutableStateOf(initialRoute) }
    var showPermissions by rememberSaveable { mutableStateOf(false) }
    val serverUrl = remember(serverSettingsStore) {
        serverSettingsStore?.getBaseUrl().orEmpty()
    }
    // 入口清单抽到 PimShellRoutes（可单测）：工单 03 D2.3 要保证「任务」始终指向
    // web 工作台的 /tasks —— 状态与计时由内嵌的 pim-web 承载，安卓侧没有原生任务界面。
    val routes = PimShellRoutes.all

    PimAppTheme(appearance = appearance) {
        Scaffold(
            topBar = {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        text = "PIM Android Companion",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "权限中心、collection quality、上传队列与嵌入 Web 工作台",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { showPermissions = true }) {
                        Text("权限中心")
                    }
                    routes.forEach { (label, targetRoute) ->
                        Button(onClick = {
                            route = targetRoute
                            showPermissions = false
                        }) {
                            Text(label)
                        }
                    }
                }

                if (showPermissions) {
                    PermissionCenterScreen(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        collectionQuality = "collection quality: good"
                    )
                } else {
                    PimWebViewScreen(
                        route = route,
                        serverUrl = serverUrl,
                        bridge = bridge,
                        okHttpClient = okHttpClient,
                        authSessionStore = authSessionStore,
                        settingsStore = serverSettingsStore,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(620.dp)
                            .weight(1f)
                    )
                }
            }
        }
    }
}
