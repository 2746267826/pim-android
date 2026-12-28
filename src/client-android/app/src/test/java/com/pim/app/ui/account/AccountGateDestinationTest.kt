package com.pim.app.ui.account

import org.junit.Assert.assertEquals
import org.junit.Test

class AccountGateDestinationTest {
    @Test
    fun missingServerRequiresServerSetup() {
        assertEquals(
            AccountGateDestination.ServerSetup,
            accountGateDestination(isServerConfigured = false, hasSessionForCurrentServer = false),
        )
    }

    @Test
    fun configuredServerWithoutSessionRequiresLogin() {
        assertEquals(
            AccountGateDestination.Login,
            accountGateDestination(isServerConfigured = true, hasSessionForCurrentServer = false),
        )
    }

    @Test
    fun sessionForConfiguredServerOpensMain() {
        assertEquals(
            AccountGateDestination.Main,
            accountGateDestination(isServerConfigured = true, hasSessionForCurrentServer = true),
        )
    }

    @Test
    fun sessionWithoutConfiguredServerStillRequiresSetup() {
        assertEquals(
            AccountGateDestination.ServerSetup,
            accountGateDestination(isServerConfigured = false, hasSessionForCurrentServer = true),
        )
    }
}
