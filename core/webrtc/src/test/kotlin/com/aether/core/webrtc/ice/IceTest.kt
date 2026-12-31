package com.aether.core.webrtc.ice

import com.aether.core.common.time.FakeClock
import com.aether.core.proto.wire.CallSignal
import com.aether.core.proto.wire.callSignal
import com.aether.core.proto.wire.turnCredentials
import com.aether.core.webrtc.net.NetworkHandover
import com.aether.core.webrtc.testing.FakeSignalingTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IceTest {
    private val creds = TurnCredentialSet("1700003600:user", "c2VjcmV0", 3600, listOf("turn:turn.aether.local:3478?transport=udp"))

    @Test
    fun `planner derives stun and turn over udp tcp and tls 443`() {
        val servers = IceServerPlanner.plan(creds)
        assertEquals(listOf("stun:turn.aether.local:3478"), servers[0].urls)
        assertNull(servers[0].username)
        assertEquals(
            listOf(
                "turn:turn.aether.local:3478?transport=udp",
                "turn:turn.aether.local:3478?transport=tcp",
                "turns:turn.aether.local:443?transport=tcp",
            ),
            servers[1].urls,
        )
        assertEquals("1700003600:user", servers[1].username)
        assertFalse(servers[1].toString().contains("c2VjcmV0"), "password never in toString")
    }

    @Test
    fun `planner keeps broker URIs and does not duplicate equivalent ones`() {
        val broker = creds.copy(uris = listOf("turns:turn.aether.local:443?transport=tcp", "turn:turn.aether.local?transport=udp"))
        val turn = IceServerPlanner.plan(broker)[1].urls
        assertEquals(3, turn.size)
        assertTrue(turn.first().startsWith("turn:turn.aether.local?transport=udp"))
        assertTrue(turn.last().startsWith("turns:"))
    }

    @Test
    fun `planner handles IPv6 hosts and missing credentials`() {
        assertEquals("[2001:db8::1]", IceServerPlanner.hostOf("turn:[2001:db8::1]:3478?transport=udp"))
        assertNull(IceServerPlanner.hostOf("https://example.com"))
        assertTrue(IceServerPlanner.plan(null).isEmpty())
        assertEquals(listOf("stun:stun.example:3478"), IceServerPlanner.plan(null, listOf("stun:stun.example:3478")).single().urls)
        assertEquals(1_700_003_600L, creds.expiresAtEpochSeconds)
    }

    @Test
    fun `turn provider requests credentials over signaling and caches until near expiry`() = runTest {
        val clock = FakeClock(startMillis = 1_700_000_000_000L)
        val transport = FakeSignalingTransport()
        transport.onSend = { signal ->
            if (signal.hasTurnRequest()) {
                deliver(
                    callSignal {
                        turnCredentials = turnCredentials {
                            username = "1700003600:me"
                            password = "pw"
                            ttlS = 3600
                            uris += "turn:t.example:3478"
                        }
                    },
                )
            }
        }
        val provider = TurnCredentialProvider(transport, clock)
        val first = provider.get(ByteArray(16))
        assertEquals("1700003600:me", first?.username)
        assertSame(first, provider.get(ByteArray(16)))
        assertEquals(1, transport.sent.size)
        clock.advanceBy(3_600_000L - TurnCredentialProvider.REFRESH_MARGIN_MS + 1)
        provider.get(ByteArray(16))
        assertEquals(2, transport.sent.size, "refreshed before expiry")
        assertTrue(transport.sent.all { it.payloadCase == CallSignal.PayloadCase.TURN_REQUEST })
    }

    @Test
    fun `turn provider times out to null`() = runTest {
        val provider = TurnCredentialProvider(FakeSignalingTransport(), FakeClock())
        assertNull(provider.get(ByteArray(16), timeoutMs = 1_000))
    }

    @Test
    fun `trickle batcher coalesces candidates within the window`() = runTest {
        val batches = mutableListOf<List<IceCandidateSpec>>()
        val batcher = TrickleIceBatcher(backgroundScope, TrickleIceBatcher.WINDOW_2G_MS) { batches += it }
        repeat(3) { batcher.add(IceCandidateSpec("candidate:$it", "0", 0)) }
        runCurrent()
        assertTrue(batches.isEmpty())
        advanceTimeBy(TrickleIceBatcher.WINDOW_2G_MS + 1)
        assertEquals(1, batches.size)
        assertEquals(3, batches[0].size)
        batcher.add(IceCandidateSpec("candidate:9", "0", 0))
        runCurrent()
        batcher.flushNow()
        assertEquals(2, batches.size)
    }

    @Test
    fun `a candidate found while a batch is being sent is sent too`() = runTest {
        val sent = mutableListOf<String>()
        val batcher = TrickleIceBatcher(backgroundScope, TrickleIceBatcher.WINDOW_DEFAULT_MS) { batch ->
            delay(500)
            sent += batch.map { it.candidate }
        }
        batcher.add(IceCandidateSpec("host", "0", 0))
        advanceTimeBy(200)
        batcher.add(IceCandidateSpec("relay", "0", 0))
        advanceTimeBy(1_000)
        assertEquals(listOf("host", "relay"), sent)
    }

    @Test
    fun `handover triggers one debounced ice restart and blip is measured`() = runTest {
        var restarts = 0
        val controller = IceRestartController(backgroundScope, nowMillis = { currentTime }, restartIce = { restarts++ })
        controller.onIceState(IceLinkState.CONNECTED)
        controller.onHandover(NetworkHandover(currentTime, "wifi", null))
        advanceTimeBy(100)
        controller.onHandover(NetworkHandover(currentTime, null, "cellular"))
        advanceTimeBy(100)
        controller.onHandover(NetworkHandover(currentTime, "cellular", "cellular"))
        advanceTimeBy(IceRestartController.DEBOUNCE_MS + 1)
        assertEquals(1, restarts)
        advanceTimeBy(400)
        controller.onIceState(IceLinkState.CONNECTED)
        val blip = controller.lastBlip.value!!
        assertEquals("wifi", blip.handover.fromTransport)
        assertEquals(currentTime, blip.blipMs, "blip measured from the first handover event")
        assertTrue(blip.blipMs < 1_200)
    }

    @Test
    fun `prolonged disconnect and failure restart ice`() = runTest {
        var restarts = 0
        val controller = IceRestartController(backgroundScope, nowMillis = { currentTime }, restartIce = { restarts++ })
        controller.onIceState(IceLinkState.DISCONNECTED)
        advanceTimeBy(500)
        controller.onIceState(IceLinkState.CONNECTED)
        advanceTimeBy(IceRestartController.DISCONNECT_GRACE_MS)
        assertEquals(0, restarts, "short disconnects recover on their own")
        controller.onIceState(IceLinkState.DISCONNECTED)
        advanceTimeBy(IceRestartController.DISCONNECT_GRACE_MS + 1)
        assertEquals(1, restarts)
        controller.onIceState(IceLinkState.FAILED)
        runCurrent()
        assertEquals(2, restarts)
        assertEquals(2, controller.restarts)
    }
}
