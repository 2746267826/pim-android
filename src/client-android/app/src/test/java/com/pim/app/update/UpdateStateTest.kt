package com.pim.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateStateTest {
    @Test
    fun releaseSequenceFollowsTheExistingMonotonicLastSegment() {
        assertEquals(10, parseReleaseSequence("2026.08.10"))
        assertEquals(10, parseReleaseSequence("v2026.08.10"))
        assertEquals(12, parseReleaseSequence("2026.08.12-pr.5"))
        assertEquals(12, parseReleaseSequence("2026.08.12+android.1"))
        assertEquals(8, parseReleaseSequence("2026.08"))
        assertNull(parseReleaseSequence("feature-branch"))
        assertNull(parseReleaseSequence(""))
    }

    @Test
    fun comparisonNeverCallsAnUnparseableReleaseNewer() {
        assertTrue(isNewerRelease("2026.08.9", "2026.08.10"))
        assertFalse(isNewerRelease("2026.08.10", "2026.08.9"))
        assertFalse(isNewerRelease("2026.08.12+android.1", "2026.08.12-pr.5"))
        assertFalse(isNewerRelease("2026.08.12", "nightly"))
        assertTrue(releaseVersionProblem("2026.08.12", "nightly")!!.contains("无法解析"))
        assertNull(releaseVersionProblem("2026.08.12", "2026.08.13"))
        assertTrue(releaseVersionProblem(null, "2026.08.13")!!.contains("当前安装版本"))
    }

    @Test
    fun downloadUrlMustBeTheOfficialHttpsReleaseAsset() {
        assertEquals(
            "https://github.com/2746267826/pim-android/releases/download/android-v1/pim.apk",
            validateReleaseUrl(
                "https://github.com/2746267826/pim-android/releases/download/android-v1/pim.apk"
            ),
        )
        assertNull(validateReleaseUrl("http://github.com/owner/repo/releases/download/v1/pim.apk"))
        assertNull(validateReleaseUrl("https://evil.example/pim.apk"))
        assertNull(
            validateReleaseUrl(
                "https://github.com/attacker/pim-android/releases/download/android-v1/pim.apk"
            )
        )
        assertNull(
            validateReleaseUrl(
                "https://github.com/2746267826/pim-android/releases/tag/android-v1"
            )
        )
        assertNull(validateReleaseUrl("javascript:alert(1)"))
        assertNull(validateReleaseUrl(null))
        assertEquals(
            "https://release-assets.githubusercontent.com/github-production-release-asset/pim.apk",
            validateReleaseRedirectUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset/pim.apk"
            ),
        )
        assertNull(validateReleaseRedirectUrl("https://evil.example/pim.apk"))
    }

    @Test
    fun onlyANewerTrustedReleaseWithASafeSourceOffersDownload() {
        val available = UpdateUiState(
            outcome = UpdateCheckOutcome.UpdateAvailable,
            currentVersion = "2026.08.9",
            latestVersion = "2026.08.10",
            downloadUrl = "https://github.com/2746267826/pim-android/releases/download/v10/pim.apk",
        )
        assertTrue(available.hasAvailableUpdate())

        assertFalse(
            available.copy(
                outcome = UpdateCheckOutcome.Failed,
            ).hasAvailableUpdate()
        )
        assertTrue(
            available.copy(
                outcome = UpdateCheckOutcome.Failed,
                lastTrustedOutcome = UpdateCheckOutcome.UpdateAvailable,
                lastTrustedLatestVersion = "2026.08.10",
                currentVersion = "2026.08.9",
            ).hasAvailableUpdate()
        )
        assertFalse(
            available.copy(
                outcome = UpdateCheckOutcome.Failed,
                lastTrustedOutcome = UpdateCheckOutcome.UpToDate,
                lastTrustedLatestVersion = "2026.08.10",
                currentVersion = "2026.08.9",
            ).hasAvailableUpdate()
        )
        assertFalse(
            available.copy(
                currentVersion = "2026.08.10",
            ).hasAvailableUpdate()
        )
        assertFalse(
            available.copy(downloadUrl = null).hasAvailableUpdate()
        )
    }

    @Test
    fun invalidReleaseSourceIsARejectedReleaseNotAnUpdateOffer() {
        val response = UpdateUiState(
            outcome = UpdateCheckOutcome.Failed,
            currentVersion = "2026.08.9",
            latestVersion = "2026.08.10",
            downloadUrl = null,
            error = "下载来源不可接受",
        )
        assertEquals(UpdateCheckOutcome.Failed, response.displayOutcome())
        assertFalse(response.hasAvailableUpdate())
    }

    @Test
    fun failedRefreshKeepsTrustedOutcomeButDoesNotMislabelItAsUpToDate() {
        val trustedAvailable = UpdateUiState(
            outcome = UpdateCheckOutcome.Failed,
            currentVersion = "2026.08.9",
            latestVersion = "2026.08.10",
            downloadUrl = "https://github.com/2746267826/pim-android/releases/download/v10/pim.apk",
            lastTrustedOutcome = UpdateCheckOutcome.UpdateAvailable,
            lastTrustedLatestVersion = "2026.08.10",
            error = "网络不可用",
        )
        assertEquals(UpdateCheckOutcome.UpdateAvailable, trustedAvailable.displayOutcome())

        val trustedUpToDate = trustedAvailable.copy(
            currentVersion = "2026.08.10",
            latestVersion = "2026.08.10",
            lastTrustedOutcome = UpdateCheckOutcome.UpToDate,
        )
        assertEquals(UpdateCheckOutcome.UpToDate, trustedUpToDate.displayOutcome())
        assertFalse(trustedUpToDate.hasAvailableUpdate())
    }

    @Test
    fun automaticChecksWaitTwentyFourHoursAndOnlyASuccessAdvancesTheWindow() {
        val lastSuccess = 1_000_000L
        val schedule = UpdateCheckSchedule(lastSuccess)
        val oneHourLater = lastSuccess + 60 * 60 * 1_000L
        val exactlyOneDayLater = lastSuccess + UPDATE_CHECK_INTERVAL_MILLIS

        assertFalse(schedule.isDue(oneHourLater))
        assertTrue(schedule.isDue(exactlyOneDayLater))
        assertTrue(UpdateCheckSchedule().isDue(oneHourLater))
        assertTrue(schedule.isDue(oneHourLater, force = true))
        assertTrue(schedule.isDue(lastSuccess - 1L))

        assertEquals(schedule, schedule.recordSuccess(lastSuccess))
        val advanced = schedule.recordSuccess(oneHourLater)
        assertFalse(advanced.isDue(oneHourLater + 60 * 60 * 1_000L))
        assertTrue(advanced.isDue(oneHourLater + UPDATE_CHECK_INTERVAL_MILLIS))
    }
}
