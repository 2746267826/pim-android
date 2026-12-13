package com.pim.core.network

import com.pim.core.contract.GlobalSearchResultApiResponse
import retrofit2.http.GET
import retrofit2.http.Query

interface WorkspaceApi {
    // Search — 契约 2xx payload 是 GlobalSearchResult（对象），不是裸数组（F-B-04）。
    suspend fun search(
        query: String,
        type: String? = null,
        scope: String? = null,
        match: String? = null,
        sort: String? = null,
        page: Int? = null,
        pageSize: Int? = null,
    ): GlobalSearchResultApiResponse = search(
        query = query,
        type = type,
        scope = scope,
        match = match,
        sort = sort,
        page = page,
        pageSize = pageSize,
        noteFields = null,
        resultSetRevision = null,
    )

    @GET("search")
    suspend fun search(
        @Query("q") query: String,
        @Query("type") type: String?,
        @Query("scope") scope: String?,
        @Query("match") match: String?,
        @Query("sort") sort: String?,
        @Query("page") page: Int?,
        @Query("pageSize") pageSize: Int?,
        @Query("noteFields") noteFields: String?,
        @Query("resultSetRevision") resultSetRevision: String?,
    ): GlobalSearchResultApiResponse
        = error("Retrofit 代理按注解发送请求；默认实现仅用于兼容只覆盖旧搜索签名的测试替身")
}
