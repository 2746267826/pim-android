package com.pim.app.contract

import com.pim.core.contract.SetupInitializeRequest
import com.pim.core.contract.SetupStatusResponse
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SetupContractModelsTest {
    private val json = Json.Default

    @Test
    fun setupStatusUsesTheBareNeedsSetupShape() {
        val encoded = json.encodeToString(SetupStatusResponse(needsSetup = true))

        assertEquals("""{"needsSetup":true}""", encoded)
        assertEquals(
            SetupStatusResponse(needsSetup = false),
            json.decodeFromString<SetupStatusResponse>("""{"needsSetup":false}"""),
        )
    }

    @Test
    fun setupInitializeCarriesExactlyTokenUsernameAndPassword() {
        val request = SetupInitializeRequest(
            token = "bootstrap-token",
            username = "root",
            password = "correct-horse",
        )

        val encoded = json.parseToJsonElement(json.encodeToString(request)).jsonObject

        assertEquals(setOf("token", "username", "password"), encoded.keys)
        assertEquals("bootstrap-token", encoded.getValue("token").jsonPrimitive.content)
        assertEquals("root", encoded.getValue("username").jsonPrimitive.content)
        assertEquals("correct-horse", encoded.getValue("password").jsonPrimitive.content)
    }

    @Test
    fun publicRegisterRequestIsNoLongerGenerated() {
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("com.pim.core.contract.RegisterRequest")
        }
    }
}
