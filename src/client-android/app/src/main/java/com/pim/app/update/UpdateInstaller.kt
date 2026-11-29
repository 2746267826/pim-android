package com.pim.app.update

import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

enum class InstallHandoff {
    Started,
    NeedsUnknownSources,
    Failed,
}

@Singleton
class UpdateInstaller @Inject constructor(@ApplicationContext private val context: Context) {
    fun canRequestPackageInstalls(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else true

    fun unknownSourcesIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun handoff(apk: File, expectedVersion: String): InstallHandoff {
        if (!apk.isFile || apk.length() <= 0L) return InstallHandoff.Failed
        if (!canRequestPackageInstalls()) return InstallHandoff.NeedsUnknownSources
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_TITLE, expectedVersion)
            .apply { clipData = ClipData.newRawUri("PIM update", uri) }
        return try {
            context.startActivity(intent)
            InstallHandoff.Started
        } catch (_: ActivityNotFoundException) {
            InstallHandoff.Failed
        } catch (_: SecurityException) {
            InstallHandoff.Failed
        }
    }
}
