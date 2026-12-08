package com.pim.core.network

import com.pim.core.contract.SystemStatusDetailDtoApiResponse
import retrofit2.http.GET

interface SystemApi {
    @GET("status")
    suspend fun getSystemStatus(): SystemStatusDetailDtoApiResponse
}
