package com.pim.app.nativework

import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.core.settings.PimServerEndpoints
import java.time.Instant
import java.util.UUID
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class L06ReminderAcceptanceTest : L05CalendarDeviceTest() {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private val api by lazy {
        val args = InstrumentationRegistry.getArguments()
        PimServerEndpoints.from(requireNotNull(args.getString("calendarQaApi"))).apiBaseUrl.also {
            require(it.scheme == "http" && it.host == "127.0.0.1" && it.port != 5858)
        }
    }
    private lateinit var readerToken: String
    private val list get() = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
        SemanticsMatcher.keyIsDefined(SemanticsProperties.IndexForKey))

    @Before
    fun startIndependentReader() {
        // The existing calendar rule signs the device in through MainActivity.
        // This second session calls the same fixed host independently of the app.
        val login = qa("device-login")
        readerToken = request("auth/login", login, authenticated = false).getJSONObject("data").getString("accessToken")
    }

    private fun request(path: String, post: JSONObject? = null, authenticated: Boolean = true): JSONObject {
        val builder = Request.Builder().url(requireNotNull(api.resolve(path)))
        if (authenticated) builder.header("Authorization", "Bearer $readerToken")
        if (post != null) builder.post(post.toString().toRequestBody("application/json".toMediaType()))
        return http.newCall(builder.build()).execute().use {
            check(it.isSuccessful) { "Isolated API returned HTTP ${it.code}" }
            JSONObject(requireNotNull(it.body).string()).also { envelope -> assertEquals(0, envelope.getInt("code")) }
        }
    }

    private fun create(title: String, hour: Int): String {
        val row = JSONObject().put("title", title).put("body", "$title 正文")
            .put("triggerReason", "$title 触发原因").put("riskLevel", "L1LowRiskAction")
            .put("relatedObjectType", "task").put("relatedObjectId", UUID.randomUUID().toString())
            .put("scheduledAt", Instant.parse("2032-02-10T00:00:00Z").plusSeconds(hour * 3600L).toString())
        return request("calendar/reminders", row).getJSONObject("data").getString("id")
    }

    private fun readRows(): Map<String, JSONObject> {
        val rows = request("calendar/reminders").getJSONArray("data")
        return (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getString("id") }
    }

    private fun position(id: String): Int =
        list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey](id)

    private fun observe(label: String, vararg values: Pair<String, Any>) {
        val observation = JSONObject().put("label", label)
        for ((key, value) in values) observation.put(key, value)
        qa("observation?data=" + Uri.encode(observation.toString()))
    }

    private fun openReminders(id: String, title: String) {
        click("native-workbench-reminders")
        compose.waitUntil(20_000) { position(id) >= 0 }
        list.performScrollToKey(id)
        compose.onNodeWithText(title).assertIsDisplayed()
    }

    @Test
    fun defaultGroupsAndContinuousTimeOrderExcludeHistoryAndShowTheReturnedReason() {
        val late = create("交接复核", 18)
        val early = create("查阅资料", 10)
        val snoozed = create("站会回顾", 8)
        val historical = create("归档清点", 6)
        request("calendar/reminders/$snoozed/snooze?scheduledAt=2032-02-10T09:00:00Z", JSONObject())
        request("calendar/reminders/$historical/dismiss", JSONObject())
        val snapshot = readRows()
        assertEquals(listOf("Open", "Open", "Snoozed", "Dismissed"),
            listOf(late, early, snoozed, historical).map { snapshot.getValue(it).getString("status") })
        openReminders(early, "查阅资料")
        val indices = listOf(early, late, snoozed, historical).map(::position)
        observe("default-positions", "ids" to JSONArray(listOf(early, late, snoozed, historical)),
            "positions" to JSONArray(indices))
        assertEquals("Dismissed row in the active list", -1, position(historical))
        assertTrue("Expected Open by time, then Snoozed. Positions: $indices",
            position(early) in 0 until position(late) && position(late) < position(snoozed))
        compose.onNode(hasText("查阅资料 触发原因", substring = true)).assertExists()
        list.performScrollToIndex(0)
        compose.onNodeWithText("按时间").performClick()
        assertTrue("Expected cross-state time order",
            position(snoozed) in 0 until position(early) && position(early) < position(late))
        list.performScrollToIndex(0)
        compose.onNodeWithText("历史").performClick()
        list.performScrollToKey(historical)
        compose.onNodeWithText("归档清点").assertIsDisplayed()
        assertEquals(-1, position(early))
    }
}
