package com.lanclip.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** The Wi-Fi network requests must use, if there is one. */
interface WifiSource {
    val wifiNetwork: StateFlow<Network?>
    fun start()
    fun stop()
    fun currentWifiNetwork(): Network?
    fun syncCurrentNetwork(): Network?
}

/**
 * Tracks the active TRANSPORT_WIFI Network handle without requesting any location permissions.
 */
class WifiNetworkMonitor(context: Context) : WifiSource {
    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val _wifiNetwork = MutableStateFlow<Network?>(findCurrentWifiNetwork())
    override val wifiNetwork: StateFlow<Network?> = _wifiNetwork.asStateFlow()
    private val started = AtomicBoolean(false)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (isWifiNetwork(network)) {
                _wifiNetwork.value = network
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                _wifiNetwork.value = network
            } else if (_wifiNetwork.value == network) {
                _wifiNetwork.value = findCurrentWifiNetwork()
            }
        }

        override fun onLost(network: Network) {
            if (_wifiNetwork.value == network) {
                _wifiNetwork.value = findCurrentWifiNetwork()
            }
        }
    }

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: SecurityException) {
            started.set(false)
        } catch (_: RuntimeException) {
            started.set(false)
        }
        _wifiNetwork.value = findCurrentWifiNetwork()
    }

    override fun stop() {
        if (!started.compareAndSet(true, false)) return
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
        }
        _wifiNetwork.value = null
    }

    override fun currentWifiNetwork(): Network? {
        val current = _wifiNetwork.value
        if (current != null && isWifiNetwork(current)) {
            return current
        }
        val refreshed = findCurrentWifiNetwork()
        _wifiNetwork.value = refreshed
        return refreshed
    }

    override fun syncCurrentNetwork(): Network? {
        val refreshed = findCurrentWifiNetwork()
        _wifiNetwork.value = refreshed
        return refreshed
    }

    private fun isWifiNetwork(network: Network): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    @Suppress("DEPRECATION")
    private fun findCurrentWifiNetwork(): Network? {
        val active = cm.activeNetwork
        if (active != null && isWifiNetwork(active)) {
            return active
        }
        return cm.allNetworks.firstOrNull { isWifiNetwork(it) }
    }
}
