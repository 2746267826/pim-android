package com.pim.core.network

import com.pim.core.contract.AuthResponseApiResponse
import com.pim.core.contract.LoginRequest
import com.pim.core.contract.RefreshRequest
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.POST

interface AuthApi {
    // Auth
    @POST("auth/login")
    suspend fun login(@Body request: LoginRequest): AuthResponseApiResponse

    @POST("auth/refresh")
    suspend fun refresh(@Body request: RefreshRequest): Response<AuthResponseApiResponse>
}
