package com.pim.app.notes

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pim.app.recording.RecordingArchive
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPermissions
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPlaybackState
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.components.PimRecordingPill
import com.pim.app.ui.theme.PimTheme
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class C07RecordingControlUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun C07WideEditorPinsRecordingControlToTopRightForEveryPhase() {
        val document = NoteDocument.create().withTitle("C07 宽屏笔记")
        var recording by mutableStateOf(recordingState(document.id))
        renderEditor(document, 1200.dp, 800.dp) { recording }

        val editor = bounds("note-editor-area")
        val active = bounds("recording-pill")
        assertTrue("宽屏录音控件应位于编辑区右上方", active.right > editor.left + editor.width * 0.75f)
        assertTrue("宽屏录音控件应贴右侧", active.right <= editor.right && editor.right - active.right < editor.width * 0.05f)
        assertTrue("宽屏录音控件不能压到顶栏", active.top >= editor.top && active.top - editor.top < editor.height * 0.1f)

        val phases = listOf(
            recording.session!!.copy(phase = RecordingPhase.Paused),
            recording.session!!.copy(phase = RecordingPhase.Interrupted, problem = RecordingProblem.Input),
            recording.session!!.copy(phase = RecordingPhase.Completed, problem = null),
        )
        phases.forEach { session ->
            compose.runOnIdle { recording = recording.copy(session = session, autoResumed = false) }
            compose.mainClock.advanceTimeByFrame()
            val current = bounds("recording-pill")
            assertTrue("所有录音阶段都应贴右侧", abs(current.right - active.right) < 1f)
            assertTrue("所有录音阶段都应保持在编辑区顶部", abs(current.top - active.top) < 1f)
        }
        compose.runOnIdle {
            recording = recording.copy(
                session = recording.session!!.copy(phase = RecordingPhase.Recording),
                autoResumed = true,
            )
        }
        compose.mainClock.advanceTimeByFrame()
        val resumed = bounds("recording-pill")
        assertTrue("自动续接状态也应贴右侧", abs(resumed.right - active.right) < 1f)
        assertTrue("自动续接状态也应保持在编辑区顶部", abs(resumed.top - active.top) < 1f)
    }

    @Test fun C07NarrowEditorPinsRecordingControlToBottomLeftAndKeepsInsertionIndependent() {
        val document = NoteDocument.create().withTitle("C07 窄屏笔记")
        renderEditor(document, 400.dp, 800.dp) { recordingState(document.id) }

        val editor = bounds("note-editor-area")
        val control = bounds("recording-pill")
        assertTrue("窄屏录音控件应位于编辑区左下方", control.left < editor.left + editor.width * 0.25f)
        assertTrue("窄屏录音控件应贴左侧", control.left >= editor.left && control.left - editor.left < editor.width * 0.1f)
        assertTrue("窄屏录音控件应贴底部", control.bottom <= editor.bottom && editor.bottom - control.bottom < editor.height * 0.1f)
        assertTrue("窄屏录音控件不能遮住独立插入入口", control.right < bounds("note-insert-menu").left)

        compose.onNodeWithTag("note-dock").assertExists()
        compose.onNodeWithTag("note-insert-menu").assertExists()
        compose.onNode(hasTestTag("recording-pill") and hasAnyAncestor(hasTestTag("note-dock"))).assertDoesNotExist()
        compose.onNode(hasTestTag("recording-entry") and hasAnyAncestor(hasTestTag("note-dock"))).assertDoesNotExist()
    }

    @Test fun C07ContinueResumesDisplayedInterruptedSessionNotLatest() {
        val document = NoteDocument.create().withTitle("C07 归属").withBlocks(listOf(inkBlock(320f)))
        val displayed = session(document.id).copy(
            id = UUID.randomUUID().toString(),
            createdAtMillis = 1,
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Input,
            currentSegment = 1,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 16_000)),
        )
        val later = session(document.id).copy(
            id = UUID.randomUUID().toString(),
            createdAtMillis = 2,
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Input,
            currentSegment = 1,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 32_000)),
        )
        var recording by mutableStateOf(
            RecordingState(session = displayed, archives = listOf(RecordingArchive(later.id, later))),
        )
        var continued: RecordingSession? = null
        compose.mainClock.autoAdvance = false
        renderEditor(document, 1200.dp, 800.dp, onContinueRecording = { continued = it }) { recording }
        advanceFrames(2)

        compose.onNodeWithTag("recording-title", useUnmergedTree = true)
            .assertTextEquals(document.title)
        compose.onNodeWithTag("recording-duration", useUnmergedTree = true)
            .assertTextEquals("00:00:01")
        compose.onNodeWithTag("recording-state", useUnmergedTree = true)
            .assertTextContains("录音已中断", substring = true)
        compose.onNodeWithTag("recording-continue").assertExists().performClick()
        compose.mainClock.autoAdvance = true
        compose.waitUntil(5_000) { continued != null }
        assertEquals("继续按钮必须续接浮层展示的 A", displayed.id, continued?.id)
        compose.runOnIdle {
            assertEquals(RecordingPhase.Interrupted, later.phase)
            assertEquals(later, recording.archives.single().session)
        }
    }

    @Test fun C07WideExpandedDoesNotOverlapBodyViewportAtDefaultSize() {
        val document = NoteDocument.create().withTitle("C07 长正文")
            .withBlocks(List(24) { index -> markdownBlock("第 $index 段用于验证宽屏正文滚动后的视口边界。") })
        compose.mainClock.autoAdvance = false
        renderEditor(document, 1200.dp, 800.dp) { recordingState(document.id) }
        advanceFrames(2)

        val pill = bounds("recording-pill")
        val viewport = bounds("note-document")
        assertFalse("展开浮层不能与正文视口相交", pill.overlaps(viewport))
        assertTrue("正文视口必须从浮层下方开始", viewport.top >= pill.bottom)

        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("note-document-end"))
        compose.mainClock.autoAdvance = false
        if (compose.onAllNodesWithTag("recording-pill-collapsed").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("recording-pill-collapsed").performClick()
        }
        advanceFrames(1)
        compose.onNodeWithTag("recording-title", useUnmergedTree = true).assertExists()
        val scrolledPill = bounds("recording-pill")
        val scrolledViewport = bounds("note-document")
        assertFalse("正文滚动后浮层仍不能与视口相交", scrolledPill.overlaps(scrolledViewport))
        assertTrue("光标避让所用的视口必须保持在浮层下方", scrolledViewport.top >= scrolledPill.bottom)
    }

    @Test fun C07Narrow320LongTitleKeepsRecordingControlAndInsertEntryOperable() {
        val document = NoteDocument.create()
            .withTitle("C07 窄屏长标题" + "用于验证录音控件与插入入口边界".repeat(8))
        compose.mainClock.autoAdvance = false
        renderEditor(document, 320.dp, 800.dp) { recordingState(document.id) }
        advanceFrames(2)

        val editor = bounds("note-editor-area")
        val control = bounds("recording-pill")
        val insert = bounds("note-insert-menu")
        assertFalse("窄屏录音控件不能与插入入口相交", control.overlaps(insert))
        assertTrue("窄屏录音控件应保持在插入入口左侧", control.right <= insert.left)
        assertTrue("窄屏录音控件仍应贴左侧", control.left - editor.left < editor.width * 0.1f)
        assertTrue("窄屏录音控件仍应贴底部", editor.bottom - control.bottom < editor.height * 0.1f)

        compose.onNodeWithTag("recording-collapse").assertHasClickAction().performClick()
        advanceFrames(1)
        compose.onNodeWithTag("recording-pill-collapsed")
            .assertExists()
            .assertHasClickAction()
            .performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithTag("recording-pill-collapsed").performClick()
        advanceFrames(1)
        compose.onNodeWithTag("recording-title", useUnmergedTree = true).assertExists()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("note-insert-menu").assertHasClickAction().performClick()
        compose.onNodeWithTag("note-insert-photo").assertExists()
    }

    @Test fun C07Narrow320InterruptedShowsDurationAndStatusWithAllActions() {
        val document = NoteDocument.create().withTitle("C07 窄屏可续中断")
        val interrupted = session(document.id).copy(
            id = UUID.randomUUID().toString(),
            createdAtMillis = 1,
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Input,
            currentSegment = 1,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 16_000)),
        )
        var continued: RecordingSession? = null
        var startedNoteId: String? = null
        compose.mainClock.autoAdvance = false
        renderEditor(
            document,
            320.dp,
            800.dp,
            onContinueRecording = { continued = it },
            onRecord = { startedNoteId = it },
        ) { RecordingState(session = interrupted) }
        advanceFrames(3)

        val pill = bounds("recording-pill")
        val insert = bounds("note-insert-menu")
        val viewport = bounds("note-document")
        assertFalse("窄屏可续中断浮层不能与插入入口相交", pill.overlaps(insert))
        assertTrue("窄屏浮层应保持在插入入口左侧", pill.right <= insert.left)
        assertFalse("窄屏展开浮层不能与正文视口相交", pill.overlaps(viewport))
        assertTrue("窄屏正文视口必须结束在浮层上方", viewport.bottom <= pill.top)

        compose.onNodeWithTag("recording-title", useUnmergedTree = true)
            .assertTextEquals(document.title)
        val duration = compose.onNodeWithTag("recording-duration", useUnmergedTree = true)
            .assertTextEquals("00:00:01")
            .fetchSemanticsNode().boundsInRoot
        val state = compose.onNodeWithTag("recording-state", useUnmergedTree = true)
            .assertTextEquals("录音已中断 · 可继续")
            .fetchSemanticsNode().boundsInRoot
        listOf("recording-duration" to duration, "recording-state" to state).forEach { (tag, text) ->
            assertTrue(
                "$tag 必须完整落在浮层内",
                text.left >= pill.left && text.right <= pill.right &&
                    text.top >= pill.top && text.bottom <= pill.bottom,
            )
            assertTrue("$tag 必须有可读尺寸", text.width > 0f && text.height > 0f)
        }
        compose.onNodeWithTag("recording-pill-waveform", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("recording-continue").assertHasClickAction().assertIsEnabled()
        compose.onNodeWithTag("note-start-recording").assertHasClickAction().assertIsEnabled()
        compose.onNodeWithTag("recording-collapse").assertHasClickAction().assertIsEnabled()

        fun ensureExpanded() {
            if (compose.onAllNodesWithTag("recording-pill-collapsed").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("recording-pill-collapsed").performClick()
                compose.mainClock.advanceTimeByFrame()
            }
        }
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("note-start-recording").performClick()
        compose.waitUntil(15_000) { startedNoteId == document.id }
        compose.waitForIdle()
        ensureExpanded()
        compose.onNodeWithTag("recording-continue").performClick()
        compose.waitUntil(15_000) { continued != null }
        assertEquals(interrupted.id, continued?.id)
        compose.waitForIdle()
        ensureExpanded()
        compose.onNodeWithTag("recording-collapse").performClick()
        assertCollapsedCircle()
        assertTrue(
            "折叠后应释放窄屏正文视口预留",
            bounds("note-document").bottom > viewport.bottom,
        )
        compose.onNodeWithTag("note-insert-menu").assertHasClickAction().assertIsEnabled().performClick()
        compose.onNodeWithTag("note-insert-photo").assertExists()
    }

    @Test fun C07BodyAndOverlayContinueAgreeOnDisplayedSession() {
        val document = NoteDocument.create().withTitle("C07 正文续录目标")
            .withBlocks(listOf(inkBlock(320f)))
        val displayed = session(document.id).copy(
            id = UUID.randomUUID().toString(),
            createdAtMillis = 1,
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Input,
            currentSegment = 1,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 16_000)),
        )
        val later = session(document.id).copy(
            id = UUID.randomUUID().toString(),
            createdAtMillis = 2,
            phase = RecordingPhase.Interrupted,
            problem = RecordingProblem.Input,
            currentSegment = 1,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 32_000)),
        )
        var recording by mutableStateOf(
            RecordingState(session = displayed, archives = listOf(RecordingArchive(later.id, later))),
        )
        val continued = mutableListOf<RecordingSession>()
        compose.mainClock.autoAdvance = false
        renderEditor(
            document,
            1200.dp,
            800.dp,
            onContinueRecording = { continued += it },
            fullScreen = true,
        ) { recording }
        advanceFrames(3)

        compose.onNodeWithTag("recording-title", useUnmergedTree = true)
            .assertTextEquals(document.title)
        compose.onNodeWithTag("recording-duration", useUnmergedTree = true)
            .assertTextEquals("00:00:01")
        compose.onNodeWithTag("recording-state", useUnmergedTree = true)
            .assertTextEquals("录音已中断 · 可继续")

        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("note-document").performScrollToIndex(0)
        compose.mainClock.autoAdvance = false
        advanceFrames(1)
        compose.onNodeWithTag("note-interrupted-recording")
            .assertIsDisplayed()
            .assertTextContains("00:00:01", substring = true)
        compose.onNodeWithTag("note-continue-interrupted-recording-label", useUnmergedTree = true)
            .assertTextContains("00:00:01", substring = true)
        val viewportHeight = bounds("note-document").height
        assertTrue("正文视口必须有可见高度，实际 $viewportHeight", viewportHeight > 0f)

        compose.onNodeWithTag("note-continue-interrupted-recording-alert")
            .assertIsDisplayed()
            .performClick()
        compose.mainClock.autoAdvance = true
        compose.waitUntil(15_000) { continued.size == 1 }
        assertEquals("正文提示必须续接浮层展示的 A", displayed.id, continued.single().id)
        compose.waitForIdle()

        if (compose.onAllNodesWithTag("recording-pill-collapsed").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("recording-pill-collapsed").performClick()
            compose.mainClock.advanceTimeByFrame()
        }
        compose.onNodeWithTag("recording-continue").performClick()
        compose.waitUntil(15_000) { continued.size == 2 }
        assertEquals(
            "正文与浮层的继续动作必须指向同一条会话 A",
            listOf(displayed.id, displayed.id),
            continued.map { it.id },
        )
        compose.runOnIdle {
            assertEquals(RecordingPhase.Interrupted, later.phase)
            assertEquals(later, recording.archives.single().session)
        }
    }

    @Test fun C07ExpandedShowsOwningTitleDurationAndLatestPhase() {
        val session = session(noteId = UUID.randomUUID().toString())
        var state by mutableStateOf(RecordingState(session = session, peaks = listOf(.25f, .5f, .75f), autoResumed = true))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            PimTheme {
                PimRecordingPill(state, "访谈原稿", onPauseOrResume = {})
            }
        }
        compose.mainClock.advanceTimeByFrame()

        compose.onNodeWithTag("recording-title").assertTextEquals("访谈原稿")
        compose.onNodeWithTag("recording-duration").assertTextEquals("00:00:03")
        compose.onNodeWithTag("recording-state").assertTextContains("已自动续接", substring = true)
        compose.onNodeWithTag("recording-pill-waveform", useUnmergedTree = true).assertExists()

        listOf(
            session.copy(phase = RecordingPhase.Paused) to "已暂停",
            session.copy(phase = RecordingPhase.Interrupted, problem = RecordingProblem.Input) to "录音已中断",
            session.copy(phase = RecordingPhase.Completed, problem = null) to "录音已保存本机",
        ).forEach { (next, label) ->
            compose.runOnIdle { state = state.copy(session = next, autoResumed = false) }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("recording-title").assertTextEquals("访谈原稿")
            compose.onNodeWithTag("recording-state").assertTextContains(label, substring = true)
        }
    }

    @Test fun C07FiveSecondIdleCollapsesToWaveformCircleAndTapRestartsTheWindow() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            PimTheme {
                PimRecordingPill(recordingState(UUID.randomUUID().toString()), "C07 闲置收起", onPauseOrResume = {})
            }
        }
        advanceFrames(2)
        compose.onNodeWithTag("recording-title").assertExists()

        compose.mainClock.advanceTimeBy(4_900)
        advanceFrames(1)
        compose.onNodeWithTag("recording-title").assertExists()
        compose.mainClock.advanceTimeBy(100)
        advanceFrames(1)
        assertCollapsedCircle()

        compose.onNodeWithTag("recording-pill-collapsed").performClick()
        advanceFrames(1)
        compose.onNodeWithTag("recording-title").assertExists()
        compose.mainClock.advanceTimeBy(4_900)
        advanceFrames(1)
        compose.onNodeWithTag("recording-title").assertExists()
        compose.mainClock.advanceTimeBy(100)
        advanceFrames(1)
        assertCollapsedCircle()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun C07KeyboardActivationRestoresTheCircleAndRestartsTheIdleWindow() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            PimTheme {
                PimRecordingPill(recordingState(UUID.randomUUID().toString()), "C07 键盘恢复", onPauseOrResume = {})
            }
        }
        advanceFrames(2)
        compose.mainClock.advanceTimeBy(5_000)
        advanceFrames(1)
        assertCollapsedCircle()

        compose.onNodeWithTag("recording-pill-collapsed")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithTag("recording-pill-collapsed")
            .performKeyInput { pressKey(Key.Enter) }
        advanceFrames(1)
        compose.onNodeWithTag("recording-title").assertExists()

        compose.mainClock.advanceTimeBy(4_900)
        advanceFrames(1)
        compose.onNodeWithTag("recording-title").assertExists()
        compose.mainClock.advanceTimeBy(100)
        advanceFrames(1)
        assertCollapsedCircle()
        compose.onNodeWithTag("recording-pill-collapsed")
            .assertContentDescriptionContains("展开录音控件", substring = true)
    }

    @Test fun C07ManualCollapseIsImmediate() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            PimTheme {
                PimRecordingPill(recordingState(UUID.randomUUID().toString()), "C07 手动收起", onPauseOrResume = {})
            }
        }
        advanceFrames(1)

        compose.onNodeWithTag("recording-collapse").performClick()
        advanceFrames(1)
        compose.onNodeWithTag("recording-pill-collapsed").assertExists()
        compose.onNodeWithTag("recording-title").assertDoesNotExist()
        compose.mainClock.advanceTimeBy(6_000)
        advanceFrames(1)
        compose.onNodeWithTag("recording-pill-collapsed").assertExists()
    }

    @Test fun C07WideFormatToolbarDoesNotOverlapBodyViewport() {
        val document = NoteDocument.create().withTitle("C07 宽屏工具栏")
            .withBlocks(listOf(markdownBlock("宽屏正文块\n\n用于验证格式工具栏不会落进正文视口。")))
        val blockId = renderRichEditor(document, 1200.dp, 800.dp, density = 0.25f)
        focusRichEditor(blockId)
        ensureRecordingExpanded()
        compose.mainClock.autoAdvance = false
        advanceFrames(4)

        assertFormatToolbarAboveBody()
        compose.onNodeWithTag("recording-pill").assertExists()
        assertDockAndRecordingOperable()
    }

    @Test fun C07Narrow320FormatToolbarDoesNotOverlapBodyViewport() {
        val document = NoteDocument.create()
            .withTitle("C07 窄屏工具栏" + "长标题用于验证控件仍可操作".repeat(8))
            .withBlocks(listOf(markdownBlock("窄屏正文块\n\n格式工具栏应保持在正文视口之外。")))
        val blockId = renderRichEditor(document, 320.dp, 800.dp)
        focusRichEditor(blockId)
        ensureRecordingExpanded()
        compose.mainClock.autoAdvance = false
        advanceFrames(4)

        assertFormatToolbarAboveBody()
        assertDockAndRecordingOperable()
        assertFalse(
            "展开录音浮层不能与插入入口相交",
            bounds("recording-pill").overlaps(bounds("note-insert-menu")),
        )

        compose.onNodeWithTag("recording-collapse").assertHasClickAction().performClick()
        advanceFrames(4)
        assertCollapsedCircle()
        assertFormatToolbarAboveBody()
        assertDockAndRecordingOperable()
        compose.onNodeWithTag("recording-pill-collapsed").assertHasClickAction()
    }

    @Test fun C07LastLineCaretRevealsAboveFormatToolbar() {
        val ending = "末行必须滚到工具栏上方"
        val body = (1..36).joinToString("\n\n") { index ->
            "第 $index 段用于制造足够长的正文，验证末行光标避让。"
        } + "\n\n$ending"
        val document = NoteDocument.create().withTitle("C07 末行光标")
            .withBlocks(listOf(markdownBlock(body)))
        val blockId = renderRichEditor(document, 1200.dp, 800.dp, fullScreen = true)
        focusRichEditor(blockId)

        eval(
            blockId,
            """
            (() => {
              const root = document.querySelector('.tiptap');
              root.focus();
              const range = document.createRange();
              range.selectNodeContents(root);
              range.collapse(false);
              const selection = window.getSelection();
              selection.removeAllRanges();
              selection.addRange(range);
              return true;
            })()
            """.trimIndent(),
        )
        compose.waitUntil(15_000) {
            eval(blockId, "JSON.parse(window.PimEditor.snapshot(true)).before").contains(ending)
        }
        var observed = ""
        compose.waitUntil(15_000) {
            val caret = caretInRoot(blockId)
            val documentBounds = bounds("note-document")
            val toolsBounds = bounds("note-text-tools")
            val limit = minOf(documentBounds.bottom, toolsBounds.top)
            observed = "caret=$caret document=$documentBounds tools=$toolsBounds"
            caret.bottom > caret.top && caret.bottom <= limit + 1f
        }
        assertTrue("末行光标未被滚到工具栏上方：$observed", observed.isNotBlank())
        assertFormatToolbarAboveBody()
    }

    @Test fun C07WideFormatToolbarFirstFrameDoesNotOverlapBodyViewport() {
        val document = NoteDocument.create().withTitle("C07 宽屏工具栏首帧")
            .withBlocks(listOf(markdownBlock("宽屏正文块\n\n用于验证格式工具栏出现的第一帧就不会落进正文视口。")))
        val blockId = renderRichEditor(document, 1200.dp, 800.dp, density = 0.25f)
        compose.mainClock.autoAdvance = false
        assertTrue("聚焦前不应显示格式工具栏", !nodeExists("note-text-tools"))

        compose.onNodeWithTag("rich-markdown-$blockId")
            .performTouchInput { click(androidx.compose.ui.geometry.Offset(30f, 30f)) }
        eval(blockId, "document.querySelector('.tiptap').focus(); true")
        assertFormatToolbarClearOfBodyOnEveryFrame("宽屏")
        assertFormatToolbarAboveBody()
    }

    @Test fun C07Narrow320FormatToolbarFirstFrameDoesNotOverlapBodyViewport() {
        val document = NoteDocument.create().withTitle("C07 窄屏工具栏首帧")
            .withBlocks(listOf(markdownBlock("窄屏正文块\n\n格式工具栏出现的第一帧就必须缩小正文视口。")))
        val blockId = renderRichEditor(document, 320.dp, 800.dp)
        compose.mainClock.autoAdvance = false
        assertTrue("聚焦前不应显示格式工具栏", !nodeExists("note-text-tools"))

        compose.onNodeWithTag("rich-markdown-$blockId")
            .performTouchInput { click(androidx.compose.ui.geometry.Offset(30f, 30f)) }
        eval(blockId, "document.querySelector('.tiptap').focus(); true")
        assertFormatToolbarClearOfBodyOnEveryFrame("窄屏")
        assertFormatToolbarAboveBody()
        assertDockAndRecordingOperable()
    }

    @Test fun C07WideRecordingFirstAppearanceFrameDoesNotOverlapBodyViewport() {
        val document = NoteDocument.create().withTitle("C07 宽屏浮层首帧")
            .withBlocks(List(8) { index -> markdownBlock("第 $index 段正文用于验证宽屏浮层出现的第一帧。") })
        var recording by mutableStateOf(RecordingState())
        compose.mainClock.autoAdvance = false
        renderEditor(document, 1200.dp, 800.dp, density = 0.25f) { recording }
        advanceFrames(3)
        compose.onNodeWithTag("recording-entry").assertExists()
        assertFalse("没有录音会话时不应有录音浮层", nodeExists("recording-pill"))

        compose.runOnIdle { recording = recordingState(document.id) }
        var firstFrame = -1
        var checked = 0
        for (frame in 0 until 90) {
            compose.mainClock.advanceTimeByFrame()
            val pill = boundsOrNull("recording-pill") ?: continue
            if (firstFrame < 0) firstFrame = frame
            val viewport = bounds("note-document")
            assertFalse("宽屏浮层出现后第 $frame 帧不能与正文视口相交：pill=$pill viewport=$viewport", pill.overlaps(viewport))
            assertTrue("宽屏正文视口必须从浮层下方开始", viewport.top >= pill.bottom)
            checked++
            if (checked >= 8) break
        }
        assertTrue("宽屏展开浮层未出现", firstFrame >= 0)
        compose.onNodeWithTag("recording-title", useUnmergedTree = true).assertExists()
        val editor = bounds("note-editor-area")
        val active = bounds("recording-pill")
        assertTrue("宽屏录音控件应位于编辑区右上方", active.right > editor.left + editor.width * 0.75f)
        assertTrue("宽屏录音控件必须贴右侧", editor.right - active.right < editor.width * 0.05f)
        assertTrue("宽屏录音控件不能压到顶栏", active.top - editor.top < editor.height * 0.1f)
    }

    @Test fun C07Narrow320RecordingFirstExpandFrameDoesNotOverlapBodyViewport() {
        val document = NoteDocument.create()
            .withTitle("C07 窄屏浮层首帧" + "长标题用于验证展开首帧".repeat(8))
            .withBlocks(List(8) { index -> markdownBlock("第 $index 段正文用于验证窄屏浮层重新展开的第一帧。") })
        compose.mainClock.autoAdvance = false
        renderEditor(document, 320.dp, 800.dp) { recordingState(document.id) }
        advanceFrames(3)
        compose.onNodeWithTag("recording-title", useUnmergedTree = true).assertExists()

        compose.onNodeWithTag("recording-collapse").assertHasClickAction().performClick()
        advanceFrames(2)
        assertCollapsedCircle()
        val collapsedViewport = bounds("note-document")
        assertFalse("折叠波形圆也不能与正文视口相交", bounds("recording-pill").overlaps(collapsedViewport))

        var expandedFirstFrame = -1
        var expandedViewportBottom = 0f
        var expandedFrames = 0
        compose.onNodeWithTag("recording-pill-collapsed").performClick()
        for (frame in 0 until 90) {
            compose.mainClock.advanceTimeByFrame()
            val pill = boundsOrNull("recording-pill") ?: continue
            val viewport = bounds("note-document")
            val insert = bounds("note-insert-menu")
            assertFalse("窄屏第 $frame 帧录音控件不能与正文视口相交：pill=$pill viewport=$viewport", pill.overlaps(viewport))
            assertFalse("窄屏第 $frame 帧录音控件不能与插入入口相交：pill=$pill insert=$insert", pill.overlaps(insert))
            assertTrue("窄屏第 $frame 帧正文视口底边必须结束在浮层上方", viewport.bottom <= pill.top)
            if (nodeExists("recording-title", useUnmergedTree = true)) {
                if (expandedFirstFrame < 0) expandedFirstFrame = frame
                expandedViewportBottom = viewport.bottom
                expandedFrames++
                if (expandedFrames >= 8) break
            }
        }
        assertTrue("录音浮层未从波形圆重新展开", expandedFirstFrame >= 0)
        assertTrue(
            "重新展开后应重新预留底部空间",
            expandedViewportBottom < collapsedViewport.bottom,
        )
        compose.onNodeWithTag("recording-pause-resume").assertHasClickAction().assertIsEnabled()
        compose.onNodeWithTag("recording-collapse").assertHasClickAction().assertIsEnabled()

        compose.mainClock.advanceTimeBy(5_000)
        advanceFrames(2)
        assertCollapsedCircle()
        assertTrue(
            "闲置折叠后必须释放正文视口预留",
            bounds("note-document").bottom > expandedViewportBottom,
        )
        compose.onNodeWithTag("note-insert-menu").assertHasClickAction().assertIsEnabled()
    }

    @Test fun C07LastLineCaretStaysAboveToolbarOnFirstFrame() {
        val ending = "末行必须滚到工具栏上方"
        val body = (1..36).joinToString("\n\n") { index ->
            "第 $index 段用于制造足够长的正文，验证首帧光标避让。"
        } + "\n\n$ending"
        val document = NoteDocument.create().withTitle("C07 末行光标首帧")
            .withBlocks(listOf(markdownBlock(body)))
        val blockId = renderRichEditor(document, 1200.dp, 800.dp, fullScreen = true)
        compose.mainClock.autoAdvance = false

        compose.onNodeWithTag("rich-markdown-$blockId")
            .performTouchInput { click(androidx.compose.ui.geometry.Offset(30f, 30f)) }
        eval(
            blockId,
            """
            (() => {
              const root = document.querySelector('.tiptap');
              root.focus();
              const range = document.createRange();
              range.selectNodeContents(root);
              range.collapse(false);
              const selection = window.getSelection();
              selection.removeAllRanges();
              selection.addRange(range);
              return JSON.parse(window.PimEditor.snapshot(true)).focused;
            })()
            """.trimIndent(),
        )

        var toolbarFirstFrame = -1
        var settledFrames = 0
        var observed = ""
        for (frame in 0 until 240) {
            compose.mainClock.advanceTimeByFrame()
            val tools = boundsOrNull("note-text-tools") ?: continue
            if (toolbarFirstFrame < 0) toolbarFirstFrame = frame
            val viewport = bounds("note-document")
            assertTrue(
                "第 $frame 帧正文视口底边必须在工具栏上方：document=$viewport tools=$tools",
                viewport.bottom <= tools.top,
            )
            val caret = caretInRoot(blockId)
            val limit = minOf(viewport.bottom, tools.top)
            observed = "frame=$frame caret=$caret document=$viewport tools=$tools"
            if (caret.bottom > caret.top) {
                if (caret.bottom <= limit + 1f) settledFrames++ else settledFrames = 0
                if (settledFrames >= 3) break
            }
        }
        assertTrue("格式工具栏未在 240 帧内出现", toolbarFirstFrame >= 0)
        assertTrue(
            "末行光标未在工具栏首帧场景中滚到 min(note-document.bottom, note-text-tools.top) 之上：$observed",
            settledFrames >= 3,
        )
        assertFormatToolbarAboveBody()
    }

    private fun assertFormatToolbarClearOfBodyOnEveryFrame(label: String) {
        var firstFrame = -1
        var checked = 0
        for (frame in 0 until 240) {
            compose.mainClock.advanceTimeByFrame()
            val tools = boundsOrNull("note-text-tools") ?: continue
            if (firstFrame < 0) firstFrame = frame
            val viewport = bounds("note-document")
            assertTrue(
                "$label 第 $frame 帧（首帧 $firstFrame）正文视口底边必须在工具栏上方：" +
                    "document=$viewport tools=$tools",
                viewport.bottom <= tools.top,
            )
            assertFalse("$label 第 $frame 帧正文视口不能与工具栏相交", viewport.overlaps(tools))
            checked++
            if (checked >= 12) break
        }
        assertTrue("$label 格式工具栏未在 240 帧内出现", firstFrame >= 0)
    }

    private fun renderRichEditor(
        document: NoteDocument,
        width: Dp,
        height: Dp,
        fullScreen: Boolean = false,
        density: Float = 0.35f,
    ): String {
        val blockId = document.blocks.single().string("id")
        compose.mainClock.autoAdvance = true
        renderEditor(document, width, height, fullScreen = fullScreen, density = density) { recordingState(document.id) }
        compose.waitForIdle()
        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.waitUntil(15_000) { richWebOrNull(blockId) != null }
        compose.waitUntil(15_000) {
            eval(blockId, "Boolean(document.querySelector('.tiptap'))") == "true"
        }
        return blockId
    }

    private fun focusRichEditor(blockId: String) {
        compose.onNodeWithTag("rich-markdown-$blockId")
            .performTouchInput { click(androidx.compose.ui.geometry.Offset(30f, 30f)) }
        eval(blockId, "document.querySelector('.tiptap').focus(); true")
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-text-tools").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun ensureRecordingExpanded() {
        if (compose.onAllNodesWithTag("recording-pill-collapsed").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("recording-pill-collapsed").performClick()
        }
        compose.onNodeWithTag("recording-pill").assertExists()
    }

    private fun assertFormatToolbarAboveBody() {
        val documentBounds = bounds("note-document")
        val toolsBounds = bounds("note-text-tools")
        assertTrue(
            "正文视口底边必须在格式工具栏上方：document=$documentBounds tools=$toolsBounds",
            documentBounds.bottom <= toolsBounds.top,
        )
        assertFalse("正文视口不能与格式工具栏相交", documentBounds.overlaps(toolsBounds))
        compose.onNodeWithTag("note-text-tools").assertIsDisplayed()
        val boldBounds = bounds("note-format-bold")
        assertTrue(
            "加粗按钮必须完整落在可见工具栏内：bold=$boldBounds tools=$toolsBounds",
            boldBounds.width > 0f && boldBounds.height > 0f &&
                boldBounds.left >= toolsBounds.left && boldBounds.right <= toolsBounds.right &&
                boldBounds.top >= toolsBounds.top && boldBounds.bottom <= toolsBounds.bottom,
        )
        compose.onNodeWithTag("note-format-bold")
            .assertHeightIsAtLeast(48.dp)
            .assertHasClickAction()
            .assertIsEnabled()
            .performClick()
    }

    private fun assertDockAndRecordingOperable() {
        compose.onNodeWithTag("note-dock").assertIsDisplayed()
        compose.onNodeWithTag("note-insert-menu").assertIsDisplayed().assertHasClickAction().assertIsEnabled()
        if (compose.onAllNodesWithTag("recording-pill-collapsed").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("recording-pill-collapsed").assertHasClickAction().assertIsEnabled()
        } else {
            compose.onNodeWithTag("recording-pause-resume").assertHasClickAction().assertIsEnabled()
            compose.onNodeWithTag("recording-collapse").assertHasClickAction().assertIsEnabled()
        }
    }

    private fun eval(blockId: String, script: String): String {
        var result = ""
        val latch = CountDownLatch(1)
        compose.runOnUiThread {
            richWeb(blockId).evaluateJavascript(script) {
                result = it
                latch.countDown()
            }
        }
        check(latch.await(10, TimeUnit.SECONDS)) { "富文本编辑器未响应 JavaScript" }
        return result
    }

    private fun caretInRoot(blockId: String): Rect {
        val raw = eval(
            blockId,
            """
            (() => {
              const selection = window.getSelection();
              if (!selection || selection.rangeCount === 0) return null;
              const range = selection.getRangeAt(0).getBoundingClientRect();
              return {top: range.top, bottom: range.bottom};
            })()
            """.trimIndent(),
        )
        if (raw == "null") return Rect.Zero
        val caret = NoteJson.parseToJsonElement(raw).jsonObject
        val webOrigin = IntArray(2)
        val rootOrigin = IntArray(2)
        var scale = 1f
        compose.runOnIdle {
            richWeb(blockId).getLocationOnScreen(webOrigin)
            compose.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0).getLocationOnScreen(rootOrigin)
            scale = compose.activity.resources.displayMetrics.density
        }
        val top = webOrigin[1] + caret.getValue("top").jsonPrimitive.float * scale - rootOrigin[1]
        val bottom = webOrigin[1] + caret.getValue("bottom").jsonPrimitive.float * scale - rootOrigin[1]
        return Rect(0f, top, 0f, bottom)
    }

    private fun richWebOrNull(blockId: String): OfflineMarkdownView? =
        descendants(compose.activity.window.decorView)
            .filterIsInstance<OfflineMarkdownView>()
            .firstOrNull { it.blockId == blockId }

    private fun richWeb(blockId: String): OfflineMarkdownView =
        checkNotNull(richWebOrNull(blockId)) { "未找到富文本编辑器 $blockId" }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else emptyList()

    private fun renderEditor(
        document: NoteDocument,
        width: Dp,
        height: Dp,
        onContinueRecording: (RecordingSession) -> Unit = {},
        onRecord: (String) -> Unit = {},
        fullScreen: Boolean = false,
        density: Float = 0.35f,
        recordingState: @Composable () -> RecordingState,
    ) {
        compose.setContent {
            PimTheme {
                val editor: @Composable () -> Unit = {
                    NativeNotesScreen(
                        state = NotesState(
                            loaded = true,
                            entries = listOf(NoteEntry(document.id, document.title)),
                            documents = mapOf(document.id to document),
                            savedRevisions = mapOf(document.id to document.revision),
                        ),
                        selectedId = document.id,
                        recording = recordingState(),
                        busy = false,
                        message = null,
                        playback = RecordingPlaybackState(),
                        recordingPermissions = RecordingPermissions(),
                        materials = NoteMaterialsState(loaded = true),
                        onCreate = {},
                        onOpen = {},
                        readDocument = { document },
                        onProblem = {},
                        onChange = { _, _ -> },
                        onRetry = {},
                        photoFile = { _, _ -> error("No photo") },
                        bodyPhotoLoader = testPimBodyPhotoSource(),
                        onInsertPhoto = { _, _, _ -> },
                        onRecord = onRecord,
                        onPauseResume = {},
                        onFinish = {},
                        onPlaybackToggle = {},
                        onPlaybackSeek = { _, _ -> },
                        onPlaybackRate = {},
                        onExport = {},
                        onRetryMaterial = {},
                        onExportMaterial = {},
                        onContinueRecording = onContinueRecording,
                    )
                }
                if (fullScreen) {
                    editor()
                } else {
                    CompositionLocalProvider(LocalDensity provides Density(density = density, fontScale = 1f)) {
                        Box(Modifier.requiredSize(width, height)) {
                            editor()
                        }
                    }
                }
            }
        }
    }

    private fun recordingState(noteId: String) = RecordingState(
        session = session(noteId),
        peaks = listOf(.2f, .45f, .8f, .35f),
    )

    private fun session(noteId: String) = RecordingSession(
        id = UUID.randomUUID().toString(),
        createdAtMillis = 1,
        phase = RecordingPhase.Recording,
        currentSegment = 2,
        chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 32_000), RecordingChunk(segment = 2, index = 1, samples = 16_000)),
        noteId = noteId,
    )

    private fun assertCollapsedCircle() {
        compose.onNodeWithTag("recording-pill-collapsed")
            .assertExists()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("recording-pill-waveform", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("recording-title").assertDoesNotExist()
        compose.onNodeWithTag("recording-duration").assertDoesNotExist()
        compose.onNodeWithTag("recording-state").assertDoesNotExist()
        compose.onNodeWithTag("recording-pause-resume").assertDoesNotExist()
        compose.onNodeWithTag("recording-collapse").assertDoesNotExist()
    }

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun boundsOrNull(tag: String, useUnmergedTree: Boolean = false): Rect? =
        compose.onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree)
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.boundsInRoot

    private fun nodeExists(tag: String, useUnmergedTree: Boolean = false): Boolean =
        compose.onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree)
            .fetchSemanticsNodes()
            .isNotEmpty()

    private fun advanceFrames(count: Int) {
        repeat(count) { compose.mainClock.advanceTimeByFrame() }
    }
}
