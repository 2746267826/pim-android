package com.pim.app.notes

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.pim.app.recording.RecordingPermissionSetting
import com.pim.app.recording.RecordingPlaybackState
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingPermissions
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.components.PimRecordingEntry
import com.pim.app.ui.theme.PimTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RecordingPermissionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun missingMicrophoneShowsRequestInEditorAndSettingsEntry() {
        var requested = 0
        var settings: RecordingPermissionSetting? = null
        compose.setContent {
            PimTheme {
                RecordingPermissionNotice(
                    permissions = RecordingPermissions(microphoneGranted = false),
                    onRequest = { requested++ },
                    onOpenSettings = { settings = it },
                )
            }
        }

        compose.onNodeWithTag("recording-permission-notice").assertIsDisplayed()
        compose.onNodeWithText("麦克风权限", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("recording-permission-request").performClick()
        compose.onNodeWithTag("recording-permission-microphone-settings").performClick()
        assertEquals(1, requested)
        assertEquals(RecordingPermissionSetting.AppSettings, settings)
    }

    @Test fun missingNotificationPermissionOffersRequestAndNotificationSettings() {
        var requested = 0
        var settings: RecordingPermissionSetting? = null
        compose.setContent {
            PimTheme {
                RecordingPermissionNotice(
                    permissions = RecordingPermissions(notificationPermissionGranted = false),
                    onRequest = { requested++ },
                    onOpenSettings = { settings = it },
                )
            }
        }

        compose.onNodeWithText("通知权限", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("recording-permission-request").performClick()
        compose.onNodeWithTag("recording-permission-notification-settings").performClick()
        assertEquals(1, requested)
        assertEquals(RecordingPermissionSetting.NotificationSettings, settings)
    }

    @Test fun requestActionNamesOnlyTheMissingPermission() {
        compose.setContent {
            PimTheme {
                RecordingPermissionNotice(
                    permissions = RecordingPermissions(notificationPermissionGranted = false),
                    onRequest = {},
                    onOpenSettings = {},
                )
            }
        }

        compose.onNodeWithText("允许使用通知").assertIsDisplayed()
        compose.onNodeWithTag("recording-permission-request").assertIsDisplayed()
        compose.onNodeWithTag("recording-permission-microphone-settings").assertDoesNotExist()
    }

    @Test fun requestWaitsForTheCurrentNoteToBeSaved() {
        compose.setContent {
            PimTheme {
                RecordingPermissionNotice(
                    permissions = RecordingPermissions(microphoneGranted = false),
                    requestEnabled = false,
                    onRequest = {},
                    onOpenSettings = {},
                )
            }
        }

        compose.onNodeWithText("笔记保存完成后才能请求录音权限", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("recording-permission-request").assertIsNotEnabled()
        compose.onNodeWithTag("recording-permission-microphone-settings").performClick()
    }

    @Test fun globalNotificationSwitchAndChannelHaveSeparateSettingsActions() {
        var settings: RecordingPermissionSetting? = null
        compose.setContent {
            PimTheme {
                RecordingPermissionNotice(
                    permissions = RecordingPermissions(notificationsEnabled = false, channelEnabled = false),
                    onRequest = {},
                    onOpenSettings = { settings = it },
                )
            }
        }

        compose.onNodeWithText("系统通知总开关", substring = true).assertIsDisplayed()
        compose.onNodeWithText("录音状态通知渠道", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("recording-permission-request").assertDoesNotExist()
        compose.onNodeWithTag("recording-permission-notification-settings").performClick()
        assertEquals(RecordingPermissionSetting.NotificationSettings, settings)
        compose.onNodeWithTag("recording-permission-channel-settings").performClick()
        assertEquals(RecordingPermissionSetting.RecordingChannelSettings, settings)
    }

    @Test fun missingMicrophonePermissionKeepsTheEditedNoteAndShowsPermissionGuidance() {
        val document = NoteDocument.create()
            .withTitle("C18 拒绝后仍保留的笔记")
            .withBlocks(listOf(markdownBlock("录音拒绝后仍应保留的编辑内容")))
        var currentDocument = document
        val recordingAttempts = AtomicInteger()

        compose.setContent {
            PimTheme {
                NativeNotesScreen(
                    state = NotesState(
                        loaded = true,
                        entries = listOf(NoteEntry(document.id, document.title)),
                        documents = mapOf(document.id to document),
                        savedRevisions = mapOf(document.id to document.revision),
                    ),
                    selectedId = document.id,
                    recording = RecordingState(),
                    playback = RecordingPlaybackState(),
                    busy = false,
                    message = null,
                    recordingPermissions = RecordingPermissions(
                        microphoneGranted = false,
                        notificationPermissionGranted = false,
                        notificationsEnabled = false,
                        channelEnabled = false,
                    ),
                    materials = NoteMaterialsState(loaded = true),
                    onCreate = {},
                    onOpen = {},
                    readDocument = { currentDocument },
                    onProblem = {},
                    onChange = { _, change -> currentDocument = change(currentDocument) },
                    onRetry = {},
                    photoFile = { _, _ -> error("No photo") },
                    bodyPhotoLoader = testPimBodyPhotoSource(),
                    onInsertPhoto = { _, _, _ -> },
                    onRecord = { recordingAttempts.incrementAndGet() },
                    onPauseResume = {},
                    onFinish = {},
                    onPlaybackToggle = {},
                    onPlaybackSeek = { _, _ -> },
                    onPlaybackRate = {},
                    onExport = {},
                    onRetryMaterial = {},
                    onExportMaterial = {},
                )
            }
        }

        val markdownBlockId = document.blocks.single().string("id")
        compose.waitUntil(10_000) { editorReady(markdownBlockId) }
        compose.onNodeWithTag("note-start-recording").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { recordingAttempts.get() == 1 }

        assertEquals(1, recordingAttempts.get())
        assertEquals("C18 拒绝后仍保留的笔记", currentDocument.title)
        assertEquals("录音拒绝后仍应保留的编辑内容", currentDocument.blocks.single().string("text"))
        compose.onNodeWithTag("recording-permission-notice").assertIsDisplayed()
    }

    private fun editorReady(blockId: String): Boolean {
        val view = descendants(compose.activity.window.decorView)
            .filterIsInstance<OfflineMarkdownView>()
            .firstOrNull { it.blockId == blockId } ?: return false
        var ready: String? = null
        val latch = CountDownLatch(1)
        compose.runOnUiThread {
            view.evaluateJavascript("Boolean(window.PimEditor && typeof window.PimEditor.snapshot === 'function')") {
                ready = it
                latch.countDown()
            }
        }
        return latch.await(250, TimeUnit.MILLISECONDS) && ready == "true"
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else emptyList()

    @Test fun activeRecordingEntryUsesTheOtherNoteTitle() {
        var clicked = false
        compose.setContent {
            PimTheme {
                Box {
                    PimRecordingEntry(
                        recording = RecordingState(RecordingSession("session-1", 1, noteId = "note-1")),
                        activeOtherTitle = "访谈原稿",
                        canRecord = true,
                        onRecord = { clicked = true },
                    )
                }
            }
        }

        compose.onNodeWithTag("note-start-recording").assertTextContains("访谈原稿", substring = true).performClick()
        assertTrue(clicked)
    }

    @Test fun interruptedRecordingOffersContinueAndNewRecordingChoices() {
        var continued = 0
        var started = 0
        val session = RecordingSession(
            "session-1", 1,
            phase = RecordingPhase.Interrupted,
            chunks = listOf(RecordingChunk(1, 1, 16_000)),
            problem = RecordingProblem.Input,
            noteId = "note-1",
        )
        compose.setContent {
            PimTheme {
                Box {
                    PimRecordingEntry(
                        recording = RecordingState(session = session),
                        activeOtherTitle = null,
                        canRecord = true,
                        onRecord = { started++ },
                        onContinueInterrupted = { continued++ },
                        interruptedSession = session,
                    )
                }
            }
        }

        compose.onNodeWithTag("note-continue-interrupted-recording").assertIsDisplayed().performClick()
        compose.onNodeWithTag("note-start-recording").assertIsDisplayed().performClick()
        assertEquals(1, continued)
        assertEquals(1, started)
    }

    @Test fun conflictDialogOffersOpenOrContinueWithoutStartingAnotherRecording() {
        var opened = false
        var continued = false
        compose.setContent {
            PimTheme {
                ActiveRecordingConflictDialog(
                    title = "访谈原稿",
                    canOpenRecording = true,
                    onOpenRecording = { opened = true },
                    onContinueEditing = { continued = true },
                )
            }
        }

        compose.onNodeWithText("《访谈原稿》仍在录音", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("recording-conflict-continue").performClick()
        assertTrue(continued)
        assertFalse(opened)
    }

    @Test fun conflictDialogCanReturnToTheRecordingNote() {
        var opened = false
        compose.setContent {
            PimTheme {
                ActiveRecordingConflictDialog(
                    title = "访谈原稿",
                    canOpenRecording = true,
                    onOpenRecording = { opened = true },
                    onContinueEditing = {},
                )
            }
        }

        compose.onNodeWithTag("recording-conflict-open").assertIsDisplayed().performClick()
        assertTrue(opened)
    }
}
