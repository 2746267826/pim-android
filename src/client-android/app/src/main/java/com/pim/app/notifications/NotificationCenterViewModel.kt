package com.pim.app.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.mobile.sync.DeviceIdentityProvider
import com.pim.core.auth.AuthSessionStore
import com.pim.core.contract.NotificationCapabilitiesDto
import com.pim.core.contract.NotificationDto
import com.pim.core.contract.NotificationPreferenceDto
import com.pim.core.contract.UpdateNotificationPreferencesRequest
import com.pim.core.network.ApiClientProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import retrofit2.HttpException

data class NotificationCategoryOption(val key: String, val label: String, val description: String)

data class NotificationCenterState(
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isSaving: Boolean = false,
    val error: String? = null,
    val status: String? = null,
    val capabilities: NotificationCapabilitiesDto? = null,
    val preferences: NotificationPreferenceDto? = null,
    val items: List<NotificationDto> = emptyList(),
    val unreadCount: Int = 0,
    val canLoadMore: Boolean = false,
    val nextBeforeCursor: Long? = null,
    val openedNotification: NotificationDto? = null
)

@HiltViewModel
class NotificationCenterViewModel @Inject constructor(
    private val sessions: AuthSessionStore,
    private val devices: DeviceIdentityProvider,
    private val clients: ApiClientProvider,
    private val pushManager: NotificationPushManager
) : ViewModel() {
    private val _state = MutableStateFlow(NotificationCenterState())
    val state: StateFlow<NotificationCenterState> = _state.asStateFlow()
    private val deviceId get() = devices.current().deviceId

    fun refresh() {
        viewModelScope.launch {
            if (sessions.snapshot().tokens == null) {
                _state.update {
                    it.copy(
                        isLoading = false,
                        isLoadingMore = false,
                        capabilities = null,
                        preferences = null,
                        items = emptyList(),
                        unreadCount = 0,
                        canLoadMore = false,
                        nextBeforeCursor = null,
                        error = "请先登录后查看通知。"
                    )
                }
                return@launch
            }
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                val api = clients.apiService()
                val capabilities = api.getNotificationCapabilities().data
                val preferences = api.getNotificationPreferences(deviceId).data
                val list = api.getNotifications(deviceId, limit = 100).data
                if (preferences == null || list == null) {
                    _state.update { it.copy(isLoading = false, error = "通知服务返回了不完整的数据。") }
                    return@launch
                }
                _state.update {
                    it.copy(
                        isLoading = false,
                        capabilities = capabilities,
                        preferences = preferences,
                        items = list.items,
                        unreadCount = list.unreadCount,
                        canLoadMore = list.items.size == PAGE_SIZE,
                        nextBeforeCursor = list.items.lastOrNull()?.cursor,
                        error = null,
                        status = null
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(isLoading = false, error = safeFailure(failure)) }
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        val cursor = current.nextBeforeCursor ?: return
        if (current.isLoading || current.isLoadingMore || !current.canLoadMore) return

        viewModelScope.launch {
            _state.update { it.copy(isLoadingMore = true, error = null) }
            try {
                val list = clients.apiService()
                    .getNotifications(deviceId, limit = PAGE_SIZE, before = cursor)
                    .data
                if (list == null) {
                    _state.update {
                        it.copy(isLoadingMore = false, error = "通知服务返回了不完整的数据。")
                    }
                    return@launch
                }

                _state.update { state ->
                    val existingIds = state.items.asSequence().map(NotificationDto::id).toSet()
                    val additionalItems = list.items.filterNot { it.id in existingIds }
                    state.copy(
                        isLoadingMore = false,
                        items = state.items + additionalItems,
                        unreadCount = list.unreadCount,
                        canLoadMore = list.items.size == PAGE_SIZE,
                        nextBeforeCursor = list.items.lastOrNull()?.cursor,
                        error = null
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(isLoadingMore = false, error = safeFailure(failure)) }
            }
        }
    }

    fun setInAppEnabled(enabled: Boolean) {
        updatePreference(UpdateNotificationPreferencesRequest(inAppEnabled = enabled))
    }

    fun reconcileDeviceState() {
        viewModelScope.launch {
            if (sessions.snapshot().tokens == null) return@launch
            when (val result = pushManager.syncCurrentSubscription()) {
                NotificationSubscriptionSyncResult.Synced -> Unit
                is NotificationSubscriptionSyncResult.Informational ->
                    _state.update { it.copy(status = result.message) }
                is NotificationSubscriptionSyncResult.RetryableFailure ->
                    _state.update { it.copy(status = result.message) }
            }
            try {
                pushManager.reconcileVisibleNotifications()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Inbox refresh remains available even when visible-notification reconciliation fails.
            }
        }
    }

    fun setPushEnabled(enabled: Boolean, systemPermissionGranted: Boolean) {
        viewModelScope.launch {
            _state.update { it.copy(isSaving = true, error = null, status = null) }
            when (val result = pushManager.setPushEnabled(enabled, systemPermissionGranted)) {
                NotificationSubscriptionSyncResult.Synced -> {
                    _state.update { it.copy(isSaving = false, status = "通知设置已保存。") }
                }
                is NotificationSubscriptionSyncResult.Informational -> {
                    _state.update { it.copy(isSaving = false, status = result.message) }
                }
                is NotificationSubscriptionSyncResult.RetryableFailure -> {
                    _state.update { it.copy(isSaving = false, error = result.message) }
                }
            }
            refresh()
        }
    }

    fun setCategoryEnabled(key: String, enabled: Boolean) {
        updatePreference(UpdateNotificationPreferencesRequest(categories = mapOf(key to enabled))) {
            pushManager.reconcileVisibleNotifications()
        }
    }

    fun markRead(notificationId: String) {
        viewModelScope.launch {
            runAction("已标记为已读。") {
                clients.apiService().markNotificationRead(notificationId)
                pushManager.cancelLocalNotification(notificationId)
            }
        }
    }

    fun markVisibleRead(notificationIds: List<String>) {
        val uniqueIds = notificationIds.distinct().filter(String::isNotBlank)
        if (uniqueIds.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(isSaving = true, error = null, status = null) }
            var completed = 0
            try {
                val api = clients.apiService()
                uniqueIds.forEach { notificationId ->
                    api.markNotificationRead(notificationId)
                    pushManager.cancelLocalNotification(notificationId)
                    completed += 1
                }
                _state.update {
                    it.copy(isSaving = false, status = "当前已显示的通知已标记为已读。")
                }
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update {
                    it.copy(
                        isSaving = false,
                        error = safeFailure(failure),
                        status = if (completed == 0) null else "已处理部分通知，请刷新核对。"
                    )
                }
                refresh()
            }
        }
    }

    fun dismiss(notificationId: String) {
        viewModelScope.launch {
            runAction("已在此设备关闭通知。") {
                pushManager.dismiss(notificationId)
            }
        }
    }

    fun open(notificationId: String, openToken: String? = null) {
        viewModelScope.launch {
            _state.update { it.copy(isSaving = true, error = null, status = null, openedNotification = null) }
            try {
                val notification = pushManager.open(notificationId, openToken)
                if (notification == null) {
                    _state.update {
                        it.copy(isSaving = false, error = "通知已失效、已关闭，或当前设备无权打开。")
                    }
                    refresh()
                    return@launch
                }
                _state.update {
                    it.copy(isSaving = false, openedNotification = notification)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(isSaving = false, error = safeFailure(failure)) }
            }
        }
    }

    fun clearOpenedNotification() {
        _state.update { it.copy(openedNotification = null) }
    }

    private fun updatePreference(
        request: UpdateNotificationPreferencesRequest,
        afterSave: suspend () -> Unit = {}
    ) {
        viewModelScope.launch {
            _state.update { it.copy(isSaving = true, error = null, status = null) }
            try {
                val preferences = clients.apiService().updateNotificationPreferences(deviceId, request).data
                afterSave()
                _state.update {
                    it.copy(
                        isSaving = false,
                        preferences = preferences ?: it.preferences,
                        status = it.status ?: "通知设置已保存。"
                    )
                }
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(isSaving = false, error = safeFailure(failure)) }
            }
        }
    }

    private suspend fun runAction(successMessage: String, action: suspend () -> Any?) {
        _state.update { it.copy(isSaving = true, error = null, status = null) }
        try {
            action()
            _state.update { it.copy(isSaving = false, status = successMessage) }
            refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _state.update { it.copy(isSaving = false, error = safeFailure(failure)) }
        }
    }

    private fun safeFailure(failure: Exception): String =
        if (failure is HttpException) "通知请求失败（HTTP " + failure.code() + "）。"
        else "通知请求失败，请检查网络后重试。"

    companion object {
        private const val PAGE_SIZE = 100

        val categories = listOf(
            NotificationCategoryOption(
                "notes.summary_ready", "整理完成", "笔记整理结果已可查看"
            ),
            NotificationCategoryOption(
                "notes.transcription_attention", "转写需处理", "笔记转写失败或需要处理"
            ),
            NotificationCategoryOption(
                "notes.organizing_review", "整理需复核", "笔记整理结果需要你复核"
            ),
            NotificationCategoryOption(
                "uploads.attention_digest", "上传需关注", "笔记材料上传遇到问题"
            ),
            NotificationCategoryOption(
                "calendar.reminder_due", "日历提醒", "日历提醒已到期"
            )
        )
    }
}
