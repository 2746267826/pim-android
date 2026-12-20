package com.pim.app.ui.tracks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pim.app.ui.shell.PimWebViewScreen
import com.pim.app.ui.today.TodayViewModel

@Composable
fun TracksScreen(
    modifier: Modifier = Modifier,
    onOpenSettings: () -> Unit = {},
    savedUrl: String? = null,
    onUrlChanged: ((String) -> Unit)? = null,
    viewModel: TodayViewModel = hiltViewModel(),
    historyViewModel: LocationHistoryViewModel = hiltViewModel(),
    usageHistoryViewModel: MobileUsageHistoryViewModel = hiltViewModel(),
) {
    val usageHistoryState by usageHistoryViewModel.state.collectAsStateWithLifecycle()
    val todayState by viewModel.state.collectAsStateWithLifecycle()
    val refreshVersion by viewModel.refreshVersion.collectAsStateWithLifecycle()
    var showLegacy by remember { mutableStateOf(false) }
    var showUsageHistory by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, historyViewModel, usageHistoryViewModel, showUsageHistory, showLegacy) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !showLegacy) {
                if (showUsageHistory) usageHistoryViewModel.refresh() else historyViewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (showLegacy) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { showLegacy = false }) {
                    Icon(Icons.Filled.ArrowBack, contentDescription = null)
                    Text("返回原生轨迹查询")
                }
                if (todayState.embedSupported == false) {
                    TextButton(onClick = onOpenSettings) { Text("打开设置") }
                }
            }
            if (todayState.embedSupported == false) {
                Text("此服务器不支持旧版轨迹页，请使用上方原生轨迹查询。", Modifier.padding(16.dp))
            } else {
                PimWebViewScreen(
                    route = "/embed/android/tracks",
                    serverUrl = viewModel.serverUrl,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    bridge = viewModel.bridge,
                    reloadKey = refreshVersion,
                    initialUrl = savedUrl,
                    onUrlChanged = onUrlChanged,
                    okHttpClient = viewModel.embedOkHttpClient,
                    authSessionStore = viewModel.embedSessionStore,
                    settingsStore = viewModel.embedSettingsStore,
                )
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    if (showUsageHistory) "手机使用历史" else "历史位置（只读）",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineSmall,
                )
                TextButton(
                    onClick = { showUsageHistory = !showUsageHistory },
                    modifier = Modifier.testTag("mobile-history-mode-toggle"),
                ) {
                    Text(if (showUsageHistory) "查看位置历史" else "查看手机使用")
                }
            }
            if (showUsageHistory) {
                MobileUsageHistoryContent(
                    modifier = Modifier.weight(1f),
                    state = usageHistoryState,
                    onStartDateChange = usageHistoryViewModel::setStartDate,
                    onEndDateChange = usageHistoryViewModel::setEndDate,
                    onDeviceChange = usageHistoryViewModel::setDevice,
                    onSearch = usageHistoryViewModel::refresh,
                    onLoadMore = usageHistoryViewModel::loadMore,
                    onRetryDevice = usageHistoryViewModel::retryDevice,
                )
                return@Column
            }
            val historyState by historyViewModel.state.collectAsStateWithLifecycle()
            LocationHistoryContent(
                state = historyState,
                onStartDateChange = historyViewModel::setStartDate,
                onEndDateChange = historyViewModel::setEndDate,
                onDeviceChange = historyViewModel::setDevice,
                onSearch = historyViewModel::refresh,
                onOpenSegment = historyViewModel::openSegment,
                onLoadMore = historyViewModel::loadNextPointsPage,
                onOpenLegacy = { showLegacy = true },
                modifier = Modifier.weight(1f),
            )
        }
    }
}
