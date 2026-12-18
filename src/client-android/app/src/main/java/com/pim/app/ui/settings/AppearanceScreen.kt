package com.pim.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pim.app.ui.components.PimSection
import com.pim.app.ui.theme.AppearanceMode

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AppearanceScreen(
    appearance: AppearanceMode,
    saveError: String?,
    onSelect: (AppearanceMode) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("appearance-root"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("appearance-back")) {
            Text("返回设置")
        }
        Text(
            text = "外观",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.testTag("settings-detail-title"),
        )
        PimSection("主题") {
            Text("选择后立即生效，各设备独立保存，重启后保留。")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppearanceMode.entries.forEach { mode ->
                    FilterChip(
                        selected = appearance == mode,
                        onClick = { onSelect(mode) },
                        label = { Text(mode.appearanceLabel()) },
                        modifier = Modifier.testTag(mode.appearanceTag()),
                    )
                }
            }
            Text(
                text = "深色界面使用纯黑 #000000，适配 OLED；照片保持当前有效图原色，手写纸面保持浅底、笔迹使用逐笔保存颜色。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            saveError?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("appearance-save-error"),
                )
            }
        }
    }
}

internal fun AppearanceMode.appearanceLabel(): String = when (this) {
    AppearanceMode.FollowSystem -> "跟随系统"
    AppearanceMode.Light -> "浅色"
    AppearanceMode.Dark -> "深色（纯黑）"
}

internal fun AppearanceMode.appearanceTag(): String = when (this) {
    AppearanceMode.FollowSystem -> "appearance-system"
    AppearanceMode.Light -> "appearance-light"
    AppearanceMode.Dark -> "appearance-dark"
}
