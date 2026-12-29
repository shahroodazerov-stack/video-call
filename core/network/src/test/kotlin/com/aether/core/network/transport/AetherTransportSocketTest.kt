package com.aether.core.network.transport

import com.aether.core.common.time.FakeClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AetherTransportSocketTest {
    private val clock = FakeClock()

    private class FakeConnector(
        override val kind: TransportKind,
        private val delayMillis: Long,
        private val error: Exception? = null,
    ) : FrameConnector {
        var attempts = 0
        var cancelled = 0
        val opened = mutableListOf<FrameConnection>()

        override suspend fun connect(bearerToken: String): FrameConnection {
            attempts++
            try {
                delay(delayMillis)
            } catch (e: CancellationException) {
                cancelled++
                throw e
            }
            error?.let { throw it }
            return LocalFramePipe().client.also { opened += it }
        }
    }

    private suspend fun TestScope.connect(socket: AetherTransportSocket) = socket.connect("token", networkId = 1)

    @Test
    fun onlyAFastUnauthenticatedProbeFallsThroughToQuic() = runTest {
        val primary = FakeConnector(TransportKind.HTTP3_STREAM, 1)
        val fallback = FakeConnector(TransportKind.WEBSOCKET, 1)
        fun socket(probe: FrameConnector) = AetherTransportSocket(primary, fallback, clock, startupProbe = probe)
        val slow = FakeConnector(TransportKind.WEBSOCKET, 13_000)
        connect(socket(slow)).close("done")
        assertEquals(1, slow.attempts)
        val rejected = FakeConnector(TransportKind.WEBSOCKET, 10, TransportUnauthorizedException("rejected"))
        assertThrows<TransportUnauthorizedException> { connect(socket(rejected)) }
        assertEquals(0, primary.attempts)
        connect(socket(FakeConnector(TransportKind.WEBSOCKET, 10, PreferQuic()))).close("done")
        assertEquals(1, primary.attempts)
        assertEquals(0, fallback.attempts)
    }

    @Test
    fun stalledScarceTlsReturnsToBackoffButFastRefusalCanUseQuic() = runTest {
        val primary = FakeConnector(TransportKind.HTTP3_STREAM, 1)
        fun candidate(elapsed: Long): AetherTransportSocket {
            val tls = object : FrameConnector {
                override val kind = TransportKind.WEBSOCKET
                override suspend fun connect(bearerToken: String): FrameConnection {
                    clock.advanceBy(elapsed)
                    throw TransportUnavailableException("unavailable")
                }
            }
            return AetherTransportSocket(primary, tls, clock, fallbackDelayMillis = 12_000, deferLargeHandshake = true)
        }
        assertThrows<TransportUnavailableException> { candidate(12_000).connect("token", 1, scarce = true) }
        assertEquals(0, primary.attempts)
        candidate(50).connect("token", 1, scarce = true).close("done")
        assertEquals(1, primary.attempts)
    }

    @Test
    fun sameRunningCallUsesOnlySlowTlsAndDoesNotRetryRejectedCredentials() = runTest {
        val call = Any()
        val guard = GatewayStartup({ listOf(call) })
        val primary = FakeConnector(TransportKind.HTTP3_STREAM, 1)
        val ordinary = FakeConnector(TransportKind.WEBSOCKET, 1)
        val slow = FakeConnector(TransportKind.WEBSOCKET, 1, TransportUnauthorizedException("expired"))
        val socket = AetherTransportSocket(primary, ordinary, clock, slowFallback = slow, startupStalled = guard::stalled)
        assertThrows<TransportUnauthorizedException> { connect(socket) }
        assertEquals(1, slow.attempts)
        assertEquals(0, ordinary.attempts)
        assertEquals(0, primary.attempts)
    }

    @Test
    fun idleOrReplacedHttpCallsCannotDelayQuicPastObservation() = runTest {
        assertFalse(GatewayStartup({ emptyList() }).stalled(1))
        assertEquals(500L, currentTime)
        assertFalse(GatewayStartup({ listOf(Any()) }).stalled(1))
        assertEquals(3_500L, currentTime)
    }

    @Test
    fun noExistingCallUsesBoundedPathObservationWithExpiry() = runTest {
        var calls = 0
        val guard = GatewayStartup({ emptyList() }, { currentTime }) { ++calls == 1 }
        assertEquals(true, guard.stalled(1))
        assertEquals(true, guard.stalled(1))
        assertFalse(guard.stalled(2))
        delay(120_000)
        assertFalse(guard.stalled(2))
        assertEquals(3, calls)
    }

    @Test
    fun missingPlayProviderCanUsePlatformWithoutStartingWebSocket() = runTest {
        val platform = FakeConnector(TransportKind.HTTP3_STREAM, 10)
        val fallback = FakeConnector(TransportKind.WEBSOCKET, 5)
        val primary = CronetStreamConnector({ null }, "https://example.org", { it.run() }, platform)
        connect(AetherTransportSocket(primary, fallback, clock))
        assertEquals(1, platform.attempts)
        assertEquals(0, fallback.attempts)
    }

    @Test
    fun platformTokenRejectionDoesNotInitiateWebSocket() = runTest {
        val error = TransportUnauthorizedException("rejected")
        val platform = FakeConnector(TransportKind.HTTP3_STREAM, 10, error)
        val fallback = FakeConnector(TransportKind.WEBSOCKET, 5)
        val primary = CronetStreamConnector({ null }, "https://example.org", { it.run() }, platform)
        assertThrows<TransportUnauthorizedException> { connect(AetherTransportSocket(primary, fallback, clock)) }
        assertEquals(0, fallback.attempts)
    }

    @Test
    fun extendedSetupIsOnlyForConstrainedPaths() = runTest {
        val normal = FakeConnector(TransportKind.WEBSOCKET, 10)
        val slow = FakeConnector(TransportKind.WEBSOCKET, 60_000)
        val socket = AetherTransportSocket(null, normal, clock, slowFallback = slow)
        socket.connect("token", scarce = true)
        assertEquals(0, normal.attempts)
        assertEquals(1, slow.attempts)
        socket.connect("token")
        assertEquals(1, normal.attempts)
    }

    @Test
    fun `fast quic wins without starting the websocket`() = runTest {
        val quic = FakeConnector(TransportKind.HTTP3_STREAM, 300)
        val ws = FakeConnector(TransportKind.WEBSOCKET, 100)
        val socket = AetherTransportSocket(quic, ws, clock)
        assertEquals(TransportKind.HTTP3_STREAM.name, quic.kind.name)
        connect(socket)
        assertEquals(0, ws.attempts)
        assertEquals(300, currentTime)
    }

    @Test
    fun `slow quic is raced by the websocket after 1500 ms and the loser is cancelled`() = runTest {
        val quic = FakeConnector(TransportKind.HTTP3_STREAM, 10_000)
        val ws = FakeConnector(TransportKind.WEBSOCKET, 200)
        val socket = AetherTransportSocket(quic, ws, clock)
        val connection = connect(socket)
        assertEquals(1_700, currentTime)
        assertEquals(ws.opened.single(), connection)
        assertEquals(1, quic.cancelled)

        // QUIC is penalized on this network: the next connect goes straight to the WebSocket.
        connect(socket)
        assertEquals(1, quic.attempts)
        assertEquals(2, ws.attempts)
        clock.advanceBy(AetherTransportSocket.DEFAULT_QUIC_PENALTY_MS)
        connect(socket)
        assertEquals(2, quic.attempts)
    }

    @Test
    fun `quic that connects during the race still wins and the websocket is discarded`() = runTest {
        val quic = FakeConnector(TransportKind.HTTP3_STREAM, 1_800)
        val ws = FakeConnector(TransportKind.WEBSOCKET, 1_000)
        val connection = connect(AetherTransportSocket(quic, ws, clock))
        assertEquals(quic.opened.single(), connection)
        assertEquals(1, ws.cancelled)
    }

    @Test
    fun `quic failure falls back immediately and unauthorized is never masked`() = runTest {
        val broken = FakeConnector(TransportKind.HTTP3_STREAM, 50, TransportUnavailableException("no cronet"))
        val ws = FakeConnector(TransportKind.WEBSOCKET, 100)
        connect(AetherTransportSocket(broken, ws, clock))
        assertEquals(150, currentTime)

        val denied = FakeConnector(TransportKind.HTTP3_STREAM, 50, TransportUnauthorizedException("401"))
        val ws2 = FakeConnector(TransportKind.WEBSOCKET, 100)
        assertThrows<TransportUnauthorizedException> { connect(AetherTransportSocket(denied, ws2, clock)) }
        assertEquals(0, ws2.attempts)
    }

    @Test
    fun `both failing reports the last error and no primary uses the fallback only`() = runTest {
        val quic = FakeConnector(TransportKind.HTTP3_STREAM, 5_000, TransportException("udp blocked"))
        val ws = FakeConnector(TransportKind.WEBSOCKET, 4_000, TransportException("tcp reset"))
        val error = assertThrows<TransportException> { connect(AetherTransportSocket(quic, ws, clock)) }
        assertEquals("tcp reset", error.message)

        val only = FakeConnector(TransportKind.WEBSOCKET, 10)
        val connection = connect(AetherTransportSocket(null, only, clock))
        assertFalse(connection.kind == TransportKind.HTTP3_STREAM)
    }

    @Test
    fun `scarce link starts one TLS connection even after the race delay`() = runTest {
        val quic = FakeConnector(TransportKind.HTTP3_STREAM, 10)
        val ws = FakeConnector(TransportKind.WEBSOCKET, 30_000)
        AetherTransportSocket(quic, ws, clock).connect("token", 1, scarce = true)
        assertEquals(0, quic.attempts)
        assertEquals(1, ws.attempts)
    }

    @Test
    fun `cancelled cronet connect discards late response headers without starting reads`() = runTest {
        var reads = 0
        var cancels = 0
        var conn: CronetStreamConnection? = null
        val job = launch {
            suspendCancellableCoroutine<FrameConnection> { cont ->
                val created = CronetStreamConnection(cont)
                created.stream = DuplexIo(
                    read = { reads++ },
                    write = { _, _ -> },
                    flush = {},
                    cancel = { cancels++ },
                )
                conn = created
            }
        }
        testScheduler.runCurrent()
        job.cancel()
        testScheduler.runCurrent()
        val connection = checkNotNull(conn)
        connection.headers(200, "h2")
        assertFalse(connection.isOpen)
        assertEquals(0, reads)
        assertEquals(1, cancels)
    }
}
