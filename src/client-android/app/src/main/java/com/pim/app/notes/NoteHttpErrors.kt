package com.pim.app.notes

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException

internal fun noteHttpErrorCode(error: HttpException): Int? = runCatching {
    val body = error.response()?.errorBody()?.use { it.string() } ?: return null
    Json.parseToJsonElement(body).jsonObject["code"]?.jsonPrimitive?.intOrNull
}.getOrNull()
