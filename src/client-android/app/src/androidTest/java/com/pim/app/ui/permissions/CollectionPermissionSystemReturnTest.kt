package com.pim.app.ui.permissions

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import com.pim.app.keepalive.KeepAliveHealthReasons
import com.pim.app.keepalive.KeepAliveSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/** The OS settings activity and app lifecycle are real. Only the user grant is scripted. */
class CollectionPermissionSystemReturnTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val packageName = instrumentation.targetContext.packageName
    private val compose = createAndroidComposeRule<MainActivity>()
    private val usagePermission = object : ExternalResource() {
        private var previousMode = "default"

        override fun before() {
            val previous = shell("cmd appops get $packageName GET_USAGE_STATS")
            previousMode = Regex("""(?m)^GET_USAGE_STATS:\s*(\w+)""")
                .find(previous)?.groupValues?.get(1) ?: "default"
            setMode("ignore")
        }

        override fun after() {
            setMode(previousMode)
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(usagePermission).around(compose)

    @Test
    fun notificationAndRuntimePermissionRowsReachTheirSystemPagesAndReturn() {
        compose.onNodeWithTag("pim-nav-more").performClick()
        compose.onNodeWithTag("pim-more-status").performScrollTo().performClick()
        awaitText("status-permission-usage-access", "未就绪")
        for ((key, action) in listOf(
            "notification" to Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            "precise-location" to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "background-location" to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "activity-recognition" to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        )) {
            val row = compose.onNodeWithTag("status-permission-$key")
            verifySystemPage(action) { row.performScrollTo().performClick() }
            shell("input keyevent KEYCODE_BACK")
            waitForPackage(packageName)
            row.performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun statusRowOpensSystemSettingsAndRereadsUsageAccessOnReturn() {
        compose.onNodeWithTag("pim-nav-more").performClick()
        compose.onNodeWithTag("pim-more-status").performScrollTo().performClick()
        val rowTag = "status-permission-usage-access"
        val row = compose.onNodeWithTag(rowTag)
        row.performScrollTo().assertHasClickAction()
        awaitText(rowTag, "未就绪")
        verifySystemPage(Settings.ACTION_USAGE_ACCESS_SETTINGS) { row.assertTextContains("建议开启").performClick() }
        grantInSystemSettingsAndReturn()
        awaitText(rowTag, "已就绪")
        row.assertTextContains("查看设置").assertIsDisplayed()
    }

    @Test
    fun statusRereadsTheLocalKeepaliveReasonOnReturnFromSystemSettings() {
        val store = KeepAliveSettingsStore(instrumentation.targetContext)
        val reason = KeepAliveHealthReasons.ALARM_CLEARED
        val label = KeepAliveHealthReasons.label(reason)
        val wasRaised = reason in store.read().activeHealthReasons
        fun setReason(raised: Boolean) {
            val settings = store.read()
            val reasons = if (raised) settings.activeHealthReasons + reason else settings.activeHealthReasons - reason
            store.write(settings.copy(activeHealthReasons = reasons))
        }
        try {
            setReason(false)
            compose.onNodeWithTag("pim-nav-more").performClick()
            compose.onNodeWithTag("pim-more-status").performScrollTo().performClick()
            val tag = "status-permission-usage-access"
            awaitText(tag, "未就绪")
            for (raised in listOf(true, false)) {
                verifySystemPage(Settings.ACTION_USAGE_ACCESS_SETTINGS) {
                    compose.onNodeWithTag(tag).performScrollTo().performClick()
                }
                setReason(raised)
                shell("input keyevent KEYCODE_BACK")
                waitForPackage(packageName)
                val reasonText = hasTestTag("status-keepalive-health-text") and hasText(label, substring = true)
                compose.waitUntil(10_000) { compose.onAllNodes(reasonText).fetchSemanticsNodes().isNotEmpty() == raised }
            }
        } finally {
            if (instrumentation.uiAutomation.rootInActiveWindow?.packageName == "com.android.settings") shell("input keyevent KEYCODE_BACK")
            setReason(wasRaised)
        }
    }

    @Test
    fun batteryRequestGrantsExemptionAndReadyRowOpensSystemList() {
        val power = requireNotNull(instrumentation.targetContext.getSystemService(PowerManager::class.java))
        val initiallyExempt = power.isIgnoringBatteryOptimizations(packageName)
        val automation = instrumentation.uiAutomation
        val previousFlags = automation.serviceInfo.flags
        val tag = "status-permission-battery-optimization"
        try {
            shell("cmd deviceidle whitelist -$packageName")
            compose.waitUntil(10_000) { !power.isIgnoringBatteryOptimizations(packageName) }
            compose.onNodeWithTag("pim-nav-more").performClick()
            compose.onNodeWithTag("pim-more-status").performScrollTo().performClick()
            awaitText(tag, "未就绪")
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = previousFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            verifySystemPage(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) {
                compose.onNodeWithTag(tag).performScrollTo().assertTextContains("去授权").performClick()
            }

            var allow: AccessibilityNodeInfo? = null
            compose.waitUntil(10_000) {
                val root = automation.rootInActiveWindow
                if (root?.packageName == "com.android.settings") {
                    allow = root.findAccessibilityNodeInfosByViewId("android:id/button1")
                        .firstOrNull { it.isEnabled && it.isClickable }
                }
                allow != null
            }
            assertTrue("System exemption dialog must accept the positive button", requireNotNull(allow).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            compose.waitUntil(10_000) { power.isIgnoringBatteryOptimizations(packageName) && automation.rootInActiveWindow?.packageName == packageName }
            awaitText(tag, "已就绪")
            verifySystemPage(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) {
                compose.onNodeWithTag(tag).performScrollTo().assertTextContains("查看设置").performClick()
            }
            shell("input keyevent KEYCODE_BACK")
            compose.waitUntil(10_000) { automation.rootInActiveWindow?.packageName == packageName }
            awaitText(tag, "已就绪")
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = previousFlags }
            if (automation.rootInActiveWindow?.packageName == "com.android.settings") shell("input keyevent KEYCODE_BACK")
            val restore = if (initiallyExempt) "+" else "-"
            shell("cmd deviceidle whitelist $restore$packageName")
        }
    }

    @Test
    fun todayRereadsPermissionCountAfterRealSystemSettingsReturns() {
        val tag = "today-local-status"
        compose.onNodeWithTag(tag).assertIsDisplayed()
        awaitText(tag, "项待处理")
        val chip = compose.onNodeWithTag(tag)
        val label = chip.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        val before = Regex("""(\d+) 项待处理""").find(label)!!.groupValues[1].toInt()
        compose.activityRule.scenario.onActivity { activity ->
            activity.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        grantInSystemSettingsAndReturn()
        val expected = if (before == 1) "采集已就绪" else "${before - 1} 项待处理"
        awaitText(tag, expected)
        chip.assertIsDisplayed().assertTextContains("本机状态 · $expected")
    }

    private fun grantInSystemSettingsAndReturn() {
        val automation = instrumentation.uiAutomation
        // The hosted AOSP-derived API 34 image uses com.android.settings.
        try {
            compose.waitUntil(10_000) { automation.rootInActiveWindow?.packageName == "com.android.settings" }
            setMode("allow")
        } finally {
            if (automation.rootInActiveWindow?.packageName == "com.android.settings") {
                shell("input keyevent KEYCODE_BACK")
            }
        }
        compose.waitUntil(10_000) { automation.rootInActiveWindow?.packageName == packageName }
    }

    private fun verifySystemPage(action: String, launch: () -> Unit) {
        val filter = IntentFilter(action).apply {
            if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS || action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) {
                addDataScheme("package")
            }
        }
        val monitor = instrumentation.addMonitor(filter, null, false)
        try {
            launch()
            waitForPackage("com.android.settings")
            assertTrue("Expected Settings intent $action", monitor.hits > 0)
            android.util.Log.i("P04Acceptance", "Settings foreground with expected action=$action")
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun waitForPackage(expected: String) {
        compose.waitUntil(10_000) { instrumentation.uiAutomation.rootInActiveWindow?.packageName == expected }
    }

    private fun awaitText(tag: String, text: String) {
        val matcher = hasTestTag(tag) and hasText(text, substring = true)
        compose.waitUntil(15_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun setMode(mode: String) {
        assertEquals("", shell("cmd appops set $packageName GET_USAGE_STATS $mode").trim())
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
}
