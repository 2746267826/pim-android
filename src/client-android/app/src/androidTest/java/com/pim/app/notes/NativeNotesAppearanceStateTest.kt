package com.pim.app.notes

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimLightColorScheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real NativeNotesActivity and real offline editor WebView. A single note is kept across manual
 * and system appearance changes; the case records note identity, focus, selection and the lazy
 * reading position instead of only checking the theme tokens.
 */
@RunWith(AndroidJUnit4::class)
class NativeNotesAppearanceStateTest {
    @get:Rule
    val compose = createAndroidComposeRule<NativeNotesActivity>()

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val model get() = compose.activity.model
    private fun note() = model.notes.state.value.documents.getValue(model.selectedId.value!!)

    @Before
    fun resetAppearance() {
        preferences().edit().clear().commit()
        compose.runOnUiThread {
            compose.activity.appearancePreference.select(AppearanceMode.FollowSystem)
        }
        preferences().edit().clear().commit()
        shell("cmd uimode night no")
    }

    @After
    fun restoreAppearance() {
        compose.runOnUiThread {
            compose.activity.appearancePreference.select(AppearanceMode.FollowSystem)
        }
        preferences().edit().clear().commit()
        runCatching { shell("cmd uimode night no") }
    }

    @Test
    fun themeSwitchKeepsSameNoteBodyFocusSelectionAndReadingPosition() {
        compose.waitUntil(15_000) { model.notes.state.value.loaded && model.materials.state.value.loaded }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { model.selectedId.value != null }
        val noteId = model.selectedId.value!!
        val blocks = (0 until 8).map { index ->
            markdownBlock("第${index + 1}段：L11 状态保全标记。保留同一正文、焦点、选区和阅读位置。")
        }
        compose.runOnUiThread {
            model.notes.update(noteId) { it.withTitle("L11 状态保全").withBlocks(blocks) }
        }
        compose.waitUntil(15_000) { model.notes.state.value.savedRevisions[noteId] == note().revision }

        val targetBlock = blocks[4]
        val targetId = targetBlock.string("id")
        compose.onNodeWithTag("note-document").performScrollToIndex(6)
        compose.waitUntil(15_000) {
            var attached = false
            compose.runOnUiThread { attached = webOrNull(targetId) != null }
            attached
        }
        compose.waitUntil(15_000) {
            eval(web(targetId), "document.querySelector('.tiptap')?.getAttribute('contenteditable')") == "\"true\""
        }
        compose.waitUntil(15_000) {
            eval(web(targetId), "document.querySelector('.tiptap')?.textContent?.includes('第5段')") == "true"
        }
        compose.runOnUiThread { web(targetId).requestFocus() }
        eval(web(targetId), "document.querySelector('.tiptap').focus();true")
        compose.waitUntil(10_000) {
            eval(web(targetId), "JSON.parse(window.PimEditor.snapshot(true)).focused") == "true"
        }
        compose.waitForIdle()

        eval(
            web(targetId),
            "(()=>{const e=document.querySelector('.tiptap');const n=e.querySelector('p').firstChild;" +
                "const r=document.createRange();r.setStart(n,n.textContent.length);r.collapse(true);" +
                "const s=getSelection();s.removeAllRanges();s.addRange(r);e.focus();" +
                "document.execCommand('insertText',false,'切换前输入');return true})()",
        )
        try {
            compose.waitUntil(15_000) { note().blocks[4].string("text").contains("切换前输入") }
        } catch (error: Throwable) {
            throw AssertionError(
                "typed suffix did not reach the note: snapshot=${eval(web(targetId), "window.PimEditor.snapshot(true)")}, " +
                    "block=${note().blocks[4].string("text")}",
                error,
            )
        }
        compose.waitUntil(15_000) {
            model.notes.state.value.savedRevisions[noteId] == note().revision
        }

        val selectionBefore = evalText(
            web(targetId),
            "(()=>{const e=document.querySelector('.tiptap');const n=e.querySelector('p').firstChild;" +
                "const r=document.createRange();r.setStart(n,2);r.setEnd(n,6);" +
                "const s=getSelection();s.removeAllRanges();s.addRange(r);e.focus();" +
                "return JSON.stringify({active:document.activeElement.className,anchor:s.anchorOffset," +
                "focus:s.focusOffset,text:s.toString()," +
                "focused:JSON.parse(window.PimEditor.snapshot(true)).focused})})()",
        )
        assertTrue("expected the real editor to keep focus: $selectionBefore", selectionBefore.contains("\"focused\":true"))
        compose.waitForIdle()

        val noteBefore = note()
        val blocksBefore = noteBefore.blocks
        val targetBoundsBefore = targetBounds(targetId)
        val scrollBefore = scrollOffset()
        val snapshotBefore = editorSnapshot(web(targetId))
        val activityBefore = compose.activity
        assertTrue("same-note body must be the typed body", snapshotBefore["text"]!!.jsonPrimitive.content == blocksBefore[4].string("text"))
        assertTrue("same-note editor must remain focused", snapshotBefore["focused"]!!.jsonPrimitive.content == "true")

        compose.runOnUiThread {
            compose.activity.appearancePreference.select(AppearanceMode.Dark)
        }
        waitForNotesSurface(Color(0xFF000000))
        assertNoteState(activityBefore, noteId, blocksBefore, targetId, targetBoundsBefore, scrollBefore, selectionBefore, snapshotBefore)

        compose.runOnUiThread {
            compose.activity.appearancePreference.select(AppearanceMode.FollowSystem)
        }
        waitForNotesSurface(PimLightColorScheme.surface)
        assertNoteState(activityBefore, noteId, blocksBefore, targetId, targetBoundsBefore, scrollBefore, selectionBefore, snapshotBefore)

        shell("cmd uimode night yes")
        waitForNotesSurface(Color(0xFF000000))
        assertNoteState(activityBefore, noteId, blocksBefore, targetId, targetBoundsBefore, scrollBefore, selectionBefore, snapshotBefore)

        shell("cmd uimode night no")
        waitForNotesSurface(PimLightColorScheme.surface)
        assertNoteState(activityBefore, noteId, blocksBefore, targetId, targetBoundsBefore, scrollBefore, selectionBefore, snapshotBefore)
    }

    @Test
    fun themeSwitchKeepsSameNoteAndPreviewTab() {
        compose.waitUntil(15_000) { model.notes.state.value.loaded && model.materials.state.value.loaded }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { model.selectedId.value != null }
        val noteId = model.selectedId.value!!
        val blocks = (0 until 6).map { index ->
            markdownBlock("第${index + 1}段：L11 预览页签保全标记。")
        }
        compose.runOnUiThread {
            model.notes.update(noteId) { it.withTitle("L11 预览页签").withBlocks(blocks) }
        }
        compose.waitUntil(15_000) { model.notes.state.value.savedRevisions[noteId] == note().revision }

        compose.onNodeWithTag("note-preview").performClick()
        compose.waitUntil(5_000) {
            compose.onNodeWithTag("note-preview").fetchSemanticsNode()
                .config.getOrNull(SemanticsProperties.ContentDescription)?.contains("编辑笔记") == true
        }
        val scrollBefore = scrollOffset()
        val activityBefore = compose.activity

        compose.runOnUiThread {
            compose.activity.appearancePreference.select(AppearanceMode.Dark)
        }
        waitForNotesSurface(Color(0xFF000000))
        assertPreviewTab(activityBefore, noteId, blocks, scrollBefore)

        compose.runOnUiThread {
            compose.activity.appearancePreference.select(AppearanceMode.FollowSystem)
        }
        waitForNotesSurface(PimLightColorScheme.surface)
        assertPreviewTab(activityBefore, noteId, blocks, scrollBefore)
    }

    private fun assertPreviewTab(
        activityBefore: NativeNotesActivity,
        noteId: String,
        blocksBefore: List<JsonObject>,
        scrollBefore: Float,
    ) {
        assertSame("theme switch must not replace the Activity", activityBefore, compose.activity)
        assertEquals(noteId, model.selectedId.value)
        assertEquals(blocksBefore, note().blocks)
        compose.onNodeWithTag("note-preview").assertContentDescriptionEquals("编辑笔记")
        assertEquals("reading position", scrollBefore, scrollOffset(), 1f)
        Log.i("PimL11Evidence", "preview-tab note=$noteId scroll=$scrollBefore")
    }

    private fun assertNoteState(
        activityBefore: NativeNotesActivity,
        noteId: String,
        blocksBefore: List<JsonObject>,
        targetId: String,
        boundsBefore: Rect,
        scrollBefore: Float,
        selectionBefore: String,
        snapshotBefore: JsonObject,
    ) {
        assertSame("theme switch must not replace the Activity", activityBefore, compose.activity)
        assertEquals(noteId, model.selectedId.value)
        assertEquals(blocksBefore, note().blocks)
        val currentWeb = web(targetId)
        assertSameRect(boundsBefore, targetBounds(targetId))
        assertEquals("reading position", scrollBefore, scrollOffset(), 1f)
        val selectionAfter = evalText(
            currentWeb,
            "(()=>{const s=getSelection();return JSON.stringify({active:document.activeElement.className," +
                "anchor:s.anchorOffset,focus:s.focusOffset,text:s.toString()," +
                "focused:JSON.parse(window.PimEditor.snapshot(true)).focused})})()",
        )
        assertEquals("focus and selection", selectionBefore, selectionAfter)
        val snapshotAfter = editorSnapshot(currentWeb)
        assertEquals("editor source", snapshotBefore["text"], snapshotAfter["text"])
        assertEquals("editor focus", snapshotBefore["focused"], snapshotAfter["focused"])
        assertEquals("caret insertion context before", snapshotBefore["before"], snapshotAfter["before"])
        assertEquals("caret insertion context after", snapshotBefore["after"], snapshotAfter["after"])
        Log.i(
            "PimL11Evidence",
            "note=$noteId block=$targetId focused=${snapshotAfter["focused"]} " +
                "selection=$selectionAfter scroll=$scrollBefore bounds=$boundsBefore",
        )
    }

    private fun waitForNotesSurface(expected: Color) {
        val expectedArgb = expected.toArgb()
        compose.waitUntil(20_000) {
            runCatching { surfaceSamples().all { it == expectedArgb } }.getOrDefault(false)
        }
        val samples = surfaceSamples()
        samples.forEachIndexed { index, actual ->
            assertEquals(
                "notes-root sample $index expected #%08X but was #%08X"
                    .format(expectedArgb, actual),
                expectedArgb,
                actual,
            )
        }
        Log.i("PimL11Evidence", "notes-root exact samples=${samples.map { "#%08X".format(it) }}")
    }

    private fun surfaceSamples(): List<Int> {
        val pixels = compose.onNodeWithTag("notes-root").captureToImage().toPixelMap()
        val width = pixels.width
        val height = pixels.height
        return listOf(
            pixels[2, 2].toArgb(),
            pixels[width - 3, 2].toArgb(),
            pixels[2, height - 3].toArgb(),
            pixels[width - 3, height - 3].toArgb(),
        )
    }

    private fun targetBounds(blockId: String): Rect =
        compose.onNodeWithTag("rich-markdown-$blockId").fetchSemanticsNode().boundsInRoot

    private fun assertSameRect(expected: Rect, actual: Rect) {
        assertEquals("left", expected.left, actual.left, 0.5f)
        assertEquals("top", expected.top, actual.top, 0.5f)
        assertEquals("right", expected.right, actual.right, 0.5f)
        assertEquals("bottom", expected.bottom, actual.bottom, 0.5f)
    }

    private fun scrollOffset(): Float =
        requireNotNull(
            compose.onNodeWithTag("note-document").fetchSemanticsNode()
                .config.getOrNull(SemanticsProperties.VerticalScrollAxisRange),
        ) { "note-document must expose its lazy reading position" }.value()

    private fun editorSnapshot(view: OfflineMarkdownView): JsonObject {
        val raw = eval(view, "window.PimEditor.snapshot(true)")
        return NoteJson.parseToJsonElement(NoteJson.parseToJsonElement(raw).jsonPrimitive.content).jsonObject
    }

    private fun evalText(view: OfflineMarkdownView, script: String): String =
        NoteJson.parseToJsonElement(eval(view, script)).jsonPrimitive.content

    private fun eval(view: OfflineMarkdownView, script: String): String {
        var result = ""
        val latch = CountDownLatch(1)
        compose.runOnUiThread {
            view.evaluateJavascript(script) {
                result = it
                latch.countDown()
            }
        }
        check(latch.await(10, TimeUnit.SECONDS)) { "Editor JS did not respond" }
        return result
    }

    private fun webOrNull(blockId: String): OfflineMarkdownView? =
        descendants(compose.activity.window.decorView)
            .filterIsInstance<OfflineMarkdownView>()
            .firstOrNull { it.blockId == blockId }

    private fun web(blockId: String): OfflineMarkdownView =
        checkNotNull(webOrNull(blockId)) { "Offline editor for $blockId is not attached" }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else {
        emptyList()
    }

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .use { String(it.readBytes(), Charsets.UTF_8) }
    }

    private fun preferences() =
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)
}
