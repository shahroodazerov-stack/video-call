package com.aether.core.network.transport

import com.aether.core.common.time.FakeClock
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.proto.wire.ping
import com.aether.core.proto.wire.pong
import com.aether.core.proto.wire.presenceUpdate
import com.aether.core.proto.wire.serverFrame
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class RelaySessionTest {
    private val pipe = LocalFramePipe()
    private val rtts = mutableListOf<Long>()
    private val clock = FakeClock()
    private val session = RelaySession(pipe.client, RawTestCodec, clock, onRoundTrip = { rtts += it })

    private fun pingFrame(ts: Long) = ClientFrame.newBuilder().setPing(ping { clientTs = ts }).build()

    @Test
    fun pendingSignalNeedsAnUnansweredFrameAndDoesNotRepeatWhenIdle() = runTest {
        var stalls = 0
        val watch = launch { session.watchPending(8_000) { stalls++ } }
        val first = session.dispatch(pingFrame(1))
        delay(1)
        first.cancel()
        clock.advanceBy(8_000)
        delay(8_000)
        assertEquals(0, stalls)
        val second = session.dispatch(pingFrame(2))
        delay(1)
        clock.advanceBy(8_000)
        delay(8_000)
        assertEquals(1, stalls)
        second.cancel()
        delay(20_000)
        assertEquals(1, stalls)
        session.close("done")
        watch.cancel()
    }

    @Test
    fun onlyOutstandingRequestsCanExtendAProbe() = runTest {
        val reply = session.dispatch(pingFrame(10))
        clock.advanceBy(7_999)
        assertEquals(false, session.awaitingReplyFor(8_000))
        clock.advanceBy(1)
        assertTrue(session.awaitingReplyFor(8_000))
        reply.cancel()
        assertEquals(false, session.awaitingReplyFor(8_000))
        session.close("done")
    }

    @Test
    fun `requests are matched by ack_seq while unsolicited frames go to their logical stream`() = runTest {
        val sizes = mutableListOf<Int>()
        val replySizes = mutableListOf<Int>()
        session.onAcknowledged = { bytes, _, received ->
            sizes += bytes
            replySizes += received
        }
        val job = session.start(this)
        val first = async { session.request(pingFrame(1)) }
        val second = async { session.request(pingFrame(2)) }
        val progressed = session.watchReplies()
        assertEquals(false, progressed())
        val firstWire = pipe.server.incoming.receive()
        val secondWire = pipe.server.incoming.receive()
        val a = RawTestCodec.decodeClient(firstWire)
        val b = RawTestCodec.decodeClient(secondWire)
        assertEquals(listOf(1, 2), listOf(a.seq, b.seq))

        // Interleave: a live delivery and a presence update arrive between the replies; replies arrive out of order.
        pipe.server.send(RawTestCodec.encodeServer(serverFrame { deliver = encryptedMessage { serverTs = 5 } }))
        pipe.server.send(RawTestCodec.encodeServer(serverFrame { pong = pong { clientTs = 2 }; ackSeq += b.seq }))
        pipe.server.send(RawTestCodec.encodeServer(serverFrame { presence = presenceUpdate { lastSeen = 9 } }))
        pipe.server.send(RawTestCodec.encodeServer(serverFrame { pong = pong { clientTs = 1 }; ackSeq += a.seq }))

        assertEquals(1, first.await().pong.clientTs)
        assertEquals(2, second.await().pong.clientTs)
        assertTrue(progressed())
        assertEquals(false, session.watchReplies().invoke())
        assertEquals(5, session.streams.deliveries.receive().deliver.serverTs)
        assertEquals(9, session.streams.presence.receive().presence.lastSeen)
        assertEquals(2, rtts.size)
        assertEquals(listOf(secondWire.size, firstWire.size), sizes)
        assertEquals(2, replySizes.count { it > 0 })
        session.close("done")
        job.join()
    }

    @Test
    fun `a dropped connection fails pending requests with ConnectionLostException`() = runTest {
        session.start(this)
        val pending = async { runCatching { session.request(pingFrame(1)) } }
        pipe.server.incoming.receive()
        pipe.sever()
        assertTrue(pending.await().exceptionOrNull() is ConnectionLostException)
        assertTrue(session.closed.await() is TransportException)
        assertThrows<ConnectionLostException> { session.request(pingFrame(2)) }
    }

    @Test
    fun `empty acknowledgement frames are not routed and post sends seq zero`() = runTest {
        session.start(this)
        launch { session.post(pingFrame(3)) }
        assertEquals(0, RawTestCodec.decodeClient(pipe.server.incoming.receive()).seq)
        pipe.server.send(RawTestCodec.encodeServer(ServerFrame.getDefaultInstance()))
        pipe.server.send(RawTestCodec.encodeServer(serverFrame { presence = presenceUpdate { lastSeen = 1 } }))
        assertEquals(1, session.streams.presence.receive().presence.lastSeen)
        session.close("done")
    }

    @Test
    fun `closing while the read loop waits on a full stream ends the loop cleanly`() = runTest {
        val job = session.start(this)
        // Nobody consumes deliveries: the read loop fills the 256-frame buffer and suspends routing the next one.
        repeat(300) {
            pipe.server.send(RawTestCodec.encodeServer(serverFrame { deliver = encryptedMessage { serverTs = it.toLong() } }))
        }
        testScheduler.advanceUntilIdle()
        session.close("user left")
        job.join()
        assertEquals(null, session.closed.await())
        assertEquals(0, session.streams.deliveries.receive().deliver.serverTs)
    }

    @Test
    fun `unsolicited server errors route to control stream without closing session`() = runTest {
        val job = session.start(this)
        val errFrame = ServerFrame.newBuilder()
            .setError(ServerError.newBuilder().setCode(ServerError.Code.BAD_FRAME))
            .build()
        pipe.server.send(RawTestCodec.encodeServer(errFrame))
        val received = session.streams.control.receive()
        assertEquals(ServerError.Code.BAD_FRAME, received.error.code)
        assertTrue(session.isOpen)
        session.close("done")
        job.join()
    }
}
