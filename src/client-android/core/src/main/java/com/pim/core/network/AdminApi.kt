package com.pim.core.network

import com.pim.core.contract.AdminUserDtoApiResponse
import com.pim.core.contract.AdminUserDtoIReadOnlyListApiResponse
import com.pim.core.contract.CreateUserRequest
import com.pim.core.contract.UpdateUserRoleRequest
import com.pim.core.contract.UpdateUserStatusRequest
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path

interface AdminApi {
    @GET("admin/users")
    suspend fun getAdminUsers(): AdminUserDtoIReadOnlyListApiResponse

    @POST("admin/users")
    suspend fun createAdminUser(@Body request: CreateUserRequest): AdminUserDtoApiResponse

    @POST("admin/users/{id}/role")
    suspend fun updateAdminUserRole(
        @Path("id") id: String,
        @Body request: UpdateUserRoleRequest,
    ): AdminUserDtoApiResponse

    @POST("admin/users/{id}/status")
    suspend fun updateAdminUserStatus(
        @Path("id") id: String,
        @Body request: UpdateUserStatusRequest,
    ): AdminUserDtoApiResponse
}
