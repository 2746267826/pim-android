package com.pim.app.ui.theme

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.pim.app.mobile.sync.UsageOutboxRecoveryPreview
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.components.LegacyOutboxClaimDialog
import com.pim.app.ui.components.PimButton
import com.pim.app.ui.components.PimFactChip
import com.pim.app.ui.components.PimFloatingSurface
import com.pim.app.ui.components.PimRecordingEntry
import com.pim.app.ui.components.PimRecordingPill
import com.pim.app.ui.components.PimSection
import com.pim.app.ui.components.PimStatusBanner
import com.pim.app.ui.components.PimStatusTone
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * O03 visual component acceptance / O03 视觉组件验收.
 *
 * Locks reachable, disabled and semantics readback behaviour of the existing
 * Material3 and Pim components under [PimTheme]. This file adds no production
 * behaviour: it only reads back what the current components already expose.
 */
class O03VisualComponentAcceptanceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun pimButtonDisabledStateReadbackAndButtonRole() {
        var enabled by mutableStateOf(false)
        var clicks = 0
        composeRule.setContent {
            PimTheme {
                PimButton(
                    onClick = { clicks++ },
                    enabled = enabled,
                    modifier = Modifier.testTag("o03-button"),
                ) { Text("保存") }
            }
        }

        composeRule.onNodeWithTag("o03-button")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertHeightIsAtLeast(48.dp)
        assertEquals(
            Role.Button,
            composeRule.onNodeWithTag("o03-button")
                .fetchSemanticsNode().config[SemanticsProperties.Role],
        )

        composeRule.runOnIdle { enabled = true }
        composeRule.onNodeWithTag("o03-button")
            .assertIsEnabled()
            .assertHasClickAction()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, clicks) }

        composeRule.runOnIdle { enabled = false }
        composeRule.onNodeWithTag("o03-button").assertIsNotEnabled()
    }

    @Test
    fun factChipMergesLabelAndValueIntoOneSemanticsNode() {
        composeRule.setContent {
            PimTheme {
                PimFactChip("待传总数", "15", Modifier.testTag("o03-chip"))
            }
        }

        val node = composeRule.onNodeWithTag("o03-chip")
        node.assertIsDisplayed().assertTextContains("待传总数").assertTextContains("15")
        assertEquals(
            listOf("待传总数", "15"),
            node.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text },
        )
    }

    @Test
    fun statusBannerMergesTextAsPoliteLiveRegionForEveryTone() {
        val cases = listOf(
            PimStatusTone.Info to "O03 信息提示",
            PimStatusTone.Success to "O03 保存成功",
            PimStatusTone.Warning to "O03 等待上传",
            PimStatusTone.Error to "O03 连接失败",
        )
        composeRule.setContent {
            PimTheme {
                Column {
                    cases.forEachIndexed { index, (tone, message) ->
                        PimStatusBanner(message, tone, Modifier.testTag("o03-banner-$index"))
                    }
                }
            }
        }

        cases.forEachIndexed { index, (_, message) ->
            val node = composeRule.onNodeWithTag("o03-banner-$index")
            node.assertIsDisplayed().assertTextContains(message)
            val config = node.fetchSemanticsNode().config
            assertEquals(LiveRegionMode.Polite, config[SemanticsProperties.LiveRegion])
            assertEquals(listOf(message), config[SemanticsProperties.Text].map { it.text })
        }
    }

    @Test
    fun sectionAndFloatingSurfaceExposeTheirContent() {
        composeRule.setContent {
            PimTheme {
                Column {
                    PimSection("O03 分区标题", modifier = Modifier.testTag("o03-section")) {
                        Text("O03 分区正文")
                    }
                    PimFloatingSurface(Modifier.testTag("o03-floating")) {
                        Text("O03 浮层正文", Modifier.padding(16.dp))
                    }
                }
            }
        }

        composeRule.onNodeWithTag("o03-section").assertIsDisplayed()
        composeRule.onNodeWithText("O03 分区标题").assertIsDisplayed()
        composeRule.onNodeWithText("O03 分区正文").assertIsDisplayed()
        composeRule.onNodeWithTag("o03-floating").assertIsDisplayed()
        composeRule.onNodeWithText("O03 浮层正文").assertIsDisplayed()
    }

    @Test
    fun materialSwitchReportsToggleAndDisabledState() {
        var checked by mutableStateOf(false)
        var enabled by mutableStateOf(true)
        var changes = 0
        composeRule.setContent {
            PimTheme {
                Switch(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        changes++
                    },
                    enabled = enabled,
                    modifier = Modifier.testTag("o03-switch"),
                )
            }
        }

        composeRule.onNodeWithTag("o03-switch")
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertIsOff()
        composeRule.onNodeWithTag("o03-switch").performClick()
        composeRule.onNodeWithTag("o03-switch").assertIsOn()
        composeRule.runOnIdle { assertEquals(1, changes) }

        composeRule.runOnIdle { enabled = false }
        composeRule.onNodeWithTag("o03-switch").assertIsNotEnabled().assertIsOn()
    }

    @Test
    fun recordingPillExpandedExposesPhaseAwareControlsAndWaveformLabel() {
        var pauses = 0
        var state by mutableStateOf(
            RecordingState(
                session = recordingSession(RecordingPhase.Recording),
                peaks = listOf(0.25f, 0.5f),
            )
        )
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            PimTheme {
                PimRecordingPill(
                    state = state,
                    noteTitle = "O03 访谈",
                    onPauseOrResume = { pauses++ },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.onNodeWithTag("recording-title").assertTextEquals("O03 访谈")
        composeRule.onNodeWithTag("recording-duration").assertTextEquals("00:00:01")
        composeRule.onNodeWithTag("recording-state").assertTextContains("录音中", substring = true)
        composeRule.onNodeWithTag("recording-pill-waveform", useUnmergedTree = true)
            .assertContentDescriptionEquals("实际音频输入波形")
        composeRule.onNodeWithContentDescription("暂停录音").assertExists()
        composeRule.onNodeWithContentDescription("收起录音控件").assertExists()
        composeRule.onNodeWithTag("recording-pause-resume")
            .assertHasClickAction()
            .assertIsEnabled()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, pauses) }

        composeRule.runOnIdle {
            state = state.copy(session = recordingSession(RecordingPhase.Paused))
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("recording-state").assertTextEquals("已暂停")
        composeRule.onNodeWithTag("recording-pill-waveform", useUnmergedTree = true)
            .assertContentDescriptionEquals("录音已暂停")
        composeRule.onNodeWithContentDescription("继续录音").assertExists()
        composeRule.onNodeWithContentDescription("暂停录音").assertDoesNotExist()
    }

    @Test
    fun recordingPillCollapsedControlAnnouncesExpandAction() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            PimTheme {
                PimRecordingPill(
                    state = RecordingState(session = recordingSession(RecordingPhase.Recording)),
                    noteTitle = "O03 收起",
                    onPauseOrResume = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.onNodeWithTag("recording-collapse").assertHasClickAction().performClick()
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.onNodeWithTag("recording-pill-collapsed")
            .assertExists()
            .assertIsEnabled()
            .assertHasClickAction()
            .assertContentDescriptionContains("展开录音控件", substring = true)
        composeRule.onNodeWithTag("recording-title").assertDoesNotExist()

        composeRule.onNodeWithTag("recording-pill-collapsed").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("recording-title").assertTextEquals("O03 收起")
    }

    @Test
    fun recordingEntryDisabledStateFollowsCanRecord() {
        var canRecord by mutableStateOf(false)
        var starts = 0
        composeRule.setContent {
            PimTheme {
                Box {
                    PimRecordingEntry(
                        recording = RecordingState(),
                        activeOtherTitle = null,
                        canRecord = canRecord,
                        onRecord = { starts++ },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("recording-entry").assertExists()
        composeRule.onNodeWithTag("note-start-recording")
            .assertIsNotEnabled()
            .assertTextContains("开始录音")

        composeRule.runOnIdle { canRecord = true }
        composeRule.onNodeWithTag("note-start-recording")
            .assertIsEnabled()
            .assertHasClickAction()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, starts) }
    }

    @Test
    fun legacyOutboxClaimDialogConfirmAndCancelStayReachable() {
        var confirmed = 0
        var dismissed = 0
        composeRule.setContent {
            PimTheme {
                LegacyOutboxClaimDialog(
                    preview = UsageOutboxRecoveryPreview(
                        serverIdentity = "https://pim.example/api/v1/",
                        ownerId = "o03-owner",
                        ownerName = "O03 Owner",
                        pendingCount = 3,
                        earliestUtc = null,
                        latestUtc = null,
                    ),
                    onConfirm = { confirmed++ },
                    onDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithTag("legacy-outbox-claim-dialog").assertIsDisplayed()
        composeRule.onNodeWithText("确认发送历史手机使用记录").assertIsDisplayed()
        composeRule.onNodeWithText("取消").assertIsDisplayed()
        composeRule.onNodeWithTag("legacy-outbox-claim-confirm")
            .assertIsEnabled()
            .assertHasClickAction()
        composeRule.onNodeWithText("确认发送给此身份").assertIsDisplayed()

        composeRule.onNodeWithTag("legacy-outbox-claim-confirm").performClick()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.runOnIdle {
            assertEquals(1, confirmed)
            assertEquals(1, dismissed)
        }
    }

    private fun recordingSession(phase: RecordingPhase) = RecordingSession(
        id = "o03-recording-session",
        createdAtMillis = 1,
        phase = phase,
        currentSegment = 1,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 16_000)),
        noteId = "o03-note",
    )
}
