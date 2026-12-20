package com.pim.app.ui.today

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.LifecycleOwner
import com.pim.app.keepalive.ui.KeepAliveViewModel
import com.pim.app.ui.components.PimButton
import com.pim.app.ui.components.PimFactChip
import com.pim.app.ui.components.LegacyOutboxClaimDialog
import com.pim.app.ui.components.OnResumeRefresh
import com.pim.app.ui.theme.PimTheme
import com.pim.app.nativework.NativeWorkbenchTodaySection
import com.pim.app.nativework.NativeWorkbenchViewModel

@Composable
fun TodayScreen(
    modifier: Modifier = Modifier,
    onOpenWorkbench: () -> Unit = {},
    onOpenStatusCenter: () -> Unit = {},
    viewModel: TodayViewModel = hiltViewModel(),
    keepAliveViewModel: KeepAliveViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val syncFeedback by viewModel.syncFeedback.collectAsStateWithLifecycle()
    val legacyOutboxClaimPrompt by viewModel.legacyOutboxClaimPrompt.collectAsStateWithLifecycle()
    val keepAlive by keepAliveViewModel.sectionState.collectAsStateWithLifecycle()
    val localStatus = TodayLocalStatusSummary.from(state, keepAlive.healthAlert, keepAlive.readState)
    val lifecycleOwner = LocalLifecycleOwner.current
    val workbenchViewModel: NativeWorkbenchViewModel = hiltViewModel()

    TodayResumeRefresh(
        lifecycleOwner = lifecycleOwner,
        refreshPermissions = viewModel::refreshOnResume,
        refreshLocalStatus = keepAliveViewModel::refresh,
    )

    LaunchedEffect(workbenchViewModel) {
        workbenchViewModel.enterToday()
    }

    Column(modifier = modifier.fillMaxSize()) {
        TodayStatusBar(
            state = state,
            syncFeedback = syncFeedback,
            onSyncNow = { viewModel.syncNow() },
            localStatus = localStatus,
            onOpenStatusCenter = onOpenStatusCenter,
        )

        NativeWorkbenchTodaySection(
            modifier = Modifier.weight(1f),
            viewModel = workbenchViewModel,
            showOperationStatus = true,
            onOpenSection = { onOpenWorkbench() },
        )
    }

    legacyOutboxClaimPrompt?.let { preview ->
        LegacyOutboxClaimDialog(
            preview = preview,
            onConfirm = viewModel::confirmLegacyOutboxClaim,
            onDismiss = viewModel::dismissLegacyOutboxClaim
        )
    }
}

@Composable
internal fun TodayResumeRefresh(
    lifecycleOwner: LifecycleOwner,
    refreshPermissions: () -> Unit,
    refreshLocalStatus: () -> Unit,
) {
    OnResumeRefresh(lifecycleOwner) {
        refreshPermissions()
        refreshLocalStatus()
    }
}

@Composable
internal fun TodayStatusBar(
    state: TodayUiState,
    syncFeedback: String?,
    onSyncNow: () -> Unit,
    localStatus: TodayLocalStatusSummary = TodayLocalStatusSummary.from(state, keepAliveAlert = null),
    onOpenStatusCenter: () -> Unit = {},
) {
    val dimensions = PimTheme.dimensions
    val busy = state.isSyncButtonDisabled
    val showSpinner = state.syncButtonShowSpinner
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = dimensions.spaceMedium, vertical = dimensions.spaceSmall)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.statusTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (state.statusDescription.isNotBlank()) {
                    Text(
                        text = state.statusDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(dimensions.spaceSmall))
            PimButton(
                onClick = onSyncNow,
                enabled = !busy,
                contentPadding = ButtonDefaults.ButtonWithIconContentPadding
            ) {
                if (showSpinner) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(dimensions.spaceExtraSmall))
                } else {
                    Icon(
                        Icons.Filled.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(dimensions.spaceExtraSmall))
                }
                Text(
                    state.syncButtonLabel,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }

        if (syncFeedback != null) {
            Text(
                text = syncFeedback,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = dimensions.spaceExtraSmall)
            )
        }

        Spacer(modifier = Modifier.height(dimensions.spaceSmall))

        AssistChip(
            onClick = onOpenStatusCenter,
            modifier = Modifier.testTag("today-local-status"),
            label = {
                Text(
                    text = localStatus.label,
                    style = MaterialTheme.typography.labelSmall,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Filled.Security,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(dimensions.spaceSmall)
        ) {
            FactChip("待传总数", state.pendingCount.toString(), "today-pending-total")
            FactChip("定位待传", state.pendingLocationPoints.toString(), "today-pending-location")
            FactChip(
                "上传中",
                if (state.isSyncing) "是" else "否"
            )
            FactChip("已确认", state.confirmedCount.toString())
            FactChip("本轮拒绝", state.rejectedCount.toString())
            FactChip("死信保留", state.permanentRejectedCount.toString())
            state.lastSuccessfulUploadAt?.let { FactChip("上次成功", it) }
            state.nextAttemptAt?.let { FactChip("下次尝试", it) }
        }
    }
}

@Composable
private fun FactChip(label: String, value: String, tag: String? = null) {
    PimFactChip(label, value, modifier = if (tag != null) Modifier.testTag(tag) else Modifier)
}
