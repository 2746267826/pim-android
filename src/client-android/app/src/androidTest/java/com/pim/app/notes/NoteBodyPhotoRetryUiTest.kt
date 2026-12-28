package com.pim.app.notes

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.ui.theme.PimMotionSettings
import com.pim.app.ui.theme.PimTheme
import com.pim.core.settings.ServerBindingSnapshot
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteBodyPhotoRetryUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun retryRepeatsRemoteResolutionAfterCoilFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolutions = AtomicInteger()
        val missingPhoto = File(context.cacheDir, "o03-missing-${System.nanoTime()}-body-photo.png")
        val bodyPhotoSource = testPimBodyPhotoSource { _, _ ->
            resolutions.incrementAndGet()
            missingPhoto.toURI().toString()
        }

        compose.setContent {
            PimTheme {
                PhotoBlockView(
                    localFile = null,
                    remoteFileId = "remote-photo-id",
                    contentIdentity = "photo-sha",
                    bodyPhotoLoader = bodyPhotoSource,
                    motion = PimMotionSettings(enabled = false, durationScale = 0f),
                    testTag = "note-photo-retry-test",
                )
            }
        }

        val retryTag = "note-photo-retry-test-retry"
        compose.waitUntil(10_000) { resolutions.get() >= 1 }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(retryTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(retryTag).assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { resolutions.get() >= 2 }
    }

    @Test
    fun retryRepeatsRemoteUrlResolutionAfterTemporaryFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolutions = AtomicInteger()
        val missingPhoto = File(context.cacheDir, "o03-missing-after-url-retry-${System.nanoTime()}.png")
        val bodyPhotoSource = testPimBodyPhotoSource { _, _ ->
            if (resolutions.incrementAndGet() == 1) error("temporary file URL failure")
            missingPhoto.toURI().toString()
        }

        compose.setContent {
            PimTheme {
                PhotoBlockView(
                    localFile = null,
                    remoteFileId = "remote-photo-id",
                    contentIdentity = "photo-sha",
                    bodyPhotoLoader = bodyPhotoSource,
                    motion = PimMotionSettings(enabled = false, durationScale = 0f),
                    testTag = "note-photo-url-retry-test",
                )
            }
        }

        val retryTag = "note-photo-url-retry-test-retry"
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(retryTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(retryTag).assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { resolutions.get() >= 2 }
    }

    @Test
    fun motionSettingChangesKeepTheLoadedPhotoWithoutResolvingItsUrlAgain() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val photo = createTinyPhoto(context)
        val retryResolution = CompletableDeferred<Unit>()
        val resolutions = AtomicInteger()
        val bodyPhotoSource = testPimBodyPhotoSource { _, _ ->
            if (resolutions.incrementAndGet() == 1) {
                photo.toURI().toString()
            } else {
                retryResolution.await()
                photo.toURI().toString()
            }
        }
        val motion = mutableStateOf(PimMotionSettings(enabled = false, durationScale = 0f))
        val photoTag = "note-photo-motion-test"

        compose.setContent {
            PimTheme {
                PhotoBlockView(
                    localFile = null,
                    remoteFileId = "remote-photo-id",
                    contentIdentity = "photo-sha",
                    bodyPhotoLoader = bodyPhotoSource,
                    motion = motion.value,
                    testTag = photoTag,
                )
            }
        }
        waitForPhoto()

        compose.runOnIdle { motion.value = PimMotionSettings(enabled = true, durationScale = 1f) }
        compose.waitForIdle()

        assertEquals(1, resolutions.get())
        compose.onNodeWithTag(photoTag).assertIsDisplayed()
    }

    @Test
    fun sessionAndServerChangesClearThePreviousPhotoWhileResolving() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val photo = createTinyPhoto(context)
        val sessionResolution = CompletableDeferred<Unit>()
        val serverResolution = CompletableDeferred<Unit>()
        val resolutions = AtomicInteger()
        val bodyPhotoSource = testPimBodyPhotoSource { _, _ ->
            when (resolutions.incrementAndGet()) {
                1 -> photo.toURI().toString()
                2 -> {
                    sessionResolution.await()
                    photo.toURI().toString()
                }
                else -> {
                    serverResolution.await()
                    photo.toURI().toString()
                }
            }
        }

        compose.setContent {
            PimTheme {
                PhotoBlockView(
                    localFile = null,
                    remoteFileId = "remote-photo-id",
                    contentIdentity = "photo-sha",
                    bodyPhotoLoader = bodyPhotoSource,
                    motion = PimMotionSettings(enabled = false, durationScale = 0f),
                    testTag = "note-photo-identity-test",
                )
            }
        }
        waitForPhoto()

        bodyPhotoSource.changeSession()
        compose.waitUntil(10_000) { resolutions.get() >= 2 }
        assertLoadingWithoutPreviousPhoto()
        sessionResolution.complete(Unit)
        waitForPhoto()

        bodyPhotoSource.changeServer(ServerBindingSnapshot(identity = "https://second-pim.invalid", generation = 1))
        compose.waitUntil(10_000) { resolutions.get() >= 3 }
        assertLoadingWithoutPreviousPhoto()
        serverResolution.complete(Unit)
    }

    private fun waitForPhoto() {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription("笔记照片").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertLoadingWithoutPreviousPhoto() {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("照片正在加载").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithContentDescription("笔记照片").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun createTinyPhoto(context: Context): File {
        val file = File(context.cacheDir, "o03-${System.nanoTime()}-body-photo.png")
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        file.outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
        bitmap.recycle()
        return file
    }
}
