package com.pim.app.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.ui.components.PimSection
import com.pim.core.contract.FileProviderDto
import com.pim.core.settings.PimServerEndpoints
import java.util.Locale

@Composable
internal fun DataSourcesSettingsPage(
    apiAddress: String,
    modifier: Modifier = Modifier,
) {
    val viewModel: DataSourcesViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var webOpenFailure by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedPlatform by rememberSaveable { mutableStateOf<String?>(null) }

    BackHandler(enabled = selectedPlatform != null) { selectedPlatform = null }

    LaunchedEffect(viewModel) {
        viewModel.refresh()
    }

    DataSourcesContent(
        state = state,
        onRefresh = viewModel::refresh,
        onOpenWebAuthorization = {
            webOpenFailure = openWebSettings(context, apiAddress)
        },
        selectedPlatform = selectedPlatform,
        onSelectPlatform = { selectedPlatform = it },
        onBackToPlatforms = { selectedPlatform = null },
        webOpenFailure = webOpenFailure,
        modifier = modifier,
    )
}

@Composable
internal fun DataSourcesContent(
    state: DataSourcesUiState,
    onRefresh: () -> Unit,
    onOpenWebAuthorization: () -> Unit,
    selectedPlatform: String? = null,
    onSelectPlatform: (String) -> Unit = {},
    onBackToPlatforms: () -> Unit = {},
    webOpenFailure: String? = null,
    modifier: Modifier = Modifier,
) {
    val cloudProviders = state.providers.filter { it.isSupportedCloudProvider() }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (selectedPlatform == null) {
            PimSection("数据平台", modifier = Modifier.testTag("data-sources-platforms")) {
                PlatformRow(
                    key = MICROSOFT_PLATFORM,
                    title = "Microsoft",
                    subtitle = "OneDrive 账号与连接状态",
                    accountCount = cloudProviders.count { it.provider.equals("onedrive", ignoreCase = true) },
                    onClick = { onSelectPlatform(MICROSOFT_PLATFORM) },
                )
                PlatformRow(
                    key = GOOGLE_PLATFORM,
                    title = "Google Drive",
                    subtitle = "账号与连接状态",
                    accountCount = cloudProviders.count { it.provider.equals("google", ignoreCase = true) },
                    onClick = { onSelectPlatform(GOOGLE_PLATFORM) },
                )
            }
        } else {
            val platformTitle = if (selectedPlatform == MICROSOFT_PLATFORM) "Microsoft" else "Google Drive"
            val platformProviders = cloudProviders.filter { provider ->
                if (selectedPlatform == MICROSOFT_PLATFORM) provider.provider.equals("onedrive", ignoreCase = true)
                else provider.provider.equals("google", ignoreCase = true)
            }
            PimSection(platformTitle, modifier = Modifier.testTag("data-sources-platform-detail")) {
                OutlinedButton(
                    onClick = onBackToPlatforms,
                    modifier = Modifier.testTag("data-sources-platform-back"),
                ) { Text("返回数据平台") }
                Text("已连接账号", style = MaterialTheme.typography.titleSmall)
                if (platformProviders.isEmpty() && !state.isLoading && state.failure == null) {
                    Text("当前没有已连接账号。")
                }
                platformProviders.forEach { provider -> CloudProviderCard(provider) }
                Text("连接授权需在 Web 设置中完成。")
                OutlinedButton(
                    onClick = onOpenWebAuthorization,
                    modifier = Modifier.testTag("data-sources-open-web"),
                ) { Text("去 Web 完成授权") }
                webOpenFailure?.let { failure -> Text(failure, color = MaterialTheme.colorScheme.error) }
            }
        }

        PimSection("账号状态", modifier = Modifier.testTag("data-sources-accounts")) {
            if (state.isLoading) {
                LinearProgressIndicator(Modifier.fillMaxWidth().testTag("data-sources-loading"))
                Text("正在读取云盘账号")
            }

            state.failure?.let { failure ->
                Text(
                    text = failure.message,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("data-sources-error"),
                )
            }

            OutlinedButton(
                onClick = onRefresh,
                enabled = !state.isLoading,
                modifier = Modifier.testTag(
                    if (state.failure == null) "data-sources-refresh" else "data-sources-retry"
                ),
            ) {
                Text(if (state.failure == null) "刷新" else "重试")
            }
        }

    }
}

@Composable
private fun PlatformRow(
    key: String,
    title: String,
    subtitle: String,
    accountCount: Int,
    onClick: () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("data-sources-platform-$key"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall)
                Text("$accountCount 个账号", style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.Default.KeyboardArrowRight, contentDescription = null)
        }
    }
}

@Composable
private fun CloudProviderCard(provider: FileProviderDto) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("data-sources-provider-${provider.id}")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = provider.displayName(),
                style = MaterialTheme.typography.titleSmall,
            )
            Text("账号：${provider.accountName?.takeIf { it.isNotBlank() } ?: "账号名称不可用"}")
            Text("连接状态：${provider.connectionLabel()}")
            Text("默认状态：${provider.defaultLabel()}")
        }
    }
}

internal fun FileProviderDto.isSupportedCloudProvider(): Boolean =
    provider.equals("onedrive", ignoreCase = true) || provider.equals("google", ignoreCase = true)

internal fun FileProviderDto.displayName(): String = when (provider.lowercase(Locale.ROOT)) {
    "onedrive" -> "Microsoft OneDrive"
    "google" -> "Google Drive"
    else -> provider.ifBlank { "未知数据来源" }
}

internal fun FileProviderDto.connectionLabel(): String = when (status.lowercase(Locale.ROOT)) {
    "connected" -> "已连接"
    "pending" -> "等待授权"
    "expired" -> "授权已过期"
    "denied" -> "授权已拒绝"
    else -> status.ifBlank { "状态未知" }
}

internal fun FileProviderDto.defaultLabel(): String = when (isDefault) {
    true -> "默认来源"
    false -> "非默认来源"
    null -> "默认状态未知"
}

private const val MICROSOFT_PLATFORM = "microsoft"
private const val GOOGLE_PLATFORM = "google"

private fun openWebSettings(context: Context, apiAddress: String): String? {
    val webSettingsUrl = runCatching {
        PimServerEndpoints.from(apiAddress).webOrigin.resolve("/settings")?.toString()
    }.getOrNull() ?: return "API 地址暂不可用，无法打开 Web 设置。"

    return runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(webSettingsUrl))
                .addCategory(Intent.CATEGORY_BROWSABLE)
        )
    }.exceptionOrNull()?.let { "无法打开 Web 设置，请稍后重试。" }
}
