package com.aether.app.net

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.aether.app.di.ApplicationScope
import com.aether.core.common.time.Clock
import com.aether.core.media.network.MediaNetworkProfile
import com.aether.core.media.network.MediaNetworkProfileSource
import com.aether.core.media.network.MediaNetworkState
import com.aether.core.network.nqe.ConnectivityMonitor
import com.aether.core.network.nqe.LinkSnapshot
import com.aether.core.network.nqe.LinkTransport
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.relay.RelayClient
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.net.NetworkHandover
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal fun NetworkProfile.toMedia(): MediaNetworkProfile = when (this) {
    NetworkProfile.OFFLINE -> MediaNetworkProfile.OFFLINE
    NetworkProfile.SURVIVAL_2G -> MediaNetworkProfile.SURVIVAL_2G
    NetworkProfile.CONSTRAINED_3G -> MediaNetworkProfile.CONSTRAINED_3G
    NetworkProfile.STANDARD_4G -> MediaNetworkProfile.STANDARD_4G
    NetworkProfile.UNLIMITED_WIFI -> MediaNetworkProfile.UNLIMITED_WIFI
}

internal fun NetworkProfile.toCall(): CallNetworkProfile = when (this) {
    NetworkProfile.OFFLINE -> CallNetworkProfile.OFFLINE
    NetworkProfile.SURVIVAL_2G -> CallNetworkProfile.SURVIVAL_2G
    NetworkProfile.CONSTRAINED_3G -> CallNetworkProfile.CONSTRAINED_3G
    NetworkProfile.STANDARD_4G -> CallNetworkProfile.STANDARD_4G
    NetworkProfile.UNLIMITED_WIFI -> CallNetworkProfile.UNLIMITED_WIFI
}

internal fun LinkTransport.label(): String? = if (this == LinkTransport.NONE) null else name.lowercase()

/** Roaming is a capability of the default network, not part of [LinkSnapshot]; read it alongside each snapshot. */
fun interface RoamingProbe {
    fun isRoaming(): Boolean
}

class ConnectivityRoamingProbe(private val connectivity: ConnectivityManager, private val sdkInt: Int) : RoamingProbe {
    @Inject constructor(connectivity: ConnectivityManager) : this(connectivity, Build.VERSION.SDK_INT)

    override fun isRoaming(): Boolean {
        val network = connectivity.activeNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return false
        return if (sdkInt >= Build.VERSION_CODES.P) notRoamingMissing(caps) else legacyRoaming(network)
    }

    @SuppressLint("InlinedApi") // Only reached on API 28+, behind the sdkInt check.
    private fun notRoamingMissing(caps: NetworkCapabilities): Boolean =
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)

    /**
     * Android 8.x does not know NET_CAPABILITY_NOT_ROAMING (API 28) and answers `false` for it, which would make every
     * cellular network look roaming there; NetworkInfo's flag is the one it maintains.
     */
    @Suppress("DEPRECATION")
    private fun legacyRoaming(network: Network): Boolean = connectivity.getNetworkInfo(network)?.isRoaming == true
}

/** Media view of the estimator: profile plus metered/roaming facts that gate auto-download. */
@Singleton
class EstimatorMediaNetworkProfileSource @Inject constructor(
    estimator: NetworkQualityEstimator,
    connectivity: ConnectivityMonitor,
    roaming: RoamingProbe,
    @ApplicationScope scope: CoroutineScope,
) : MediaNetworkProfileSource {
    override val state: StateFlow<MediaNetworkState> = combine(estimator.profile, connectivity.link) { profile, link ->
        mediaState(profile, link, roaming.isRoaming())
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, MediaNetworkState(estimator.profile.value.toMedia()))

    companion object {
        fun mediaState(profile: NetworkProfile, link: LinkSnapshot, roaming: Boolean) = MediaNetworkState(
            profile = profile.toMedia(),
            isRoaming = roaming,
            isMetered = !link.notMetered,
        )
    }
}

/** Call view of the estimator: the profile drives the degradation FSM, handovers trigger ICE restarts. */
@Singleton
class EstimatorCallNetworkSignals @Inject constructor(
    private val estimator: NetworkQualityEstimator,
    connectivity: ConnectivityMonitor,
    private val clock: Clock,
    private val relay: RelayClient,
    @ApplicationScope private val scope: CoroutineScope,
) : CallNetworkSignals {
    override val profile: StateFlow<CallNetworkProfile> = estimator.profile
        .map { it.toCall() }
        .stateIn(scope, SharingStarted.Eagerly, estimator.profile.value.toCall())

    override val handovers: Flow<NetworkHandover> = handoversOf(connectivity.link) { clock.monotonicNanos() / NANOS_PER_MILLI }

    override fun onCallRtt(millis: Long) = estimator.recordRttUpperBound(millis)

    override fun onCallLinkLost() {
        scope.launch { relay.revive() }
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L

        /**
         * Emits when a usable default network replaces the previous usable one (Wi-Fi → cellular, even across a short
         * gap with no network); capability updates of the same network are not handovers.
         */
        fun handoversOf(links: Flow<LinkSnapshot>, nowMillis: () -> Long): Flow<NetworkHandover> = links
            .runningFold(HandoverState(null, null)) { state, next ->
                when {
                    !next.usable -> HandoverState(state.lastUsable, null)
                    state.lastUsable == null || state.lastUsable.networkId == next.networkId -> HandoverState(next, null)
                    else -> HandoverState(next, NetworkHandover(nowMillis(), state.lastUsable.transport.label(), next.transport.label()))
                }
            }
            .mapNotNull { it.handover }
    }
}

internal class HandoverState(val lastUsable: LinkSnapshot?, val handover: NetworkHandover?)
