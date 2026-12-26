package com.pim.core.network

import com.pim.core.contract.FileItemDtoApiResponse
import com.pim.core.contract.FileLinkDtoApiResponse
import com.pim.core.contract.FileListResponseApiResponse
import com.pim.core.contract.FileProviderDtoIReadOnlyListApiResponse
import com.pim.core.contract.FileSearchResultDtoApiResponse
import com.pim.core.contract.StorageSnapshotDtoApiResponse
import com.pim.core.contract.FileTextDtoApiResponse
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * Read-only files surface (WO-L07-ANDROID-FILES first slice).
 *
 * Only same-origin GET operations are declared here; upload, delete, move,
 * rename, share, external OAuth, text write and restore stay out of scope.
 */
interface FilesApi {
    @GET("files/providers")
    suspend fun listProviders(): FileProviderDtoIReadOnlyListApiResponse

    @GET("files/providers/{id}/storage")
    suspend fun getStorageSnapshot(@Path("id") id: String): StorageSnapshotDtoApiResponse

    @GET("files/items")
    suspend fun listItems(
        @Query("path") path: String? = null,
        @Query("providerId") providerId: String? = null,
        @Query("page") page: Int? = null,
        @Query("pageSize") pageSize: Int? = null,
        @Query("q") q: String? = null,
        @Query("sort") sort: String? = null,
        @Query("order") order: String? = null,
        @Query("type") type: String? = null,
        @Query("expectedFolderId") expectedFolderId: String? = null,
    ): FileListResponseApiResponse

    @GET("files/search")
    suspend fun searchItems(
        @Query("q") q: String? = null,
        @Query("mode") mode: String? = null,
        @Query("providerId") providerId: String? = null,
        @Query("page") page: Int? = null,
        @Query("pageSize") pageSize: Int? = null,
    ): FileSearchResultDtoApiResponse

    @GET("files/items/{id}")
    suspend fun getItem(@Path("id") id: String): FileItemDtoApiResponse

    @GET("files/items/{id}/download-url")
    suspend fun getDownloadUrl(@Path("id") id: String): FileLinkDtoApiResponse

    @GET("files/items/{id}/text")
    suspend fun getText(@Path("id") id: String): FileTextDtoApiResponse

    @GET("files/items/{id}/extracted-text")
    suspend fun getExtractedText(
        @Path("id") id: String,
        @Query("maxBytes") maxBytes: Int? = null,
    ): FileTextDtoApiResponse
}
