package com.pim.app.notes

/**
 * C18: after the system permission dialog returns, recording does not start by itself.
 * The user must explicitly press record again once both the microphone and the recording
 * notification are available.
 */
internal fun recordingPermissionReturnMessage(
    audioGranted: Boolean,
    notificationsGranted: Boolean,
): String = when {
    !audioGranted && !notificationsGranted ->
        "未授予录音和通知权限，录音未开始。请在系统设置中允许后再次点击录音。"
    !audioGranted ->
        "未授予录音权限，录音未开始。请在系统设置中允许后再次点击录音。"
    !notificationsGranted ->
        "已授予录音权限，但通知权限未开启；录音未开始。请允许录音通知后再次点击录音。"
    else ->
        "录音和通知权限已授予，请再次点击录音开始。"
}
