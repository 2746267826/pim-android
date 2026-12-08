package com.pim.core.network

import com.pim.core.contract.CreateQuickNoteRequest
import com.pim.core.contract.QuickNoteDetailDtoApiResponse
import com.pim.core.contract.QuickNoteListItemDtoPagedResultApiResponse
import com.pim.core.contract.RestoreQuickNoteRequest
import com.pim.core.contract.StringApiResponse
import com.pim.core.contract.UpdateQuickNoteRequest
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

interface QuickNotesApi {
    // Legacy quick-note compatibility. Attachments are referenced by existing IDs only.
    @GET("quick-notes")
    suspend fun getQuickNotes(
        @Query("status") status: String? = null,
        @Query("search") search: String? = null,
        @Query("page") page: Int? = null,
        @Query("pageSize") pageSize: Int? = null
    ): QuickNoteListItemDtoPagedResultApiResponse

    @POST("quick-notes")
    suspend fun createQuickNote(@Body request: CreateQuickNoteRequest): QuickNoteDetailDtoApiResponse

    @GET("quick-notes/{id}")
    suspend fun getQuickNote(@Path("id") id: String): QuickNoteDetailDtoApiResponse

    @PUT("quick-notes/{id}")
    suspend fun updateQuickNote(
        @Path("id") id: String,
        @Body request: UpdateQuickNoteRequest
    ): QuickNoteDetailDtoApiResponse

    @DELETE("quick-notes/{id}")
    suspend fun deleteQuickNote(@Path("id") id: String): StringApiResponse

    @POST("quick-notes/{id}/archive")
    suspend fun archiveQuickNote(@Path("id") id: String): QuickNoteDetailDtoApiResponse

    @POST("quick-notes/{id}/process")
    suspend fun processQuickNote(@Path("id") id: String): QuickNoteDetailDtoApiResponse

    @POST("quick-notes/{id}/restore")
    suspend fun restoreQuickNote(
        @Path("id") id: String,
        @Body request: RestoreQuickNoteRequest
    ): QuickNoteDetailDtoApiResponse
}
