package com.pim.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pim.app.ui.components.PimSection
import com.pim.app.ui.theme.AppearanceMode

@OptIn(ExperimentalMaterial3Api::class)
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
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("appearance-back")) {
            Text("返回设置")
        }
        Text("外观", style = MaterialTheme.typography.titleLarge)
        PimSection("主题") {
            Text("选择后立即生效，各设备独立保存。")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppearanceMode.entries.forEach { mode ->
                    FilterChip(
                        selected = appearance == mode,
                        onClick = { onSelect(mode) },
                        label = { Text(mode.label()) },
                        modifier = Modifier.testTag("appearance-${mode.tag()}"),
                    )
                }
            }
            Text(
                text = "跟随系统会随设备浅色/深色设置变化。深色界面使用纯黑 #000000；照片和手写纸面保持原色，便于辨认笔迹。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            saveError?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

internal fun AppearanceMode.label(): String = when (this) {
    AppearanceMode.FollowSystem -> "跟随系统"
    AppearanceMode.Light -> "浅色"
    AppearanceMode.Dark -> "深色"
}

internal fun AppearanceMode.tag(): String = when (this) {
    AppearanceMode.FollowSystem -> "system"
    AppearanceMode.Light -> "light"
    AppearanceMode.Dark -> "dark"
}
