package com.pim.app.ui.permissions

import com.pim.app.status.CollectionPermissionKind
import com.pim.app.status.CollectionPermissionState
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.status.collectionPermissions
import com.pim.app.recording.RECORDING_CHANNEL_DISABLED_ISSUE_CODE
import com.pim.app.recording.RECORDING_MICROPHONE_ISSUE_CODE
import com.pim.app.recording.RECORDING_NOTIFICATION_PERMISSION_ISSUE_CODE
import com.pim.app.recording.RECORDING_NOTIFICATIONS_DISABLED_ISSUE_CODE
import com.pim.app.recording.RecordingPermissions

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
    val requirementLabel: String? = null,
    val sectionTitle: String = "采集权限",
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
    snapshot.recordingPermissions?.let { addAll(recordingPermissionRows(it)) }
}

fun recordingPermissionRows(permissions: RecordingPermissions): List<PermissionSettingRow> = buildList {
    val section = "录音权限"
    val required = "录音必需"
    add(
        PermissionSettingRow(
            issueCode = RECORDING_MICROPHONE_ISSUE_CODE,
            title = "麦克风权限",
            granted = permissions.microphoneGranted,
            isHardBlock = true,
            requirementLabel = required,
            sectionTitle = section,
        )
    )
    if (permissions.notificationPermissionRequired) {
        add(
            PermissionSettingRow(
                issueCode = RECORDING_NOTIFICATION_PERMISSION_ISSUE_CODE,
                title = "通知运行时权限",
                granted = permissions.notificationPermissionGranted,
                isHardBlock = true,
                requirementLabel = required,
                sectionTitle = section,
            )
        )
    }
    add(
        PermissionSettingRow(
            issueCode = RECORDING_NOTIFICATIONS_DISABLED_ISSUE_CODE,
            title = "应用通知总开关",
            granted = permissions.notificationsEnabled,
            isHardBlock = true,
            requirementLabel = required,
            sectionTitle = section,
        )
    )
    add(
        PermissionSettingRow(
            issueCode = RECORDING_CHANNEL_DISABLED_ISSUE_CODE,
            title = "录音状态通知渠道",
            granted = permissions.channelEnabled,
            isHardBlock = true,
            requirementLabel = required,
            sectionTitle = section,
        )
    )
}
