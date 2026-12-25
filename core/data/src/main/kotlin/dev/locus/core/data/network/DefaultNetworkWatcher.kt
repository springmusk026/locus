package dev.locus.core.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import dev.locus.core.llm.NetworkSwitches

/**
 * Feeds [NetworkSwitches] from the platform: `registerDefaultNetworkCallback` calls `onAvailable` at
 * once with the default network in use, then again whenever another network becomes the default.
 * "When a new network becomes the default, any new connection the app opens uses this network. At
 * some point later, all remaining connections on the previous default network are forcefully
 * terminated" (developer.android.com/develop/connectivity/network-ops/reading-network-state).
 * Registered once for the life of the process.
 *
 * It also says when there is no network ([NetworkSwitches.online]): none is the default, or the default is suspended,
 * "temporarily unable to transfer data ... for example, if a cellular network experiences a temporary loss of signal,
 * such as when driving through a tunnel" (NET_CAPABILITY_NOT_SUSPENDED, API 28,
 * developer.android.com/reference/android/net/NetworkCapabilities, read 2026-12-25). A network that Android couldn't
 * validate counts as one: a server at home, or a country that blocks the check, works without it.
 */
internal object DefaultNetworkWatcher {
    fun register(context: Context, switches: NetworkSwitches) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            // With no network, registering calls nothing; one that comes up from here on is reported.
            if (cm.activeNetwork == null) switches.unavailable()
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = switches.available(network)

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                    if (suspended(capabilities)) switches.unavailable() else switches.available(network)

                override fun onLost(network: Network) = switches.unavailable()
            })
        }
    }

    private fun suspended(capabilities: NetworkCapabilities): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
}
