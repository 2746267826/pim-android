package com.pim.app.nativework

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.core.settings.PimServerEndpoints
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private val deviceZone = ZoneId.systemDefault()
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
        val builder = Request.Builder().url(requireNotNull(api.resolve(path))).header("X-L06-Reader", "1")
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

    private fun createAt(title: String, scheduledAt: Instant): String {
        val row = JSONObject().put("title", title).put("body", "$title 正文")
            .put("triggerReason", "$title 触发原因").put("riskLevel", "L1LowRiskAction")
            .put("relatedObjectType", "task").put("relatedObjectId", UUID.randomUUID().toString())
            .put("scheduledAt", scheduledAt.toString())
        return request("calendar/reminders", row).getJSONObject("data").getString("id")
    }

    private fun readRows(): Map<String, JSONObject> {
        val rows = request("calendar/reminders").getJSONArray("data")
        return (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getString("id") }
    }

    private fun rawRows(): List<JSONObject> {
        val rows = request("calendar/reminders").getJSONArray("data")
        return (0 until rows.length()).map(rows::getJSONObject)
    }

    private fun restoreAsReader(id: String): JSONObject =
        request("calendar/reminders/$id/restore", JSONObject()).getJSONObject("data")

    private fun deliveries(id: String): List<JSONObject> {
        val rows = request("calendar/reminders/delivery-log").getJSONArray("data")
        return (0 until rows.length()).map(rows::getJSONObject)
            .filter { it.getString("reminderId") == id }
    }

    private fun position(id: String): Int =
        list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey](id)

    private fun events(): List<JSONObject> {
        val rows = qa("l06").getJSONArray("events")
        return (0 until rows.length()).map(rows::getJSONObject).filter { it.getString("client") == "app" }
    }

    private fun writes(id: String) = events().filter {
        it.getString("method") == "POST" && it.getString("path").startsWith("/api/v1/calendar/reminders/$id/")
    }

    private fun appReads(id: String, status: String): List<JSONObject> = events().filter {
        it.getString("method") == "GET" && it.getInt("http") == 200 && it.getBoolean("authenticated")
    }.flatMap { event ->
        val rows = event.getJSONArray("rows")
        (0 until rows.length()).map(rows::getJSONObject)
    }.filter { it.getString("id") == id && it.getString("status") == status }

    private fun stateAndTime(rows: Map<String, JSONObject>) = rows.mapValues { (_, row) ->
        row.getString("status") to instant(row)
    }

    private fun instant(row: JSONObject) = OffsetDateTime.parse(row.getString("scheduledAt")).toInstant()

    private fun deviceTime(at: Instant, pattern: String = "yyyy-MM-dd HH:mm") =
        DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withZone(deviceZone).format(at)

    private val connectivity get() = requireNotNull(
        instrumentation.targetContext.getSystemService(ConnectivityManager::class.java),
    )

    private fun capabilities(network: Network): NetworkCapabilities? =
        connectivity.getNetworkCapabilities(network)

    private fun waitForCapability(network: Network, capability: Int, expected: Boolean, timeoutMs: Long = 30_000) {
        compose.waitUntil(timeoutMs) {
            capabilities(network)?.hasCapability(capability) == expected
        }
    }

    private fun shell(command: String): String {
        val fd = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
    }

    private fun setWanBlocked(blocked: Boolean) {
        val result = qa("l06?action=${if (blocked) "wan-off" else "wan-on"}")
        check(result.optInt("rc") == 0) { "WAN toggle failed: $result" }
    }

    // Locate the action immediately following the selected row's title. This also runs on the
    // pre-change cards, which have keyed rows but no card tags or localized status labels.
    private fun rowAction(id: String, title: String, action: String) {
        list.performScrollToKey(id)
        val top = compose.onNodeWithText(title).fetchSemanticsNode().boundsInRoot.top
        val actions = compose.onAllNodes(hasText(action) and hasClickAction())
        val nodes = actions.fetchSemanticsNodes()
        val index = nodes.indices.filter { nodes[it].boundsInRoot.top >= top && nodes[it].boundsInRoot.height > 0 }
            .minByOrNull { nodes[it].boundsInRoot.top }
        checkNotNull(index) { "Missing $action beneath visible title $title" }
        actions[index].performScrollTo().performClick()
    }

    private val confirm get() = compose.onNode(hasText("确认") and hasClickAction() and hasAnyAncestor(isDialog()))

    private fun confirmPendingOrNormal() {
        val normal = compose.onAllNodes(hasText("确认") and hasClickAction() and hasAnyAncestor(isDialog()))
        if (normal.fetchSemanticsNodes().isNotEmpty()) {
            normal[0].performClick()
            return
        }
        val retry = compose.onAllNodes(hasText("核对并重试") and hasClickAction() and hasAnyAncestor(isDialog()))
        check(retry.fetchSemanticsNodes().isNotEmpty()) { "No confirmation action in the snooze dialog" }
        retry[0].performClick()
    }

    private fun appReadAfterWrite(id: String, status: String): JSONObject {
        compose.waitUntil(20_000) { appReads(id, status).isNotEmpty() }
        val result = readRows().getValue(id)
        assertEquals(status, result.getString("status"))
        assertEquals(instant(result), instant(appReads(id, status).last()))
        assertEquals(1, writes(id).count { it.getInt("http") == 200 })
        val requests = events()
        val committed = requests.indexOfFirst {
            it.getString("method") == "POST" && it.getString("path").contains("/$id/") && it.getInt("http") == 200
        }
        assertTrue("The device must GET after changing this row", committed >= 0 && requests.drop(committed + 1).any {
            it.getString("method") == "GET" && it.getInt("http") == 200
        })
        return result
    }

    private fun appReadAfterChange(id: String, status: String): JSONObject {
        compose.waitUntil(20_000) { appReads(id, status).isNotEmpty() }
        val result = readRows().getValue(id)
        assertEquals(status, result.getString("status"))
        assertEquals(instant(result), instant(appReads(id, status).last()))
        return result
    }

    private fun assertCardText(id: String, value: String) {
        list.performScrollToKey(id)
        assertTrue("Missing '$value' in reminder card $id",
            compose.onAllNodes(hasText(value, substring = true) and
                hasAnyAncestor(hasTestTag("native-reminder-$id")), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty())
    }

    private fun assertCardTextAbsent(id: String, value: String) {
        list.performScrollToKey(id)
        assertTrue("Unexpected '$value' in reminder card $id",
            compose.onAllNodes(hasText(value, substring = true) and
                hasAnyAncestor(hasTestTag("native-reminder-$id")), useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty())
    }

    private fun preview(): Instant {
        val utc = compose.onNode(hasText("服务端时间（UTC）：", substring = true), useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        val at = Instant.parse(utc.substringAfter("："))
        compose.onNodeWithText("设备时间（$deviceZone）：${deviceTime(at, "yyyy-MM-dd HH:mm:ss")}").assertExists()
        return at
    }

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

    private fun openHistoryReminders(id: String, title: String) {
        click("native-workbench-reminders")
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("历史") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("历史").performClick()
        compose.waitUntil(20_000) { position(id) >= 0 }
        list.performScrollToKey(id)
        compose.onNodeWithText(title).assertIsDisplayed()
    }

    private fun showCurrent() {
        list.performScrollToIndex(0)
        compose.onNodeWithText("当前").performClick()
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
        assertCardText(early, "待处理")
        assertCardText(early, deviceTime(instant(snapshot.getValue(early))))
        assertCardText(snoozed, "已延后")
        list.performScrollToIndex(0)
        compose.onNodeWithText("按时间").performClick()
        assertTrue("Expected cross-state time order",
            position(snoozed) in 0 until position(early) && position(early) < position(late))
        list.performScrollToIndex(0)
        compose.onNodeWithText("历史").performClick()
        list.performScrollToKey(historical)
        compose.onNodeWithText("归档清点").assertIsDisplayed()
        assertEquals(-1, position(early))
        assertCardText(historical, "已忽略")
    }

    @Test
    fun presetSnoozeWritesAndReopensTheSameServerRow() {
        val title = "预设延后检查"
        val id = create(title, 1)
        val before = stateAndTime(readRows())
        openReminders(id, title)
        rowAction(id, title, "延后")
        val start = Instant.now()
        compose.onNodeWithText("30 分钟").performClick()
        confirm.performClick()
        val changed = appReadAfterWrite(id, "Snoozed")
        val at = instant(changed)
        assertTrue("Expected the 30 minute preset: $at", !at.isBefore(start.plusSeconds(1798)) &&
            !at.isAfter(Instant.now().plusSeconds(1802)))
        assertEquals(at, Instant.parse(writes(id).single().getString("target")))
        val reads = appReads(id, "Snoozed").size
        click("native-workbench-tasks")
        openReminders(id, title)
        compose.waitUntil(20_000) { appReads(id, "Snoozed").size > reads }
        assertEquals(at, instant(appReads(id, "Snoozed").last()))
        assertEquals(before - id, stateAndTime(readRows()) - id)
        observe("preset-reopened", "id" to id, "utc" to at.toString(), "reads" to appReads(id, "Snoozed").size)
    }

    @Test
    fun customDelayMatchesBothPreviewClocksAndRejectsPastInput() {
        val title = "自定义延后检查"
        val id = create(title, 2)
        openReminders(id, title)
        rowAction(id, title, "延后")
        val input = compose.onNode(hasSetTextAction())
        input.performTextReplacement("-5")
        confirm.assertIsNotEnabled()
        assertTrue(writes(id).isEmpty())
        Espresso.closeSoftKeyboard()
        compose.onNodeWithText("明天").performClick()
        val tomorrow = preview()
        assertEquals(Instant.now().atZone(deviceZone).toLocalDate().plusDays(1), tomorrow.atZone(deviceZone).toLocalDate())
        val before = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        input.performTextReplacement("47")
        Espresso.closeSoftKeyboard()
        val target = preview()
        assertTrue("Custom 47 minute target $target", !target.isBefore(before.plusSeconds(47 * 60L)) &&
            !target.isAfter(Instant.now().plusSeconds(47 * 60L)))
        confirm.performClick()
        val changed = appReadAfterWrite(id, "Snoozed")
        assertEquals(target, instant(changed))
        assertCardText(id, deviceTime(target))
        observe("custom-preview", "id" to id, "previewUtc" to target.toString(),
            "deviceTime" to deviceTime(target), "readUtc" to instant(changed).toString())
    }

    @Test
    fun dismissMovesOnlyTheSelectedRowToHistoryForBothReaders() {
        val id = create("待忽略检查", 4)
        create("保留对照", 5)
        val before = stateAndTime(readRows())
        openReminders(id, "待忽略检查")
        rowAction(id, "待忽略检查", "忽略")
        val changed = appReadAfterWrite(id, "Dismissed")
        assertEquals(before.getValue(id).second, instant(changed))
        assertEquals(before - id, stateAndTime(readRows()) - id)
        expectText("提醒已忽略")
        assertEquals("Dismissed ID remains on active screen", -1, position(id))
        list.performScrollToIndex(0)
        compose.onNodeWithText("历史").performClick()
        assertCardText(id, "已忽略")
        observe("dismissed-history", "id" to id, "peerStatus" to changed.getString("status"))
    }

    @Test
    fun failedWritePreservesCustomInputAndAllowsOneSuccessfulRetry() {
        val id = create("延后重试检查", 7)
        val before = stateAndTime(readRows())
        openReminders(id, "延后重试检查")
        rowAction(id, "延后重试检查", "延后")
        compose.onNode(hasSetTextAction()).performTextReplacement("37")
        Espresso.closeSoftKeyboard()
        qa("l06?action=fail-write")
        confirm.performClick()
        compose.waitUntil(20_000) { writes(id).any { it.getInt("http") == 503 && !it.getBoolean("forwarded") } }
        val failed = writes(id).single()
        assertFalse("The pre-forward failure must not be treated as forwarded", failed.getBoolean("forwarded"))
        assertEquals(503, failed.getInt("http"))
        assertEquals(before, stateAndTime(readRows()))
        compose.onNode(hasSetTextAction()).assertTextContains("37")
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("HTTP 503", substring = true) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
        }
        val target = preview()
        confirm.performClick()
        assertEquals(target, instant(appReadAfterWrite(id, "Snoozed")))
        assertEquals(listOf(503, 200), writes(id).map { it.getInt("http") })
        assertEquals(listOf(false, true), writes(id).map { it.getBoolean("forwarded") })
        assertEquals(before - id, stateAndTime(readRows()) - id)
        observe("write-retry", "id" to id, "utc" to target.toString())
    }

    @Test
    fun committedDismissWithFailedGetKeepsLastListAndRetryDoesNotWriteAgain() {
        val id = create("回读故障检查", 11)
        openReminders(id, "回读故障检查")
        qa("l06?action=fail-read")
        rowAction(id, "回读故障检查", "忽略")
        compose.waitUntil(20_000) { events().any { it.getString("method") == "GET" && it.getInt("http") == 503 } }
        assertEquals("Dismissed", readRows().getValue(id).getString("status"))
        list.performScrollToKey(id)
        compose.onNodeWithText("回读故障检查").assertIsDisplayed()
        observe("committed-read-failed", "id" to id, "uiIndex" to position(id), "peerStatus" to "Dismissed")
        compose.onNode(hasText("列表读取失败", substring = true)).assertExists()
        compose.onNodeWithText("重试读取").performClick()
        appReadAfterWrite(id, "Dismissed")
        compose.waitUntil(10_000) { position(id) == -1 }
        assertEquals(1, writes(id).size)
        compose.onNodeWithText("历史").performClick()
        assertCardText(id, "已忽略")
    }

    @Test
    fun offlineKeepsLastReadAndReconnectRefreshesTheOtherReadersChange() {
        val title = "重新联网检查"
        val id = create(title, 13)
        openReminders(id, title)
        val network = requireNotNull(instrumentation.targetContext.getSystemService(ConnectivityManager::class.java))
        assertEquals("disabled", airplaneMode("").trim())
        compose.waitUntil(20_000) { network.activeNetwork != null }
        val initial = instant(readRows().getValue(id))
        try {
            qa("l06?action=offline")
            airplaneMode("enable")
            compose.waitUntil(15_000) { network.activeNetwork == null }
            // Only the observer can reach the fixed API while the device is disconnected.
            request("calendar/reminders/$id/dismiss", JSONObject())
            assertEquals("Dismissed", readRows().getValue(id).getString("status"))
            compose.onNodeWithContentDescription("刷新").performClick()
            list.performScrollToKey(id)
            compose.onNodeWithText(title).assertIsDisplayed()
            assertTrue(appReads(id, "Dismissed").isEmpty())
            observe("offline-before-reconnect", "activeNetwork" to false, "id" to id, "lastReadUtc" to initial.toString())
        } finally {
            qa("l06?action=online")
            airplaneMode("disable")
            compose.waitUntil(30_000) { network.activeNetwork != null }
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
        compose.waitUntil(20_000) { appReads(id, "Dismissed").isNotEmpty() || android.os.SystemClock.elapsedRealtime() >= deadline }
        assertTrue("No refreshed GET for dismissed row $id after the emulator reconnected", appReads(id, "Dismissed").isNotEmpty())
        compose.waitUntil(10_000) { position(id) == -1 }
        compose.onNodeWithText("历史").performClick()
        assertCardText(id, "已忽略")
        assertTrue(writes(id).isEmpty())
    }

    @Test
    fun committedSnoozeWithLostReceiptIsReconciledBeforeAnyRetryWrite() {
        val title = "回执丢失延后"
        val id = create(title, 21)
        openReminders(id, title)
        rowAction(id, title, "延后")
        compose.onNodeWithText("30 分钟").performClick()
        val target = preview()
        qa("l06?action=drop-write-response")
        confirm.performClick()
        compose.waitUntil(20_000) { writes(id).any { it.optBoolean("dropped") } }
        assertEquals(1, writes(id).size)
        compose.waitUntil(20_000) {
            compose.onAllNodes(
                (hasText("无法连接服务器", substring = true) or hasText("结果未知", substring = true)) and
                    hasAnyAncestor(isDialog()),
            ).fetchSemanticsNodes().isNotEmpty()
        }
        val committed = readRows().getValue(id)
        assertEquals("Snoozed", committed.getString("status"))
        assertEquals(target, instant(committed))
        // The response was lost after the server commit. The next confirmation must
        // read the same row first and end the draft instead of posting again.
        confirmPendingOrNormal()
        compose.waitUntil(20_000) { appReads(id, "Snoozed").isNotEmpty() }
        assertEquals(1, writes(id).size)
        assertEquals(target, instant(readRows().getValue(id)))
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("延后提醒") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isEmpty()
        }
        assertCardText(id, "已延后")
        observe("lost-receipt-committed", "id" to id, "utc" to target.toString(),
            "writes" to writes(id).size, "reads" to appReads(id, "Snoozed").size)
    }

    @Test
    fun lostReceiptThenPeerDismissShowsLatestStateWithoutRestoringTheOldDraft() {
        val title = "回执丢失后忽略"
        val id = create(title, 22)
        val original = instant(readRows().getValue(id))
        openReminders(id, title)
        rowAction(id, title, "延后")
        compose.onNodeWithText("30 分钟").performClick()
        val snoozeTarget = preview()
        qa("l06?action=drop-write-response")
        confirm.performClick()
        compose.waitUntil(20_000) { writes(id).any { it.optBoolean("dropped") } }
        assertEquals(1, writes(id).size)
        compose.waitUntil(20_000) {
            compose.onAllNodes(
                (hasText("无法连接服务器", substring = true) or hasText("结果未知", substring = true)) and
                    hasAnyAncestor(isDialog()),
            ).fetchSemanticsNodes().isNotEmpty()
        }
        request("calendar/reminders/$id/dismiss", JSONObject())
        val peer = readRows().getValue(id)
        assertEquals("Dismissed", peer.getString("status"))
        assertEquals(snoozeTarget, instant(peer))
        // A retry must GET first. The peer's Dismissed state wins; the old Snoozed
        // draft must not be posted over it.
        confirmPendingOrNormal()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("延后提醒") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isEmpty()
        }
        assertEquals(1, writes(id).size)
        val latest = readRows().getValue(id)
        assertEquals("Dismissed", latest.getString("status"))
        assertEquals(snoozeTarget, instant(latest))
        compose.waitUntil(10_000) { position(id) == -1 }
        compose.onNodeWithText("历史").performClick()
        assertCardText(id, "已忽略")
        observe("lost-receipt-peer-dismissed", "id" to id, "originalUtc" to original.toString(),
            "snoozeTargetUtc" to snoozeTarget.toString(), "peerStatus" to latest.getString("status"),
            "writes" to writes(id).size)
    }

    @Test
    fun gateway504AfterCommittedSnoozeIsReconciledBeforeAnyRetryWrite() {
        val title = "网关 504 延后"
        val id = create(title, 25)
        openReminders(id, title)
        rowAction(id, title, "延后")
        compose.onNodeWithText("30 分钟").performClick()
        val target = preview()
        qa("l06?action=gateway-504")
        confirm.performClick()
        compose.waitUntil(20_000) {
            writes(id).any { it.getInt("http") == 504 && it.getBoolean("forwarded") }
        }
        assertEquals(1, writes(id).size)
        val first = writes(id).single()
        assertEquals(504, first.getInt("http"))
        assertEquals(200, first.getInt("upstreamHttp"))
        assertTrue(first.getBoolean("forwarded"))
        assertTrue(first.getBoolean("gateway504"))
        val committed = readRows().getValue(id)
        assertEquals("Snoozed", committed.getString("status"))
        assertEquals(target, instant(committed))
        compose.waitUntil(20_000) {
            compose.onAllNodes(
                (hasText("结果未知", substring = true) or hasText("HTTP 504", substring = true)) and
                    hasAnyAncestor(isDialog()),
            ).fetchSemanticsNodes().isNotEmpty()
        }
        val unknownShown = compose.onAllNodes(
            hasText("结果未知", substring = true) and hasAnyAncestor(isDialog()),
        ).fetchSemanticsNodes().isNotEmpty()
        val definiteFailureShown = compose.onAllNodes(
            hasText("服务器返回 HTTP 504", substring = true) and hasAnyAncestor(isDialog()),
        ).fetchSemanticsNodes().isNotEmpty()
        observe("gateway-504-result", "id" to id, "utc" to target.toString(),
            "writes" to writes(id).size, "unknownShown" to unknownShown,
            "definiteFailureShown" to definiteFailureShown)
        // A 504 can arrive after the upstream commit. The next confirmation must
        // GET this row and end the draft instead of posting the old target again.
        confirmPendingOrNormal()
        compose.waitUntil(20_000) { appReads(id, "Snoozed").isNotEmpty() }
        assertEquals(1, writes(id).size)
        assertTrue("HTTP 504 must be shown as an unknown result", unknownShown)
        assertFalse("HTTP 504 must not be shown as a definite write failure", definiteFailureShown)
        assertEquals(target, instant(readRows().getValue(id)))
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("延后提醒") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isEmpty()
        }
        assertCardText(id, "已延后")
        observe("gateway-504-reconciled", "id" to id, "utc" to target.toString(),
            "writes" to writes(id).size, "reads" to appReads(id, "Snoozed").size)
    }

    @Test
    fun sameDefaultNetworkCapabilityRecoveryReadsPeerChangeWithoutAnyWrite() {
        val title = "同网能力恢复"
        val peerTitle = "同网恢复对照"
        val id = create(title, 23)
        val peerId = create(peerTitle, 24)
        openReminders(id, title)
        assertEquals("disabled", airplaneMode("").trim())
        compose.waitUntil(20_000) { connectivity.activeNetwork != null }
        val network = requireNotNull(connectivity.activeNetwork)
        compose.waitUntil(30_000) {
            capabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
        val before = requireNotNull(capabilities(network))
        assertTrue("The same-network case requires a Wi-Fi default", before.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        var blocked = false
        try {
            qa("l06?action=offline")
            setWanBlocked(true)
            blocked = true
            shell("cmd connectivity reevaluate")
            waitForCapability(network, NetworkCapabilities.NET_CAPABILITY_VALIDATED, false)
            assertEquals("The WAN cut must not replace the default network", network, connectivity.activeNetwork)
            compose.onNodeWithContentDescription("刷新").performClick()
            compose.waitUntil(20_000) {
                events().any { event -> event.getString("method") == "GET" && event.getInt("http") == 503 }
            }
            compose.onNode(hasText("列表读取失败", substring = true)).assertExists()
            // The fixed API is on loopback. It must stay usable while Android has
            // no internet validation on this same Wi-Fi network.
            qa("l06?action=online")
            request("calendar/reminders/$id/dismiss", JSONObject())
            assertEquals("Dismissed", readRows().getValue(id).getString("status"))
            assertFalse("The WAN cut must clear internet validation",
                requireNotNull(capabilities(network)).hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            compose.onNodeWithText("重试读取").performClick()
            compose.waitUntil(20_000) { appReads(id, "Dismissed").isNotEmpty() }
            // This peer update lands after the manual local read, so only the
            // capability recovery can make the app perform the next GET.
            request("calendar/reminders/$peerId/dismiss", JSONObject())
            assertEquals("Dismissed", readRows().getValue(peerId).getString("status"))
            val peerReadsBeforeRecovery = appReads(peerId, "Dismissed").size
            assertEquals(0, peerReadsBeforeRecovery)
            setWanBlocked(false)
            blocked = false
            val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
            while (capabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true &&
                android.os.SystemClock.elapsedRealtime() < deadline
            ) {
                shell("cmd connectivity reevaluate")
                Thread.sleep(500)
            }
            assertTrue("The same Network object must regain validation",
                capabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            assertEquals("The default Network object must stay the same", network, connectivity.activeNetwork)
            assertTrue("The Wi-Fi association must stay the same",
                requireNotNull(capabilities(network)).hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            compose.waitUntil(20_000) { appReads(peerId, "Dismissed").size > peerReadsBeforeRecovery }
            assertTrue("The recovery must not write the app's old rows", writes(id).isEmpty())
            assertTrue("The recovery must not write the peer row", writes(peerId).isEmpty())
            compose.waitUntil(10_000) { position(peerId) == -1 }
            compose.onNodeWithText("历史").performClick()
            assertCardText(peerId, "已忽略")
            observe("same-network-recovery", "network" to network.toString(), "peerId" to peerId,
                "peerReads" to appReads(peerId, "Dismissed").size, "appWrites" to 0)
        } finally {
            qa("l06?action=online")
            if (blocked) setWanBlocked(false)
        }
    }

    @Test
    fun restoringExpiredHistoryKeepsTheSameOpenMissedRowWithoutDelivery() {
        val title = "过期恢复检查"
        val original = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(3, ChronoUnit.HOURS)
        val id = createAt(title, original)
        request("calendar/reminders/$id/dismiss", JSONObject())
        assertEquals("Dismissed", readRows().getValue(id).getString("status"))

        openHistoryReminders(id, title)
        rowAction(id, title, "恢复")
        val restored = appReadAfterWrite(id, "Open")

        assertEquals(id, restored.getString("id"))
        assertEquals(original, instant(restored))
        assertTrue("The expired restore must return isMissed=true", restored.getBoolean("isMissed"))
        assertEquals(1, rawRows().count { it.getString("id") == id })
        assertTrue("Expired restore must not create a delivery record", deliveries(id).isEmpty())

        showCurrent()
        compose.waitUntil(20_000) { position(id) >= 0 }
        assertCardText(id, "已错过")

        val secondSession = readRows().getValue(id)
        assertEquals("Open", secondSession.getString("status"))
        assertEquals(original, instant(secondSession))
        assertTrue(secondSession.getBoolean("isMissed"))

        val repeated = restoreAsReader(id)
        assertEquals(id, repeated.getString("id"))
        assertEquals("Open", repeated.getString("status"))
        assertEquals(original, instant(repeated))
        assertTrue(repeated.getBoolean("isMissed"))
        assertEquals(1, rawRows().count { it.getString("id") == id })
        assertEquals("Restore must never schedule a replacement row", 1, writes(id).count { it.getInt("http") == 200 })
        assertTrue("Repeated restore must not queue delivery", deliveries(id).isEmpty())
        observe("restore-expired", "id" to id, "utc" to original.toString(),
            "writes" to writes(id).size, "deliveries" to deliveries(id).size)
    }

    @Test
    fun peerRestoredExpiredReminderRendersMissedOnTheActiveList() {
        val title = "过期展示检查"
        val original = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(3, ChronoUnit.HOURS)
        val id = createAt(title, original)
        request("calendar/reminders/$id/dismiss", JSONObject())
        val restored = restoreAsReader(id)
        assertEquals("Open", restored.getString("status"))
        assertEquals(original, instant(restored))
        assertTrue(restored.getBoolean("isMissed"))

        openReminders(id, title)
        assertCardText(id, "已错过")
        assertTrue(deliveries(id).isEmpty())
        observe("restore-missed-display", "id" to id, "utc" to original.toString())
    }

    @Test
    fun reschedulingRestoredExpiredReminderKeepsTheIdAndClearsMissed() {
        val title = "恢复后改期检查"
        val original = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(3, ChronoUnit.HOURS)
        val id = createAt(title, original)
        request("calendar/reminders/$id/dismiss", JSONObject())

        openHistoryReminders(id, title)
        rowAction(id, title, "恢复")
        assertTrue(appReadAfterWrite(id, "Open").getBoolean("isMissed"))

        showCurrent()
        compose.waitUntil(20_000) { position(id) >= 0 }
        rowAction(id, title, "延后")
        compose.onNodeWithText("30 分钟").performClick()
        val before = Instant.now()
        confirm.performClick()
        val changed = appReadAfterChange(id, "Snoozed")

        assertEquals(id, changed.getString("id"))
        assertFalse("A future reschedule must clear isMissed", changed.getBoolean("isMissed"))
        assertTrue("Expected a future time", instant(changed).isAfter(before.plusSeconds(29 * 60L)))
        assertEquals(1, rawRows().count { it.getString("id") == id })
        assertCardText(id, "已延后")
        assertCardTextAbsent(id, "已错过")
        assertTrue("Not due yet, so nothing may be queued", deliveries(id).isEmpty())
        observe("restore-rescheduled", "id" to id, "originalUtc" to original.toString(),
            "newUtc" to instant(changed).toString())
    }

    @Test
    fun restoringFutureOriginalKeepsTheTimeAndDoesNotQueueEarly() {
        val title = "未来恢复检查"
        val original = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(3, ChronoUnit.HOURS)
        val id = createAt(title, original)
        request("calendar/reminders/$id/dismiss", JSONObject())
        assertEquals("Dismissed", readRows().getValue(id).getString("status"))

        openHistoryReminders(id, title)
        rowAction(id, title, "恢复")
        val restored = appReadAfterWrite(id, "Open")

        assertEquals(id, restored.getString("id"))
        assertEquals("Restore must not reschedule the original time", original, instant(restored))
        assertFalse(restored.getBoolean("isMissed"))
        assertEquals(1, rawRows().count { it.getString("id") == id })
        assertTrue("A future original time must not be delivered early", deliveries(id).isEmpty())

        showCurrent()
        compose.waitUntil(20_000) { position(id) >= 0 }
        assertCardText(id, "待处理")
        assertCardTextAbsent(id, "已错过")
        observe("restore-future", "id" to id, "utc" to original.toString(),
            "writes" to writes(id).size, "deliveries" to deliveries(id).size)
    }

    @Test
    fun lostRestoreReceiptReconcilesByGetBeforeAnyRetryPost() {
        val title = "恢复回执丢失检查"
        val original = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(3, ChronoUnit.HOURS)
        val id = createAt(title, original)
        request("calendar/reminders/$id/dismiss", JSONObject())

        openHistoryReminders(id, title)
        qa("l06?action=drop-write-response")
        rowAction(id, title, "恢复")
        compose.waitUntil(20_000) { writes(id).any { it.optBoolean("dropped") } }
        assertEquals(1, writes(id).size)
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("上次写请求结果未知，尚未重复提交。")).fetchSemanticsNodes().isNotEmpty()
        }
        val committed = readRows().getValue(id)
        assertEquals("Open", committed.getString("status"))
        assertEquals(original, instant(committed))
        assertTrue(committed.getBoolean("isMissed"))

        compose.onNodeWithText("核对并重试").performClick()
        compose.waitUntil(20_000) { appReads(id, "Open").isNotEmpty() }
        assertEquals("The retry must reconcile, not POST again", 1, writes(id).size)
        assertEquals(1, rawRows().count { it.getString("id") == id })
        showCurrent()
        compose.waitUntil(20_000) { position(id) >= 0 }
        assertCardText(id, "已错过")
        assertTrue(deliveries(id).isEmpty())
        observe("restore-lost-receipt", "id" to id, "utc" to original.toString(),
            "writes" to writes(id).size, "reads" to appReads(id, "Open").size)
    }

    @Test
    fun restoreWithFailedGetStaysInHistoryUntilTheRetryRead() {
        val title = "恢复回读失败检查"
        val original = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(3, ChronoUnit.HOURS)
        val id = createAt(title, original)
        request("calendar/reminders/$id/dismiss", JSONObject())

        openHistoryReminders(id, title)
        qa("l06?action=fail-read")
        rowAction(id, title, "恢复")
        compose.waitUntil(20_000) {
            events().any { it.getString("method") == "GET" && it.getInt("http") == 503 }
        }
        assertEquals("Open", readRows().getValue(id).getString("status"))
        assertEquals(1, writes(id).size)
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("列表读取失败", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue("The old Dismissed row must stay visible until a GET succeeds", position(id) >= 0)

        compose.onNodeWithText("重试读取").performClick()
        compose.waitUntil(20_000) { appReads(id, "Open").isNotEmpty() }
        showCurrent()
        compose.waitUntil(20_000) { position(id) >= 0 }
        assertCardText(id, "已错过")
        assertEquals(1, writes(id).size)
        assertEquals(1, rawRows().count { it.getString("id") == id })
        assertTrue(deliveries(id).isEmpty())
        observe("restore-read-failed", "id" to id, "utc" to original.toString(),
            "writes" to writes(id).size, "reads" to appReads(id, "Open").size)
    }

    private fun airplaneMode(command: String): String {
        val fd = instrumentation.uiAutomation.executeShellCommand("cmd connectivity airplane-mode $command")
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
    }
}
