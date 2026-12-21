package com.aether.feature.settings.network

import com.aether.core.network.nqe.ActiveRttProber
import com.aether.core.network.nqe.NetworkMetrics
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.relay.ConnectionState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The lab mirrors the estimator and relay live, and a probe burst lists each result, timeouts included. */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkLabViewModelTest {
    private val profile = MutableStateFlow(NetworkProfile.STANDARD_4G)
    private val estimator = mockk<NetworkQualityEstimator> {
        every { this@mockk.profile } returns this@NetworkLabViewModelTest.profile
        every { metrics } returns MutableStateFlow(NetworkMetrics.OFFLINE)
    }
    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connecting(2))
    private val queued = MutableStateFlow(3)
    private val prober = mockk<ActiveRttProber>()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun mirrorsLiveStateAndListsEveryProbe() = runTest {
        coEvery { prober.probeOnce() } returnsMany listOf(120L, null, 95L, 101L, 99L)
        val vm = NetworkLabViewModel(estimator, connection, queued, prober)
        val first = vm.state.first { it.connection is ConnectionState.Connecting }
        assertEquals(NetworkProfile.STANDARD_4G, first.profile)
        assertEquals(3, first.queuedFrames)

        profile.value = NetworkProfile.SURVIVAL_2G
        assertEquals(NetworkProfile.SURVIVAL_2G, vm.state.first { it.profile == NetworkProfile.SURVIVAL_2G }.profile)

        vm.runProbes()
        val done = vm.state.first { it.samples.size == NetworkLabViewModel.PROBES && !it.probing }
        assertEquals(listOf(120L, null, 95L, 101L, 99L), done.samples.map { it.rttMillis })
        assertFalse(done.probing)
    }
}
