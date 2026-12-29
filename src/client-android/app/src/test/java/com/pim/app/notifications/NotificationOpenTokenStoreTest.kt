package com.pim.app.notifications

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NotificationOpenTokenStoreTest {
    @Test
    fun notificationOpenTokenIsPrivateOneTimeAndBoundToItsNotification() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = NotificationOpenTokenStore(context)
        store.clear()

        val notificationId = "00000000-0000-0000-0000-000000000001"
        val token = store.issue(notificationId)

        assertEquals(notificationId, NotificationOpenTokenStore(context).consume(token))
        assertNull(store.consume(token))
        assertNull(store.consume("00000000-0000-0000-0000-000000000002"))

        store.clear()
    }

    @Test
    fun replacementTokenInvalidatesAnOlderNotificationPendingIntent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = NotificationOpenTokenStore(context)
        store.clear()

        val notificationId = "00000000-0000-0000-0000-000000000003"
        val oldToken = store.issue(notificationId)
        val currentToken = store.issue(notificationId)

        assertNull(store.consume(oldToken))
        assertEquals(notificationId, store.consume(currentToken))

        store.clear()
    }
}
