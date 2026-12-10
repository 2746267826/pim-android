package com.pim.app.ui.settings

import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.pim.app.ui.components.PimSection
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import com.pim.app.ui.components.PimRecordingPill
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimAppTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * L11 component readback. The confirmed requirement names settings, cards, inputs, menus,
 * dialogs and error/disabled states; each is rendered through the product theme and sampled
 * from the actual pixels instead of relying only on token assertions.
 */
class AppearanceSurfaceCoverageTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun darkCardInputErrorAndDisabledStatesReadBackAsBlackSurfaces() {
        compose.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PimSection("卡片", Modifier.testTag("sample-card")) {
                        Text("卡片内容")
                    }
                    OutlinedTextField(
                        value = "",
                        onValueChange = {},
                        label = { Text("输入") },
                        modifier = Modifier.fillMaxWidth().testTag("sample-input"),
                    )
                    PimStatusBanner(
                        "错误提示",
                        PimStatusTone.Error,
                        Modifier.testTag("sample-error"),
                    )
                    OutlinedButton(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.testTag("sample-disabled"),
                    ) {
                        Text("禁用操作")
                    }
                }
            }
        }
        compose.waitForIdle()

        listOf("sample-card", "sample-input", "sample-error", "sample-disabled")
            .forEach(::assertMostlyPureBlack)
        compose.onNodeWithText("错误提示").assertIsDisplayed()
        compose.onNodeWithTag("sample-disabled").assertIsNotEnabled()
    }

    @Test
    fun darkDropdownMenuSurfaceReadsBackAsBlack() {
        compose.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    DropdownMenu(
                        expanded = true,
                        onDismissRequest = {},
                        modifier = Modifier.testTag("sample-menu"),
                    ) {
                        DropdownMenuItem(text = { Text("菜单项") }, onClick = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("sample-menu").assertIsDisplayed()
        assertMostlyPureBlack("sample-menu")
    }

    @Test
    fun darkAlertDialogSurfaceReadsBackAsBlack() {
        compose.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    AlertDialog(
                        onDismissRequest = {},
                        modifier = Modifier.testTag("sample-dialog"),
                        title = { Text("弹窗") },
                        text = { Text("弹窗内容") },
                        confirmButton = {
                            TextButton(onClick = {}) { Text("确定") }
                        },
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("sample-dialog").assertIsDisplayed()
        assertMostlyPureBlack("sample-dialog")
    }

    @Test
    fun darkSelectedNavigationIndicatorUsesPureBlack() {
        compose.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                NavigationBar(
                    modifier = Modifier.fillMaxWidth().testTag("sample-nav"),
                    containerColor = Color(0xFF303030),
                ) {
                    NavigationBarItem(
                        selected = true,
                        onClick = {},
                        icon = { Box(Modifier.size(24.dp)) },
                        label = { Text("笔记") },
                        modifier = Modifier.testTag("sample-nav-item"),
                    )
                }
            }
        }
        compose.waitForIdle()

        val pixels = compose.onNodeWithTag("sample-nav-item").captureToImage().toPixelMap()
        val black = Color(0xFF000000).toArgb()
        val container = Color(0xFF303030).toArgb()
        var blackPixels = 0
        var containerPixels = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                when (pixels[x, y].toArgb()) {
                    black -> blackPixels += 1
                    container -> containerPixels += 1
                }
            }
        }
        Log.i(
            "PimL11Evidence",
            "selected-nav black=$blackPixels container=$containerPixels total=${pixels.width * pixels.height}",
        )
        assertTrue("selected navigation indicator must contain #000000", blackPixels > 100)
        assertTrue("navigation container must remain distinguishable", containerPixels > 100)
    }

    @Test
    fun darkRecordingFloatingPillReadsBackAsBlack() {
        val session = RecordingSession(
            id = "l11-recording-session",
            createdAtMillis = 0,
            phase = RecordingPhase.Recording,
            noteId = "l11-recording-note",
        )
        compose.setContent {
            PimAppTheme(appearance = AppearanceMode.Dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    PimRecordingPill(
                        state = RecordingState(session = session),
                        noteTitle = "L11 录音",
                        onPauseOrResume = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("recording-pill").assertIsDisplayed()
        assertMostlyPureBlack("recording-pill")
    }

    private fun assertMostlyPureBlack(tag: String) {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        val black = Color(0xFF000000).toArgb()
        val insetX = maxOf(2, pixels.width / 10)
        val insetY = maxOf(2, pixels.height / 10)
        val stepX = maxOf(1, pixels.width / 16)
        val stepY = maxOf(1, pixels.height / 16)
        var total = 0
        var blackPixels = 0
        var y = insetY
        while (y < pixels.height - insetY) {
            var x = insetX
            while (x < pixels.width - insetX) {
                total += 1
                if (pixels[x, y].toArgb() == black) blackPixels += 1
                x += stepX
            }
            y += stepY
        }
        val ratio = if (total == 0) 0.0 else blackPixels.toDouble() / total
        Log.i(
            "PimL11Evidence",
            "$tag pure-black samples=$blackPixels/$total ratio=$ratio",
        )
        assertTrue("$tag expected mostly #000000, got $blackPixels/$total", ratio >= 0.6)
    }
}
