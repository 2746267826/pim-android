// ---------------------------------------------------------------------------
// 本文件由工具生成，请勿手工修改 / GENERATED FILE — DO NOT EDIT BY HAND.
//
//   契约快照 : contract/openapi.json (sha256 b0dbc9dbd3684d7899998aa5dd8722978dddcb8cf1477c4da634060e05cf223c)
//   生成器   : scripts/contract/generate-kotlin.py
//   重新生成 : bash scripts/ci/generate-contract-kotlin.sh
//   一致性   : bash scripts/ci/check-contract-kotlin.sh（CI 逐字节比对，改了就红）
//
// 只覆盖 scripts/contract/client-operations.json 声明的 operation 的 schema 闭包；
// 需要新接口时先让后端在 pim-api 实现并刷新契约，再往清单里加，不要在客户端造类型。
// ---------------------------------------------------------------------------
package com.pim.core.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.Serializable

/** 契约 `components.schemas.AiAsrDestinationConsent`（request+response）。 */
@Serializable
data class AiAsrDestinationConsent(
    val confirmed: Boolean,
    val endpoint: String,
    val modelId: String,
    val modelRevision: String,
    val presetId: String,
    val presetVersion: String,
)

/** 契约 `components.schemas.AiPurpose`（response）。 */
/**
 * 契约枚举 `AiPurpose`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class AiPurpose {
    @SerialName("NoteOrganization")
    NOTEORGANIZATION,
    @SerialName("NoteTodo")
    NOTETODO,
    @SerialName("CalendarPlanning")
    CALENDARPLANNING,
}

/** 契约 `components.schemas.AppKnowledgeAppDto`（response）。 */
@Serializable
data class AppKnowledgeAppDto(
    val categoryPath: String? = null,
    val confidence: Double,
    val contextCount: Int,
    val createdAt: String,
    val description: String? = null,
    val displayName: String,
    val icon: String? = null,
    val id: String,
    val lastSeenAt: String? = null,
    val pendingContextCount: Int,
    val processName: String,
    val productivity: String? = null,
    val recentAffectedDurationSeconds: Double,
    val source: String,
)

/** 契约 `components.schemas.AppKnowledgeAppDtoListApiResponse`（response）。 */
@Serializable
data class AppKnowledgeAppDtoListApiResponse(
    val code: Int,
    val data: List<AppKnowledgeAppDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.AppKnowledgeContextDto`（response）。 */
@Serializable
data class AppKnowledgeContextDto(
    val affectedDurationSeconds: Double,
    val affectedRecordCount: Int,
    val appId: String? = null,
    val confidence: Double,
    val enabled: Boolean,
    val id: String,
    val lastMatchedAt: String? = null,
    val patternType: String,
    val patternValue: String,
    val processName: String,
    val projectTag: String? = null,
    val scopeSummary: String,
    val source: String,
    val targetCategoryName: String? = null,
)

/** 契约 `components.schemas.AppKnowledgeContextDtoApiResponse`（response）。 */
@Serializable
data class AppKnowledgeContextDtoApiResponse(
    val code: Int,
    val data: AppKnowledgeContextDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.AppKnowledgeContextDtoListApiResponse`（response）。 */
@Serializable
data class AppKnowledgeContextDtoListApiResponse(
    val code: Int,
    val data: List<AppKnowledgeContextDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.AuthResponse`（response）。 */
@Serializable
data class AuthResponse(
    val accessToken: String,
    val expiresAt: String,
    val refreshToken: String,
    val user: UserInfo,
)

/** 契约 `components.schemas.AuthResponseApiResponse`（response）。 */
@Serializable
data class AuthResponseApiResponse(
    val code: Int,
    val data: AuthResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.BeginNoteMaterialUploadRequest`（request）。 */
@Serializable
data class BeginNoteMaterialUploadRequest(
    val baseVersionId: String? = null,
    val folderId: String? = null,
    val inputJson: String,
    val manifestJson: String,
    val noteId: String,
    val storageConsent: Boolean,
    val versionId: String,
)

/** 契约 `components.schemas.CalendarOperationResult`（response）。 */
@Serializable
data class CalendarOperationResult(
    val affectedCount: Int,
    val affectedIds: List<String>,
    val message: String,
    val operation: String,
    val operationId: String,
    val samples: List<CalendarOperationSample>,
)

/** 契约 `components.schemas.CalendarOperationResultApiResponse`（response）。 */
@Serializable
data class CalendarOperationResultApiResponse(
    val code: Int,
    val data: CalendarOperationResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.CalendarOperationSample`（response）。 */
@Serializable
data class CalendarOperationSample(
    val bookName: String? = null,
    val end: String? = null,
    val id: String,
    val start: String? = null,
    val title: String,
    val type: String,
)

/** 契约 `components.schemas.CalendarResponse`（response）。 */
@Serializable
data class CalendarResponse(
    val canEdit: Boolean? = null,
    val color: String,
    val defaultMuted: Boolean? = null,
    val eventCount: Int,
    val id: String,
    val isDefault: Boolean,
    val kind: String,
    val name: String,
    val outlookCalendarBindingId: String? = null,
    val source: String? = null,
)

/** 契约 `components.schemas.CalendarResponseApiResponse`（response）。 */
@Serializable
data class CalendarResponseApiResponse(
    val code: Int,
    val data: CalendarResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.CalendarResponseListApiResponse`（response）。 */
@Serializable
data class CalendarResponseListApiResponse(
    val code: Int,
    val data: List<CalendarResponse>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.CategorySaveRequest`（request）。 */
@Serializable
data class CategorySaveRequest(
    val color: String,
    val icon: String? = null,
    val id: String? = null,
    val name: String,
    val parentId: String? = null,
    val productivity: String,
    val sortOrder: Int,
)

/** 契约 `components.schemas.CategoryTreeNode`（response）。 */
@Serializable
data class CategoryTreeNode(
    val children: List<CategoryTreeNode>,
    val color: String,
    val icon: String? = null,
    val id: String,
    val isBuiltin: Boolean,
    val name: String,
    val parentId: String? = null,
    val productivity: String,
    val sortOrder: Int,
)

/** 契约 `components.schemas.CategoryTreeNodeApiResponse`（response）。 */
@Serializable
data class CategoryTreeNodeApiResponse(
    val code: Int,
    val data: CategoryTreeNode? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.CategoryTreeNodeListApiResponse`（response）。 */
@Serializable
data class CategoryTreeNodeListApiResponse(
    val code: Int,
    val data: List<CategoryTreeNode>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.ClientShellLatestResponse`（response）。 */
@Serializable
data class ClientShellLatestResponse(
    val androidUrl: String? = null,
    val androidVersion: String? = null,
    val checkedAt: String? = null,
    val error: String? = null,
    val shellAndroidUrl: String? = null,
    val shellAndroidVersion: String? = null,
    val shellWindowsUrl: String? = null,
    val shellWindowsVersion: String? = null,
    val windowsUrl: String? = null,
    val windowsVersion: String? = null,
)

/** 契约 `components.schemas.CloneNoteMaterialVersionRequest`（request）。 */
@Serializable
data class CloneNoteMaterialVersionRequest(
    val expectedCurrentVersionId: String? = null,
    val material: BeginNoteMaterialUploadRequest,
)

/** 契约 `components.schemas.ConfirmNoteTaskSuggestionRequest`（request）。 */
@Serializable
data class ConfirmNoteTaskSuggestionRequest(
    val expectedRevision: String,
    val requestId: String,
)

/** 契约 `components.schemas.CreateCalendarRequest`（request）。 */
@Serializable
data class CreateCalendarRequest(
    val color: String? = null,
    val kind: String? = null,
    val name: String,
)

/** 契约 `components.schemas.CreateEventRequest`（request）。 */
@Serializable
data class CreateEventRequest(
    val allDayEndDateExclusive: String? = null,
    val allDayStartDate: String? = null,
    val attachmentReferences: List<EventAttachmentReferenceDto>? = null,
    val attendees: List<EventAttendeeDto>? = null,
    val calendarId: String,
    val categories: List<String>? = null,
    val description: String? = null,
    val descriptionFormat: String? = null,
    val dtEnd: String,
    val dtStart: String,
    val externalLink: String? = null,
    val importance: String? = null,
    val isAllDay: Boolean? = null,
    val isException: Boolean? = null,
    val isMuted: Boolean? = null,
    val isOnlineMeeting: Boolean? = null,
    val isReminderOn: Boolean? = null,
    val isSeriesMaster: Boolean? = null,
    val location: String? = null,
    val onlineMeetingProvider: String? = null,
    val onlineMeetingUrl: String? = null,
    val organizer: EventPersonDto? = null,
    val rRule: String? = null,
    val recurrenceId: String? = null,
    val reminderMinutesBeforeStart: Int? = null,
    val sensitivity: String? = null,
    val seriesMasterId: String? = null,
    val showAs: String? = null,
    val timeZoneId: String? = null,
    val title: String,
    val uid: String? = null,
)

/** 契约 `components.schemas.CreateQuickNoteRequest`（request）。 */
@Serializable
data class CreateQuickNoteRequest(
    val attachmentIds: List<String>? = null,
    val contentMarkdown: String,
    val source: String? = null,
)

/** 契约 `components.schemas.CreateTaskBookRequest`（request）。 */
@Serializable
data class CreateTaskBookRequest(
    val domainProjectId: String? = null,
    val kind: String? = null,
    val name: String,
    val status: String? = null,
)

/** 契约 `components.schemas.CreateTaskRequest`（request）。 */
@Serializable
data class CreateTaskRequest(
    val calendarId: String? = null,
    val description: String? = null,
    val dtStart: String? = null,
    val due: String? = null,
    val estimatedDuration: String? = null,
    val minimumSegment: String? = null,
    val percentComplete: Int? = null,
    val plannedEnd: String? = null,
    val priority: Int,
    val status: String? = null,
    val taskBookId: String? = null,
    val title: String,
)

/** 契约 `components.schemas.DaemonHeartbeatDto`（response）。 */
@Serializable
data class DaemonHeartbeatDto(
    val activityWatchState: DaemonSourceState,
    val collectionPaused: Boolean,
    val daemonKind: String,
    val deviceId: String,
    val keyStatsState: DaemonSourceState,
    val lastAttemptedUploadAt: String? = null,
    val lastError: String? = null,
    val lastSuccessfulUploadAt: String? = null,
    val offlineReason: String? = null,
    val plannedOfflineAt: String? = null,
    val receivedAt: String,
    val serverUrl: String,
    val statusJson: String,
    val uploadQueueCount: Int? = null,
    val version: String,
)

/** 契约 `components.schemas.DaemonHeartbeatDtoApiResponse`（response）。 */
@Serializable
data class DaemonHeartbeatDtoApiResponse(
    val code: Int,
    val data: DaemonHeartbeatDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.DaemonHeartbeatRequest`（request）。 */
@Serializable
data class DaemonHeartbeatRequest(
    val activityWatchState: DaemonSourceState,
    val collectionPaused: Boolean,
    val daemonKind: String,
    val deviceId: String,
    val keyStatsState: DaemonSourceState,
    val lastAttemptedUploadAt: String? = null,
    val lastError: String? = null,
    val lastSuccessfulUploadAt: String? = null,
    val serverUrl: String,
    val statusJson: String,
    val uploadQueueCount: Int? = null,
    val version: String,
)

/** 契约 `components.schemas.DaemonSourceState`（request+response）。 */
/**
 * 契约枚举 `DaemonSourceState`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class DaemonSourceState {
    @SerialName("Unknown")
    UNKNOWN,
    @SerialName("Available")
    AVAILABLE,
    @SerialName("Unavailable")
    UNAVAILABLE,
    @SerialName("Paused")
    PAUSED,
}

/** 契约 `components.schemas.DeviceDeletePreviewDto`（response）。 */
@Serializable
data class DeviceDeletePreviewDto(
    val deviceId: String,
    val displayName: String,
    val eventCount: Int,
    val locationCount: Int,
    val sessionCount: Int,
    val summaryCount: Int,
    val tables: List<DeviceTableCountDto>,
)

/** 契约 `components.schemas.DeviceDeletePreviewDtoApiResponse`（response）。 */
@Serializable
data class DeviceDeletePreviewDtoApiResponse(
    val code: Int,
    val data: DeviceDeletePreviewDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.DeviceDeleteResultDto`（response）。 */
@Serializable
data class DeviceDeleteResultDto(
    val deviceId: String,
    val tables: List<DeviceTableCountDto>,
    val totalRows: Int,
)

/** 契约 `components.schemas.DeviceDeleteResultDtoApiResponse`（response）。 */
@Serializable
data class DeviceDeleteResultDtoApiResponse(
    val code: Int,
    val data: DeviceDeleteResultDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.DeviceDto`（response）。 */
@Serializable
data class DeviceDto(
    val deviceId: String,
    val displayName: String,
)

/** 契约 `components.schemas.DeviceDtoApiResponse`（response）。 */
@Serializable
data class DeviceDtoApiResponse(
    val code: Int,
    val data: DeviceDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.DeviceListDto`（response）。 */
@Serializable
data class DeviceListDto(
    val appVersion: String,
    val brand: String,
    val dataQuality: String,
    val deviceId: String,
    val displayName: String,
    val earliest: String? = null,
    val eventCount: Int,
    val isOnline: Boolean,
    val lastSeenAtUtc: String,
    val latest: String? = null,
    val locationCount: Int,
    val model: String,
    val osVersion: String,
    val registeredAtUtc: String,
    val sessionCount: Int,
    val storageEstimateKb: Long,
    val storagePressure: String,
    val summaryCount: Int,
    val syncStatus: String,
)

/** 契约 `components.schemas.DeviceListDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class DeviceListDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<DeviceListDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.DeviceRenameRequest`（request）。 */
@Serializable
data class DeviceRenameRequest(
    val displayName: String,
)

/** 契约 `components.schemas.DeviceTableCountDto`（response）。 */
@Serializable
data class DeviceTableCountDto(
    val rowCount: Int,
    val table: String,
)

/** 契约 `components.schemas.DismissNoteTaskSuggestionRequest`（request）。 */
@Serializable
data class DismissNoteTaskSuggestionRequest(
    val expectedRevision: String,
)

/** 契约 `components.schemas.EndpointHeartbeatRequest`（request）。 */
@Serializable
data class EndpointHeartbeatRequest(
    val appVersion: String? = null,
    val collectionCacheCount: Int? = null,
    val lastWakeBlockReason: String? = null,
    val platform: String,
    val uploadStatus: String? = null,
)

/** 契约 `components.schemas.EndpointNotificationActionRequest`（request）。 */
@Serializable
data class EndpointNotificationActionRequest(
    val action: String,
    val confirmationId: String? = null,
    val relatedObjectId: String? = null,
    val relatedObjectType: String? = null,
    val riskLevel: String,
)

/** 契约 `components.schemas.EndpointNotificationActionResponse`（response）。 */
@Serializable
data class EndpointNotificationActionResponse(
    val detailUrl: String? = null,
    val message: String? = null,
    val result: String,
)

/** 契约 `components.schemas.EndpointNotificationActionResponseApiResponse`（response）。 */
@Serializable
data class EndpointNotificationActionResponseApiResponse(
    val code: Int,
    val data: EndpointNotificationActionResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.EndpointStatusDto`（response）。 */
@Serializable
data class EndpointStatusDto(
    val appVersion: String? = null,
    val collectionCacheCount: Int,
    val deviceId: String,
    val lastHeartbeatAt: String? = null,
    val lastWakeBlockReason: String? = null,
    val onlineOnlyBlockedCount: Int,
    val platform: String,
    val uploadStatus: String,
)

/** 契约 `components.schemas.EndpointStatusDtoApiResponse`（response）。 */
@Serializable
data class EndpointStatusDtoApiResponse(
    val code: Int,
    val data: EndpointStatusDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.EventAttachmentReferenceDto`（request+response）。 */
@Serializable
data class EventAttachmentReferenceDto(
    val canDownload: Boolean? = null,
    val contentType: String? = null,
    val id: String,
    val kind: String,
    val name: String,
    val size: Long? = null,
)

/** 契约 `components.schemas.EventAttendeeDto`（request+response）。 */
@Serializable
data class EventAttendeeDto(
    val email: String,
    val name: String? = null,
    val type: String? = null,
)

/** 契约 `components.schemas.EventPersonDto`（request+response）。 */
@Serializable
data class EventPersonDto(
    val email: String? = null,
    val name: String? = null,
)

/** 契约 `components.schemas.EventResponse`（response）。 */
@Serializable
data class EventResponse(
    val allDayEndDateExclusive: String? = null,
    val allDayStartDate: String? = null,
    val attachmentReferences: List<EventAttachmentReferenceDto>? = null,
    val attendees: List<EventAttendeeDto>? = null,
    val calendarId: String,
    val categories: List<String>? = null,
    val clientOperationId: String? = null,
    val description: String? = null,
    val descriptionFormat: String? = null,
    val displayLocalEnd: String? = null,
    val displayLocalStart: String? = null,
    val displayTimeZoneId: String? = null,
    val dtEnd: String,
    val dtStart: String,
    val exDatesJson: String? = null,
    val externalLink: String? = null,
    val id: String,
    val importance: String? = null,
    val isAllDay: Boolean? = null,
    val isCancelled: Boolean? = null,
    val isException: Boolean? = null,
    val isMuted: Boolean? = null,
    val isOnlineMeeting: Boolean? = null,
    val isReminderOn: Boolean? = null,
    val isSeriesMaster: Boolean? = null,
    val localEnd: String? = null,
    val localStart: String? = null,
    val location: String? = null,
    val onlineMeetingProvider: String? = null,
    val onlineMeetingUrl: String? = null,
    val organizer: EventPersonDto? = null,
    val originalEventId: String? = null,
    val outlookAdditionalInfo: OutlookAdditionalInfoDto? = null,
    val outlookCalendarBindingId: String? = null,
    val outlookEtag: String? = null,
    val outlookEventId: String? = null,
    val outlookEventType: String? = null,
    val rRule: String? = null,
    val recurrenceId: String? = null,
    val recurrenceMetadataJson: String? = null,
    val reminderMinutesBeforeStart: Int? = null,
    val replayed: Boolean? = null,
    val requiresConfirmation: Boolean? = null,
    val sensitivity: String? = null,
    val seriesMasterId: String? = null,
    val showAs: String? = null,
    val source: String,
    val sourceTimeZoneId: String? = null,
    val sourceUid: String? = null,
    val status: String,
    val timeZoneId: String? = null,
    val timeZoneIdType: String? = null,
    val timeZoneResolution: String? = null,
    val timeZoneSourceType: String? = null,
    val title: String,
    val uid: String,
    val undoAvailable: Boolean? = null,
    val userMessage: String? = null,
)

/** 契约 `components.schemas.EventResponseApiResponse`（response）。 */
@Serializable
data class EventResponseApiResponse(
    val code: Int,
    val data: EventResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.EventResponsePagedResult`（response）。 */
@Serializable
data class EventResponsePagedResult(
    val items: List<EventResponse>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Int,
    val totalPages: Int,
)

/** 契约 `components.schemas.EventResponsePagedResultApiResponse`（response）。 */
@Serializable
data class EventResponsePagedResultApiResponse(
    val code: Int,
    val data: EventResponsePagedResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.GlobalSearchResult`（response）。 */
@Serializable
data class GlobalSearchResult(
    val generatedAt: String,
    val groups: List<SearchGroup>,
    val items: List<SearchResult>,
    val match: String,
    val noteFields: String? = null,
    val page: Int,
    val pageSize: Int,
    val query: String,
    val resultSetRevision: String? = null,
    val scope: String,
    val sort: String,
    val totalCount: Int,
    val totalPages: Int,
)

/** 契约 `components.schemas.GlobalSearchResultApiResponse`（response）。 */
@Serializable
data class GlobalSearchResultApiResponse(
    val code: Int,
    val data: GlobalSearchResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.HabitCadence`（response）。 */
/**
 * 契约枚举 `HabitCadence`（整数，取值：0, 1, 2, 3）。
 * 契约没有给出成员名，臆造名字等于编造接口，因此这里保留契约类型名但按 Int 处理。
 */
typealias HabitCadence = Int

/** 契约 `components.schemas.HabitRoutineDto`（response）。 */
@Serializable
data class HabitRoutineDto(
    val cadence: HabitCadence,
    val description: String? = null,
    val id: String,
    val source: String,
    val status: String,
    val title: String,
)

/** 契约 `components.schemas.HabitRoutineDtoApiResponse`（response）。 */
@Serializable
data class HabitRoutineDtoApiResponse(
    val code: Int,
    val data: HabitRoutineDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.HabitRoutineDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class HabitRoutineDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<HabitRoutineDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.IcsImportForm`（request）。 */
@Serializable
data class IcsImportForm(
    val calendarId: String? = null,
    val file: String,
)

/** 契约 `components.schemas.ImportReport`（response）。 */
@Serializable
data class ImportReport(
    val imported: Int,
    val samples: List<ImportSkippedItem>,
    val skipped: Int,
    val skippedReasons: Map<String, Int>,
)

/** 契约 `components.schemas.ImportReportApiResponse`（response）。 */
@Serializable
data class ImportReportApiResponse(
    val code: Int,
    val data: ImportReport? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.ImportSkippedItem`（response）。 */
@Serializable
data class ImportSkippedItem(
    val reason: String,
    val start: String? = null,
    val title: String,
    val uid: String? = null,
)

/** 契约 `components.schemas.LoginRequest`（request）。 */
@Serializable
data class LoginRequest(
    val password: String,
    val username: String,
)

/** 契约 `components.schemas.MobileAnalyticsRangeDto`（response）。 */
@Serializable
data class MobileAnalyticsRangeDto(
    val localEndDate: String,
    val localStartDate: String,
    val rangeEndUtc: String,
    val rangeStartUtc: String,
    val timezone: String,
)

/** 契约 `components.schemas.MobileAppMetadataDto`（request）。 */
@Serializable
data class MobileAppMetadataDto(
    val category: String? = null,
    val categoryName: String? = null,
    val clientItemKey: String? = null,
    val displayName: String,
    val firstInstallTimeUtc: String? = null,
    val installerPackage: String? = null,
    val installerPackageName: String? = null,
    val isSystemApp: Boolean,
    val lastUpdateTimeUtc: String? = null,
    val packageName: String,
    val rawJson: String,
    val versionCode: Long,
    val versionName: String? = null,
)

/** 契约 `components.schemas.MobileAppUsageSummaryDto`（response）。 */
@Serializable
data class MobileAppUsageSummaryDto(
    val categoryName: String? = null,
    val displayName: String,
    val foregroundSeconds: Long,
    val lastUsedAt: String? = null,
    val launchCount: Int,
    val packageName: String,
    val sessionCount: Int,
    val share: Double,
    val source: String,
)

/** 契约 `components.schemas.MobileDeviceDto`（response）。 */
@Serializable
data class MobileDeviceDto(
    val androidIdHash: String? = null,
    val androidVersion: String,
    val apiLevel: Int? = null,
    val appVersion: String,
    val brand: String,
    val deviceHash: String? = null,
    val deviceId: String,
    val displayName: String,
    val firstSeenAt: String,
    val id: String,
    val isActive: Boolean,
    val lastHeartbeatAt: String? = null,
    val lastSeenAt: String,
    val lastSyncAt: String? = null,
    val manufacturer: String,
    val metadataJson: String,
    val model: String,
    val osVersion: String? = null,
    val sdkInt: Int,
)

/** 契约 `components.schemas.MobileDeviceDtoApiResponse`（response）。 */
@Serializable
data class MobileDeviceDtoApiResponse(
    val code: Int,
    val data: MobileDeviceDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileDeviceRegisterRequest`（request）。 */
@Serializable
data class MobileDeviceRegisterRequest(
    val androidIdHash: String? = null,
    val androidVersion: String,
    val apiLevel: Int? = null,
    val appVersion: String,
    val brand: String,
    val deviceHash: String? = null,
    val deviceId: String,
    val displayName: String,
    val manufacturer: String,
    val metadataJson: String,
    val model: String,
    val osVersion: String? = null,
    val sdkInt: Int,
)

/** 契约 `components.schemas.MobileDroppedReasonSummaryItem`（request）。 */
@Serializable
data class MobileDroppedReasonSummaryItem(
    val count: Int,
    val localDate: String,
    val reason: String,
)

/** 契约 `components.schemas.MobileForensicEventUploadItem`（request）。 */
@Serializable
data class MobileForensicEventUploadItem(
    val clientItemKey: String,
    val eventType: String,
    val occurredAtUtc: String,
    val payloadJson: String? = null,
)

/** 契约 `components.schemas.MobileForensicsIngestResult`（response）。 */
@Serializable
data class MobileForensicsIngestResult(
    val acceptedCount: Int,
    val acceptedDroppedReasonCount: Int,
    val acceptedKeys: List<String>,
    val failedCount: Int,
    val rejectedCount: Int,
    val rejectedKeys: List<String>,
    val skippedCount: Int,
    val skippedKeys: List<String>,
)

/** 契约 `components.schemas.MobileForensicsIngestResultApiResponse`（response）。 */
@Serializable
data class MobileForensicsIngestResultApiResponse(
    val code: Int,
    val data: MobileForensicsIngestResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileForensicsUploadRequest`（request）。 */
@Serializable
data class MobileForensicsUploadRequest(
    val batchId: String? = null,
    val deviceId: String,
    val droppedReasonSummaries: List<MobileDroppedReasonSummaryItem>? = null,
    val events: List<MobileForensicEventUploadItem>? = null,
)

/** 契约 `components.schemas.MobileGapRequest`（request）。 */
@Serializable
data class MobileGapRequest(
    val capabilitiesJson: String? = null,
    val capabilityJson: String,
    val deviceId: String,
    val rangeEndUtc: String,
    val rangeStartUtc: String,
)

/** 契约 `components.schemas.MobileGapResponse`（response）。 */
@Serializable
data class MobileGapResponse(
    val maxBackfillStartUtc: String,
    val windows: List<MobileGapWindowDto>,
)

/** 契约 `components.schemas.MobileGapResponseApiResponse`（response）。 */
@Serializable
data class MobileGapResponseApiResponse(
    val code: Int,
    val data: MobileGapResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileGapWindowDto`（response）。 */
@Serializable
data class MobileGapWindowDto(
    val reason: String,
    val signalsJson: String? = null,
    val sourcePreference: String,
    val windowEndUtc: String,
    val windowStartUtc: String,
)

/** 契约 `components.schemas.MobileGeoBoundsDto`（response）。 */
@Serializable
data class MobileGeoBoundsDto(
    val maxLatitude: Double,
    val maxLongitude: Double,
    val minLatitude: Double,
    val minLongitude: Double,
)

/** 契约 `components.schemas.MobileIngestItemResult`（response）。 */
@Serializable
data class MobileIngestItemResult(
    val clientItemKey: String,
    val code: String,
    val entityType: String,
    val message: String,
    val outcome: String,
)

/** 契约 `components.schemas.MobileLocationAnalyticsOverviewResponse`（response）。 */
@Serializable
data class MobileLocationAnalyticsOverviewResponse(
    val activeSpanSeconds: Long,
    val averageAccuracyMeters: Double,
    val distanceMeters: Double,
    val generatedAt: String,
    val longestStaySeconds: Long,
    val pointCount: Int,
    val qualityFlags: List<String>,
    val qualityIssueCount: Int,
    val range: MobileAnalyticsRangeDto,
    val rejectedPointCount: Int,
    val stayCount: Int,
    val usablePointCount: Int,
)

/** 契约 `components.schemas.MobileLocationAnalyticsOverviewResponseApiResponse`（response）。 */
@Serializable
data class MobileLocationAnalyticsOverviewResponseApiResponse(
    val code: Int,
    val data: MobileLocationAnalyticsOverviewResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileLocationHistoryResponse`（response）。 */
@Serializable
data class MobileLocationHistoryResponse(
    val deviceId: String? = null,
    val end: String? = null,
    val maxAccuracyMeters: Double,
    val points: List<MobileLocationPointDto>,
    val start: String? = null,
)

/** 契约 `components.schemas.MobileLocationHistoryResponseApiResponse`（response）。 */
@Serializable
data class MobileLocationHistoryResponseApiResponse(
    val code: Int,
    val data: MobileLocationHistoryResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileLocationPathPointDto`（response）。 */
@Serializable
data class MobileLocationPathPointDto(
    val horizontalAccuracyMeters: Double,
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val quality: String,
    val qualityFlags: List<String>,
    val recordedAtUtc: String,
)

/** 契约 `components.schemas.MobileLocationPointDto`（response）。 */
@Serializable
data class MobileLocationPointDto(
    val altitudeMeters: Double? = null,
    val bearingAccuracyDegrees: Double? = null,
    val bearingDegrees: Double? = null,
    val deviceId: String,
    val horizontalAccuracyMeters: Double,
    val id: String,
    val isAutoSubmitted: Boolean,
    val latitude: Double,
    val longitude: Double,
    val provider: String,
    val quality: String,
    val rawJson: String,
    val recordedAtUtc: String,
    val source: String? = null,
    val sourceKind: String,
    val speedAccuracyMetersPerSecond: Double? = null,
    val speedMetersPerSecond: Double? = null,
    val submittedAtUtc: String,
    val verticalAccuracyMeters: Double? = null,
)

/** 契约 `components.schemas.MobileLocationPointDtoApiResponse`（response）。 */
@Serializable
data class MobileLocationPointDtoApiResponse(
    val code: Int,
    val data: MobileLocationPointDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileLocationPointRequest`（request）。 */
@Serializable
data class MobileLocationPointRequest(
    val altitudeMeters: Double? = null,
    val bearingAccuracyDegrees: Double? = null,
    val bearingDegrees: Double? = null,
    val deviceId: String,
    val horizontalAccuracyMeters: Double,
    val isAutoSubmitted: Boolean,
    val isMock: Boolean? = null,
    val latitude: Double,
    val longitude: Double,
    val provider: String,
    val rawJson: String,
    val recordedAtUtc: String,
    val source: String? = null,
    val sourceKind: String,
    val speedAccuracyMetersPerSecond: Double? = null,
    val speedMetersPerSecond: Double? = null,
    val verticalAccuracyMeters: Double? = null,
)

/** 契约 `components.schemas.MobileLocationPointsUploadRequest`（request）。 */
@Serializable
data class MobileLocationPointsUploadRequest(
    val points: List<MobileLocationPointRequest>,
)

/** 契约 `components.schemas.MobileLocationPointsUploadResult`（response）。 */
@Serializable
data class MobileLocationPointsUploadResult(
    val acceptedCount: Int,
    val itemResults: List<MobileIngestItemResult>,
    val rejectedCount: Int,
    val skippedCount: Int,
)

/** 契约 `components.schemas.MobileLocationPointsUploadResultApiResponse`（response）。 */
@Serializable
data class MobileLocationPointsUploadResultApiResponse(
    val code: Int,
    val data: MobileLocationPointsUploadResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileLocationSegmentDto`（response）。 */
@Serializable
data class MobileLocationSegmentDto(
    val averageAccuracyMeters: Double,
    val averageSpeedMetersPerSecond: Double,
    val bounds: MobileGeoBoundsDto? = null,
    val deviceId: String,
    val distanceMeters: Double,
    val durationSeconds: Long,
    val endUtc: String,
    val id: String,
    val kind: String,
    val localEnd: String,
    val localStart: String,
    val maxAccuracyMeters: Double,
    val path: List<MobileLocationPathPointDto>,
    val pointCount: Int,
    val quality: String,
    val qualityFlags: List<String>,
    val startUtc: String,
    val trackId: String,
)

/** 契约 `components.schemas.MobileLocationSegmentPointPageDto`（response）。 */
@Serializable
data class MobileLocationSegmentPointPageDto(
    val hasMore: Boolean,
    val items: List<MobileLocationPointDto>,
    val nextCursor: String? = null,
)

/** 契约 `components.schemas.MobileLocationSegmentPointPageDtoApiResponse`（response）。 */
@Serializable
data class MobileLocationSegmentPointPageDtoApiResponse(
    val code: Int,
    val data: MobileLocationSegmentPointPageDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileLocationTrackDto`（response）。 */
@Serializable
data class MobileLocationTrackDto(
    val bounds: MobileGeoBoundsDto? = null,
    val deviceId: String,
    val distanceMeters: Double,
    val durationSeconds: Long,
    val endUtc: String,
    val id: String,
    val pointCount: Int,
    val qualityFlags: List<String>,
    val segmentCount: Int,
    val segments: List<MobileLocationSegmentDto>,
    val startUtc: String,
)

/** 契约 `components.schemas.MobileLocationTrackDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class MobileLocationTrackDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<MobileLocationTrackDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileQualityComponentDto`（response）。 */
@Serializable
data class MobileQualityComponentDto(
    val checkedAt: String,
    val details: Map<String, String>,
    val key: String,
    val message: String,
    val name: String,
    val status: PimHealthStatus,
)

/** 契约 `components.schemas.MobileQualityIssueDto`（response）。 */
@Serializable
data class MobileQualityIssueDto(
    val code: String,
    val componentKey: String,
    val message: String,
    val nextStep: String? = null,
    val severity: PimHealthStatus,
)

/** 契约 `components.schemas.MobileQualityResponse`（response）。 */
@Serializable
data class MobileQualityResponse(
    val checkedAt: String,
    val components: List<MobileQualityComponentDto>,
    val issues: List<MobileQualityIssueDto>,
    val label: String,
    val message: String,
    val nextSteps: List<String>,
    val overallStatus: PimHealthStatus,
)

/** 契约 `components.schemas.MobileQualityResponseApiResponse`（response）。 */
@Serializable
data class MobileQualityResponseApiResponse(
    val code: Int,
    val data: MobileQualityResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileSyncBatchSummaryDto`（response）。 */
@Serializable
data class MobileSyncBatchSummaryDto(
    val acceptedEventCount: Int,
    val acceptedLocationCount: Int,
    val clientBatchId: String,
    val deviceId: String,
    val errorMessage: String? = null,
    val id: String,
    val rejectedItemCount: Int,
    val rejectedLocationCount: Int,
    val skippedEventCount: Int,
    val sourceWindowEndUtc: String,
    val sourceWindowStartUtc: String,
    val status: String,
    val submittedAtUtc: String,
)

/** 契约 `components.schemas.MobileTimelineItemDto`（response）。 */
@Serializable
data class MobileTimelineItemDto(
    val confidence: Double,
    val deviceId: String,
    val displayName: String,
    val durationSeconds: Long,
    val end: String? = null,
    val id: String,
    val kind: String,
    val packageName: String,
    val reason: String,
    val source: String,
    val start: String,
)

/** 契约 `components.schemas.MobileTimelineResponse`（response）。 */
@Serializable
data class MobileTimelineResponse(
    val date: String,
    val deviceId: String? = null,
    val fallbackSummaries: List<MobileTimelineItemDto>,
    val fallbackTotalCount: Int? = null,
    val generatedAt: String,
    val hasMore: Boolean? = null,
    val items: List<MobileTimelineItemDto>,
    val page: Int? = null,
    val pageSize: Int? = null,
    val sessionTotalCount: Int? = null,
    val sessions: List<MobileTimelineItemDto>,
    val totalCount: Int? = null,
    val truncated: Boolean? = null,
)

/** 契约 `components.schemas.MobileTimelineResponseApiResponse`（response）。 */
@Serializable
data class MobileTimelineResponseApiResponse(
    val code: Int,
    val data: MobileTimelineResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileUsageEventDto`（request）。 */
@Serializable
data class MobileUsageEventDto(
    val className: String? = null,
    val clientItemKey: String? = null,
    val collectedAtUtc: String,
    val eventTimestampUtc: String,
    val eventType: String,
    val packageName: String,
    val rawJson: String,
)

/** 契约 `components.schemas.MobileUsageEventsUploadRequest`（request）。 */
@Serializable
data class MobileUsageEventsUploadRequest(
    val apps: List<MobileAppMetadataDto>,
    val batchId: String? = null,
    val clientBatchId: String,
    val deviceId: String,
    val events: List<MobileUsageEventDto>,
    val fallbackSummaries: List<MobileUsageSummaryDto>,
    val sourceWindowEndUtc: String,
    val sourceWindowStartUtc: String,
    val summaries: List<MobileUsageSummaryDto>? = null,
    val windowEndUtc: String? = null,
    val windowStartUtc: String? = null,
)

/** 契约 `components.schemas.MobileUsageIngestResult`（response）。 */
@Serializable
data class MobileUsageIngestResult(
    val acceptedCount: Int,
    val batchId: String,
    val failedCount: Int,
    val itemResults: List<MobileIngestItemResult>,
    val leaseUntilUtc: String? = null,
    val processingState: String? = null,
    val rejectedCount: Int,
    val retryAfterSeconds: Int? = null,
    val retryAtUtc: String? = null,
    val skippedCount: Int,
)

/** 契约 `components.schemas.MobileUsageIngestResultApiResponse`（response）。 */
@Serializable
data class MobileUsageIngestResultApiResponse(
    val code: Int,
    val data: MobileUsageIngestResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.MobileUsageSummaryDto`（request）。 */
@Serializable
data class MobileUsageSummaryDto(
    val clientItemKey: String? = null,
    val lastTimeUsedUtc: String? = null,
    val packageName: String,
    val rawJson: String,
    val sourceKind: String,
    val totalTimeForegroundMs: Long,
    val totalTimeVisibleMs: Long? = null,
    val windowEndUtc: String,
    val windowStartUtc: String,
)

/** 契约 `components.schemas.MobileUsageSummaryResponse`（response）。 */
@Serializable
data class MobileUsageSummaryResponse(
    val appRanking: List<MobileAppUsageSummaryDto>,
    val appSwitchCount: Int,
    val appsUsed: Int,
    val completeness: Double,
    val date: String,
    val deviceId: String? = null,
    val fallbackForegroundSeconds: Long,
    val generatedAt: String,
    val lastSyncAt: String? = null,
    val qualityIssueCount: Int,
    val syncBatches: List<MobileSyncBatchSummaryDto>,
    val totalForegroundSeconds: Long,
)

/** 契约 `components.schemas.MobileUsageSummaryResponseApiResponse`（response）。 */
@Serializable
data class MobileUsageSummaryResponseApiResponse(
    val code: Int,
    val data: MobileUsageSummaryResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NativeNotePageDto`（response）。 */
@Serializable
data class NativeNotePageDto(
    val items: List<NativeNoteSummaryDto>,
    val nextCursor: String? = null,
    val offset: Int,
    val total: Int,
)

/** 契约 `components.schemas.NativeNotePageDtoApiResponse`（response）。 */
@Serializable
data class NativeNotePageDtoApiResponse(
    val code: Int,
    val data: NativeNotePageDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NativeNoteProcessingSummaryDto`（response）。 */
@Serializable
data class NativeNoteProcessingSummaryDto(
    val organizationState: NoteProcessingChainState,
    val organizationUpdatedAt: String? = null,
    val state: NoteProcessingState,
    val transcriptionState: NoteProcessingChainState,
    val transcriptionUpdatedAt: String? = null,
    val uploadCreatedAt: String,
    val uploadPhase: String,
)

/** 契约 `components.schemas.NativeNoteRecordingSummaryDto`（response）。 */
@Serializable
data class NativeNoteRecordingSummaryDto(
    val recordingCount: Int,
    val sampleRate: Int,
    val totalDurationMilliseconds: Long,
    val totalSamples: Long,
)

/** 契约 `components.schemas.NativeNoteSummaryDto`（response）。 */
@Serializable
data class NativeNoteSummaryDto(
    val audio: NativeNoteRecordingSummaryDto,
    val createdAt: String,
    val currentVersionId: String,
    val hasConflict: Boolean,
    val lastModifiedAt: String? = null,
    val noteId: String,
    val processing: NativeNoteProcessingSummaryDto,
    val title: String,
)

/** 契约 `components.schemas.NoteAsrAttemptDto`（response）。 */
@Serializable
data class NoteAsrAttemptDto(
    val errorMessage: String? = null,
    val evidenceId: String? = null,
    val logId: String? = null,
    val providerHandle: String? = null,
    val receiptKind: String? = null,
    val requestId: String,
    val status: String,
)

/** 契约 `components.schemas.NoteAsrDestinationDto`（response）。 */
@Serializable
data class NoteAsrDestinationDto(
    val backgroundProcessingAvailable: Boolean,
    val displayName: String,
    val endpoint: String,
    val languages: List<String>,
    val model: String,
    val modelId: String,
    val modelRevision: String,
    val presetId: String,
    val presetVersion: String,
)

/** 契约 `components.schemas.NoteAsrDestinationsDto`（response）。 */
@Serializable
data class NoteAsrDestinationsDto(
    val items: List<NoteAsrDestinationDto>,
    val total: Int,
)

/** 契约 `components.schemas.NoteAsrDestinationsDtoApiResponse`（response）。 */
@Serializable
data class NoteAsrDestinationsDtoApiResponse(
    val code: Int,
    val data: NoteAsrDestinationsDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteAsrRouteConsent`（request）。 */
@Serializable
data class NoteAsrRouteConsent(
    val batchScopeConfirmed: Boolean? = null,
    val configRevision: String,
    val confirmed: Boolean,
    val consentVersion: String,
    val executionMode: String? = null,
    val route: String,
)

/** 契约 `components.schemas.NoteAsrSegmentDto`（response）。 */
@Serializable
data class NoteAsrSegmentDto(
    val attempts: List<NoteAsrAttemptDto>,
    val chunkIndex: Int,
    val coverageJson: String? = null,
    val evidenceId: String? = null,
    val index: Int,
    val providerHandle: String? = null,
    val receiptKind: String? = null,
    val recordingId: String,
    val recordingOffsetSamples: Long,
    val recordingSegment: Int,
    val samples: Long,
    val sourceFileIndex: Int,
    val sourceOffsetSamples: Long,
    val sourcePath: String,
    val sourceSha256: String,
    val status: String,
    val timelineOffsetSamples: Long,
    val transcript: String? = null,
)

/** 契约 `components.schemas.NoteAsrSegmentsDto`（response）。 */
@Serializable
data class NoteAsrSegmentsDto(
    val items: List<NoteAsrSegmentDto>,
    val offset: Int,
    val total: Int,
)

/** 契约 `components.schemas.NoteAsrSegmentsDtoApiResponse`（response）。 */
@Serializable
data class NoteAsrSegmentsDtoApiResponse(
    val code: Int,
    val data: NoteAsrSegmentsDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteAsrSourceDto`（response）。 */
@Serializable
data class NoteAsrSourceDto(
    val createdAt: String,
    val hasConflict: Boolean,
    val isCurrent: Boolean,
    val noteId: String,
    val phase: String,
    val recordings: Int,
    val sampleRate: Int,
    val title: String,
    val totalSamples: Long,
    val versionId: String,
)

/** 契约 `components.schemas.NoteAsrSourcesDto`（response）。 */
@Serializable
data class NoteAsrSourcesDto(
    val items: List<NoteAsrSourceDto>,
    val offset: Int,
    val total: Int,
)

/** 契约 `components.schemas.NoteAsrSourcesDtoApiResponse`（response）。 */
@Serializable
data class NoteAsrSourcesDtoApiResponse(
    val code: Int,
    val data: NoteAsrSourcesDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteAsrTaskDto`（response）。 */
@Serializable
data class NoteAsrTaskDto(
    val attemptId: String? = null,
    val backgroundProcessingAvailable: Boolean? = null,
    val completedSamples: Long,
    val completedSegments: Int,
    val createdAt: String,
    val destination: AiAsrDestinationConsent? = null,
    val executionMode: String? = null,
    val failedSegments: Int,
    val inputSha256: String,
    val language: String,
    val manifestSha256: String,
    val noteId: String,
    val phase: String,
    val revision: String,
    val route: String? = null,
    val routeConfigRevision: String? = null,
    val routeConsentVersion: String? = null,
    val sampleRate: Int,
    val stopRequested: Boolean,
    val taskId: String,
    val totalSamples: Long,
    val totalSegments: Int,
    val updatedAt: String,
    val versionId: String,
)

/** 契约 `components.schemas.NoteAsrTaskDtoApiResponse`（response）。 */
@Serializable
data class NoteAsrTaskDtoApiResponse(
    val code: Int,
    val data: NoteAsrTaskDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteAsrTaskDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class NoteAsrTaskDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<NoteAsrTaskDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedArtifactDto`（response）。 */
@Serializable
data class NoteDerivedArtifactDto(
    val artifactId: String,
    val headVersionId: String? = null,
    val kind: NoteDerivedArtifactKind,
    val noteId: String,
    val revision: String,
    val versions: List<NoteDerivedVersionSummaryDto>,
)

/** 契约 `components.schemas.NoteDerivedArtifactDtoApiResponse`（response）。 */
@Serializable
data class NoteDerivedArtifactDtoApiResponse(
    val code: Int,
    val data: NoteDerivedArtifactDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedArtifactDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class NoteDerivedArtifactDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<NoteDerivedArtifactDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedArtifactKind`（response）。 */
/**
 * 契约枚举 `NoteDerivedArtifactKind`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteDerivedArtifactKind {
    @SerialName("CompleteRecord")
    COMPLETERECORD,
    @SerialName("IndependentAnalysis")
    INDEPENDENTANALYSIS,
}

/** 契约 `components.schemas.NoteDerivedArtifactRefDto`（response）。 */
@Serializable
data class NoteDerivedArtifactRefDto(
    val artifactId: String,
    val headVersionId: String? = null,
    val kind: NoteDerivedArtifactKind,
)

/** 契约 `components.schemas.NoteDerivedAttemptDto`（response）。 */
@Serializable
data class NoteDerivedAttemptDto(
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val logId: String? = null,
    val requestId: String,
    val status: String,
)

/** 契约 `components.schemas.NoteDerivedCoverageDto`（response）。 */
@Serializable
data class NoteDerivedCoverageDto(
    val complete: Boolean,
    val completedInkPreviews: Int,
    val completedPhotos: Int,
    val completedTranscriptSegments: Int,
    val completedVisionBatches: Int,
    val inkPreviews: Int,
    val issues: List<NoteDerivedIssueDto>,
    val photos: Int,
    val textBlocks: Int,
    val transcriptSegments: Int,
    val visionBatches: Int,
)

/** 契约 `components.schemas.NoteDerivedDestinationDto`（response）。 */
@Serializable
data class NoteDerivedDestinationDto(
    val backgroundProcessingAvailable: Boolean,
    val capabilities: List<String>,
    val displayName: String,
    val endpoint: String,
    val model: String,
    val modelId: String,
    val modelRevision: String,
)

/** 契约 `components.schemas.NoteDerivedDestinationsDto`（response）。 */
@Serializable
data class NoteDerivedDestinationsDto(
    val defaultModelId: String? = null,
    val items: List<NoteDerivedDestinationDto>,
    val purpose: AiPurpose? = null,
    val total: Int,
)

/** 契约 `components.schemas.NoteDerivedDestinationsDtoApiResponse`（response）。 */
@Serializable
data class NoteDerivedDestinationsDtoApiResponse(
    val code: Int,
    val data: NoteDerivedDestinationsDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedGenerationConsent`（request+response）。 */
@Serializable
data class NoteDerivedGenerationConsent(
    val confirmed: Boolean,
    val endpoint: String,
    val modelId: String,
    val modelRevision: String,
)

/** 契约 `components.schemas.NoteDerivedIssueDto`（response）。 */
@Serializable
data class NoteDerivedIssueDto(
    val blockId: String? = null,
    val code: String,
    val message: String,
    val sourcePath: String? = null,
    val stepKey: String? = null,
)

/** 契约 `components.schemas.NoteDerivedLimitsDto`（response）。 */
@Serializable
data class NoteDerivedLimitsDto(
    val maxDerivedContentCharacters: Int,
    val maxEvidenceCharsPerStep: Int,
    val maxEvidenceSteps: Int,
    val maxImageBytes: Int,
    val maxImages: Int,
    val maxImagesPerVisionCall: Int,
    val maxSynthesisInputChars: Int,
    val maxVisionCallBytes: Int,
    val maxVisionCalls: Int,
)

/** 契约 `components.schemas.NoteDerivedLimitsDtoApiResponse`（response）。 */
@Serializable
data class NoteDerivedLimitsDtoApiResponse(
    val code: Int,
    val data: NoteDerivedLimitsDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedMutationDto`（response）。 */
@Serializable
data class NoteDerivedMutationDto(
    val artifact: NoteDerivedArtifactDto,
    val hasConflict: Boolean,
    val isHead: Boolean,
    val versionId: String,
)

/** 契约 `components.schemas.NoteDerivedMutationDtoApiResponse`（response）。 */
@Serializable
data class NoteDerivedMutationDtoApiResponse(
    val code: Int,
    val data: NoteDerivedMutationDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedStepDto`（response）。 */
@Serializable
data class NoteDerivedStepDto(
    val attempts: List<NoteDerivedAttemptDto>,
    val key: String,
    val kind: NoteDerivedStepKind,
    val status: String,
)

/** 契约 `components.schemas.NoteDerivedStepKind`（response）。 */
/**
 * 契约枚举 `NoteDerivedStepKind`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteDerivedStepKind {
    @SerialName("ImageEvidence")
    IMAGEEVIDENCE,
    @SerialName("RecordSynthesis")
    RECORDSYNTHESIS,
    @SerialName("AnalysisSynthesis")
    ANALYSISSYNTHESIS,
}

/** 契约 `components.schemas.NoteDerivedStepsDto`（response）。 */
@Serializable
data class NoteDerivedStepsDto(
    val items: List<NoteDerivedStepDto>,
    val offset: Int,
    val total: Int,
)

/** 契约 `components.schemas.NoteDerivedStepsDtoApiResponse`（response）。 */
@Serializable
data class NoteDerivedStepsDtoApiResponse(
    val code: Int,
    val data: NoteDerivedStepsDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedTaskDto`（response）。 */
@Serializable
data class NoteDerivedTaskDto(
    val artifacts: List<NoteDerivedArtifactRefDto>,
    val asrRevision: String? = null,
    val asrTaskId: String? = null,
    val awaitingAsr: Boolean? = null,
    val backgroundProcessingAvailable: Boolean? = null,
    val coverage: NoteDerivedCoverageDto,
    val createdAt: String,
    val destination: NoteDerivedGenerationConsent,
    val inputSha256: String,
    val issues: List<NoteDerivedIssueDto>,
    val manifestSha256: String,
    val noteId: String,
    val phase: String,
    val planVersion: String,
    val revision: String,
    val sourceVersionId: String,
    val steps: List<NoteDerivedStepDto>,
    val stopRequested: Boolean,
    val taskId: String,
    val updatedAt: String,
)

/** 契约 `components.schemas.NoteDerivedTaskDtoApiResponse`（response）。 */
@Serializable
data class NoteDerivedTaskDtoApiResponse(
    val code: Int,
    val data: NoteDerivedTaskDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedTaskDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class NoteDerivedTaskDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<NoteDerivedTaskDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedVersionAuthor`（response）。 */
/**
 * 契约枚举 `NoteDerivedVersionAuthor`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteDerivedVersionAuthor {
    @SerialName("Model")
    MODEL,
    @SerialName("User")
    USER,
}

/** 契约 `components.schemas.NoteDerivedVersionDto`（response）。 */
@Serializable
data class NoteDerivedVersionDto(
    val aiCallLogId: String? = null,
    val artifactId: String,
    val author: NoteDerivedVersionAuthor,
    val contentMarkdown: String,
    val contentSha256: String,
    val coverage: NoteDerivedCoverageDto? = null,
    val createdAt: String,
    val generationTaskId: String? = null,
    val hasConflict: Boolean,
    val inputSha256: String,
    val isHead: Boolean,
    val kind: NoteDerivedArtifactKind,
    val manifestSha256: String,
    val modelEndpoint: String? = null,
    val modelProfileId: String? = null,
    val modelRevision: String? = null,
    val observedHeadVersionId: String? = null,
    val parentVersionId: String? = null,
    val planVersion: String,
    val promptVersion: String,
    val sourceCompleteRecordVersionId: String? = null,
    val sourceVersionId: String,
    val versionId: String,
)

/** 契约 `components.schemas.NoteDerivedVersionDtoApiResponse`（response）。 */
@Serializable
data class NoteDerivedVersionDtoApiResponse(
    val code: Int,
    val data: NoteDerivedVersionDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteDerivedVersionSummaryDto`（response）。 */
@Serializable
data class NoteDerivedVersionSummaryDto(
    val author: NoteDerivedVersionAuthor,
    val contentSha256: String,
    val createdAt: String,
    val generationTaskId: String? = null,
    val hasConflict: Boolean,
    val isHead: Boolean,
    val parentVersionId: String? = null,
    val sourceCompleteRecordVersionId: String? = null,
    val sourceVersionId: String,
    val versionId: String,
)

/** 契约 `components.schemas.NoteMaterialUploadDto`（response）。 */
@Serializable
data class NoteMaterialUploadDto(
    val baseVersionId: String? = null,
    val createdAt: String,
    val currentVersionId: String? = null,
    val expiresAt: String,
    val files: List<NoteMaterialUploadFileDto>,
    val hasConflict: Boolean,
    val isCurrent: Boolean,
    val lastModifiedAt: String? = null,
    val limits: NoteMaterialUploadLimitsDto,
    val noteId: String,
    val phase: String,
    val versionId: String,
)

/** 契约 `components.schemas.NoteMaterialUploadDtoApiResponse`（response）。 */
@Serializable
data class NoteMaterialUploadDtoApiResponse(
    val code: Int,
    val data: NoteMaterialUploadDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteMaterialUploadFileDto`（response）。 */
@Serializable
data class NoteMaterialUploadFileDto(
    val index: Int,
    val kind: String,
    val partCount: Int,
    val path: String,
    val sha256: String,
    val sizeBytes: Long,
    val uploadedParts: List<Int>,
)

/** 契约 `components.schemas.NoteMaterialUploadLimitsDto`（response）。 */
@Serializable
data class NoteMaterialUploadLimitsDto(
    val maxFiles: Int,
    val maxMetadataCharacters: Int,
    val maxPendingVersions: Int,
    val maxUserReservedBytes: Long,
    val maxVersionBytes: Long,
    val maxVersionsPerUser: Int,
    val partSizeBytes: Int,
    val uploadExpiryHours: Int,
)

/** 契约 `components.schemas.NoteMaterialVersionDto`（response）。 */
@Serializable
data class NoteMaterialVersionDto(
    val inputJson: String,
    val manifestJson: String,
    val upload: NoteMaterialUploadDto,
)

/** 契约 `components.schemas.NoteMaterialVersionDtoApiResponse`（response）。 */
@Serializable
data class NoteMaterialVersionDtoApiResponse(
    val code: Int,
    val data: NoteMaterialVersionDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteProcessingArtifactDto`（response）。 */
@Serializable
data class NoteProcessingArtifactDto(
    val artifactId: String,
    val headVersionId: String? = null,
    val kind: NoteDerivedArtifactKind,
)

/** 契约 `components.schemas.NoteProcessingChainDto`（response）。 */
@Serializable
data class NoteProcessingChainDto(
    val completedItems: Int,
    val errors: List<String>,
    val failedItems: Int,
    val hasResult: Boolean,
    val items: List<NoteProcessingItemDto>,
    val kind: NoteProcessingTaskKind,
    val phase: String? = null,
    val revision: String? = null,
    val state: NoteProcessingChainState,
    val taskCreated: Boolean,
    val taskId: String? = null,
    val totalItems: Int,
    val waitingReason: String? = null,
)

/** 契约 `components.schemas.NoteProcessingChainState`（response）。 */
/**
 * 契约枚举 `NoteProcessingChainState`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteProcessingChainState {
    @SerialName("NotApplicable")
    NOTAPPLICABLE,
    @SerialName("WaitingForMaterial")
    WAITINGFORMATERIAL,
    @SerialName("WaitingForAsr")
    WAITINGFORASR,
    @SerialName("PendingStart")
    PENDINGSTART,
    @SerialName("Queued")
    QUEUED,
    @SerialName("Running")
    RUNNING,
    @SerialName("Succeeded")
    SUCCEEDED,
    @SerialName("NeedsAttention")
    NEEDSATTENTION,
    @SerialName("Stopped")
    STOPPED,
}

/** 契约 `components.schemas.NoteProcessingIssueDto`（response）。 */
@Serializable
data class NoteProcessingIssueDto(
    val code: String,
    val message: String,
    val task: NoteProcessingTaskKind? = null,
)

/** 契约 `components.schemas.NoteProcessingItemDto`（response）。 */
@Serializable
data class NoteProcessingItemDto(
    val error: String? = null,
    val key: String,
    val state: String,
)

/** 契约 `components.schemas.NoteProcessingState`（response）。 */
/**
 * 契约枚举 `NoteProcessingState`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteProcessingState {
    @SerialName("WaitingForMaterial")
    WAITINGFORMATERIAL,
    @SerialName("PendingProcessing")
    PENDINGPROCESSING,
    @SerialName("Processing")
    PROCESSING,
    @SerialName("PartiallyCompleted")
    PARTIALLYCOMPLETED,
    @SerialName("Completed")
    COMPLETED,
    @SerialName("NeedsAttention")
    NEEDSATTENTION,
}

/** 契约 `components.schemas.NoteProcessingStatusDto`（response）。 */
@Serializable
data class NoteProcessingStatusDto(
    val artifacts: List<NoteProcessingArtifactDto>,
    val asr: NoteProcessingChainDto,
    val autoProcessingEnabled: Boolean,
    val autoStarted: Boolean,
    val createdAt: String,
    val derived: NoteProcessingChainDto,
    val incrementalScopeSupported: Boolean,
    val issues: List<NoteProcessingIssueDto>,
    val manualStartAvailable: Boolean,
    val noteId: String,
    val pendingReason: String? = null,
    val processingId: String,
    val recycleStopped: Boolean? = null,
    val resumePending: Boolean? = null,
    val scope: String,
    val state: NoteProcessingState,
    val updatedAt: String,
    val versionId: String,
)

/** 契约 `components.schemas.NoteProcessingStatusDtoApiResponse`（response）。 */
@Serializable
data class NoteProcessingStatusDtoApiResponse(
    val code: Int,
    val data: NoteProcessingStatusDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteProcessingTaskKind`（response）。 */
/**
 * 契约枚举 `NoteProcessingTaskKind`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteProcessingTaskKind {
    @SerialName("Asr")
    ASR,
    @SerialName("Derived")
    DERIVED,
}

/** 契约 `components.schemas.NoteTaskSuggestionDto`（response）。 */
@Serializable
data class NoteTaskSuggestionDto(
    val artifactId: String,
    val calendarId: String? = null,
    val confirmedAt: String? = null,
    val createdAt: String,
    val description: String? = null,
    val dismissedAt: String? = null,
    val due: String? = null,
    val end: String? = null,
    val eventId: String? = null,
    val extractionId: String,
    val id: String,
    val kind: NoteTaskSuggestionKindDto,
    val noteId: String,
    val ordinal: Int,
    val priority: Int,
    val revision: String,
    val sourceContentSha256: String,
    val sourceGenerationTaskId: String? = null,
    val sourceInputSha256: String,
    val sourceManifestSha256: String,
    val start: String? = null,
    val status: NoteTaskSuggestionStatusDto,
    val taskBookId: String? = null,
    val taskId: String? = null,
    val timeZoneId: String? = null,
    val title: String,
    val updatedAt: String,
    val versionId: String,
)

/** 契约 `components.schemas.NoteTaskSuggestionDtoApiResponse`（response）。 */
@Serializable
data class NoteTaskSuggestionDtoApiResponse(
    val code: Int,
    val data: NoteTaskSuggestionDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteTaskSuggestionExtractionDto`（response）。 */
@Serializable
data class NoteTaskSuggestionExtractionDto(
    val aiCallLogId: String? = null,
    val artifactId: String,
    val attemptCount: Int,
    val createdAt: String,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val finishedAt: String? = null,
    val id: String,
    val modelEndpoint: String,
    val modelProfileId: String,
    val modelRevision: String,
    val noteId: String,
    val promptVersion: String,
    val requestId: String,
    val revision: String,
    val sourceContentSha256: String,
    val sourceGenerationTaskId: String? = null,
    val sourceInputSha256: String,
    val sourceManifestSha256: String,
    val startedAt: String? = null,
    val status: NoteTaskSuggestionExtractionStatusDto,
    val suggestionCount: Int,
    val updatedAt: String,
    val versionId: String,
)

/** 契约 `components.schemas.NoteTaskSuggestionExtractionDtoApiResponse`（response）。 */
@Serializable
data class NoteTaskSuggestionExtractionDtoApiResponse(
    val code: Int,
    val data: NoteTaskSuggestionExtractionDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteTaskSuggestionExtractionStatusDto`（response）。 */
/**
 * 契约枚举 `NoteTaskSuggestionExtractionStatusDto`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteTaskSuggestionExtractionStatusDto {
    @SerialName("Queued")
    QUEUED,
    @SerialName("Running")
    RUNNING,
    @SerialName("Succeeded")
    SUCCEEDED,
    @SerialName("Failed")
    FAILED,
}

/** 契约 `components.schemas.NoteTaskSuggestionKindDto`（response）。 */
/**
 * 契约枚举 `NoteTaskSuggestionKindDto`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteTaskSuggestionKindDto {
    @SerialName("Task")
    TASK,
    @SerialName("Event")
    EVENT,
}

/** 契约 `components.schemas.NoteTaskSuggestionListDto`（response）。 */
@Serializable
data class NoteTaskSuggestionListDto(
    val items: List<NoteTaskSuggestionDto>,
    val total: Int,
)

/** 契约 `components.schemas.NoteTaskSuggestionListDtoApiResponse`（response）。 */
@Serializable
data class NoteTaskSuggestionListDtoApiResponse(
    val code: Int,
    val data: NoteTaskSuggestionListDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.NoteTaskSuggestionStatusDto`（response）。 */
/**
 * 契约枚举 `NoteTaskSuggestionStatusDto`：wire 值由 `@SerialName` 固定，写错取值编译期就不通过。
 */
@Serializable
enum class NoteTaskSuggestionStatusDto {
    @SerialName("Draft")
    DRAFT,
    @SerialName("Confirmed")
    CONFIRMED,
    @SerialName("Dismissed")
    DISMISSED,
}

/** 契约 `components.schemas.OperationConfirmationDto`（response）。 */
@Serializable
data class OperationConfirmationDto(
    val afterJson: String? = null,
    val aiRecommendation: String? = null,
    val allowedActions: List<String>? = null,
    val auditBatchId: String? = null,
    val beforeJson: String? = null,
    val changedFields: List<String>? = null,
    val confirmedAt: String? = null,
    val correlationId: String? = null,
    val createdAt: String,
    val executedAt: String? = null,
    val expiresAt: String,
    val externalEffect: String? = null,
    val id: String,
    val objectId: String? = null,
    val objectType: String? = null,
    val operationType: String,
    val payloadJson: String,
    val previewJson: String,
    val recoveryPath: String? = null,
    val requestedByUserId: String? = null,
    val requiresSecondLevelConfirmation: Boolean? = null,
    val requiresStrictConfirmation: Boolean? = null,
    val resultJson: String? = null,
    val riskLevel: OperationRiskLevel,
    val source: String,
    val status: OperationConfirmationStatus,
    val summary: String,
)

/** 契约 `components.schemas.OperationConfirmationDtoApiResponse`（response）。 */
@Serializable
data class OperationConfirmationDtoApiResponse(
    val code: Int,
    val data: OperationConfirmationDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.OperationConfirmationDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class OperationConfirmationDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<OperationConfirmationDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.OperationConfirmationStatus`（response）。 */
/**
 * 契约枚举 `OperationConfirmationStatus`（整数，取值：0, 1, 2, 3, 4）。
 * 契约没有给出成员名，臆造名字等于编造接口，因此这里保留契约类型名但按 Int 处理。
 */
typealias OperationConfirmationStatus = Int

/** 契约 `components.schemas.OperationRiskLevel`（response）。 */
/**
 * 契约枚举 `OperationRiskLevel`（整数，取值：0, 1, 2, 10, 11, 12, 13, 14）。
 * 契约没有给出成员名，臆造名字等于编造接口，因此这里保留契约类型名但按 Int 处理。
 */
typealias OperationRiskLevel = Int

/** 契约 `components.schemas.OutlookAdditionalInfoDto`（response）。 */
@Serializable
data class OutlookAdditionalInfoDto(
    val groups: List<OutlookAdditionalInfoGroupDto>,
    val hiddenFieldCount: Int,
)

/** 契约 `components.schemas.OutlookAdditionalInfoGroupDto`（response）。 */
@Serializable
data class OutlookAdditionalInfoGroupDto(
    val items: List<OutlookAdditionalInfoItemDto>,
    val key: String,
    val label: String,
)

/** 契约 `components.schemas.OutlookAdditionalInfoItemDto`（response）。 */
@Serializable
data class OutlookAdditionalInfoItemDto(
    val key: String,
    val label: String,
    val value: String,
)

/** 契约 `components.schemas.OutlookSyncBatchResponse`（response）。 */
@Serializable
data class OutlookSyncBatchResponse(
    val cancelRequested: Boolean? = null,
    val confirmationCount: Int,
    val conflictCount: Int,
    val createdCount: Int,
    val errorSummary: String? = null,
    val failureCount: Int,
    val finishedAt: String? = null,
    val id: String,
    val mode: String? = null,
    val perCalendarJson: String? = null,
    val provider: String,
    val readCount: Int,
    val requestedWindowEnd: String? = null,
    val requestedWindowStart: String? = null,
    val startedAt: String,
    val status: String,
    val steps: List<OutlookSyncStep>,
    val updatedCount: Int,
)

/** 契约 `components.schemas.OutlookSyncBatchResponseApiResponse`（response）。 */
@Serializable
data class OutlookSyncBatchResponseApiResponse(
    val code: Int,
    val data: OutlookSyncBatchResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.OutlookSyncRequest`（request）。 */
@Serializable
data class OutlookSyncRequest(
    val calendarBindingIds: List<String>? = null,
    val mode: String,
    val rangeEnd: String? = null,
    val rangeStart: String? = null,
    val retryOfBatchId: String? = null,
)

/** 契约 `components.schemas.OutlookSyncStep`（response）。 */
@Serializable
data class OutlookSyncStep(
    val at: String,
    val detail: String,
    val name: String,
    val status: String,
)

/** 契约 `components.schemas.OutlookWriteResult`（response）。 */
@Serializable
data class OutlookWriteResult(
    val clientOperationId: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val event: EventResponse? = null,
    val latestEtag: String? = null,
    val latestEvent: EventResponse? = null,
    val noChangesApplied: Boolean? = null,
    val replayed: Boolean? = null,
    val requiresConfirmation: Boolean? = null,
    val status: String,
    val undoAvailable: Boolean? = null,
    val userMessage: String? = null,
)

/** 契约 `components.schemas.OutlookWriteResultApiResponse`（response）。 */
@Serializable
data class OutlookWriteResultApiResponse(
    val code: Int,
    val data: OutlookWriteResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.PcDetailRecord`（response）。 */
@Serializable
data class PcDetailRecord(
    val absorbedDurationSeconds: Double? = null,
    val absorbedShortEventsCount: Int? = null,
    val appName: String? = null,
    val audible: Boolean? = null,
    val browserAppName: String? = null,
    val browserWindowTitle: String? = null,
    val bucketType: String? = null,
    val categoryColor: String? = null,
    val categoryName: String? = null,
    val classificationConfidence: Double? = null,
    val classificationExplanation: String? = null,
    val classificationSource: String? = null,
    val deviceId: String,
    val displayName: String? = null,
    val domain: String? = null,
    val durationSeconds: Double? = null,
    val end: String? = null,
    val incognito: Boolean? = null,
    val interpretationVersion: String? = null,
    val isLocalFile: Boolean? = null,
    val keyCounts: Map<String, Int>? = null,
    val keyPresses: Int? = null,
    val mouseDistance: Double? = null,
    val path: String? = null,
    val projectTag: String? = null,
    val raw: JsonElement? = null,
    val recordKey: String? = null,
    val recordKeyStability: String? = null,
    val recordKeyVersion: String? = null,
    val recordType: String,
    val scrollDistance: Double? = null,
    val sourceBucketIds: List<String>? = null,
    val sourceType: String? = null,
    val sourceWebEventIds: List<Long>? = null,
    val sourceWindowEventIds: List<Long>? = null,
    val start: String,
    val tabCount: Int? = null,
    val title: String? = null,
    val totalClicks: Int? = null,
    val url: String? = null,
)

/** 契约 `components.schemas.PimHealthStatus`（response）。 */
/**
 * 契约枚举 `PimHealthStatus`（整数，取值：0, 1, 2, 3）。
 * 契约没有给出成员名，臆造名字等于编造接口，因此这里保留契约类型名但按 Int 处理。
 */
typealias PimHealthStatus = Int

/** 契约 `components.schemas.PromoteNoteMaterialVersionRequest`（request）。 */
@Serializable
data class PromoteNoteMaterialVersionRequest(
    val expectedCurrentVersionId: String? = null,
)

/** 契约 `components.schemas.QuickNoteAttachmentDto`（response）。 */
@Serializable
data class QuickNoteAttachmentDto(
    val contentType: String,
    val createdAt: String,
    val downloadUrl: String,
    val fileName: String,
    val id: String,
    val previewUrl: String? = null,
    val sizeBytes: Long,
)

/** 契约 `components.schemas.QuickNoteDetailDto`（response）。 */
@Serializable
data class QuickNoteDetailDto(
    val archivedAt: String? = null,
    val attachments: List<QuickNoteAttachmentDto>,
    val contentMarkdown: String,
    val createdAt: String,
    val id: String,
    val metadataJson: String,
    val source: String,
    val status: String,
    val updatedAt: String,
)

/** 契约 `components.schemas.QuickNoteDetailDtoApiResponse`（response）。 */
@Serializable
data class QuickNoteDetailDtoApiResponse(
    val code: Int,
    val data: QuickNoteDetailDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.QuickNoteListItemDto`（response）。 */
@Serializable
data class QuickNoteListItemDto(
    val archivedAt: String? = null,
    val attachmentCount: Int,
    val attachments: List<QuickNoteAttachmentDto>? = null,
    val contentPreview: String,
    val createdAt: String,
    val id: String,
    val source: String,
    val status: String,
    val updatedAt: String,
)

/** 契约 `components.schemas.QuickNoteListItemDtoPagedResult`（response）。 */
@Serializable
data class QuickNoteListItemDtoPagedResult(
    val items: List<QuickNoteListItemDto>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Int,
    val totalPages: Int,
)

/** 契约 `components.schemas.QuickNoteListItemDtoPagedResultApiResponse`（response）。 */
@Serializable
data class QuickNoteListItemDtoPagedResultApiResponse(
    val code: Int,
    val data: QuickNoteListItemDtoPagedResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.RefreshRequest`（request）。 */
@Serializable
data class RefreshRequest(
    val refreshToken: String,
)

/** 契约 `components.schemas.ReminderResponse`（response）。 */
@Serializable
data class ReminderResponse(
    val body: String,
    val channels: List<String>,
    val doNotDisturbEnd: String? = null,
    val doNotDisturbStart: String? = null,
    val id: String,
    val relatedObjectId: String,
    val relatedObjectType: String,
    val riskLevel: String,
    val scheduledAt: String,
    val status: String,
    val title: String,
    val triggerReason: String,
)

/** 契约 `components.schemas.ReminderResponseApiResponse`（response）。 */
@Serializable
data class ReminderResponseApiResponse(
    val code: Int,
    val data: ReminderResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.ReminderResponseIReadOnlyListApiResponse`（response）。 */
@Serializable
data class ReminderResponseIReadOnlyListApiResponse(
    val code: Int,
    val data: List<ReminderResponse>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.RestoreQuickNoteRequest`（request）。 */
@Serializable
data class RestoreQuickNoteRequest(
    val status: String,
)

/** 契约 `components.schemas.RetryNoteAsrRequest`（request）。 */
@Serializable
data class RetryNoteAsrRequest(
    val acknowledgePossibleDuplicateCharge: Boolean,
    val consent: AiAsrDestinationConsent? = null,
    val expectedRevision: String,
    val expectedUserId: String,
    val retryId: String,
    val segmentIndexes: List<Int>,
)

/** 契约 `components.schemas.RetryNoteDerivedTaskRequest`（request）。 */
@Serializable
data class RetryNoteDerivedTaskRequest(
    val acknowledgePossibleDuplicateCharge: Boolean,
    val consent: NoteDerivedGenerationConsent,
    val expectedRevision: String,
    val expectedUserId: String,
    val retryId: String,
    val stepKeys: List<String>,
)

/** 契约 `components.schemas.SaveAppKnowledgeContextRequest`（request）。 */
@Serializable
data class SaveAppKnowledgeContextRequest(
    val appId: String? = null,
    val confidence: Double? = null,
    val enabled: Boolean? = null,
    val patternType: String,
    val patternValue: String,
    val processName: String,
    val projectTag: String? = null,
    val targetCategoryName: String? = null,
)

/** 契约 `components.schemas.SaveNoteDerivedManualRevisionRequest`（request）。 */
@Serializable
data class SaveNoteDerivedManualRevisionRequest(
    val contentMarkdown: String,
    val expectedHeadRevision: String,
    val expectedHeadVersionId: String? = null,
    val revisionId: String,
)

/** 契约 `components.schemas.SearchEventOccurrence`（response）。 */
@Serializable
data class SearchEventOccurrence(
    val eventId: String,
    val recurrenceId: String? = null,
    val seriesMasterId: String? = null,
    val startsAt: String,
)

/** 契约 `components.schemas.SearchFieldLocation`（response）。 */
@Serializable
data class SearchFieldLocation(
    val evidenceId: String? = null,
    val excerpt: String? = null,
    val field: String,
    val index: Int? = null,
    val label: String,
    val pending: Boolean? = null,
    val segmentIndex: Int? = null,
    val sourceId: String? = null,
    val taskId: String? = null,
    val versionId: String? = null,
)

/** 契约 `components.schemas.SearchGroup`（response）。 */
@Serializable
data class SearchGroup(
    val domain: String,
    val failure: SearchGroupFailure? = null,
    val items: List<SearchResult>,
    val label: String,
    val totalCount: Int,
)

/** 契约 `components.schemas.SearchGroupFailure`（response）。 */
@Serializable
data class SearchGroupFailure(
    val code: String,
    val correlationId: String,
    val message: String,
    val retryable: Boolean,
)

/** 契约 `components.schemas.SearchResult`（response）。 */
@Serializable
data class SearchResult(
    val createdAt: String? = null,
    val domain: String? = null,
    val eventOccurrence: SearchEventOccurrence? = null,
    val fieldLocations: List<SearchFieldLocation>? = null,
    val hasConflict: Boolean? = null,
    val id: String,
    val matchedFields: List<String>? = null,
    val moduleName: String,
    val score: Double? = null,
    val snippet: String,
    val sortKey: String? = null,
    val sourceState: String? = null,
    val title: String,
    val type: String,
    val updatedAt: String? = null,
    val url: String,
)

/** 契约 `components.schemas.SelectNoteDerivedVersionRequest`（request）。 */
@Serializable
data class SelectNoteDerivedVersionRequest(
    val expectedHeadRevision: String,
    val versionId: String,
)

/** 契约 `components.schemas.SetupInitializeRequest`（request）。 */
@Serializable
data class SetupInitializeRequest(
    val password: String,
    val token: String,
    val username: String,
)

/** 契约 `components.schemas.SetupStatusResponse`（response）。 */
@Serializable
data class SetupStatusResponse(
    val needsSetup: Boolean,
)

/** 契约 `components.schemas.SiteDailyRowDto`（response）。 */
@Serializable
data class SiteDailyRowDto(
    val date: String,
    val focusMs: Long,
    val host: String,
    val mediaMs: Long,
    val runMs: Long,
    val visitCount: Long,
)

/** 契约 `components.schemas.SiteDailyRowDtoListApiResponse`（response）。 */
@Serializable
data class SiteDailyRowDtoListApiResponse(
    val code: Int,
    val data: List<SiteDailyRowDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.SiteSummaryDto`（response）。 */
@Serializable
data class SiteSummaryDto(
    val from: String,
    val siteCount: Int,
    val to: String,
    val topHosts: List<SiteTopHostDto>,
    val totalFocusMs: Long,
    val totalMediaMs: Long,
    val totalRunMs: Long,
    val totalVisits: Long,
)

/** 契约 `components.schemas.SiteSummaryDtoApiResponse`（response）。 */
@Serializable
data class SiteSummaryDtoApiResponse(
    val code: Int,
    val data: SiteSummaryDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.SiteTimelineRowDto`（response）。 */
@Serializable
data class SiteTimelineRowDto(
    val durationMs: Long,
    val host: String,
    val startMs: Long,
)

/** 契约 `components.schemas.SiteTimelineRowDtoListApiResponse`（response）。 */
@Serializable
data class SiteTimelineRowDtoListApiResponse(
    val code: Int,
    val data: List<SiteTimelineRowDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.SiteTopHostDto`（response）。 */
@Serializable
data class SiteTopHostDto(
    val alias: String? = null,
    val focusMs: Long,
    val host: String,
    val visitCount: Long,
)

/** 契约 `components.schemas.StartNoteAsrRequest`（request）。 */
@Serializable
data class StartNoteAsrRequest(
    val consent: AiAsrDestinationConsent? = null,
    val expectedUserId: String,
    val language: String? = null,
    val parentTaskId: String? = null,
    val reprocessReason: String? = null,
    val route: NoteAsrRouteConsent? = null,
    val taskId: String,
    val versionId: String,
)

/** 契约 `components.schemas.StartNoteDerivedTaskRequest`（request）。 */
@Serializable
data class StartNoteDerivedTaskRequest(
    val asrTaskId: String? = null,
    val consent: NoteDerivedGenerationConsent,
    val expectedUserId: String,
    val taskId: String,
    val versionId: String,
)

/** 契约 `components.schemas.StartNoteTaskSuggestionExtractionRequest`（request）。 */
@Serializable
data class StartNoteTaskSuggestionExtractionRequest(
    val acknowledgePossibleCharge: Boolean,
    val artifactId: String,
    val consent: NoteDerivedGenerationConsent,
    val expectedContentSha256: String,
    val expectedUserId: String,
    val noteId: String,
    val requestId: String,
    val versionId: String,
)

/** 契约 `components.schemas.StatusComponentDto`（response）。 */
@Serializable
data class StatusComponentDto(
    val checkedAt: String,
    val details: Map<String, String>,
    val key: String,
    val kind: StatusComponentKind,
    val message: String,
    val name: String,
    val status: PimHealthStatus,
)

/** 契约 `components.schemas.StatusComponentKind`（response）。 */
/**
 * 契约枚举 `StatusComponentKind`（整数，取值：0, 1, 2, 3, 4, 5, 6, 7）。
 * 契约没有给出成员名，臆造名字等于编造接口，因此这里保留契约类型名但按 Int 处理。
 */
typealias StatusComponentKind = Int

/** 契约 `components.schemas.StringApiResponse`（response）。 */
@Serializable
data class StringApiResponse(
    val code: Int,
    val data: String? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.SystemStatusDetailDto`（response）。 */
@Serializable
data class SystemStatusDetailDto(
    val components: List<StatusComponentDto>,
    val nextSteps: List<String>,
    val summary: SystemStatusSummaryDto,
)

/** 契约 `components.schemas.SystemStatusDetailDtoApiResponse`（response）。 */
@Serializable
data class SystemStatusDetailDtoApiResponse(
    val code: Int,
    val data: SystemStatusDetailDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.SystemStatusSummaryDto`（response）。 */
@Serializable
data class SystemStatusSummaryDto(
    val checkedAt: String,
    val label: String,
    val message: String,
    val status: PimHealthStatus,
)

/** 契约 `components.schemas.TaskBookDto`（response）。 */
@Serializable
data class TaskBookDto(
    val domainProjectId: String? = null,
    val id: String,
    val kind: String,
    val name: String,
    val status: String,
    val taskCount: Int? = null,
)

/** 契约 `components.schemas.TaskBookDtoApiResponse`（response）。 */
@Serializable
data class TaskBookDtoApiResponse(
    val code: Int,
    val data: TaskBookDto? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.TaskBookDtoIReadOnlyListApiResponse`（response）。 */
@Serializable
data class TaskBookDtoIReadOnlyListApiResponse(
    val code: Int,
    val data: List<TaskBookDto>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.TaskExecutionSegmentResponse`（response）。 */
@Serializable
data class TaskExecutionSegmentResponse(
    val confirmationId: String? = null,
    val endsAt: String? = null,
    val id: String,
    val planningReason: String? = null,
    val source: String,
    val startsAt: String,
    val status: String,
    val taskId: String,
    val taskTitle: String,
)

/** 契约 `components.schemas.TaskExecutionSegmentResponseApiResponse`（response）。 */
@Serializable
data class TaskExecutionSegmentResponseApiResponse(
    val code: Int,
    val data: TaskExecutionSegmentResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.TaskExecutionSegmentResponseIReadOnlyListApiResponse`（response）。 */
@Serializable
data class TaskExecutionSegmentResponseIReadOnlyListApiResponse(
    val code: Int,
    val data: List<TaskExecutionSegmentResponse>? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.TaskResponse`（response）。 */
@Serializable
data class TaskResponse(
    val calendarId: String? = null,
    val description: String? = null,
    val dtStart: String? = null,
    val due: String? = null,
    val estimatedDuration: String? = null,
    val id: String,
    val isInbox: Boolean,
    val minimumSegment: String? = null,
    val percentComplete: Int? = null,
    val plannedEnd: String? = null,
    val priority: Int,
    val sortOrder: Int,
    val status: String,
    val subTasks: List<TaskResponse>,
    val taskBookId: String? = null,
    val title: String,
    val uid: String,
)

/** 契约 `components.schemas.TaskResponseApiResponse`（response）。 */
@Serializable
data class TaskResponseApiResponse(
    val code: Int,
    val data: TaskResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.TaskResponsePagedResult`（response）。 */
@Serializable
data class TaskResponsePagedResult(
    val items: List<TaskResponse>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Int,
    val totalPages: Int,
)

/** 契约 `components.schemas.TaskResponsePagedResultApiResponse`（response）。 */
@Serializable
data class TaskResponsePagedResultApiResponse(
    val code: Int,
    val data: TaskResponsePagedResult? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.TaskTimerStateResponse`（response）。 */
@Serializable
data class TaskTimerStateResponse(
    val accumulatedSeconds: Long,
    val runningSegmentId: String? = null,
    val runningSince: String? = null,
    val segmentCount: Int,
    val taskId: String,
    val taskStatus: String,
)

/** 契约 `components.schemas.TaskTimerStateResponseApiResponse`（response）。 */
@Serializable
data class TaskTimerStateResponseApiResponse(
    val code: Int,
    val data: TaskTimerStateResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.TypedDetailQueryResponse`（response）。 */
@Serializable
data class TypedDetailQueryResponse(
    val items: List<PcDetailRecord>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Int,
    val totalPages: Int,
)

/** 契约 `components.schemas.TypedDetailQueryResponseApiResponse`（response）。 */
@Serializable
data class TypedDetailQueryResponseApiResponse(
    val code: Int,
    val data: TypedDetailQueryResponse? = null,
    val message: String,
    val timestamp: String,
)

/** 契约 `components.schemas.UpdateEventRequest`（request）。 */
@Serializable
data class UpdateEventRequest(
    val allDayEndDateExclusive: String? = null,
    val allDayStartDate: String? = null,
    val attachmentReferences: List<EventAttachmentReferenceDto>? = null,
    val attendees: List<EventAttendeeDto>? = null,
    val calendarId: String,
    val categories: List<String>? = null,
    val description: String? = null,
    val descriptionFormat: String? = null,
    val dtEnd: String,
    val dtStart: String,
    val externalLink: String? = null,
    val importance: String? = null,
    val isAllDay: Boolean? = null,
    val isException: Boolean? = null,
    val isMuted: Boolean? = null,
    val isOnlineMeeting: Boolean? = null,
    val isReminderOn: Boolean? = null,
    val isSeriesMaster: Boolean? = null,
    val location: String? = null,
    val onlineMeetingProvider: String? = null,
    val onlineMeetingUrl: String? = null,
    val organizer: EventPersonDto? = null,
    val rRule: String? = null,
    val recurrenceId: String? = null,
    val reminderMinutesBeforeStart: Int? = null,
    val sensitivity: String? = null,
    val seriesMasterId: String? = null,
    val showAs: String? = null,
    val timeZoneId: String? = null,
    val title: String,
    val uid: String? = null,
)

/** 契约 `components.schemas.UpdateNoteTaskSuggestionRequest`（request）。 */
@Serializable
data class UpdateNoteTaskSuggestionRequest(
    val calendarId: String? = null,
    val description: String? = null,
    val due: String? = null,
    val end: String? = null,
    val expectedRevision: String,
    val priority: Int,
    val start: String? = null,
    val taskBookId: String? = null,
    val timeZoneId: String? = null,
    val title: String,
)

/** 契约 `components.schemas.UpdateQuickNoteRequest`（request）。 */
@Serializable
data class UpdateQuickNoteRequest(
    val attachmentIds: List<String>? = null,
    val contentMarkdown: String,
    val status: String? = null,
)

/** 契约 `components.schemas.UpdateTaskRequest`（request）。 */
@Serializable
data class UpdateTaskRequest(
    val calendarId: String? = null,
    val description: String? = null,
    val dtStart: String? = null,
    val due: String? = null,
    val estimatedDuration: String? = null,
    val minimumSegment: String? = null,
    val percentComplete: Int? = null,
    val plannedEnd: String? = null,
    val priority: Int? = null,
    val status: String? = null,
    val taskBookId: String? = null,
    val title: String? = null,
)

/** 契约 `components.schemas.UserInfo`（response）。 */
@Serializable
data class UserInfo(
    val displayName: String? = null,
    val id: String,
    val role: String,
    val username: String,
)
