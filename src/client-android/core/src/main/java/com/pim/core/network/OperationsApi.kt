package com.pim.core.network

import com.pim.core.contract.OperationConfirmationDtoApiResponse
import com.pim.core.contract.OperationConfirmationDtoIReadOnlyListApiResponse
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path

interface OperationsApi {
    @GET("operations/confirmations/pending")
    suspend fun getPendingOperationConfirmations(): OperationConfirmationDtoIReadOnlyListApiResponse

    @GET("operations/confirmations/{id}")
    suspend fun getOperationConfirmation(
        @Path("id") id: String
    ): OperationConfirmationDtoApiResponse

    @POST("operations/confirmations/{id}/reject")
    suspend fun rejectOperationConfirmation(
        @Path("id") id: String
    ): OperationConfirmationDtoApiResponse
}
