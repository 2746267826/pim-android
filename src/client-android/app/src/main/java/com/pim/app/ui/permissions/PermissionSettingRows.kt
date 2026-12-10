package com.pim.app.ui.permissions

import com.pim.app.status.CollectionPermissionKind
import com.pim.app.status.CollectionPermissionState
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.status.collectionPermissions

/**
 * 工单 04：勿扰访问权限的 issue code。
 *
 * 设置页的「日程静音」分区与「权限」清单共用这一个常量，避免两处字面量漂移导致
 * 「提示没有授权入口」或「入口点了没反应」。
 */
const val DND_ACCESS_ISSUE_CODE = "dnd-access-missing"

data class PermissionSettingRow(
    val issueCode: String,
    val title: String,
    val granted: Boolean,
    val isHardBlock: Boolean,
    val collectionState: CollectionPermissionState? = null,
)

fun permissionSettingRows(snapshot: PermissionStatusSnapshot): List<PermissionSettingRow> = buildList {
    snapshot.collectionPermissions().forEach { permission ->
        val kind = permission.kind
        if (kind == CollectionPermissionKind.BATTERY_OPTIMIZATION) {
            // Keep the independent schedule-mute permission in its existing Settings position.
            add(PermissionSettingRow(DND_ACCESS_ISSUE_CODE, "勿扰访问权限", snapshot.doNotDisturbAccessGranted, false))
        }
        val title = when (kind) {
            CollectionPermissionKind.NOTIFICATION -> "通知权限"
            CollectionPermissionKind.PRECISE_LOCATION -> "精确定位权限"
            CollectionPermissionKind.BACKGROUND_LOCATION -> "后台定位权限"
            CollectionPermissionKind.USAGE_ACCESS -> "使用情况权限"
            CollectionPermissionKind.ACTIVITY_RECOGNITION -> "运动识别权限"
            CollectionPermissionKind.BATTERY_OPTIMIZATION -> "电池优化豁免"
        }
        add(PermissionSettingRow(kind.issueCode, title, permission.isReady, kind.required, permission))
    }
}
