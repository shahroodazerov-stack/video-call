package com.aether.core.network.relay

import com.aether.core.common.time.FakeClock
import com.aether.core.network.nqe.LinkSnapshot
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.testing.FakeConnectivity
import com.aether.core.network.testing.FakeDoze
import com.aether.core.network.testing.SchedulerClock
import com.aether.core.network.transport.AetherTransportSocket
import com.aether.core.network.transport.FrameConnection
import com.aether.core.network.transport.FrameConnector
import com.aether.core.network.transport.LocalFramePipe
import com.aether.core.network.transport.RawTestCodec
import com.aether.core.network.transport.TransportException
import com.aether.core.network.transport.TransportKind
import com.aether.core.network.transport.TransportUnauthorizedException
import com.aether.core.proto.wire.CallSignal
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.PresenceUpdate
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.pong
import com.aether.core.proto.wire.serverError
import com.aether.core.proto.wire.serverFrame
import com.aether.core.proto.wire.serverReceipt
import com.google.protobuf.ByteString
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RelayClientTest {
    /** Accepts connections and answers every frame with an acknowledging reply; records what it received. */
    private class ScriptedGateway(private val scope: CoroutineScope) : FrameConnector {
        override val kind = TransportKind.WEBSOCKET
        val pipes = mutableListOf<LocalFramePipe>()
        val received = mutableListOf<ClientFrame>()
        val tokens = mutableListOf<String>()
        var failures = mutableListOf<Exception>()
        var swallow = false
        var hangs = 0
        var records = false

        override suspend fun connect(bearerToken: String): FrameConnection {
            tokens += bearerToken
            failures.removeFirstOrNull()?.let { throw it }
            if (hangs > 0) {
                hangs--
                awaitCancellation()
            }
            val pipe = LocalFramePipe()
            pipes += pipe
            scope.launch {
                runCatching { serve(pipe) }
            }
            if (!records) return pipe.client
            return object : FrameConnection by pipe.client {
                override val negotiatedProtocol = "aether-relay-rs/2"
            }
        }

        private suspend fun serve(pipe: LocalFramePipe) {
            run {
                for (raw in pipe.server.incoming) {
                    val frame = RawTestCodec.decodeClient(raw)
                    received += frame
                    if (swallow) continue
                    val reply = when {
                        frame.hasPing() -> serverFrame { pong = pong { clientTs = frame.ping.clientTs } }
                        frame.hasSend() -> serverFrame { receipt = serverReceipt { messageId = frame.send.id } }
                        else -> serverFrame {}
                    }
                    runCatching { pipe.server.send(RawTestCodec.encodeServer(reply.toBuilder().addAckSeq(frame.seq).build())) }
                }
            }
        }
    }

    private class Tokens : AuthTokenProvider {
        var refreshes = 0
        override suspend fun token(forceRefresh: Boolean): String {
            if (forceRefresh) refreshes++
            return "t$refreshes"
        }
    }

    private fun TestScope.client(
        gateway: ScriptedGateway,
        connectivity: FakeConnectivity,
        tokens: AuthTokenProvider = Tokens(),
        foreground: MutableStateFlow<Boolean> = MutableStateFlow(false),
    ) =
        RelayClient(
            socket = AetherTransportSocket(null, gateway, FakeClock()),
            codec = RawTestCodec,
            tokens = tokens,
            connectivity = connectivity,
            estimator = NetworkQualityEstimator(SchedulerClock(testScheduler)),
            doze = FakeDoze(),
            clock = SchedulerClock(testScheduler),
            random = Random(3),
            foreground = foreground,
        )

    private fun sendFrame(id: Int) = ClientFrame.newBuilder().setSend(
        com.aether.core.proto.wire.EncryptedMessage.newBuilder().setId(ByteString.copyFrom(ByteArray(16) { id.toByte() })),
    ).build()

    @Test
    fun staleTypingExpiresOfflineButTheStopStillTravels() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val connectivity = FakeConnectivity(LinkSnapshot.NONE)
        val relay = client(gateway, connectivity)
        relay.start(backgroundScope)
        fun hint(state: PresenceUpdate.State) = ClientFrame.newBuilder()
            .setPresence(PresenceUpdate.newBuilder().setState(state)).build()
        val typing = launch { relay.post(hint(PresenceUpdate.State.TYPING)) }
        val stop = launch { relay.post(hint(PresenceUpdate.State.PAUSED)) }
        advanceTimeBy(5_000)
        assertTrue(typing.isCompleted)
        assertTrue(!stop.isCompleted)
        connectivity.switchTo(FakeConnectivity.wifi(1))
        stop.join()
        runCurrent()
        assertEquals(listOf(PresenceUpdate.State.PAUSED), gateway.received.map { it.presence.state })
    }

    @Test
    fun `waits for a network, connects, and answers requests`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val connectivity = FakeConnectivity(LinkSnapshot.NONE)
        val relay = client(gateway, connectivity)
        relay.start(backgroundScope)
        runCurrent()
        assertEquals(ConnectionState.Offline, relay.state.value)
        val reply = async { relay.request(sendFrame(1)) }
        runCurrent()
        assertTrue(gateway.received.isEmpty(), "nothing is sent while offline")
        connectivity.switchTo(FakeConnectivity.wifi(1))
        assertEquals(1, reply.await().receipt.messageId.byteAt(0).toInt())
        assertEquals(ConnectionState.Connected(TransportKind.LOCAL), relay.state.value)
    }

    @Test
    fun `a call that arrives before anyone listens is kept`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity(FakeConnectivity.wifi(1)))
        relay.start(backgroundScope)
        runCurrent()
        val ringing = CallSignal.newBuilder().setCallId(ByteString.copyFromUtf8("call-1")).build()
        gateway.pipes.single().server.send(RawTestCodec.encodeServer(ServerFrame.newBuilder().setCall(ringing).build()))
        runCurrent()
        assertEquals(ringing, relay.calls.first().call)
    }

    @Test
    fun `unacknowledged frames are resent exactly once on the next connection after a reset`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        relay.session.first { it != null }
        gateway.swallow = true
        val reply = async { relay.request(sendFrame(9)) }
        runCurrent()
        assertEquals(1, gateway.received.size)
        gateway.swallow = false
        gateway.pipes.last().sever()
        advanceTimeBy(2_000)
        assertEquals(9, reply.await().receipt.messageId.byteAt(0).toInt())
        assertEquals(2, gateway.pipes.size)
        assertEquals(2, gateway.received.count { it.hasSend() }, "sent once per connection, never re-sent after the ack")
    }

    @Test
    fun `backoff waits are cut short by onAvailable and 401 forces a token refresh`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        gateway.failures += TransportUnauthorizedException("401")
        repeat(3) { gateway.failures += TransportException("refused") }
        val connectivity = FakeConnectivity()
        val tokens = Tokens()
        val relay = client(gateway, connectivity, tokens)
        relay.start(backgroundScope)
        runCurrent()
        assertEquals(listOf("t0"), gateway.tokens)
        advanceTimeBy(1_600)
        runCurrent()
        assertEquals("t1", gateway.tokens[1], "the attempt after a 401 uses a refreshed token")
        assertTrue(relay.state.value !is ConnectionState.Connected)
        // Network comes back (handover): the pending backoff sleep ends immediately.
        val before = gateway.tokens.size
        connectivity.switchTo(FakeConnectivity.cellular(2))
        runCurrent()
        assertTrue(gateway.tokens.size > before || relay.state.value is ConnectionState.Connected)
        advanceTimeBy(600_000)
        assertTrue(relay.state.value is ConnectionState.Connected)
    }

    @Test
    fun `a woken phone replaces a connection that died in its sleep, and keeps one that answers`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        val first = relay.session.first { it != null }
        relay.revive()
        assertEquals(first, relay.session.value, "it answered")

        gateway.swallow = true
        relay.revive()
        gateway.swallow = false
        runCurrent()
        assertEquals(2, gateway.pipes.size, "the new connection does not wait for a backoff")
        assertTrue(relay.session.value.let { it != null && it != first && it.isOpen })
    }

    @Test
    fun periodicFetchOnlyYieldsToBusyForegroundSessions() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val visible = MutableStateFlow(true)
        val relay = client(gateway, FakeConnectivity(FakeConnectivity.wifi(1)), foreground = visible)
        assertTrue(!relay.deferPeriodicFetch())
        relay.start(backgroundScope)
        val live = requireNotNull(relay.session.first { it != null })
        gateway.swallow = true
        val request = live.dispatch(sendFrame(1))
        advanceTimeBy(8_001)
        assertTrue(relay.deferPeriodicFetch())
        visible.value = false
        assertTrue(!relay.deferPeriodicFetch())
        request.cancel()
    }

    @Test
    fun foregroundWorkerDoesNotRaceAnOutstandingHeartbeat() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity(FakeConnectivity.wifi(1)), foreground = MutableStateFlow(true))
        relay.start(backgroundScope)
        val first = relay.session.first { it != null }
        relay.request(sendFrame(1))
        gateway.swallow = true
        advanceTimeBy(36_000)
        runCurrent()
        val sent = gateway.received.size
        assertTrue(sent >= 2)
        relay.revive()
        runCurrent()
        assertEquals(sent, gateway.received.size)
        assertEquals(first, relay.session.value)
        advanceTimeBy(101_000)
        runCurrent()
        assertTrue(gateway.pipes.size >= 2, "silence still reaches the original heartbeat deadline")
    }

    @Test
    fun foregroundWakeWaitsForTheOrderedRecordsProbe() = runTest {
        val gateway = ScriptedGateway(backgroundScope).apply { records = true }
        val relay = client(gateway, FakeConnectivity(), foreground = MutableStateFlow(true))
        relay.start(backgroundScope)
        val first = relay.session.first { it != null }
        gateway.swallow = true
        val worker = backgroundScope.launch { relay.revive() }
        runCurrent()
        val probe = gateway.received.single()
        advanceTimeBy(115_000)
        assertTrue(worker.isActive)
        assertEquals(first, relay.session.value)
        val answer = serverFrame { pong = pong { clientTs = probe.ping.clientTs } }
        gateway.pipes.single().server.send(RawTestCodec.encodeServer(answer.toBuilder().addAckSeq(probe.seq).build()))
        runCurrent()
        assertTrue(worker.isCompleted)
        assertEquals(first, relay.session.value)
    }

    @Test
    fun activeForegroundWakeUsesRecentInboundProgressOnly() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val visible = MutableStateFlow(true)
        val relay = client(gateway, FakeConnectivity(), foreground = visible)
        relay.start(backgroundScope)
        val first = relay.session.first { it != null }
        relay.revive()
        val sent = gateway.received.size
        assertTrue(sent > 0)
        gateway.swallow = true
        relay.revive()
        assertEquals(sent, gateway.received.size)
        assertEquals(first, relay.session.value)
        visible.value = false
        relay.revive()
        runCurrent()
        assertEquals(2, gateway.pipes.size)
        assertEquals("wake", relay.previousCloseCategory)
    }

    @Test
    fun `a woken phone does not sit out the backoff`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        repeat(6) { gateway.failures += TransportException("refused") }
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        relay.state.first { it is ConnectionState.WaitingToRetry }
        val before = gateway.tokens.size
        relay.revive()
        runCurrent()
        assertEquals(before + 1, gateway.tokens.size)
    }

    @Test
    fun `an attempt still setting up over the network that was left is given up at once`() = runTest {
        val gateway = ScriptedGateway(backgroundScope).apply { hangs = 1 }
        val connectivity = FakeConnectivity()
        val relay = client(gateway, connectivity)
        relay.start(backgroundScope)
        advanceTimeBy(20_000)
        // The same network saying more about itself is no reason to start over.
        connectivity.handover(FakeConnectivity.wifi(1))
        runCurrent()
        assertEquals(1, gateway.tokens.size)

        connectivity.handover(FakeConnectivity.wifi(2))
        runCurrent()

        assertEquals(2, gateway.tokens.size)
        assertTrue(relay.session.value?.isOpen == true)
    }

    @Test
    fun `a gateway that closes sessions right away is retried with backoff, not in a tight loop`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        // Every accepted session is closed cleanly by the server as soon as it is up.
        backgroundScope.launch {
            var closed = 0
            while (true) {
                relay.session.first { it != null }
                gateway.pipes.drop(closed).forEach { it.server.close("going away") }
                closed = gateway.pipes.size
                runCatching { relay.session.first { it == null } }
            }
        }
        advanceTimeBy(10_000)
        assertTrue(gateway.pipes.size in 2..12, "connections in 10 s: ${gateway.pipes.size}")
    }

    @Test
    fun `a restart notice spreads the reconnect over the announced window, even across a network change`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val connectivity = FakeConnectivity()
        val relay = client(gateway, connectivity)
        relay.start(backgroundScope)
        relay.session.first { it != null && it.isOpen }
        // A long, healthy session: without the notice its clean close would reconnect at once.
        advanceTimeBy(60_000)
        val notice = serverFrame { error = serverError { code = ServerError.Code.SERVER_RESTARTING; retryAfterMs = 20_000 } }
        gateway.pipes.single().server.send(RawTestCodec.encodeServer(notice))
        gateway.pipes.single().server.close("service restart")
        val waiting = relay.state.first { it is ConnectionState.WaitingToRetry }
        val delay = (waiting as ConnectionState.WaitingToRetry).delayMillis
        assertTrue(delay in 1..20_000, "restart delay $delay ms")
        connectivity.switchTo(FakeConnectivity.cellular(2))
        advanceTimeBy(delay - 1)
        assertEquals(1, gateway.pipes.size, "reconnected before its slot in the spread")
        advanceTimeBy(2)
        relay.session.first { it != null && it.isOpen }
        assertEquals(2, gateway.pipes.size)
    }

    private suspend fun ScriptedGateway.announceRestart(spreadMillis: Int) {
        val notice = serverFrame { error = serverError { code = ServerError.Code.SERVER_RESTARTING; retryAfterMs = spreadMillis } }
        pipes.last().server.send(RawTestCodec.encodeServer(notice))
        pipes.last().server.close("service restart")
    }

    @Test
    fun `a phone in use reconnects within a short window after a restart notice`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity(), foreground = MutableStateFlow(true))
        relay.start(backgroundScope)
        relay.session.first { it != null && it.isOpen }
        advanceTimeBy(60_000)
        gateway.announceRestart(600_000)
        relay.state.first { it is ConnectionState.WaitingToRetry }
        advanceTimeBy(3_001)
        relay.session.first { it != null && it.isOpen }
        assertEquals(2, gateway.pipes.size)
    }

    @Test
    fun `opening the app during a restart wait cuts it short`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val foreground = MutableStateFlow(false)
        val relay = client(gateway, FakeConnectivity(), foreground = foreground)
        relay.start(backgroundScope)
        relay.session.first { it != null && it.isOpen }
        advanceTimeBy(60_000)
        gateway.announceRestart(600_000)
        val waiting = relay.state.first { it is ConnectionState.WaitingToRetry } as ConnectionState.WaitingToRetry
        assertTrue(waiting.delayMillis > 10_000, "seeded draw from the 10 min window: ${waiting.delayMillis}")
        advanceTimeBy(5_000)
        assertEquals(1, gateway.pipes.size)
        foreground.value = true
        advanceTimeBy(3_001)
        relay.session.first { it != null && it.isOpen }
        assertEquals(2, gateway.pipes.size)
    }

    @Test
    fun `sessions that carry acknowledged traffic keep the reconnect delay short despite repeated resets`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        val started = testScheduler.currentTime
        // A flaky radio: every session delivers one message, then the connection is reset.
        repeat(RESETS) { i ->
            val session = relay.session.first { it != null && it.isOpen }!!
            assertEquals(i, relay.request(sendFrame(i)).receipt.messageId.byteAt(0).toInt())
            gateway.pipes.last().sever()
            relay.session.first { it !== session }
        }
        relay.session.first { it != null && it.isOpen }
        val elapsed = testScheduler.currentTime - started
        assertEquals(RESETS + 1, gateway.pipes.size)
        // Each reconnect waits one base backoff draw (0.5–1.5 s); compounding would reach tens of seconds per attempt.
        assertTrue(elapsed < RESETS * 2_000L, "$RESETS resets took $elapsed ms")
    }

    @Test
    fun `circuit opens after repeated failures instead of hammering the gateway`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        repeat(50) { gateway.failures += TransportException("503") }
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        advanceTimeBy(20_000)
        assertTrue(relay.state.value is ConnectionState.CircuitOpen)
        assertEquals(5, gateway.tokens.size)
    }

    @Test
    fun `losing the network closes a websocket-class connection and re-attaches on the new one`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val connectivity = FakeConnectivity(FakeConnectivity.wifi(1))
        val relay = client(gateway, connectivity)
        relay.start(backgroundScope)
        val first = relay.session.first { it != null }
        connectivity.switchTo(FakeConnectivity.cellular(2))
        advanceTimeBy(5_000)
        val second = relay.session.first { it != null && it !== first }
        assertTrue(second!!.isOpen)
        assertEquals(2, gateway.pipes.size)
    }
    @Test
    fun `a dispatched frame lost with its connection is resent when its handle is awaited`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        relay.session.first { it != null }
        gateway.swallow = true
        val handle = relay.dispatch(sendFrame(5))
        runCurrent()
        assertEquals(1, gateway.received.count { it.hasSend() })
        gateway.swallow = false
        gateway.pipes.last().sever()
        val reply = async { handle.await() }
        advanceTimeBy(2_000)
        assertEquals(5, reply.await().receipt.messageId.byteAt(0).toInt())
        assertEquals(2, gateway.received.count { it.hasSend() })
    }

    @Test
    fun `post is fire and forget and reconnect re-attaches with a new connection`() = runTest {
        val gateway = ScriptedGateway(backgroundScope)
        val relay = client(gateway, FakeConnectivity())
        relay.start(backgroundScope)
        val first = relay.session.first { it != null }
        relay.post(sendFrame(7))
        runCurrent()
        assertEquals(7, gateway.received.single { it.hasSend() }.send.id.byteAt(0).toInt())

        relay.reconnect("token revoked")
        advanceTimeBy(5_000)
        val second = relay.session.first { it != null && it !== first }
        assertTrue(second!!.isOpen)
        assertEquals(2, gateway.pipes.size)
    }

    private companion object {
        const val RESETS = 10
    }
}
