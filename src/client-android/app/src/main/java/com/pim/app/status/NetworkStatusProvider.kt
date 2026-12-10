package com.pim.app.status

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

enum class NetworkAvailability { Unavailable, Restricted, Validated }

@Singleton
class NetworkStatusProvider @Inject constructor(
    @ApplicationContext private val context: Context
) {
    val availability: Flow<NetworkAvailability> = callbackFlow {
        val connectivityManager = context.getSystemService<ConnectivityManager>()
        if (connectivityManager == null) {
            trySend(NetworkAvailability.Unavailable)
            close()
            return@callbackFlow
        }

        fun currentAvailability(lost: Network? = null): NetworkAvailability = safeNetworkRead {
            val active = connectivityManager.activeNetwork
            if (active == null || active == lost) {
                NetworkAvailability.Unavailable
            } else {
                availabilityFor(hasNetwork = true, capabilities = connectivityManager.getNetworkCapabilities(active))
            }
        }

        // A callback can race registration. Never overwrite it with an older initial sample.
        val initialReadLock = Any()
        var receivedCallback = false
        fun publishCallback(value: NetworkAvailability) {
            synchronized(initialReadLock) {
                receivedCallback = true
                trySend(value)
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                publishCallback(safeNetworkRead {
                    val caps = connectivityManager.getNetworkCapabilities(network)
                    availabilityFor(hasNetwork = true, capabilities = caps)
                })
            }

            override fun onLost(network: Network) {
                // Use a replacement default when available, never the just-lost network.
                publishCallback(currentAvailability(lost = network))
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities
            ) {
                publishCallback(availabilityFor(hasNetwork = true, capabilities = capabilities))
            }
        }

        var registered = false
        try {
            connectivityManager.registerDefaultNetworkCallback(callback)
            registered = true
            val initial = currentAvailability()
            synchronized<Unit>(initialReadLock) {
                if (!receivedCallback) trySend(initial)
            }
        } catch (_: SecurityException) {
            trySend(NetworkAvailability.Unavailable)
        }

        awaitClose {
            if (registered) {
                try {
                    connectivityManager.unregisterNetworkCallback(callback)
                } catch (_: SecurityException) {
                    // The flow is already closing; fail closed without crashing the collector.
                }
            }
        }
    }.distinctUntilChanged()

    companion object {
        internal fun availabilityFor(
            hasNetwork: Boolean,
            capabilities: NetworkCapabilities?
        ): NetworkAvailability {
            if (!hasNetwork) return NetworkAvailability.Unavailable
            if (capabilities == null) return NetworkAvailability.Restricted
            val hasInternet = capabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET
            )
            val hasValidated = capabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            )
            return if (hasInternet && hasValidated) NetworkAvailability.Validated
            else NetworkAvailability.Restricted
        }

        internal inline fun safeNetworkRead(
            block: () -> NetworkAvailability
        ): NetworkAvailability = try {
            block()
        } catch (_: SecurityException) {
            NetworkAvailability.Unavailable
        }
    }
}
