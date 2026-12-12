package com.pim.app.notes

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.util.Log
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * L11 single-PNG acceptance. The test clicks the formal note-editor hand-written material
 * action and lets the real CreateDocument(image/png) launcher deliver a provider URI. It never
 * calls InkRendering or NoteFileStore directly; the file is the app's output.
 */
class L11InkPngExportAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<NativeNotesActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val model get() = compose.activity.model
    private fun note() = model.notes.state.value.documents.getValue(model.selectedId.value!!)
    private fun saved() = compose.waitUntil(15_000) {
        model.notes.state.value.savedRevisions[note().id] == note().revision
    }

    @Before
    fun initIntents() {
        Intents.init()
    }

    @After
    fun releaseIntents() {
        Intents.release()
    }

    /** Creates and saves one note holding a two-stroke ink block; returns the ink block id. */
    private fun createSavedInkNote(): String {
        compose.waitUntil(15_000) {
            model.notes.state.value.loaded && model.materials.state.value.loaded
        }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { model.selectedId.value != null }
        val noteId = model.selectedId.value!!
        val ink = InkData(
            width = 320f,
            height = 240f,
            strokes = listOf(
                InkStroke(
                    points = listOf(InkPoint(40f, 60f), InkPoint(280f, 60f)),
                    width = INK_WIDTH_COARSE,
                    color = INK_COLOR_RED,
                    id = newNoteId(),
                ),
                InkStroke(
                    points = listOf(InkPoint(40f, 180f), InkPoint(280f, 180f)),
                    width = INK_WIDTH_COARSE,
                    color = INK_COLOR_BLUE,
                    id = newNoteId(),
                ),
            ),
        )
        val inkBlock = withInk(inkBlock(320f), ink)
        val blockId = inkBlock.string("id")
        compose.runOnUiThread {
            model.notes.update(noteId) {
                it.withTitle("L11 单张手写 PNG").withBlocks(
                    listOf(markdownBlock("从正式编辑页导出手写 PNG"), inkBlock),
                )
            }
        }
        saved()
        return blockId
    }

    @Test
    fun formalInkActionExportsExactlyOnePngWithWhitePaperAndTwoStrokeColors() {
        val blockId = createSavedInkNote()

        val exportDir = File(context.filesDir, "l11-export-test").apply {
            deleteRecursively()
            check(mkdirs())
        }
        val target = File(exportDir, "PIM-ink-$blockId.png")
        val output = Uri.parse("content://${context.packageName}.l11-export/${target.name}")
        Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(
                Activity.RESULT_OK,
                Intent().apply {
                    data = output
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                },
            ),
        )

        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("ink-card-$blockId"))
        compose.onNodeWithTag("ink-export-$blockId").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            target.isFile && target.length() > 0 && !model.busy.value
        }
        val files = checkNotNull(exportDir.listFiles()).filter { it.isFile }
        assertEquals("export action must create exactly one file", 1, files.size)
        assertEquals(target.name, files.single().name)
        val bytes = target.readBytes()
        assertArrayEquals(
            byteArrayOf(
                0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
                0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte(),
            ),
            bytes.copyOfRange(0, 8),
        )
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(320, bitmap.width)
            assertEquals(240, bitmap.height)
            listOf(1 to 1, 318 to 1, 1 to 238, 318 to 238).forEach { (x, y) ->
                assertEquals("paper at $x,$y", Color.WHITE, bitmap.getPixel(x, y))
            }
            assertEquals(Color.parseColor(INK_COLOR_RED), bitmap.getPixel(160, 60))
            assertEquals(Color.parseColor(INK_COLOR_BLUE), bitmap.getPixel(160, 180))
        } finally {
            bitmap.recycle()
        }

        val createIntents = Intents.getIntents().filter { it.action == Intent.ACTION_CREATE_DOCUMENT }
        assertEquals("one formal launcher invocation", 1, createIntents.size)
        assertEquals("image/png", createIntents.single().type)
        assertEquals(target.name, createIntents.single().getStringExtra(Intent.EXTRA_TITLE))

        val evidence = JSONObject()
            .put("producer", "formal NativeNotesActivity ink material action")
            .put("fileName", target.name)
            .put("exportedFileCount", files.size)
            .put("bytes", bytes.size)
            .put("sha256", sha256(bytes))
            .put("pngSignature", "89504E470D0A1A0A")
            .put("width", 320)
            .put("height", 240)
            .put("paperCorners", "1,1=#FFFFFFFF;318,1=#FFFFFFFF;1,238=#FFFFFFFF;318,238=#FFFFFFFF")
            .put("redStroke", "#%08X".format(Color.parseColor(INK_COLOR_RED)))
            .put("blueStroke", "#%08X".format(Color.parseColor(INK_COLOR_BLUE)))
            .put("intentType", createIntents.single().type)
            .put("intentTitle", createIntents.single().getStringExtra(Intent.EXTRA_TITLE))
            .put("message", model.message.value)
        val evidenceFile = File(context.filesDir, "l11-acceptance/ink-export-evidence.json")
        evidenceFile.parentFile?.mkdirs()
        evidenceFile.writeText(evidence.toString(2))
        Log.i("PimL11Evidence", "exported ink evidence=${evidenceFile.absolutePath} $evidence")
    }

    /**
     * Delayed-picker regression: the stubbed picker result is only produced after the notes
     * Activity has been recreated, so delivery lands on the new Activity instance. The export
     * must still write the original saved ink block to the URI the picker created.
     */
    @Test
    fun delayedPickerResultAfterActivityRecreateStillExportsOriginalInkPng() {
        val blockId = createSavedInkNote()

        val exportDir = File(context.filesDir, "l11-export-test").apply {
            deleteRecursively()
            check(mkdirs())
        }
        val target = File(exportDir, "PIM-ink-$blockId.png")
        val output = Uri.parse("content://${context.packageName}.l11-export/${target.name}")
        lateinit var activityAtLaunch: NativeNotesActivity
        Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWithFunction {
            activityAtLaunch = compose.activity
            // Synchronous recreate() inside the stub: the ActivityManager transaction is queued
            // before this function returns, so the stubbed result is delivered afterwards to the
            // recreated instance. Posting an extra hop would let the old instance win the race.
            activityAtLaunch.recreate()
            Instrumentation.ActivityResult(
                Activity.RESULT_OK,
                Intent().apply {
                    data = output
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                },
            )
        }

        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("ink-card-$blockId"))
        compose.onNodeWithTag("ink-export-$blockId").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            target.isFile && target.length() > 0 && !model.busy.value
        }
        assertTrue(
            "export must complete on the recreated Activity instance",
            compose.activity !== activityAtLaunch,
        )
        val files = checkNotNull(exportDir.listFiles()).filter { it.isFile }
        assertEquals("export action must create exactly one file", 1, files.size)
        assertEquals(target.name, files.single().name)
        val bytes = target.readBytes()
        assertArrayEquals(
            byteArrayOf(
                0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
                0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte(),
            ),
            bytes.copyOfRange(0, 8),
        )
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(320, bitmap.width)
            assertEquals(240, bitmap.height)
            listOf(1 to 1, 318 to 1, 1 to 238, 318 to 238).forEach { (x, y) ->
                assertEquals("paper at $x,$y", Color.WHITE, bitmap.getPixel(x, y))
            }
            assertEquals(Color.parseColor(INK_COLOR_RED), bitmap.getPixel(160, 60))
            assertEquals(Color.parseColor(INK_COLOR_BLUE), bitmap.getPixel(160, 180))
        } finally {
            bitmap.recycle()
        }

        val createIntents = Intents.getIntents().filter { it.action == Intent.ACTION_CREATE_DOCUMENT }
        assertEquals("one formal launcher invocation", 1, createIntents.size)
        assertEquals("image/png", createIntents.single().type)
        assertEquals(target.name, createIntents.single().getStringExtra(Intent.EXTRA_TITLE))

        val evidence = JSONObject()
            .put("producer", "delivery to recreated NativeNotesActivity after delayed picker result")
            .put("recreatedBeforeDelivery", true)
            .put("fileName", target.name)
            .put("exportedFileCount", files.size)
            .put("bytes", bytes.size)
            .put("sha256", sha256(bytes))
            .put("pngSignature", "89504E470D0A1A0A")
            .put("width", 320)
            .put("height", 240)
            .put("paperCorners", "1,1=#FFFFFFFF;318,1=#FFFFFFFF;1,238=#FFFFFFFF;318,238=#FFFFFFFF")
            .put("redStroke", "#%08X".format(Color.parseColor(INK_COLOR_RED)))
            .put("blueStroke", "#%08X".format(Color.parseColor(INK_COLOR_BLUE)))
            .put("intentType", createIntents.single().type)
            .put("intentTitle", createIntents.single().getStringExtra(Intent.EXTRA_TITLE))
            .put("message", model.message.value)
        val evidenceFile = File(context.filesDir, "l11-acceptance/ink-export-recreate-evidence.json")
        evidenceFile.parentFile?.mkdirs()
        evidenceFile.writeText(evidence.toString(2))
        Log.i("PimL11Evidence", "recreated ink evidence=${evidenceFile.absolutePath} $evidence")
    }

    private fun sha256(value: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
}
