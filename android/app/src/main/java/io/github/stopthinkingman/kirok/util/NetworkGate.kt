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

/**
 * v3.1 §1.2: the one place that answers "is this Wi-Fi?" — an unmetered network, the same rule as the cellular limit
 * and the `NetworkType.UNMETERED` wake-ups. Workers and screens only call this.
 * A VPN (Tailscale) on top of an unmetered Wi-Fi counts as Wi-Fi ([NetworkPolicy.isMetered]).
 */
object NetworkGate {
    /** True when an active network reports internet capability (used to avoid running uploads offline). */
    fun isConnected(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val n = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(n) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isMetered(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val activeMetered = cm.isActiveNetworkMetered
        if (!activeMetered) return false
        return runCatching {
            val active = cm.activeNetwork?.let { snapshot(cm, it) }
            @Suppress("DEPRECATION")
            val all = cm.allNetworks.mapNotNull { snapshot(cm, it) }
            NetworkPolicy.isMetered(activeMetered, active, all)
        }.getOrDefault(true)
    }

    /**
     * The current [isMetered] for screens (home "Wi‑Fi 대기 중 N개", detail chips): re-evaluated on every default-network
     * change and on every non-VPN network change (Wi-Fi joining under a VPN does not change the default network).
     */
    fun observeMetered(context: Context): Flow<Boolean> = callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) { trySend(true); awaitClose { }; return@callbackFlow }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(isMetered(context)) }
            override fun onLost(network: Network) { trySend(isMetered(context)) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(isMetered(context)) }
        }
        val all = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(isMetered(context)) }
            override fun onLost(network: Network) { trySend(isMetered(context)) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(isMetered(context)) }
        }
        trySend(isMetered(context))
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
            validated = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
    }
}
