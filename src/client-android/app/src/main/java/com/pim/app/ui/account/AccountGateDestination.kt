package com.pim.app.ui.account

enum class AccountGateDestination {
    ServerSetup,
    Login,
    Main,
}

fun accountGateDestination(
    isServerConfigured: Boolean,
    hasSessionForCurrentServer: Boolean,
): AccountGateDestination = when {
    !isServerConfigured -> AccountGateDestination.ServerSetup
    !hasSessionForCurrentServer -> AccountGateDestination.Login
    else -> AccountGateDestination.Main
}
