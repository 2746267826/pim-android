package com.pim.app.notifications

import com.pim.core.contract.NotificationDto
import com.pim.core.contract.NotificationPreferenceDto
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

internal fun shouldRouteNotificationToActiveNote(
    notification: NotificationDto,
    activeNoteId: String?,
    preferences: NotificationPreferenceDto
): Boolean {
    if (notification.isRead || notification.isInvalidated == true ||
        notification.isDismissed == true || notification.isDeviceSuppressed == true
    ) return false
    val sourceNoteId = notification.sourceNoteId ?: return false
    val categoryKey = notification.categoryKey ?: notification.type
    return preferences.inAppEnabled &&
        NotificationPreferencePolicy.categoryEnabled(preferences, categoryKey) &&
        !activeNoteId.isNullOrBlank() &&
        sourceNoteId.equals(activeNoteId, ignoreCase = true) &&
        notificationInAppUpdateMessage(categoryKey) != null
}

/** Sends a matching note event to the resumed native note page without posting a system alert. */
@Singleton
class NotificationForegroundRouter @Inject constructor() {
    private val lock = Any()
    private val updates = Channel<NotificationDto>(Channel.BUFFERED)
    private var activeNote: ActiveNote? = null

    val noteUpdates = updates.receiveAsFlow()

    fun setActiveNote(owner: Any, noteId: String?) {
        synchronized(lock) {
            activeNote = noteId
                ?.takeIf(String::isNotBlank)
                ?.let { ActiveNote(owner, it) }
        }
    }

    fun clearActiveNote(owner: Any) {
        synchronized(lock) {
            if (activeNote?.owner === owner) activeNote = null
        }
    }

    fun routeToActiveNote(
        notification: NotificationDto,
        preferences: NotificationPreferenceDto
    ): Boolean {
        val isCurrentNote = synchronized(lock) {
            shouldRouteNotificationToActiveNote(notification, activeNote?.noteId, preferences)
        }
        if (!isCurrentNote) return false
        return updates.trySend(notification).isSuccess
    }

    private data class ActiveNote(val owner: Any, val noteId: String)
}
