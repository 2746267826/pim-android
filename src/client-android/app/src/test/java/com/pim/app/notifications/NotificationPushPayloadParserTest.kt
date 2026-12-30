package com.pim.app.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPushPayloadParserTest {
    @Test
    fun acceptsOnlyNotificationIdAndSilentUpdateFromThePushEnvelope() {
        val payload = parseNotificationPushPayload(
            mapOf(
                "notificationId" to "00000000-0000-0000-0000-000000000001",
                "silentUpdate" to "true",
                "title" to "private remote title",
                "body" to "private remote body"
            )
        )

        assertEquals("00000000-0000-0000-0000-000000000001", payload?.notificationId)
        assertTrue(payload?.silentUpdate == true)
    }

    @Test
    fun treatsMissingSilentUpdateAsInitialPresentation() {
        val payload = parseNotificationPushPayload(
            mapOf("notificationId" to "00000000-0000-0000-0000-000000000001")
        )

        assertFalse(payload?.silentUpdate == true)
    }

    @Test
    fun rejectsMissingOrNonCanonicalNotificationIds() {
        assertNull(parseNotificationPushPayload(mapOf("title" to "ignored")))
        assertNull(
            parseNotificationPushPayload(
                mapOf("notificationId" to "00000000-0000-0000-0000-000000000001-invalid")
            )
        )
    }
}
