package com.pim.app.status

/**
 * P04：持续采集需要的六项 Android 权限。
 *
 * 勿扰访问属于日程静音的独立权限，不进入采集健康计数；录音的麦克风/通知
 * 硬门控仍由 C18 的录音流程单独处理。
 */
enum class CollectionPermissionKind(
    val issueCode: String,
    val title: String,
    val tagSuffix: String,
    /** Stable key returned by startup recovery for each required permission. */
    val recoveryCode: String? = null,
) {
    NOTIFICATION(
        issueCode = "notification-permission-missing",
        title = "通知权限",
        tagSuffix = "notification",
        recoveryCode = "notification",
    ),
    PRECISE_LOCATION(
        issueCode = "foreground-location-missing",
        title = "前台定位",
        tagSuffix = "precise-location",
        recoveryCode = "precise_location",
    ),
    BACKGROUND_LOCATION(
        issueCode = "background-location-missing",
        title = "后台定位",
        tagSuffix = "background-location",
        recoveryCode = "background_location",
    ),
    USAGE_ACCESS(
        issueCode = "usage-access-missing",
        title = "使用情况",
        tagSuffix = "usage-access",
    ),
    ACTIVITY_RECOGNITION(
        issueCode = "activity-recognition-missing",
        title = "运动识别",
        tagSuffix = "activity-recognition",
    ),
    BATTERY_OPTIMIZATION(
        issueCode = "battery-optimization-missing",
        title = "电池优化",
        tagSuffix = "battery-optimization",
    );

    val required: Boolean get() = recoveryCode != null
}

enum class CollectionPermissionAccess {
    GRANTED,
    RESTRICTED,
    MISSING,
    CHECK_FAILED,
}

data class CollectionPermissionState(
    val kind: CollectionPermissionKind,
    val access: CollectionPermissionAccess,
    val restrictedReason: String? = null,
) {
    val isReady: Boolean get() = access == CollectionPermissionAccess.GRANTED

    val statusText: String
        get() = when (access) {
            CollectionPermissionAccess.GRANTED -> "已就绪"
            CollectionPermissionAccess.MISSING -> "未就绪"
            CollectionPermissionAccess.RESTRICTED -> restrictedReason
                ?.takeIf { it.isNotBlank() }
                ?.let { "受限：$it" }
                ?: "受限"
            CollectionPermissionAccess.CHECK_FAILED -> "检查失败"
        }

    val actionLabel: String
        get() = when (access) {
            CollectionPermissionAccess.GRANTED -> "查看设置"
            CollectionPermissionAccess.CHECK_FAILED -> "去设置"
            CollectionPermissionAccess.RESTRICTED,
            CollectionPermissionAccess.MISSING -> "去授权"
        }
}

fun PermissionStatusSnapshot.isGranted(kind: CollectionPermissionKind): Boolean = when (kind) {
    CollectionPermissionKind.NOTIFICATION -> notificationGranted
    CollectionPermissionKind.PRECISE_LOCATION -> preciseLocationGranted
    CollectionPermissionKind.BACKGROUND_LOCATION -> backgroundLocationGranted
    CollectionPermissionKind.USAGE_ACCESS -> usageAccessGranted
    CollectionPermissionKind.ACTIVITY_RECOGNITION -> activityRecognitionGranted
    CollectionPermissionKind.BATTERY_OPTIMIZATION -> batteryOptimizationGranted
}

fun PermissionStatusSnapshot.accessOf(kind: CollectionPermissionKind): CollectionPermissionAccess = when {
    kind in failedPermissionChecks -> CollectionPermissionAccess.CHECK_FAILED
    restrictedPermissions.containsKey(kind) -> CollectionPermissionAccess.RESTRICTED
    isGranted(kind) -> CollectionPermissionAccess.GRANTED
    else -> CollectionPermissionAccess.MISSING
}

fun PermissionStatusSnapshot.collectionPermissions(): List<CollectionPermissionState> =
    CollectionPermissionKind.entries.map { kind ->
        CollectionPermissionState(
            kind = kind,
            access = accessOf(kind),
            restrictedReason = restrictedPermissions[kind],
        )
    }

fun PermissionStatusSnapshot.unreadyCollectionPermissionCount(): Int =
    collectionPermissions().count { !it.isReady }

/** 持续采集硬门控只接受 GRANTED；受限与检查失败都不能启动前台采集。 */
fun PermissionStatusSnapshot.blockingCollectionPermissions(): List<CollectionPermissionState> =
    collectionPermissions().filter { it.kind.required && !it.isReady }
