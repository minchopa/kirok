package io.github.stopthinkingman.kirok.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import io.github.stopthinkingman.kirok.data.budget.NetworkPolicy
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute

/**
 * v3.1 §1.2: the one place that answers "is this Wi-Fi?" and "is this metered?" for the active route
 * ([NetworkPolicy.route]). Workers and screens only call this. A VPN (Tailscale) on top of an unmetered Wi-Fi counts as
 * Wi-Fi; unmetered mobile data and a VPN on it do not.
 */
object NetworkGate {
    /** True when an active network reports internet capability (used to avoid running uploads offline). */
    fun isConnected(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val n = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(n) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isMetered(context: Context): Boolean = route(context) == NetworkRoute.METERED

    fun route(context: Context): NetworkRoute {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return NetworkRoute.METERED
        return runCatching {
            NetworkPolicy.route(cm.isActiveNetworkMetered, active(context), connected(context))
        }.getOrDefault(NetworkRoute.METERED)
    }

    /** The network this app's traffic uses now (null: offline or unknown). */
    fun active(context: Context): NetworkPolicy.Net? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return runCatching { cm.activeNetwork?.let { snapshot(cm, it) } }.getOrNull()
    }

    /** Every connected network, used by this app or not. */
    fun connected(context: Context): List<NetworkPolicy.Net> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        @Suppress("DEPRECATION")
        return runCatching { cm.allNetworks.mapNotNull { snapshot(cm, it) } }.getOrDefault(emptyList())
    }

    /**
     * The current [route] for screens (home "Wi‑Fi 대기 중 N개", detail chips): re-evaluated on every default-network
     * change and on every non-VPN network change (Wi-Fi joining under a VPN does not change the default network).
     */
    fun observeRoute(context: Context): Flow<NetworkRoute> = callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) { trySend(NetworkRoute.METERED); awaitClose { }; return@callbackFlow }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(route(context)) }
            override fun onLost(network: Network) { trySend(route(context)) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(route(context)) }
        }
        val all = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(route(context)) }
            override fun onLost(network: Network) { trySend(route(context)) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(route(context)) }
        }
        trySend(route(context))
        runCatching { cm.registerDefaultNetworkCallback(cb) }
        runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().build(), all) }
        awaitClose {
            runCatching { cm.unregisterNetworkCallback(cb) }
            runCatching { cm.unregisterNetworkCallback(all) }
        }
    }.distinctUntilChanged()

    private fun snapshot(cm: ConnectivityManager, n: Network): NetworkPolicy.Net? {
        val c = cm.getNetworkCapabilities(n) ?: return null
        return NetworkPolicy.Net(
            isVpn = c.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            isWifi = c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            notMetered = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            isEthernet = c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            isCellular = c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            validated = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
    }
}
