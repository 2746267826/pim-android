package com.pim.core.network

import com.pim.core.contract.ClientShellLatestResponse
import com.pim.core.contract.DaemonHeartbeatDtoApiResponse
import com.pim.core.contract.DaemonHeartbeatRequest
import com.pim.core.contract.EndpointHeartbeatRequest
import com.pim.core.contract.EndpointNotificationActionRequest
import com.pim.core.contract.EndpointNotificationActionResponseApiResponse
import com.pim.core.contract.EndpointStatusDtoApiResponse
import com.pim.core.contract.CreateNotificationSubscriptionRequest
import com.pim.core.contract.NotificationCapabilitiesDtoApiResponse
import com.pim.core.contract.NotificationClickedResponseApiResponse
import com.pim.core.contract.NotificationDismissResponseApiResponse
import com.pim.core.contract.NotificationDtoApiResponse
import com.pim.core.contract.NotificationListResponseApiResponse
import com.pim.core.contract.NotificationLocalPostAcceptedResponseApiResponse
import com.pim.core.contract.NotificationPreferenceDtoApiResponse
import com.pim.core.contract.NotificationReadAllResponseApiResponse
import com.pim.core.contract.NotificationReadResponseApiResponse
import com.pim.core.contract.NotificationSubscriptionDtoApiResponse
import com.pim.core.contract.NotificationSubscriptionRevokeResponseApiResponse
import com.pim.core.contract.RevokeCurrentNotificationSubscriptionRequest
import com.pim.core.contract.UpdateNotificationPreferencesRequest
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.Header
import retrofit2.http.GET
import retrofit2.http.PUT
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

interface DevicesApi {
    // Daemon
    @POST("daemon/heartbeat")
    suspend fun sendHeartbeat(@Body request: DaemonHeartbeatRequest): DaemonHeartbeatDtoApiResponse

    // Endpoint shell
    /**
     * 端点心跳（工单 06）：端点页 `GET /api/v1/endpoints` 的唯一数据来源。
     *
     * `last_heartbeat_at` 由服务端按**收到请求的时刻**写入 —— 请求体里没有时间字段，
     * 客户端无法（也不应该）伪造"设备最后一次活着的时间"。
     */
    @POST("endpoints/{deviceId}/heartbeat")
    suspend fun sendEndpointHeartbeat(
        @Path("deviceId") deviceId: String,
        @Body request: EndpointHeartbeatRequest
    ): EndpointStatusDtoApiResponse

    @POST("endpoints/{deviceId}/notification-actions")
    suspend fun sendEndpointNotificationAction(
        @Path("deviceId") deviceId: String,
        @Body request: EndpointNotificationActionRequest
    ): EndpointNotificationActionResponseApiResponse

    @GET("notifications/capabilities")
    suspend fun getNotificationCapabilities(): NotificationCapabilitiesDtoApiResponse

    @GET("notifications/preferences")
    suspend fun getNotificationPreferences(
        @Header("X-Pim-Device-Id") deviceId: String
    ): NotificationPreferenceDtoApiResponse

    @PUT("notifications/preferences")
    suspend fun updateNotificationPreferences(
        @Header("X-Pim-Device-Id") deviceId: String,
        @Body request: UpdateNotificationPreferencesRequest
    ): NotificationPreferenceDtoApiResponse

    @POST("notifications/subscriptions")
    suspend fun upsertNotificationSubscription(
        @Body request: CreateNotificationSubscriptionRequest
    ): NotificationSubscriptionDtoApiResponse

    @POST("notifications/subscriptions/revoke-current")
    suspend fun revokeCurrentNotificationSubscription(
        @Body request: RevokeCurrentNotificationSubscriptionRequest
    ): NotificationSubscriptionRevokeResponseApiResponse

    @GET("notifications")
    suspend fun getNotifications(
        @Header("X-Pim-Device-Id") deviceId: String,
        @Query("limit") limit: Int,
        @Query("before") before: Long? = null
    ): NotificationListResponseApiResponse

    @GET("notifications/{id}")
    suspend fun getNotification(
        @Path("id") id: String,
        @Header("X-Pim-Device-Id") deviceId: String
    ): NotificationDtoApiResponse

    @POST("notifications/{id}/read")
    suspend fun markNotificationRead(@Path("id") id: String): NotificationReadResponseApiResponse

    @POST("notifications/read-all")
    suspend fun markAllNotificationsRead(): NotificationReadAllResponseApiResponse

    @POST("notifications/{id}/dismiss")
    suspend fun dismissNotification(
        @Path("id") id: String,
        @Header("X-Pim-Device-Id") deviceId: String
    ): NotificationDismissResponseApiResponse

    @POST("notifications/{id}/clicked")
    suspend fun markNotificationClicked(
        @Path("id") id: String,
        @Header("X-Pim-Device-Id") deviceId: String
    ): NotificationClickedResponseApiResponse

    @POST("notifications/{id}/local-post-accepted")
    suspend fun markNotificationLocalPostAccepted(
        @Path("id") id: String,
        @Header("X-Pim-Device-Id") deviceId: String
    ): NotificationLocalPostAcceptedResponseApiResponse

    @GET("/api/client/shell/latest")
    suspend fun getClientLatest(): ClientShellLatestResponse
}
