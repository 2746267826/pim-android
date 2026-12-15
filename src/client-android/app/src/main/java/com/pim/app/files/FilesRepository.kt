package com.pim.app.files

import com.pim.core.network.FilesApi
import com.pim.core.settings.ServerSettingsStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import retrofit2.Converter
import retrofit2.Retrofit
import okhttp3.RequestBody
import okhttp3.ResponseBody
import java.lang.reflect.Type

/**
 * Builds the read-only files client on the shared authenticated OkHttp stack
 * against the currently configured server origin. No write operation exists
 * on [FilesApi], so no bound-session route family is needed for this slice.
 * The primary (lambda) constructor is the unit-test seam; Hilt uses the
 * secondary one.
 */
@Singleton
class FilesRepository private constructor(
    private val loaderFactory: () -> FilesLoader,
) {
    @Inject
    constructor(
        okHttpClient: OkHttpClient,
        json: Json,
        settings: ServerSettingsStore,
    ) : this({
        val api = Retrofit.Builder()
            .baseUrl(settings.getBaseUrl())
            .client(okHttpClient)
            .addConverterFactory(filesJsonConverterFactory(json))
            .build()
            .create(FilesApi::class.java)
        FilesHttpLoader(api, json)
    })

    internal fun loader(): FilesLoader = loaderFactory()

    companion object {

        internal fun withLoader(loader: FilesLoader): FilesRepository = FilesRepository({ loader })
    }
}

/**
 * Retrofit converter for the files DTOs only. The JakeWharton kotlinx
 * converter is a core-only compile dependency, so this slice dispatches
 * explicitly on the six response types it declares.
 */
internal fun filesJsonConverterFactory(json: Json): Converter.Factory = object : Converter.Factory() {
    override fun responseBodyConverter(
        type: Type,
        annotations: Array<out Annotation>,
        retrofit: Retrofit,
    ): Converter<ResponseBody, *> {
        val decode: (String) -> Any = when (type) {
            com.pim.core.contract.FileProviderDtoIReadOnlyListApiResponse::class.java ->
                { text -> json.decodeFromString<com.pim.core.contract.FileProviderDtoIReadOnlyListApiResponse>(text) }
            com.pim.core.contract.FileListResponseApiResponse::class.java ->
                { text -> json.decodeFromString<com.pim.core.contract.FileListResponseApiResponse>(text) }
            com.pim.core.contract.FileSearchResultDtoApiResponse::class.java ->
                { text -> json.decodeFromString<com.pim.core.contract.FileSearchResultDtoApiResponse>(text) }
            com.pim.core.contract.FileItemDtoApiResponse::class.java ->
                { text -> json.decodeFromString<com.pim.core.contract.FileItemDtoApiResponse>(text) }
            com.pim.core.contract.FileLinkDtoApiResponse::class.java ->
                { text -> json.decodeFromString<com.pim.core.contract.FileLinkDtoApiResponse>(text) }
            com.pim.core.contract.FileTextDtoApiResponse::class.java ->
                { text -> json.decodeFromString<com.pim.core.contract.FileTextDtoApiResponse>(text) }
            else -> throw IllegalArgumentException("Unsupported files response type: $type")
        }
        return Converter<ResponseBody, Any> { body -> decode(body.string()) }
    }

    override fun requestBodyConverter(
        type: Type,
        parameterAnnotations: Array<out Annotation>,
        methodAnnotations: Array<out Annotation>,
        retrofit: Retrofit,
    ): Converter<*, RequestBody> = throw IllegalArgumentException("files slice is read-only")
}
