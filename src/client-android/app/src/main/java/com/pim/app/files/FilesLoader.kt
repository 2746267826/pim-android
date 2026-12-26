package com.pim.app.files

import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto
import com.pim.core.contract.StringApiResponse
import com.pim.core.contract.StorageSnapshotDto
import com.pim.core.network.FilesApi
import com.pim.core.network.UploadSessionChangedException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import retrofit2.HttpException

interface FilesLoader {
    suspend fun providers(): List<FileProviderDto>

    suspend fun storageSnapshot(providerId: String): StorageSnapshotDto =
        throw FilesRequestException(FilesFailure("此文件来源暂不支持存储空间读取", retryable = false))

    suspend fun list(
        providerId: String?,
        path: String,
        folderId: String?,
        page: Int,
        pageSize: Int,
    ): FilesListPage

    suspend fun search(query: String, providerId: String?, page: Int, pageSize: Int): List<FileItemDto>

    suspend fun item(id: String): FileItemDto

    suspend fun downloadUrl(id: String): String

    suspend fun text(id: String): Pair<String, Boolean>
}

/**
 * HTTP boundary for the read-only files slice. Transport failures become one
 * [FilesFailure] each; a business envelope (`code != 0`) is a failure too,
 * never an empty list. HTTP mapping: 401 login expired (not retryable),
 * 403 forbidden, 404 missing, 409 conflict (keep loaded content, restart
 * from the first page), 503 unavailable (retryable); other statuses keep
 * their code in the message.
 */
class FilesHttpLoader(
    private val api: FilesApi,
    private val json: Json,
    private val checkCurrent: () -> Unit = {},
) : FilesLoader {

    override suspend fun providers(): List<FileProviderDto> {
        checkCurrent()
        try {
            val response = api.listProviders()
            checkCurrent()
            if (response.code != 0) {
                throw FilesRequestException(
                    FilesFailure(
                        message = response.message.ifBlank { "文件来源服务返回业务错误" },
                        code = response.code.toString(),
                        retryable = false,
                    )
                )
            }
            return response.data ?: throw InvalidFilesResponseException("文件来源响应缺少来源列表")
        } catch (error: Exception) {
            throw mapFailure(error, "文件来源加载")
        }
    }

    override suspend fun storageSnapshot(providerId: String): StorageSnapshotDto {
        checkCurrent()
        try {
            val response = api.getStorageSnapshot(providerId)
            checkCurrent()
            if (response.code != 0) {
                throw FilesRequestException(
                    FilesFailure(
                        message = response.message.ifBlank { "存储空间服务返回业务错误" },
                        code = response.code.toString(),
                        retryable = false,
                    )
                )
            }
            val snapshot = response.data
                ?: throw InvalidFilesResponseException("存储空间响应缺少数据")
            if (!snapshot.providerId.equals(providerId, ignoreCase = true)) {
                throw InvalidFilesResponseException("存储空间响应与请求的来源不一致")
            }
            return snapshot
        } catch (error: Exception) {
            throw mapFailure(error, "存储空间读取")
        }
    }

    override suspend fun list(
        providerId: String?,
        path: String,
        folderId: String?,
        page: Int,
        pageSize: Int,
    ): FilesListPage {
        checkCurrent()
        try {
            val response = api.listItems(
                path = path,
                providerId = providerId,
                page = page,
                pageSize = pageSize,
                q = null,
                sort = null,
                order = null,
                type = null,
                expectedFolderId = folderId,
            )
            checkCurrent()
            if (response.code != 0) {
                throw FilesRequestException(
                    FilesFailure(
                        message = response.message.ifBlank { "文件列表服务返回业务错误" },
                        code = response.code.toString(),
                        retryable = false,
                    )
                )
            }
            val result = response.data?.result
                ?: throw InvalidFilesResponseException("文件列表响应缺少分页结果")
            if (result.page != page) throw InvalidFilesResponseException("文件列表响应页码与请求不一致")
            if (result.page < 1 || result.totalCount < 0) {
                throw InvalidFilesResponseException("文件列表响应分页字段无效")
            }
            if (folderId != null && result.folderId != folderId) {
                throw InvalidFilesResponseException("文件列表响应目录与请求不一致")
            }
            return FilesListPage(
                items = dedupeItems(result.items),
                page = result.page,
                pageSize = result.pageSize,
                totalCount = result.totalCount,
                totalPages = result.totalPages,
                folderId = result.folderId,
            )
        } catch (error: Exception) {
            throw mapFailure(error, "文件列表加载")
        }
    }

    override suspend fun search(
        query: String,
        providerId: String?,
        page: Int,
        pageSize: Int,
    ): List<FileItemDto> {
        checkCurrent()
        try {
            val response = api.searchItems(q = query, mode = null, providerId = providerId, page = page, pageSize = pageSize)
            checkCurrent()
            if (response.code != 0) {
                throw FilesRequestException(
                    FilesFailure(
                        message = response.message.ifBlank { "文件搜索服务返回业务错误" },
                        code = response.code.toString(),
                        retryable = false,
                    )
                )
            }
            val data = response.data ?: throw InvalidFilesResponseException("文件搜索响应缺少结果")
            return dedupeItems(data.items)
        } catch (error: Exception) {
            throw mapFailure(error, "文件搜索")
        }
    }

    override suspend fun item(id: String): FileItemDto {
        checkCurrent()
        try {
            val response = api.getItem(id)
            checkCurrent()
            if (response.code != 0) {
                throw FilesRequestException(
                    FilesFailure(
                        message = response.message.ifBlank { "文件信息服务返回业务错误" },
                        code = response.code.toString(),
                        retryable = false,
                    )
                )
            }
            return response.data ?: throw InvalidFilesResponseException("文件信息响应缺少文件")
        } catch (error: Exception) {
            throw mapFailure(error, "文件信息加载")
        }
    }

    override suspend fun downloadUrl(id: String): String {
        checkCurrent()
        try {
            val response = api.getDownloadUrl(id)
            checkCurrent()
            if (response.code != 0) {
                throw FilesRequestException(
                    FilesFailure(
                        message = response.message.ifBlank { "下载链接服务返回业务错误" },
                        code = response.code.toString(),
                        retryable = false,
                    )
                )
            }
            val url = response.data?.url?.trim().orEmpty()
            if (url.isEmpty()) throw InvalidFilesResponseException("下载链接响应缺少链接")
            return url
        } catch (error: Exception) {
            throw mapFailure(error, "下载链接获取")
        }
    }

    override suspend fun text(id: String): Pair<String, Boolean> {
        checkCurrent()
        try {
            val response = api.getText(id)
            checkCurrent()
            if (response.code != 0) {
                throw FilesRequestException(
                    FilesFailure(
                        message = response.message.ifBlank { "文本读取服务返回业务错误" },
                        code = response.code.toString(),
                        retryable = false,
                    )
                )
            }
            val data = response.data ?: throw InvalidFilesResponseException("文本响应缺少内容")
            return data.content to data.truncated
        } catch (error: Exception) {
            throw mapFailure(error, "文本读取")
        }
    }

    private fun mapFailure(error: Exception, action: String): Exception = when (error) {
        is CancellationException -> error
        is FilesRequestException -> error
        is UploadSessionChangedException -> FilesRequestException(
            FilesFailure(message = "账号或服务器已切换，请重新进入文件页", retryable = false),
            error,
        )
        is HttpException -> FilesRequestException(httpFailure(action, error), error)
        is SocketTimeoutException -> FilesRequestException(
            FilesFailure(message = "$action 超时，未收到服务器响应", network = true, retryable = true),
            error,
        )
        is SerializationException -> FilesRequestException(
            FilesFailure(message = "$action 响应无法解析，请重试", retryable = true),
            error,
        )
        is IOException -> FilesRequestException(
            FilesFailure(message = "未连接到服务器或连接中断", network = true, retryable = true),
            error,
        )
        is InvalidFilesResponseException -> FilesRequestException(
            FilesFailure(message = error.message ?: "$action 响应格式无效", retryable = true),
            error,
        )
        else -> FilesRequestException(
            FilesFailure(message = "$action 失败，请重试", retryable = true),
            error,
        )
    }

    private fun httpFailure(action: String, error: HttpException): FilesFailure {
        val status = error.code()
        val body = runCatching { error.response()?.errorBody()?.string() }.getOrNull()
        val parsed = body?.takeIf(String::isNotBlank)?.let { value ->
            runCatching { json.decodeFromString<StringApiResponse>(value) }.getOrNull()
        }
        val message = parsed?.message?.takeIf(String::isNotBlank) ?: when (status) {
            401 -> "登录状态已失效，请重新登录"
            403 -> "无权访问该文件或来源"
            404 -> "文件或目录不存在"
            409 -> "文件或目录已变化，请刷新后重试"
            503 -> "文件服务暂时不可用，请稍后重试"
            else -> "$action 请求失败（HTTP $status）"
        }
        return FilesFailure(
            message = message,
            code = parsed?.code?.toString(),
            retryable = status != 401,
            httpStatus = status,
        )
    }
}

/** Duplicate wire entries collapse by id, keeping the first occurrence. */
internal fun dedupeItems(items: List<FileItemDto>): List<FileItemDto> {
    val seen = HashSet<String>()
    return items.filter { seen.add(it.id) }
}
