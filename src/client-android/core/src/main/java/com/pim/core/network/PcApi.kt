package com.pim.core.network

import com.pim.core.contract.AppKnowledgeAppDtoListApiResponse
import com.pim.core.contract.AppKnowledgeContextDtoApiResponse
import com.pim.core.contract.AppKnowledgeContextDtoListApiResponse
import com.pim.core.contract.CategorySaveRequest
import com.pim.core.contract.CategoryTreeNodeApiResponse
import com.pim.core.contract.CategoryTreeNodeListApiResponse
import com.pim.core.contract.SaveAppKnowledgeContextRequest
import com.pim.core.contract.SiteDailyRowDtoListApiResponse
import com.pim.core.contract.SiteSummaryDtoApiResponse
import com.pim.core.contract.SiteTimelineRowDtoListApiResponse
import com.pim.core.contract.StringApiResponse
import com.pim.core.contract.TypedDetailQueryResponseApiResponse
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

interface PcApi {
    @GET("pc/detail")
    suspend fun getPcDetail(
        @Query("dateFrom") dateFrom: String? = null,
        @Query("dateTo") dateTo: String? = null,
        @Query("deviceId") deviceId: String? = null,
        @Query("eventType") eventType: String? = null,
        @Query("domain") domain: String? = null,
        @Query("title") title: String? = null,
        @Query("url") url: String? = null,
        @Query("view") view: String? = null,
        @Query("page") page: Int = 1,
        @Query("pageSize") pageSize: Int = 50,
    ): TypedDetailQueryResponseApiResponse

    @GET("pc/browser-tt/summary")
    suspend fun getBrowserUsageSummary(
        @Query("date") date: String? = null,
        @Query("from") from: String? = null,
        @Query("to") to: String? = null,
    ): SiteSummaryDtoApiResponse

    @GET("pc/browser-tt/daily")
    suspend fun getBrowserUsageDaily(
        @Query("date") date: String? = null,
        @Query("from") from: String? = null,
        @Query("to") to: String? = null,
    ): SiteDailyRowDtoListApiResponse

    @GET("pc/browser-tt/timeline")
    suspend fun getBrowserUsageTimeline(@Query("date") date: String): SiteTimelineRowDtoListApiResponse

    // Workbench knowledge categories and app-context rules.
    @GET("pc/categories/tree")
    suspend fun getKnowledgeCategoryTree(): CategoryTreeNodeListApiResponse

    @POST("pc/categories")
    suspend fun saveKnowledgeCategory(@Body request: CategorySaveRequest): CategoryTreeNodeApiResponse

    @DELETE("pc/categories/{id}")
    suspend fun deleteKnowledgeCategory(@Path("id") id: String): StringApiResponse

    @GET("pc/app-knowledge/apps")
    suspend fun getAppKnowledgeApps(@Query("search") search: String? = null): AppKnowledgeAppDtoListApiResponse

    @GET("pc/app-knowledge/apps/{appId}/contexts")
    suspend fun getAppKnowledgeContexts(@Path("appId") appId: String): AppKnowledgeContextDtoListApiResponse

    @POST("pc/app-knowledge/contexts")
    suspend fun saveAppKnowledgeContext(
        @Body request: SaveAppKnowledgeContextRequest
    ): AppKnowledgeContextDtoApiResponse

    @DELETE("pc/app-knowledge/contexts/{id}")
    suspend fun deleteAppKnowledgeContext(@Path("id") id: String): StringApiResponse
}
