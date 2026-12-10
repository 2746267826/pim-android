package com.pim.app.mobile.usage

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

enum class UsageAccessState {
    Granted,
    Denied,
    ForegroundOnly,
    CheckFailed,
}

@Singleton
class UsageAccessChecker @Inject constructor(
    @ApplicationContext private val context: Context
) {
    fun hasUsageAccess(): Boolean = checkAccess() == UsageAccessState.Granted

    @Suppress("DEPRECATION")
    fun checkAccess(): UsageAccessState {
        return try {
            val appOpsManager = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                ?: return UsageAccessState.CheckFailed
            val op = AppOpsManager.OPSTR_GET_USAGE_STATS
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOpsManager.unsafeCheckOpRawNoThrow(op, Process.myUid(), context.packageName)
            } else {
                appOpsManager.checkOpNoThrow(op, Process.myUid(), context.packageName)
            }
            when (mode) {
                AppOpsManager.MODE_ALLOWED -> UsageAccessState.Granted
                AppOpsManager.MODE_FOREGROUND -> UsageAccessState.ForegroundOnly
                else -> UsageAccessState.Denied
            }
        } catch (_: Exception) {
            UsageAccessState.CheckFailed
        }
    }
}
