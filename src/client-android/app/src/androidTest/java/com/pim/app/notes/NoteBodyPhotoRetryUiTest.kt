package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.ui.theme.PimMotionSettings
import com.pim.app.ui.theme.PimTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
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
}
