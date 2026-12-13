package com.pim.core.network

import com.pim.core.contract.GlobalSearchResultApiResponse
import retrofit2.http.GET
import retrofit2.http.Query

interface WorkspaceApi {
    // Search — 契约 2xx payload 是 GlobalSearchResult（对象），不是裸数组（F-B-04）。
    @GET("search")
    suspend fun search(
        @Query("q") query: String,
        @Query("type") type: String? = null,
        @Query("scope") scope: String? = null,
        @Query("match") match: String? = null,
        @Query("sort") sort: String? = null,
        @Query("page") page: Int? = null,
        @Query("pageSize") pageSize: Int? = null,
        @Query("noteFields") noteFields: String? = null,
        @Query("resultSetRevision") resultSetRevision: String? = null,
    ): GlobalSearchResultApiResponse
}
