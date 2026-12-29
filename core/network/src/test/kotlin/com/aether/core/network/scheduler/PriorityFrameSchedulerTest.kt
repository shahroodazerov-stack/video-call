package com.aether.core.network.scheduler

import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.testing.SchedulerClock
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.PresenceUpdate
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.callSignal
import com.aether.core.proto.wire.clientFrame
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.proto.wire.presenceUpdate
import com.aether.core.proto.wire.serverError
import com.aether.core.proto.wire.serverFrame
import com.google.protobuf.ByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PriorityFrameSchedulerTest {
    private class RecordingSink(private val now: () -> Long) : RelayFrameSink {
        val written = mutableListOf<Pair<Long, ClientFrame>>()

        /** Replies to the next this-many receipt batches with `RATE_LIMITED`. */
        var refuseReceipts = 0
        var replyDelay = 0L
        val posted = mutableListOf<ClientFrame>()

        override suspend fun dispatch(frame: ClientFrame): ReplyHandle {
            written += now() to frame
            val refused = frame.hasAck() && refuseReceipts > 0
            if (refused) refuseReceipts--
            return ReplyHandle {
                kotlinx.coroutines.delay(replyDelay)
                serverFrame {
                    ackSeq += written.size
                    if (refused) error = serverError { code = ServerError.Code.RATE_LIMITED; retryAfterMs = 1_500 }
                }
            }
        }

        override suspend fun request(frame: ClientFrame): ServerFrame = dispatch(frame).await()

        override suspend fun post(frame: ClientFrame) {
            posted += frame
            written += now() to frame
        }
    }

    private val profile = MutableStateFlow(NetworkProfile.STANDARD_4G)
    private val call = MutableStateFlow(false)

    private fun TestScope.scheduler(): Pair<PriorityFrameScheduler, RecordingSink> {
        val sink = RecordingSink { currentTime }
        val scheduler = PriorityFrameScheduler(sink, profile, call, SchedulerClock(testScheduler))
        scheduler.start(backgroundScope)
        runCurrent()
        return scheduler to sink
    }

    private fun text(n: Int) = clientFrame { send = encryptedMessage { ciphertext = ByteString.copyFromUtf8("m$n") } }

    private fun id(n: Int) = ByteString.copyFrom(ByteArray(16) { n.toByte() })

    @Test
    fun `P1 frames are written immediately and in order on 4G`() = runTest {
        val (scheduler, sink) = scheduler()
        val replies = (1..3).map { n -> async { scheduler.send(text(n)) } }
        runCurrent()
        replies.forEach { it.await() }
        assertEquals(listOf("m1", "m2", "m3"), sink.written.map { it.second.send.ciphertext.toStringUtf8() })
        assertTrue(sink.written.all { it.first == 0L })
    }

    @Test
    fun `P1 coalesces a 250ms burst on SURVIVAL_2G`() = runTest {
        profile.value = NetworkProfile.SURVIVAL_2G
        val (scheduler, sink) = scheduler()
        val first = async { scheduler.send(text(1)) }
        advanceTimeBy(100)
        val second = async { scheduler.send(text(2)) }
        advanceTimeBy(100)
        runCurrent()
        assertTrue(sink.written.isEmpty(), "held inside the coalescing window")
        advanceTimeBy(51)
        first.await()
        second.await()
        assertEquals(listOf(250L, 250L), sink.written.map { it.first })
        assertEquals(listOf("m1", "m2"), sink.written.map { it.second.send.ciphertext.toStringUtf8() })
    }

    @Test
    fun `P0 signalling is never held behind a coalescing window`() = runTest {
        profile.value = NetworkProfile.SURVIVAL_2G
        val (scheduler, sink) = scheduler()
        launch { scheduler.send(text(1)) }
        runCurrent()
        scheduler.signal(clientFrame { call = callSignal { callId = ByteString.copyFromUtf8("c") } })
        assertEquals(ClientFrame.BodyCase.CALL, sink.written.single().second.bodyCase)
        assertEquals(0L, sink.written.single().first)
        advanceTimeBy(300)
        assertEquals(2, sink.written.size)
    }

    @Test
    fun `P2 receipts merge per chat and flush every 5s on 2G`() = runTest {
        profile.value = NetworkProfile.SURVIVAL_2G
        val (scheduler, sink) = scheduler()
        val chat = id(9)
        val sender = id(8)
        scheduler.receipt(AckBatch.Kind.READ, chat, sender, listOf(id(1), id(2)))
        advanceTimeBy(1_000)
        scheduler.receipt(AckBatch.Kind.READ, chat, sender, listOf(id(2), id(3)))
        scheduler.receipt(AckBatch.Kind.DELIVERED, chat, sender, listOf(id(4)))
        advanceTimeBy(3_900)
        runCurrent()
        assertTrue(sink.written.isEmpty())
        advanceTimeBy(101)
        runCurrent()
        assertEquals(2, sink.written.size)
        val read = sink.written.first { it.second.ack.kind == AckBatch.Kind.READ }
        assertEquals(5_000L, read.first)
        assertEquals(48, read.second.ack.messageIds.size(), "three distinct 16-byte ids")
    }

    @Test
    fun `P2 batches every 3s on 3G and sends immediately on Wi-Fi`() = runTest {
        profile.value = NetworkProfile.CONSTRAINED_3G
        val (scheduler, sink) = scheduler()
        scheduler.receipt(AckBatch.Kind.READ, id(1), id(2), listOf(id(3)))
        advanceTimeBy(3_001)
        assertEquals(listOf(3_000L), sink.written.map { it.first })
        profile.value = NetworkProfile.UNLIMITED_WIFI
        runCurrent()
        scheduler.receipt(AckBatch.Kind.READ, id(1), id(2), listOf(id(4)))
        runCurrent()
        assertEquals(2, sink.written.size)
        assertEquals(currentTime, sink.written.last().first)
    }

    @Test
    fun `a receipt batch refused by the relay send budget is sent again after the retry hint`() = runTest {
        profile.value = NetworkProfile.UNLIMITED_WIFI
        val (scheduler, sink) = scheduler()
        sink.refuseReceipts = 1
        scheduler.receipt(AckBatch.Kind.READ, id(1), id(2), listOf(id(3), id(4)))
        runCurrent()
        assertEquals(1, sink.written.size)
        advanceTimeBy(1_499)
        assertEquals(1, sink.written.size, "waits for the budget to refill")
        // A receipt queued meanwhile merges with the retried ones.
        sink.refuseReceipts = 0
        scheduler.receipt(AckBatch.Kind.READ, id(1), id(2), listOf(id(5)))
        runCurrent()
        advanceTimeBy(2)
        val ids = sink.written.drop(1).flatMap { f -> f.second.ack.messageIds.toByteArray().toList().chunked(16) }
        assertEquals(setOf(3, 4, 5), ids.map { it.first().toInt() }.toSet())
    }

    @Test
    fun `deferred receipts are held offline and released when the link returns`() = runTest {
        profile.value = NetworkProfile.OFFLINE
        val (scheduler, sink) = scheduler()
        scheduler.receipt(AckBatch.Kind.READ, id(1), id(2), listOf(id(3)))
        advanceTimeBy(60_000)
        assertTrue(sink.written.isEmpty())
        profile.value = NetworkProfile.STANDARD_4G
        runCurrent()
        assertEquals(1, sink.written.size)
    }

    @Test
    fun `typing is suppressed on 2G, throttled on 3G, newest presence wins`() = runTest {
        profile.value = NetworkProfile.SURVIVAL_2G
        val (scheduler, sink) = scheduler()
        val typing = presenceUpdate {
            state = PresenceUpdate.State.TYPING
            chatId = id(1)
        }
        assertFalse(scheduler.presence(typing))
        profile.value = NetworkProfile.CONSTRAINED_3G
        runCurrent()
        assertTrue(scheduler.presence(typing))
        assertFalse(scheduler.presence(typing), "within the 4s throttle")
        assertTrue(scheduler.presence(typing.toBuilder().setState(PresenceUpdate.State.PAUSED).build()))
        advanceTimeBy(3_001)
        val sent = sink.written.map { it.second.presence.state }
        assertEquals(listOf(PresenceUpdate.State.PAUSED), sent)
        advanceTimeBy(1_000)
        assertTrue(scheduler.presence(typing), "throttle elapsed")
    }

    @Test
    fun `P3 yields during calls and during 2G bursts`() = runTest {
        val (scheduler, sink) = scheduler()
        assertTrue(scheduler.bulkAllowed.value)
        call.value = true
        runCurrent()
        val bulk = async { scheduler.sendBulk(text(99)) }
        advanceTimeBy(10_000)
        assertFalse(bulk.isCompleted)
        call.value = false
        runCurrent()
        bulk.await()
        assertEquals(1, sink.written.size)

        profile.value = NetworkProfile.SURVIVAL_2G
        runCurrent()
        launch { scheduler.send(text(1)) }
        runCurrent()
        assertFalse(scheduler.bulkAllowed.value, "a text burst is queued")
        advanceTimeBy(250 + 1_000)
        assertFalse(scheduler.bulkAllowed.value, "still inside the quiet period")
        advanceTimeBy(1_100)
        assertTrue(scheduler.bulkAllowed.value)
        backgroundScope.coroutineContext.cancelChildren()
    }

    @Test
    fun measuredScarcitySuppressesDiscretionaryPresenceEvenOnWifi() = runTest {
        profile.value = NetworkProfile.UNLIMITED_WIFI
        val sink = RecordingSink { currentTime }
        var constrained = true
        val scheduler = PriorityFrameScheduler(sink, profile, call, SchedulerClock(testScheduler), scarce = { constrained })
        scheduler.start(backgroundScope)
        val typing = presenceUpdate {
            state = PresenceUpdate.State.TYPING
            chatId = id(1)
        }
        assertFalse(scheduler.presence(typing))
        runCurrent()
        assertTrue(sink.written.isEmpty())
        constrained = false
        assertTrue(scheduler.presence(typing))
    }

    @Test
    fun onlyCommittedMailboxCleanupUsesOneWayPostsOnScarceLinks() = runTest {
        val sink = RecordingSink { currentTime }
        var scarce = true
        val scheduler = PriorityFrameScheduler(sink, profile, call, SchedulerClock(testScheduler), scarce = { scarce })
        scheduler.start(backgroundScope)
        scheduler.receipt(AckBatch.Kind.SERVER_DELIVERY, ByteString.EMPTY, ByteString.EMPTY, listOf(id(1)))
        scheduler.receipt(AckBatch.Kind.DELIVERED, id(2), id(3), listOf(id(1)))
        advanceTimeBy(6_000)
        assertEquals(2, sink.written.size)
        assertEquals(AckBatch.Kind.SERVER_DELIVERY, sink.posted.single().ack.kind)
        assertEquals(id(1), sink.posted.single().ack.messageIds)
        scarce = false
        scheduler.receipt(AckBatch.Kind.SERVER_DELIVERY, ByteString.EMPTY, ByteString.EMPTY, listOf(id(4)))
        advanceTimeBy(6_000)
        assertEquals(3, sink.written.size)
        assertEquals(1, sink.posted.size)
    }

    @Test
    fun `scarce text permits one outstanding send and skips cancelled waiting work`() = runTest {
        profile.value = NetworkProfile.SURVIVAL_2G
        val sink = RecordingSink { currentTime }
        sink.replyDelay = 5_000
        val scheduler = PriorityFrameScheduler(sink, profile, call, SchedulerClock(testScheduler), scarce = { true })
        scheduler.start(backgroundScope)
        val first = async { scheduler.send(text(1)) }
        val cancelled = async { scheduler.send(text(2)) }
        val third = async { scheduler.send(text(3)) }
        runCurrent()
        assertEquals(listOf(text(1)), sink.written.map { it.second })
        cancelled.cancel()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(text(1), text(3)), sink.written.map { it.second })
        first.await()
        third.await()
    }
}
