package com.pim.app.notes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.theme.PimTheme

/**
 * First read of the current scope. A successful empty library and a failed read are different
 * states (A10 L51): this block only appears for a failure and always offers an in-place retry.
 */
@Composable
internal fun NoteLibraryFirstReadFailure(
    failure: NoteLibraryLoadFailure,
    busy: Boolean,
    onRetry: () -> Unit,
) {
    val d = PimTheme.dimensions
    Column(
        Modifier.fillMaxWidth().testTag("notes-load-error"),
        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
        PimStatusBanner(
            "本机记录读取失败：${failure.reason}。原文件保留，已有记录不会被空白内容覆盖。" +
                "可以就地重试读取。",
            PimStatusTone.Error,
        )
        TextButton(
            onClick = onRetry,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("notes-load-retry"),
        ) { Text("重试读取") }
    }
}

/**
 * A reread of a list that is already on screen. The rows stay exactly as they are, so the
 * browsing position survives; the failure is reported compactly with a retry in place.
 */
@Composable
internal fun NoteLibraryRefreshFailure(
    failure: NoteLibraryLoadFailure,
    busy: Boolean,
    onRetry: () -> Unit,
) {
    val d = PimTheme.dimensions
    Column(
        Modifier.fillMaxWidth().testTag("notes-refresh-error"),
        verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
        PimStatusBanner(
            "更新失败：${failure.reason}。已显示的列表和浏览位置保持不变，可原处重试。",
            PimStatusTone.Warning,
        )
        TextButton(
            onClick = onRetry,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("notes-refresh-retry"),
        ) { Text("重试更新") }
    }
}

/** A single note row that could not be decoded keeps its identity and its own retry entry. */
@Composable
internal fun NoteRowReadProblem(
    entry: NoteEntry,
    busy: Boolean,
    onRetry: () -> Unit,
) {
    val d = PimTheme.dimensions
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(d.spaceSmall),
    ) {
        Text(
            entry.readProblem ?: "记录无法读取，原材料保留",
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        TextButton(
            onClick = onRetry,
            enabled = !busy,
            modifier = Modifier.testTag("note-read-retry-${entry.id}"),
        ) { Text("重试读取此篇") }
    }
}
