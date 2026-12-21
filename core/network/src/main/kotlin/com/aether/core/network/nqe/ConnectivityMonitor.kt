package com.aether.core.network.nqe

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.aether.core.common.log.SafeLogger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Discrete default-network transitions (backoff reset, handover/migration, push of new link snapshots). */
sealed interface LinkEvent {
    val networkId: Long

    /** A (new) default network connected — `NetworkCallback.onAvailable`. */
    data class Available(override val networkId: Long) : LinkEvent

    /** The default network's capabilities changed (validated, metered, bandwidth). */
    data class CapabilitiesChanged(override val networkId: Long, val snapshot: LinkSnapshot) : LinkEvent

    /** The default network was lost — `NetworkCallback.onLost`. */
    data class Lost(override val networkId: Long) : LinkEvent
}

/** Source of default-network state. [AndroidConnectivityMonitor] in production, a fake in tests. */
interface ConnectivityMonitor {
    val link: StateFlow<LinkSnapshot>
    val events: SharedFlow<LinkEvent>

    fun start()

    fun stop()
}

/**
 * `ConnectivityManager.NetworkCallback` adapter: tracks the system default network (`registerDefaultNetworkCallback`)
 * and turns `NET_CAPABILITY_VALIDATED`, `NET_CAPABILITY_NOT_METERED`, transport types and the link bandwidth
 * estimates into [LinkSnapshot]s. Feeds a [NetworkQualityEstimator] when one is supplied.
 */
class AndroidConnectivityMonitor(
    private val connectivityManager: ConnectivityManager,
    private val estimator: NetworkQualityEstimator? = null,
) : ConnectivityMonitor {
    private val _link = MutableStateFlow(LinkSnapshot.NONE)
    private val _events = MutableSharedFlow<LinkEvent>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val lock = Any()
    private var registered = false
    private var blocked = false

    override val link: StateFlow<LinkSnapshot> = _link.asStateFlow()
    override val events: SharedFlow<LinkEvent> = _events.asSharedFlow()

    internal val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val id = network.networkHandle
            blocked = false
            _events.tryEmit(LinkEvent.Available(id))
            val caps = runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
            publish(caps?.let { snapshotOf(id, it) } ?: LinkSnapshot.NONE.copy(networkId = id, available = true))
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val snapshot = snapshotOf(network.networkHandle, networkCapabilities)
            _events.tryEmit(LinkEvent.CapabilitiesChanged(snapshot.networkId, snapshot))
            publish(snapshot)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            this@AndroidConnectivityMonitor.blocked = blocked
            val current = _link.value
            if (current.networkId == network.networkHandle) publish(current.copy(blocked = blocked))
        }

        override fun onLost(network: Network) {
            val id = network.networkHandle
            _events.tryEmit(LinkEvent.Lost(id))
            if (_link.value.networkId == id) publish(LinkSnapshot.NONE)
        }
    }

    @SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE is declared in this module's manifest.
    override fun start() = synchronized(lock) {
        if (registered) return@synchronized
        val active = connectivityManager.activeNetwork
        val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
        if (active != null && caps != null) publish(snapshotOf(active.networkHandle, caps))
        connectivityManager.registerDefaultNetworkCallback(callback)
        registered = true
        SafeLogger.d(TAG) { "default network callback registered" }
    }

    override fun stop() = synchronized(lock) {
        if (!registered) return@synchronized
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        registered = false
    }

    private fun publish(snapshot: LinkSnapshot) {
        _link.value = snapshot
        estimator?.onLinkChanged(snapshot)
    }

    private fun snapshotOf(id: Long, caps: NetworkCapabilities): LinkSnapshot = LinkSnapshot(
        networkId = id,
        available = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        notMetered = notMetered(caps),
        transport = transportOf(caps),
        downstreamKbps = caps.linkDownstreamBandwidthKbps,
        upstreamKbps = caps.linkUpstreamBandwidthKbps,
        blocked = blocked,
    )

    /**
     * Unmetered now: always-unmetered networks, and (Android 11+) cellular plans the carrier marks as temporarily
     * unmetered, such as unlimited 5G, which the platform asks apps to treat the same way.
     */
    private fun notMetered(caps: NetworkCapabilities): Boolean =
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)
                )

    private fun transportOf(caps: NetworkCapabilities): LinkTransport = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> LinkTransport.VPN
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkTransport.WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkTransport.ETHERNET
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkTransport.CELLULAR
        caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> LinkTransport.BLUETOOTH
        else -> LinkTransport.OTHER
    }

    private companion object {
        const val TAG = "Connectivity"
        const val EVENT_BUFFER = 32
    }
}
