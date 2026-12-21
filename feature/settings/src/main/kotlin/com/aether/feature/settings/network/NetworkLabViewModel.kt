package com.aether.feature.settings.network

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.OutboxDao
import com.aether.core.network.http.HttpRttProbe
import com.aether.core.network.nqe.ActiveRttProber
import com.aether.core.network.nqe.NetworkMetrics
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.relay.ConnectionState
import com.aether.core.network.relay.RelayClient
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One manual probe: its round-trip time, or null when it timed out (counted as loss). */
@Immutable
data class ProbeSample(val index: Int, val rttMillis: Long?)

@Immutable
data class NetworkLabUi(
    val profile: NetworkProfile = NetworkProfile.OFFLINE,
    val metrics: NetworkMetrics = NetworkMetrics.OFFLINE,
    val connection: ConnectionState = ConnectionState.Offline,
    val queuedFrames: Int = 0,
    val probing: Boolean = false,
    val samples: ImmutableList<ProbeSample> = persistentListOf(),
)

/**
 * The Network Lab: the live inputs behind the adaptive profile (link, throughput, RTT, loss), the relay connection
 * and the outbox backlog, plus a burst of [PROBES] active RTT probes on demand. Probe results feed the estimator
 * exactly like the background prober's, so the user sees the profile react.
 */
@HiltViewModel
class NetworkLabViewModel internal constructor(
    estimator: NetworkQualityEstimator,
    connection: Flow<ConnectionState>,
    queued: Flow<Int>,
    private val prober: ActiveRttProber,
) : ViewModel() {
    @Inject
    constructor(estimator: NetworkQualityEstimator, relay: RelayClient, outbox: OutboxDao, probe: HttpRttProbe, clock: Clock) :
        this(estimator, relay.state, outbox.observePendingCount(), ActiveRttProber(estimator, probe, clock))

    private val probes = MutableStateFlow(ProbeRun())

    val state: StateFlow<NetworkLabUi> = combine(estimator.profile, estimator.metrics, connection, queued, probes) { p, m, c, q, run ->
        NetworkLabUi(p, m, c, q, run.running, run.samples)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), NetworkLabUi())

    fun runProbes() {
        if (probes.value.running) return
        probes.value = ProbeRun(running = true)
        viewModelScope.launch {
            try {
                repeat(PROBES) { i ->
                    val rtt = prober.probeOnce()
                    probes.update { it.copy(samples = (it.samples + ProbeSample(i + 1, rtt)).toImmutableList()) }
                }
            } finally {
                probes.update { it.copy(running = false) }
            }
        }
    }

    private data class ProbeRun(val running: Boolean = false, val samples: ImmutableList<ProbeSample> = persistentListOf())

    companion object {
        const val PROBES = 5
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}
