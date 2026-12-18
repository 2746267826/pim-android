package com.pim.app.notifications

import com.pim.core.contract.EndpointNotificationActionRequest
import com.pim.core.contract.EndpointNotificationActionResponse
import com.pim.core.contract.EndpointNotificationActionResponseApiResponse
import com.pim.core.network.ApiService
import java.io.IOException

class EndpointNotificationActionDispatcher(
    private val sender: suspend (
        String,
        EndpointNotificationActionRequest
    ) -> EndpointNotificationActionResponseApiResponse
) {
    constructor(apiService: ApiService) : this(apiService::sendEndpointNotificationAction)

    suspend fun execute(
        deviceId: String,
        action: String,
        riskLevel: String,
        confirmationId: String?,
        relatedObjectType: String?,
        relatedObjectId: String?
    ): EndpointNotificationActionResponse? = execute(
        deviceId,
        EndpointNotificationActionRequest(
            action = action,
            riskLevel = riskLevel,
            confirmationId = confirmationId,
            relatedObjectType = relatedObjectType,
            relatedObjectId = relatedObjectId
        )
    )

    internal suspend fun execute(
        deviceId: String,
        request: EndpointNotificationActionRequest
    ): EndpointNotificationActionResponse {
        val response = sender(deviceId, request)
        if (response.code != 0) throw IOException("Notification action rejected")
        return response.data ?: throw IOException("Missing notification action acknowledgement")
    }
}
