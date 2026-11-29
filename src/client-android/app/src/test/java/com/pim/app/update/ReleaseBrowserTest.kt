package com.pim.app.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReleaseBrowserTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val release =
        "https://github.com/2746267826/pim-android/releases/download/android-v26.11.1201/pim.apk"

    @Test
    fun opensTheValidatedReleaseUrlInABrowsableViewIntent() {
        val browser = ReleaseBrowser(context)
        var sent: Intent? = null
        browser.launch = { sent = it }

        assertEquals(ReleasePageResult.Opened, browser.open(release))

        val intent = sent!!
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse(release), intent.data)
        assertEquals(true, intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun refusesNonReleaseSourcesWithoutLaunchingAnything() {
        val browser = ReleaseBrowser(context)
        var sent: Intent? = null
        browser.launch = { sent = it }

        assertEquals(ReleasePageResult.NoBrowser, browser.open("https://evil.example/pim.apk"))
        assertNull(sent)
    }

    @Test
    fun missingBrowserIsReportedAsFailure() {
        val browser = ReleaseBrowser(context)
        browser.launch = { throw ActivityNotFoundException("no browser") }

        assertEquals(ReleasePageResult.NoBrowser, browser.open(release))
    }
}
