package com.pim.app.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

enum class ReleasePageResult {
    Opened,
    NoBrowser,
}

/**
 * Android's update flow ends at the browser: the server only publishes the release URL, and
 * the browser owns the download and the user's decision about installing it.
 */
@Singleton
class ReleaseBrowser @Inject constructor(@ApplicationContext private val context: Context) {
    internal var launch: (Intent) -> Unit = { context.startActivity(it) }

    fun open(rawUrl: String?): ReleasePageResult {
        val url = validateReleaseUrl(rawUrl) ?: return ReleasePageResult.NoBrowser
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            launch(intent)
            ReleasePageResult.Opened
        } catch (_: ActivityNotFoundException) {
            ReleasePageResult.NoBrowser
        } catch (_: SecurityException) {
            ReleasePageResult.NoBrowser
        }
    }
}
