package com.pim.core.network

import com.pim.core.contract.SetupInitializeRequest
import com.pim.core.contract.SetupStatusResponse
import com.pim.core.contract.StringApiResponse
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST

/**
 * Q01 首启初始化边界。
 *
 * `GET /api/setup/status` 与 `POST /api/setup/initialize` 都不在 `/api/v1/` 下，
 * 因此这里用绝对路径；客户端只能通过 [ApiClientProvider.setupApiServiceForServer]
 * 创建匿名、按服务器隔离的实例。
 */
interface SetupApiService {
    @GET("/api/setup/status")
    suspend fun getSetupStatus(): SetupStatusResponse

    @POST("/api/setup/initialize")
    suspend fun initializeSetup(@Body request: SetupInitializeRequest): StringApiResponse
}
