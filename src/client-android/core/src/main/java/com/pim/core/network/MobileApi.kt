package com.pim.core.network

import com.pim.core.contract.DeviceDeletePreviewDtoApiResponse
import com.pim.core.contract.DeviceDeleteResultDtoApiResponse
import com.pim.core.contract.DeviceDtoApiResponse
import com.pim.core.contract.DeviceListDtoIReadOnlyListApiResponse
import com.pim.core.contract.DeviceRenameRequest
import com.pim.core.contract.MobileDeviceDtoApiResponse
import com.pim.core.contract.MobileDeviceRegisterRequest
import com.pim.core.contract.MobileForensicsIngestResultApiResponse
import com.pim.core.contract.MobileForensicsUploadRequest
import com.pim.core.contract.MobileGapRequest
import com.pim.core.contract.MobileGapResponseApiResponse
import com.pim.core.contract.MobileLocationAnalyticsOverviewResponseApiResponse
import com.pim.core.contract.MobileLocationHistoryResponseApiResponse
import com.pim.core.contract.MobileLocationPointDtoApiResponse
import com.pim.core.contract.MobileLocationPointRequest
import com.pim.core.contract.MobileLocationPointsUploadRequest
import com.pim.core.contract.MobileLocationPointsUploadResultApiResponse
import com.pim.core.contract.MobileLocationSegmentPointPageDtoApiResponse
import com.pim.core.contract.MobileLocationTrackDtoIReadOnlyListApiResponse
import com.pim.core.contract.MobileQualityResponseApiResponse
import com.pim.core.contract.MobileTimelineResponseApiResponse
import com.pim.core.contract.MobileUsageEventsUploadRequest
import com.pim.core.contract.MobileUsageIngestResultApiResponse
import com.pim.core.contract.MobileUsageSummaryResponseApiResponse
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

interface MobileApi {
    // Mobile
    @POST("mobile/devices/register")
    suspend fun registerMobileDevice(@Body request: MobileDeviceRegisterRequest): MobileDeviceDtoApiResponse

    @GET("mobile/devices/manage")
    suspend fun getManagedDevices(@Query("sortBy") sortBy: String? = null): DeviceListDtoIReadOnlyListApiResponse

    @POST("mobile/devices/{deviceId}/rename")
    suspend fun renameManagedDevice(
        @Path("deviceId") deviceId: String,
        @Body request: DeviceRenameRequest
    ): DeviceDtoApiResponse

    @GET("mobile/devices/{deviceId}/delete-preview")
    suspend fun getManagedDeviceDeletePreview(@Path("deviceId") deviceId: String): DeviceDeletePreviewDtoApiResponse

    @DELETE("mobile/devices/{deviceId}")
    suspend fun deleteManagedDevice(@Path("deviceId") deviceId: String): DeviceDeleteResultDtoApiResponse

    @POST("mobile/sync/gaps")
    suspend fun getMobileGaps(@Body request: MobileGapRequest): MobileGapResponseApiResponse

    @POST("mobile/usage/events")
    suspend fun uploadMobileUsage(@Body request: MobileUsageEventsUploadRequest): MobileUsageIngestResultApiResponse

    /** 阶段一取证事件上报（REQ-5）：与使用记录走独立通道。 */
    @POST("mobile/forensics/events")
    suspend fun uploadMobileForensics(
        @Body request: MobileForensicsUploadRequest
    ): MobileForensicsIngestResultApiResponse

    @POST("mobile/location/points")
    suspend fun uploadMobileLocation(@Body request: MobileLocationPointRequest): MobileLocationPointDtoApiResponse

    /**
     * 批量补传通道（客户端积压时用）：一次请求上传多个定位点，逐条返回结果。
     *
     * 与单点端点共用同一套幂等语义（同一 设备+时刻+经纬度 只保留一行）。
     */
    @POST("mobile/location/points/batch")
    suspend fun uploadMobileLocationsBatch(
        @Body request: MobileLocationPointsUploadRequest
    ): MobileLocationPointsUploadResultApiResponse

    @GET("mobile/summary")
    suspend fun getMobileSummary(
        @Query("date") date: String? = null,
        @Query("deviceId") deviceId: String? = null
    ): MobileUsageSummaryResponseApiResponse

    @GET("mobile/timeline")
    suspend fun getMobileTimeline(
        @Query("date") date: String? = null,
        @Query("deviceId") deviceId: String? = null,
        @Query("page") page: Int? = null,
        @Query("pageSize") pageSize: Int? = null
    ): MobileTimelineResponseApiResponse

    @GET("mobile/quality")
    suspend fun getMobileQuality(
        @Query("date") date: String? = null,
        @Query("deviceId") deviceId: String? = null,
        @Query("rangeStartUtc") rangeStartUtc: String? = null,
        @Query("rangeEndUtc") rangeEndUtc: String? = null
    ): MobileQualityResponseApiResponse

    @GET("mobile/location/history")
    suspend fun getMobileLocationHistory(
        @Query("rangeStartUtc") rangeStartUtc: String? = null,
        @Query("rangeEndUtc") rangeEndUtc: String? = null,
        @Query("deviceId") deviceId: String? = null,
        @Query("maxAccuracyMeters") maxAccuracyMeters: Double = 50.0
    ): MobileLocationHistoryResponseApiResponse

    @GET("mobile/location/analytics/overview")
    suspend fun getMobileLocationOverview(
        @Query("rangeStartUtc") rangeStartUtc: String,
        @Query("rangeEndUtc") rangeEndUtc: String,
        @Query("deviceId") deviceId: String? = null,
        @Query("maxAccuracyMeters") maxAccuracyMeters: Double = 50.0
    ): MobileLocationAnalyticsOverviewResponseApiResponse

    @GET("mobile/location/analytics/tracks")
    suspend fun getMobileLocationTracks(
        @Query("rangeStartUtc") rangeStartUtc: String,
        @Query("rangeEndUtc") rangeEndUtc: String,
        @Query("deviceId") deviceId: String? = null,
        @Query("maxAccuracyMeters") maxAccuracyMeters: Double = 50.0
    ): MobileLocationTrackDtoIReadOnlyListApiResponse

    @GET("mobile/location/analytics/segments/{segmentId}/points")
    suspend fun getMobileLocationSegmentPoints(
        @Path("segmentId") segmentId: String,
        @Query("rangeStartUtc") rangeStartUtc: String? = null,
        @Query("rangeEndUtc") rangeEndUtc: String? = null,
        @Query("timezone") timezone: String? = null,
        @Query("deviceId") deviceId: String? = null,
        @Query("maxAccuracyMeters") maxAccuracyMeters: Double = 50.0,
        @Query("includeRejected") includeRejected: Boolean = false,
        @Query("cursor") cursor: String? = null,
        @Query("pageSize") pageSize: Int? = null
    ): MobileLocationSegmentPointPageDtoApiResponse
}
