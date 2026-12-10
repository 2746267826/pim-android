package com.pim.app.ui.today

import com.pim.app.keepalive.ui.KeepAliveSectionReadState

data class TodayLocalStatusSummary(
    val pendingCount: Int = 0,
    val checking: Boolean = false,
    val keepAliveReadFailed: Boolean = false,
) {
    val hasPendingItems: Boolean get() = pendingCount > 0

    val label: String
        get() = when {
            hasPendingItems && keepAliveReadFailed -> "本机状态 · $pendingCount 项待处理 · 保活读取失败"
            hasPendingItems -> "本机状态 · $pendingCount 项待处理"
            keepAliveReadFailed -> "本机状态 · 保活读取失败"
            checking -> "本机状态 · 检查中"
            else -> "本机状态 · 采集已就绪"
        }

    companion object {
        fun from(
            state: TodayUiState,
            keepAliveAlert: String?,
            keepAliveReadState: KeepAliveSectionReadState = KeepAliveSectionReadState.Loaded,
        ): TodayLocalStatusSummary {
            var count = state.missingLocalPermissionCount
            if (state.collectionServiceStopped) count++
            if (keepAliveReadState == KeepAliveSectionReadState.Loaded && !keepAliveAlert.isNullOrBlank()) count++
            return TodayLocalStatusSummary(
                pendingCount = count,
                checking = state.localPermissionsChecking || keepAliveReadState == KeepAliveSectionReadState.Loading,
                keepAliveReadFailed = keepAliveReadState == KeepAliveSectionReadState.Failed,
            )
        }
    }
}
