package com.aether.core.network.nqe

import com.aether.core.common.time.FakeClock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class NetworkQualityEstimatorTest {
    private val clock = FakeClock()
    private val nqe = NetworkQualityEstimator(clock)

    private fun link(id: Long = 1, kbps: Int = 0, unmetered: Boolean = false, validated: Boolean = true) = LinkSnapshot(
        networkId = id,
        available = true,
        validated = validated,
        notMetered = unmetered,
        transport = if (unmetered) LinkTransport.WIFI else LinkTransport.CELLULAR,
        downstreamKbps = kbps,
        upstreamKbps = kbps / 4,
    )

    private fun metrics(kbps: Double?, rtt: Double?, loss: Double?, unmetered: Boolean = false) =
        NetworkMetrics(link(unmetered = unmetered), kbps, rtt, loss)

    @Test
    fun manualPreferenceDoesNotInventSamplesOrReachability() {
        nqe.preferText(true)
        assertFalse(nqe.scarce())
        nqe.onLinkChanged(link())
        assertTrue(nqe.scarce(1))
        assertFalse(nqe.scarce(2))
        assertNull(nqe.relayBitsPerSecond())
        nqe.preferText(false)
        assertFalse(nqe.scarce(1))
    }

    @Test
    fun slowSuccessfulSetupProtectsFirstSendWithoutInventingThroughput() {
        nqe.onLinkChanged(link())
        nqe.recordRelaySetup(2, 240_000)
        assertFalse(nqe.scarce())
        nqe.recordRelaySetup(1, 240_000)
        assertTrue(nqe.scarce())
        assertNull(nqe.relayBitsPerSecond())
        assertEquals(240_000L, nqe.relayBudgetMillis(600, 90_000))
        nqe.recordRelaySetup(1, 480_000)
        assertEquals(270_000L, nqe.relayBudgetMillis(600, 90_000))
        clock.advanceBy(120_001)
        assertFalse(nqe.scarce())
        nqe.recordRelaySetup(1, 240_000)
        repeat(3) {
            clock.advanceBy(200)
            nqe.acknowledged(1, 32, 100)
        }
        assertFalse(nqe.scarce())
        nqe.recordRelaySetup(1, 240_000)
        nqe.onLinkChanged(link(2))
        assertFalse(nqe.scarce())
    }

    @Test
    fun liveSetupSurvivesAnExpiredStallWithoutManufacturingThroughput() = runTest {
        nqe.onLinkChanged(link())
        nqe.duringSetup(1) {
            clock.advanceBy(7_999)
            assertFalse(nqe.scarce())
            clock.advanceBy(1)
            assertTrue(nqe.scarce())
            clock.advanceBy(240_000)
            assertTrue(nqe.scarce())
            assertNull(nqe.relayBitsPerSecond())
            assertFalse(nqe.scarce(2))
        }
        assertFalse(nqe.scarce())
    }

    @Test
    fun setupHintClearsOnRouteChangeAndFailure() = runTest {
        nqe.onLinkChanged(link())
        val failed = runCatching {
            nqe.duringSetup(1) {
                clock.advanceBy(10_000)
                nqe.onLinkChanged(link(2))
                assertFalse(nqe.scarce())
                nqe.duringSetup(2) {
                    clock.advanceBy(10_000)
                    assertTrue(nqe.scarce())
                    error("setup interrupted")
                }
            }
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertFalse(nqe.scarce())
    }

    @Test
    fun stalledSetupIsTemporaryAndBoundToOneRoute() {
        nqe.onLinkChanged(link())
        nqe.recordStall(1)
        assertTrue(nqe.scarce())
        assertNull(nqe.relayBitsPerSecond())
        clock.advanceBy(120_001)
        assertFalse(nqe.scarce())
        nqe.recordStall(1)
        nqe.onLinkChanged(link(2))
        assertFalse(nqe.scarce())
    }

    @ParameterizedTest(name = "kbps={0} rtt={1} loss={2} unmetered={3} -> {4}")
    @CsvSource(
        "32, 800, 0.25, false, SURVIVAL_2G",
        "49, 100, 0.0, false, SURVIVAL_2G",
        "1000, 601, 0.0, false, SURVIVAL_2G",
        "1000, 100, 0.16, false, SURVIVAL_2G",
        "150, 100, 0.0, false, CONSTRAINED_3G",
        "50, 100, 0.0, false, CONSTRAINED_3G",
        "1000, 250, 0.0, false, CONSTRAINED_3G",
        "1000, 600, 0.0, false, CONSTRAINED_3G",
        "1000, 100, 0.05, false, CONSTRAINED_3G",
        "1000, 100, 0.15, false, CONSTRAINED_3G",
        "300, 100, 0.0, false, STANDARD_4G",
        "4000, 60, 0.01, false, STANDARD_4G",
        "20000, 30, 0.0, false, STANDARD_4G",
        "4000, 30, 0.0, true, STANDARD_4G",
        "5001, 30, 0.0, true, UNLIMITED_WIFI",
    )
    fun `classifier follows the spec thresholds`(kbps: Double, rtt: Double, loss: Double, unmetered: Boolean, expected: NetworkProfile) {
        assertEquals(expected, ProfileClassifier.classify(metrics(kbps, rtt, loss, unmetered)))
    }

    @Test
    fun `a call's round trip corrects a slow start but never makes the link look worse`() {
        nqe.onLinkChanged(link(kbps = 30_000, unmetered = true))
        nqe.recordRttUpperBound(500)
        assertNull(nqe.metrics.value.rttMillis, "says nothing about a link that was not measured")
        nqe.recordRtt(2_000)
        clock.advanceBy(3_000)
        nqe.evaluate()
        nqe.evaluate()
        assertEquals(NetworkProfile.SURVIVAL_2G, nqe.profile.value)

        repeat(30) {
            clock.advanceBy(1_000)
            nqe.recordRttUpperBound(1)
        }
        assertEquals(NetworkProfile.UNLIMITED_WIFI, nqe.profile.value)

        repeat(30) {
            clock.advanceBy(1_000)
            nqe.recordRttUpperBound(900)
        }
        assertEquals(NetworkProfile.UNLIMITED_WIFI, nqe.profile.value)
    }

    @Test
    fun `a ping held up by a past jam does not turn a link the call finds quick into 2G`() {
        nqe.onLinkChanged(link(kbps = 30_000, unmetered = true))
        nqe.recordRtt(40)
        clock.advanceBy(15_000)
        nqe.evaluate()
        assertEquals(NetworkProfile.UNLIMITED_WIFI, nqe.profile.value)

        // Sent while the link was jammed, answered after it cleared.
        nqe.recordRtt(9_000)
        repeat(10) {
            clock.advanceBy(1_000)
            nqe.recordRttUpperBound(15)
            nqe.evaluate()
            assertEquals(NetworkProfile.UNLIMITED_WIFI, nqe.profile.value)
        }
        assertEquals(15.0, nqe.metrics.value.rttMillis)
    }

    @Test
    fun `unknown signals are ignored and unvalidated links are offline`() {
        assertEquals(NetworkProfile.STANDARD_4G, ProfileClassifier.classify(metrics(null, null, null)))
        assertEquals(NetworkProfile.CONSTRAINED_3G, ProfileClassifier.classify(metrics(null, 300.0, null)))
        assertEquals(
            NetworkProfile.OFFLINE,
            ProfileClassifier.classify(NetworkMetrics(link(validated = false), 9_000.0, 10.0, 0.0)),
        )
    }

    @Test
    fun `losing the network is immediate and regaining it publishes without dwell`() {
        nqe.onLinkChanged(link(kbps = 2_000))
        assertEquals(NetworkProfile.STANDARD_4G, nqe.profile.value)
        nqe.onLinkChanged(LinkSnapshot.NONE)
        assertEquals(NetworkProfile.OFFLINE, nqe.profile.value)
    }

    @Test
    fun `downgrades need dwell time and upgrades need margin plus longer dwell`() {
        nqe.onLinkChanged(link(kbps = 2_000))
        repeat(4) { nqe.recordRtt(700) }
        assertEquals(NetworkProfile.STANDARD_4G, nqe.profile.value, "a single burst of slow pings does not flap")
        clock.advanceBy(3_000)
        nqe.evaluate()
        assertEquals(NetworkProfile.SURVIVAL_2G, nqe.profile.value)

        // RTT recovers to just under the 2G boundary: inside the hysteresis margin, so no upgrade.
        repeat(30) { nqe.recordRtt(560) }
        clock.advanceBy(20_000)
        nqe.evaluate()
        assertEquals(NetworkProfile.SURVIVAL_2G, nqe.profile.value)

        // Clearly better: 3G after the 10 s upgrade dwell, not before.
        repeat(30) { nqe.recordRtt(300) }
        clock.advanceBy(9_000)
        nqe.evaluate()
        assertEquals(NetworkProfile.SURVIVAL_2G, nqe.profile.value)
        clock.advanceBy(1_000)
        nqe.evaluate()
        assertEquals(NetworkProfile.CONSTRAINED_3G, nqe.profile.value)
    }

    @Test
    fun `loss window and ewma throughput drive the profile`() {
        nqe.onLinkChanged(link(kbps = 0, unmetered = true))
        assertNull(nqe.metrics.value.lossRatio)
        repeat(10) { nqe.recordTransfer(bytes = 1_000_000, durationMillis = 1_000) } // 8 Mbps
        clock.advanceBy(10_000)
        nqe.evaluate()
        assertEquals(NetworkProfile.UNLIMITED_WIFI, nqe.profile.value)

        repeat(30) { nqe.recordOutcome(lost = it % 4 == 0) } // ~27 % loss
        clock.advanceBy(3_000)
        nqe.evaluate()
        assertEquals(NetworkProfile.SURVIVAL_2G, nqe.profile.value)
        assertTrue(nqe.metrics.value.lossRatio!! > 0.15)
    }

    @Test
    fun `small transfers do not count as throughput and handover resets measurements`() {
        nqe.onLinkChanged(link(kbps = 1_000))
        nqe.recordTransfer(bytes = 200, durationMillis = 1_000)
        assertEquals(1_000.0, nqe.metrics.value.throughputKbps)
        nqe.recordRtt(900)
        assertEquals(900.0, nqe.metrics.value.rttMillis)
        assertFalse(nqe.needsRttProbe())

        nqe.onLinkChanged(link(id = 2, kbps = 40_000, unmetered = true))
        assertNull(nqe.metrics.value.rttMillis)
        assertTrue(nqe.needsRttProbe())
    }

    @Test
    fun `stale rtt expires`() {
        nqe.onLinkChanged(link(kbps = 1_000))
        nqe.recordRtt(700)
        clock.advanceBy(91_000)
        nqe.evaluate()
        assertNull(nqe.metrics.value.rttMillis)
    }

    @Test
    fun recoveredPongDoesNotReviveExpiredScarcity() {
        nqe.onLinkChanged(link())
        nqe.recordRtt(160_000)
        assertTrue(nqe.scarce())
        clock.advanceBy(91_000)
        nqe.recordRttUpperBound(20_000)
        assertFalse(nqe.scarce())
        nqe.recordRtt(40)
        assertEquals(40.0, nqe.metrics.value.rttMillis)
        assertFalse(nqe.scarce())
        nqe.recordRtt(80)
        assertEquals(50.0, nqe.metrics.value.rttMillis)
    }

    @Test
    fun overlappingRepliesBoundRetriesWithoutInventingThroughput() {
        nqe.onLinkChanged(link())
        clock.advanceBy(60_000)
        nqe.acknowledged(1, 120, 50)
        nqe.acknowledged(1, 180, 60_000)
        assertNull(nqe.relayBitsPerSecond())
        assertTrue(nqe.scarce())
        assertEquals(180_000L, nqe.relayBudgetMillis(180, 90_000))
        repeat(3) {
            clock.advanceBy(50)
            nqe.acknowledged(1, 120, 50)
        }
        assertEquals(90_000L, nqe.relayBudgetMillis(180, 90_000))
        clock.advanceBy(65_000)
        nqe.acknowledged(1, 180, 65_000)
        nqe.onLinkChanged(link(id = 2))
        assertFalse(nqe.scarce())
    }

    @Test
    fun separateReplyGoodputExcludesOverlapsAndUnobservedBytes() {
        nqe.onLinkChanged(link())
        repeat(3) {
            clock.advanceBy(8_000)
            nqe.acknowledged(1, 400, 8_000, 100)
            nqe.acknowledged(1, 1_200, 8_000, 1_200)
        }
        assertEquals(400.0, nqe.relayBitsPerSecond())
        assertEquals(100.0, nqe.replyBitsPerSecond())
        nqe.onLinkChanged(link(id = 2))
        assertNull(nqe.replyBitsPerSecond())
        repeat(3) {
            clock.advanceBy(1_000)
            nqe.acknowledged(2, 400, 1_000)
        }
        assertNull(nqe.replyBitsPerSecond())
    }

    @Test
    fun relayBudgetRequiresMeasuredProgressAndExpires() {
        nqe.onLinkChanged(link())
        nqe.recordStall(1)
        assertEquals(90_000L, nqe.relayBudgetMillis(2_000, 90_000))
        repeat(3) {
            clock.advanceBy(10_000)
            nqe.acknowledged(1, 400, 10_000)
        }
        assertEquals(150_000L, nqe.relayBudgetMillis(2_000, 90_000))
        assertEquals(270_000L, nqe.relayBudgetMillis(Int.MAX_VALUE, 90_000))
        clock.advanceBy(121_000)
        assertEquals(90_000L, nqe.relayBudgetMillis(2_000, 90_000))
        nqe.recordRtt(60_000)
        assertEquals(180_000L, nqe.relayBudgetMillis(1, 90_000))
        nqe.onLinkChanged(link(id = 2))
        assertEquals(90_000L, nqe.relayBudgetMillis(1, 90_000))
    }

    @Test
    fun `small relay replies preserve fractional kilobits and expire on handover and idle`() {
        nqe.onLinkChanged(link())
        repeat(3) {
            clock.advanceBy(10_000)
            nqe.acknowledged(1, 400, 10_000)
        }
        assertEquals(320.0, nqe.relayBitsPerSecond())
        assertTrue(nqe.scarce())
        clock.advanceBy(121_000)
        assertNull(nqe.relayBitsPerSecond())
        nqe.recordRtt(5_000)
        assertTrue(nqe.scarce())
        nqe.onLinkChanged(link(id = 2))
        assertFalse(nqe.scarce())
    }
}
