package com.pim.app.ui.theme

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.pim.app.files.PimBodyPhotoCacheIdentity
import com.pim.app.files.PimBodyPhotoLoader
import com.pim.app.notes.NoteWorkspaceHingePlacement
import com.pim.app.notes.separatingVerticalHingePlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class O03VisualComponentSafetyTest {
    @Test
    fun motionSettingsDisableBothPanelAndPhotoCrossfadeWhenSystemDisablesAnimations() {
        assertFalse(pimMotionSettings(animatorDurationScale = 0f, transitionAnimationScale = 1f).enabled)
        assertFalse(pimMotionSettings(animatorDurationScale = 1f, transitionAnimationScale = 0f).enabled)
        assertTrue(pimMotionSettings(animatorDurationScale = 0.5f, transitionAnimationScale = 1f).enabled)
        assertEquals(0.5f, pimMotionSettings(0.5f, 1f).durationScale)
    }

    @Test
    fun bodyPhotoCacheKeySeparatesEnvironmentAccountContentAndPurpose() {
        val base = PimBodyPhotoCacheIdentity(
            environment = "https://pim.example",
            account = "owner-a",
            contentIdentity = "sha-a",
            displayPurpose = "note-body-photo",
        )
        assertNotEquals(
            PimBodyPhotoLoader.cacheKey(base),
            PimBodyPhotoLoader.cacheKey(base.copy(environment = "https://other.example")),
        )
        assertNotEquals(
            PimBodyPhotoLoader.cacheKey(base),
            PimBodyPhotoLoader.cacheKey(base.copy(account = "owner-b")),
        )
        assertNotEquals(
            PimBodyPhotoLoader.cacheKey(base),
            PimBodyPhotoLoader.cacheKey(base.copy(contentIdentity = "sha-b")),
        )
        assertNotEquals(
            PimBodyPhotoLoader.cacheKey(base),
            PimBodyPhotoLoader.cacheKey(base.copy(displayPurpose = "thumbnail")),
        )
    }

    @Test
    fun bodyPhotoUrlFollowsServerReturnedOriginWithoutAllowingInsecureExternalLinks() {
        val trustedOrigin = "https://pim.example"
        assertEquals(
            "https://pim.example/api/v1/files/local/content?ticket=abc",
            PimBodyPhotoLoader.resolveImageUrl(
                "/api/v1/files/local/content?ticket=abc",
                trustedOrigin,
            ).toString(),
        )
        assertEquals(
            "https://cdn.example/photo.jpg?signature=redacted",
            PimBodyPhotoLoader.resolveImageUrl(
                "https://cdn.example/photo.jpg?signature=redacted",
                trustedOrigin,
            ).toString(),
        )
        assertTrue(runCatching {
            PimBodyPhotoLoader.resolveImageUrl("http://cdn.example/photo.jpg", trustedOrigin)
        }.isFailure)
        assertTrue(runCatching {
            PimBodyPhotoLoader.resolveImageUrl("https://user:pw@cdn.example/photo.jpg", trustedOrigin)
        }.isFailure)
    }

    @Test
    fun verticalSeparatingHingePositionsTheEditorAfterItsWindowBounds() {
        assertEquals(
            NoteWorkspaceHingePlacement(left = 600.dp, gap = 20.dp),
            separatingVerticalHingePlacement(
                excludedBounds = listOf(Rect(left = 600f, top = 0f, right = 620f, bottom = 1_000f)),
                windowWidth = 1_200.dp,
                density = Density(1f),
            ),
        )
        assertEquals(
            NoteWorkspaceHingePlacement(left = 600.dp, gap = 20.dp),
            separatingVerticalHingePlacement(
                excludedBounds = listOf(Rect(left = 700f, top = 0f, right = 720f, bottom = 1_000f)),
                windowWidth = 1_200.dp,
                density = Density(1f),
                workspaceWindowLeftPx = 100f,
            ),
        )
        assertEquals(
            null,
            separatingVerticalHingePlacement(
                excludedBounds = listOf(Rect(left = 400f, top = 500f, right = 800f, bottom = 520f)),
                windowWidth = 1_200.dp,
                density = Density(1f),
            ),
        )
        assertEquals(
            null,
            separatingVerticalHingePlacement(
                excludedBounds = listOf(Rect(left = 0f, top = 0f, right = 20f, bottom = 1_000f)),
                windowWidth = 1_200.dp,
                density = Density(1f),
            ),
        )
    }
}
