package com.pim.app.ui.permissions

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.provider.Settings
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
import org.junit.Assert.assertEquals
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
            previousMode = Regex("""GET_USAGE_STATS:\s*(\w+)""")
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
    fun statusRowOpensSystemSettingsAndRereadsUsageAccessOnReturn() {
        compose.onNodeWithTag("pim-nav-more").performClick()
        compose.onNodeWithTag("pim-more-status").performScrollTo().performClick()
        val rowTag = "status-permission-usage-access"
        val row = compose.onNodeWithTag(rowTag)
        row.performScrollTo().assertHasClickAction()
        awaitText(rowTag, "未就绪")
        row.assertTextContains("建议开启").performClick()
        grantInSystemSettingsAndReturn()
        awaitText(rowTag, "已就绪")
        row.assertTextContains("查看设置").assertIsDisplayed()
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
