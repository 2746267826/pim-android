package com.pim.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.BuildConfig
import com.pim.app.ui.components.PimSection
import timber.log.Timber

/**
 * WO-L12-DEVICE-UPDATE「应用维护」页（本切片：手动检查更新）。
 *
 * 入口：设置页「应用维护」行（与外观同款二级页面模式，按 L08 列表组织）。
 * 本页只做检查与结果展示：发现新版后提供既有浏览器下载入口（`ACTION_VIEW` 打开
 * 服务端给出的 URL）。应用内下载/校验/安装交接与录音门控不在本切片内
 * （见 [UpdateCoordinator] 说明），页面据此不展示安装包大小、摘要等尚未上游的字段。
 *
 * 状态严格区分（L12 成组异常要求）：
 * - 检查中：按钮禁用并显示进度，保留当前版本与上次可信结果；
 * - 已是最新版 / 发现新版 / 暂未获取到适用版本：三者互斥展示，文案不混淆；
 * - 检查失败：保留上次可信结果（版本号、下载入口、上次可信时间）并单列本次原因。
 */
@Composable
fun AppMaintenanceContent(
    state: UpdateUiState,
    appVersion: String,
    onCheckUpdate: () -> Unit,
    onBack: () -> Unit,
    onOpenDownloadUrl: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    displayVersion: String? = null,
    onCopyVersion: (() -> Unit)? = null,
    onResetDefaults: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("maintenance-root"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("maintenance-back")) {
            Text("返回设置")
        }
        Text(
            text = "应用维护",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.testTag("settings-detail-title"),
        )

        PimSection("版本") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "当前版本：" + appVersion,
                    modifier = Modifier.weight(1f).testTag("maintenance-current-version"),
                )
                if (onCopyVersion != null) {
                    IconButton(onClick = onCopyVersion, modifier = Modifier.testTag("maintenance-copy-version")) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "复制版本信息")
                    }
                }
            }
            displayVersion?.let { Text("PIM " + it + " (" + appVersion + ")") }
            state.latestVersion?.let {
                Text(
                    text = "最新版本：$it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("maintenance-latest-version"),
                )
            }
            state.lastTrustedCheckedAt?.let {
                Text(
                    text = "上次可信检查时间：$it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("maintenance-checked-at"),
                )
            }
        }

        if (onResetDefaults != null) {
            PimSection("恢复默认设置") {
                Text("恢复采集、网络和日志的默认设置，服务器地址和登录状态将保留。")
                OutlinedButton(
                    onClick = onResetDefaults,
                    modifier = Modifier.fillMaxWidth().testTag("maintenance-reset-defaults"),
                ) {
                    Icon(Icons.Default.Restore, contentDescription = null)
                    Text("恢复默认设置")
                }
            }
        }

        PimSection("检查更新") {
            OutlinedButton(
                onClick = onCheckUpdate,
                enabled = !state.checking,
                modifier = Modifier.fillMaxWidth().testTag("maintenance-check-update"),
            ) {
                if (state.checking) {
                    CircularProgressIndicator(modifier = Modifier.testTag("maintenance-checking"))
                    Text("检查中…")
                } else {
                    Text("检查更新")
                }
            }
            // 检查中保留上次状态文案；只有终态才显示对应结论，避免「检查中」与「已是最新」叠加误导。
            if (!state.checking) {
                when (state.status) {
                    UpdateStatus.UpToDate -> Text(
                        text = "已是最新版本",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("maintenance-status-up-to-date"),
                    )
                    UpdateStatus.UpdateAvailable -> Text(
                        text = "发现新版 v${state.latestVersion}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("maintenance-status-update-available"),
                    )
                    UpdateStatus.NoApplicableRelease -> Text(
                        text = "暂未获取到适用版本，请稍后重试。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.testTag("maintenance-status-no-applicable"),
                    )
                    UpdateStatus.Failed -> Text(
                        text = "本次检查失败${state.error?.let { "：$it" } ?: ""}" +
                            (state.lastTrustedCheckedAt?.let { "。上次可信结果时间：$it" } ?: "。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("maintenance-status-failed"),
                    )
                    UpdateStatus.NotChecked, UpdateStatus.Checking -> Unit
                }
            }
            state.error?.takeIf { state.status != UpdateStatus.Failed }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("maintenance-error"),
                )
            }
        }

        if (state.hasUpdate) {
            PimSection("下载更新") {
                Text("将打开服务端给出的发布页面完成下载。")
                Button(
                    onClick = { state.updateUrl?.takeIf { it.isNotBlank() }?.let(onOpenDownloadUrl) },
                    enabled = !state.updateUrl.isNullOrBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("maintenance-open-download"),
                ) {
                    Text("去下载")
                }
                if (state.updateUrl.isNullOrBlank()) {
                    Text(
                        text = "暂未获取到适用下载地址。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("maintenance-download-missing"),
                    )
                }
            }
        }
    }
}

/** 无参入口：用当前 [SettingsViewModel] 的检查状态渲染维护页，下载动作走系统浏览器。 */
@Composable
fun AppMaintenanceScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onResetDefaults: (() -> Unit)? = null,
) {
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val settingsState by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var downloadError by remember { mutableStateOf<String?>(null) }
    Column(modifier = modifier.fillMaxSize()) {
        AppMaintenanceContent(
            state = updateState,
            appVersion = settingsState.appVersion,
            onCheckUpdate = viewModel::checkUpdateAsync,
            onBack = onBack,
            displayVersion = BuildConfig.DISPLAY_VERSION,
            onResetDefaults = onResetDefaults,
            onCopyVersion = {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText(
                        "PIM version",
                        "PIM " + BuildConfig.DISPLAY_VERSION + " / " + settingsState.appVersion + " sha=" + settingsState.gitSha,
                    )
                )
            },
            onOpenDownloadUrl = { url ->
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
                    )
                    downloadError = null
                } catch (e: Exception) {
                    Timber.w(e, "open update download url failed")
                    downloadError = "打开下载链接失败，请重试。"
                }
            },
        )
        downloadError?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp).testTag("maintenance-download-error"),
            )
        }
    }
}
