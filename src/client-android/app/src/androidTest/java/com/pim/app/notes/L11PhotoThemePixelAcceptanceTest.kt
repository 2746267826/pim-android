package com.pim.app.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.ui.theme.AppearanceMode
import com.pim.app.ui.theme.PimLightColorScheme
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/**
 * L11 photo readback. A square, isolated PNG with four exact quadrants is inserted through the
 * production photo import path, then the real note editor is switched through FollowSystem,
 * Light and Dark. The photo node is located from its unique colors and sampled at quadrant
 * centers; the surrounding note surface is sampled from notes-root corners.
 */
@RunWith(AndroidJUnit4::class)
class L11PhotoThemePixelAcceptanceTest {
    private val compose = createAndroidComposeRule<NativeNotesActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(NoteWorkspacePreferenceResetRule()).around(compose)

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val model get() = compose.activity.model
    private fun note() = model.notes.state.value.documents.getValue(model.selectedId.value!!)
    private fun saved() = compose.waitUntil(15_000) {
        model.notes.state.value.savedRevisions[note().id] == note().revision
    }

    @Before
    fun resetAppearance() {
        preferences().edit().clear().commit()
        compose.runOnUiThread { compose.activity.appearancePreference.select(AppearanceMode.FollowSystem) }
        preferences().edit().clear().commit()
        shell("cmd uimode night no")
    }

    @After
    fun restoreAppearance() {
        compose.runOnUiThread { compose.activity.appearancePreference.select(AppearanceMode.FollowSystem) }
        preferences().edit().clear().commit()
        runCatching { shell("cmd uimode night no") }
    }

    @Test
    fun photoPixelsStayExactWhenFollowSystemLightAndDarkSurroundingsChange() {
        compose.waitUntil(15_000) {
            model.notes.state.value.loaded && model.materials.state.value.loaded
        }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { model.selectedId.value != null }
        val noteId = model.selectedId.value!!
        val anchorText = "照片像素读回"
        compose.runOnUiThread {
            model.notes.update(noteId) {
                it.withTitle("L11 照片主题像素").withBlocks(listOf(markdownBlock(anchorText)))
            }
        }
        saved()

        val anchorId = note().blocks.single().string("id")
        val photoBytes = quadrantPng()
        compose.waitUntil(5_000) { !model.busy.value }
        compose.runOnUiThread {
            model.prepareMaterial(noteId, NoteInsertion(anchorId, anchorText.length))
            model.importPhoto({ ByteArrayInputStream(photoBytes) })
        }
        compose.waitUntil(15_000) {
            !model.busy.value && note().blocks.count { it.string("kind") == "photo" } == 1
        }
        saved()
        val photoId = note().blocks.single { it.string("kind") == "photo" }.string("id")
        val activityBefore = compose.activity
        compose.waitUntil(20_000) {
            runCatching {
                compose.onNodeWithTag("note-document")
                    .performScrollToNode(hasTestTag("note-photo-$photoId"))
                compose.onAllNodes(hasTestTag("note-photo-$photoId"))
                    .fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
        }
        compose.onNodeWithTag("note-photo-$photoId").performScrollTo().assertIsDisplayed()
        compose.waitUntil(15_000) {
            runCatching { readPhoto(photoId) }.isSuccess
        }

        val states = JSONArray()
        assertState(
            states,
            "FollowSystem (system light)",
            AppearanceMode.FollowSystem,
            PimLightColorScheme.surface.toArgb(),
            photoId,
            activityBefore,
        )
        assertState(
            states,
            "Light",
            AppearanceMode.Light,
            PimLightColorScheme.surface.toArgb(),
            photoId,
            activityBefore,
        )
        assertState(
            states,
            "Dark",
            AppearanceMode.Dark,
            Color.BLACK,
            photoId,
            activityBefore,
        )

        val evidence = JSONObject()
            .put("noteId", noteId)
            .put("photoBlockId", photoId)
            .put("sourceWidth", 64)
            .put("sourceHeight", 64)
            .put("sourceQuadrants", "TL=#FFFF00FF;TR=#FF00FFFF;BL=#FFFFFF00;BR=#FF00FF00")
            .put("sampling", "locate exact quadrant colors in captureToImage; sample at 25%/75% of photo bounds")
            .put("states", states)
        val evidenceFile = File(context.filesDir, "l11-acceptance/photo-theme-evidence.json")
        evidenceFile.parentFile?.mkdirs()
        evidenceFile.writeText(evidence.toString(2))
        Log.i("PimL11Evidence", "photo theme evidence=${evidenceFile.absolutePath} $evidence")
    }

    private fun assertState(
        states: JSONArray,
        label: String,
        mode: AppearanceMode,
        expectedSurface: Int,
        photoId: String,
        activityBefore: NativeNotesActivity,
    ) {
        compose.runOnUiThread { compose.activity.appearancePreference.select(mode) }
        compose.waitUntil(20_000) { runCatching { notesCorners().all { it == expectedSurface } }.getOrDefault(false) }
        assertSame("theme switch must not replace the Activity", activityBefore, compose.activity)
        val photo = readPhoto(photoId)
        val expected = listOf(0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(), 0xFFFFFF00.toInt(), 0xFF00FF00.toInt())
        photo.samples.forEachIndexed { index, actual ->
            assertEquals("$label photo quadrant $index changed", expected[index], actual)
        }
        val corners = notesCorners()
        assertTrue("$label surrounding corners must be #%08X: $corners".format(expectedSurface), corners.all { it == expectedSurface })
        val fileLabel = label.replace(Regex("[^A-Za-z0-9-]"), "_")
        saveTag("notes-root", "notes-$fileLabel.png")
        saveTag("note-photo-$photoId", "photo-$fileLabel.png")
        states.put(
            JSONObject()
                .put("label", label)
                .put("mode", mode.name)
                .put("photoBounds", JSONObject().put("left", photo.left).put("top", photo.top)
                    .put("right", photo.right).put("bottom", photo.bottom))
                .put("photoSamples", JSONArray(photo.samples))
                .put("expectedPhotoSamples", JSONArray(expected))
                .put("notesSurfaceCorners", JSONArray(corners))
                .put("expectedSurface", expectedSurface)
                .put("surfaceMatches", corners.all { it == expectedSurface }),
        )
        Log.i(
            "PimL11Evidence",
            "$label photo=${photo.boundsText} samples=${photo.samples.map { "#%08X".format(it) }} " +
                "surface=${corners.map { "#%08X".format(it) }}",
        )
    }

    private data class PhotoReadback(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val samples: List<Int>,
    ) {
        val boundsText: String get() = "($left,$top)-($right,$bottom)"
    }

    private fun readPhoto(photoId: String): PhotoReadback {
        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("note-photo-$photoId"))
        val pixels = compose.onNodeWithTag("note-photo-$photoId").captureToImage().toPixelMap()
        val expected = setOf(
            0xFFFF00FF.toInt(),
            0xFF00FFFF.toInt(),
            0xFFFFFF00.toInt(),
            0xFF00FF00.toInt(),
        )
        var left = pixels.width
        var top = pixels.height
        var right = -1
        var bottom = -1
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                if (pixels[x, y].toArgb() in expected) {
                    left = minOf(left, x)
                    top = minOf(top, y)
                    right = maxOf(right, x)
                    bottom = maxOf(bottom, y)
                }
            }
        }
        assertTrue("photo quadrant colors were not found in $photoId", right >= left && bottom >= top)
        val width = right - left + 1
        val height = bottom - top + 1
        assertTrue("photo content must be square, was ${width}x$height", abs(width - height) <= 2)
        fun sample(fx: Float, fy: Float): Int {
            val x = (left + width * fx).toInt().coerceIn(left, right)
            val y = (top + height * fy).toInt().coerceIn(top, bottom)
            return pixels[x, y].toArgb()
        }
        return PhotoReadback(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            samples = listOf(
                sample(0.25f, 0.25f),
                sample(0.75f, 0.25f),
                sample(0.25f, 0.75f),
                sample(0.75f, 0.75f),
            ),
        )
    }

    private fun notesCorners(): List<Int> {
        val pixels = compose.onNodeWithTag("notes-root").captureToImage().toPixelMap()
        return listOf(
            pixels[2, 2].toArgb(),
            pixels[pixels.width - 3, 2].toArgb(),
            pixels[2, pixels.height - 3].toArgb(),
            pixels[pixels.width - 3, pixels.height - 3].toArgb(),
        )
    }

    private fun saveTag(tag: String, name: String) {
        val bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val target = File(context.filesDir, "l11-acceptance/photo-theme/$name")
        target.parentFile?.mkdirs()
        target.outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    private fun quadrantPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val colors = intArrayOf(0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(), 0xFFFFFF00.toInt(), 0xFF00FF00.toInt())
        for (y in 0 until 64) {
            for (x in 0 until 64) {
                val index = (if (y < 32) 0 else 2) + (if (x < 32) 0 else 1)
                bitmap.setPixel(x, y, colors[index])
            }
        }
        return ByteArrayOutputStream().also {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            bitmap.recycle()
        }.toByteArray()
    }

    private fun preferences() =
        context.getSharedPreferences("pim_appearance", Context.MODE_PRIVATE)

    private fun shell(command: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .use { String(it.readBytes(), Charsets.UTF_8) }
    }
}
