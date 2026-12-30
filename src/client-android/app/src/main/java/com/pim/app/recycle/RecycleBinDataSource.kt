package com.pim.app.recycle

import com.pim.core.contract.RecycleBinBatchReceiptDtoApiResponse
import com.pim.core.contract.RecycleBinPurgeRequest
import com.pim.core.contract.UnifiedRecycleBinPageDtoApiResponse
import com.pim.core.contract.UnifiedRecycleBinRestoreRequest
import com.pim.core.contract.UnifiedRecycleBinRestoreResponseApiResponse
import com.pim.core.network.ApiClientProvider
import javax.inject.Inject

interface RecycleBinDataSource {
    suspend fun list(
        search: String?,
        page: Int,
        pageSize: Int,
    ): UnifiedRecycleBinPageDtoApiResponse

    suspend fun restore(request: UnifiedRecycleBinRestoreRequest): UnifiedRecycleBinRestoreResponseApiResponse

    suspend fun purge(request: RecycleBinPurgeRequest): RecycleBinBatchReceiptDtoApiResponse
}

class ApiRecycleBinDataSource @Inject constructor(
    private val apiClientProvider: ApiClientProvider,
) : RecycleBinDataSource {
    override suspend fun list(
        search: String?,
        page: Int,
        pageSize: Int,
    ): UnifiedRecycleBinPageDtoApiResponse = apiClientProvider.apiService().listRecycleBin(
        search = search,
        page = page,
        pageSize = pageSize,
    )

    override suspend fun restore(
        request: UnifiedRecycleBinRestoreRequest,
    ): UnifiedRecycleBinRestoreResponseApiResponse =
        apiClientProvider.apiService().restoreRecycleBin(request)

    override suspend fun purge(
        request: RecycleBinPurgeRequest,
    ): RecycleBinBatchReceiptDtoApiResponse =
        apiClientProvider.apiService().purgeRecycleBin(request)
}
