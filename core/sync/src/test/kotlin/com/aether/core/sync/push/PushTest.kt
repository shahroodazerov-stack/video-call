package com.aether.core.sync.push

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.network.transport.LocalFramePipe
import com.aether.core.network.transport.RelayFrameCodec
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.proto.wire.reaction
import com.aether.core.proto.wire.serverFrame
import com.aether.core.proto.wire.syncCursor
import com.aether.core.sync.engine.InboundSource
import com.aether.core.sync.engine.PlaintextOpener
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Protobuf frames without the codec header (codec behaviour is covered by :core:network). */
object PlainCodec : RelayFrameCodec {
    override fun encodeClient(frame: ClientFrame): ByteArray = frame.toByteArray()

    override fun decodeServer(frame: ByteArray): ServerFrame = ServerFrame.parseFrom(frame)
}

@RunWith(RobolectricTestRunner::class)
class PushTest {
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val db = inMemoryDatabase(clock)
    private val dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined)
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val idleSource = object : InboundSource {
        override val deliveries = Channel<ServerFrame>()
        override val syncReplies = Channel<ServerFrame>()

        override suspend fun request(frame: ClientFrame): ServerFrame = error("unused")
    }
    private val engine = SyncEngine(
        idleSource,
        PlaintextOpener,
        ContentApplier(db.chatDao(), db.userDao(), db.messageDao()),
        db.syncStateDao(),
        TestTransactions(db),
        { error("the push path acknowledges on its own socket") },
        clock,
        dispatchers,
    )

    @After
    fun tearDown() {
        serverScope.cancel()
        db.close()
    }

    private fun delivery(n: Int, id: Ulid = fx.ulids.next()) = serverFrame {
        deliver = encryptedMessage {
            this.id = id.toByteString()
            senderUser = Ulid.parse(Fixtures.PEER).toByteString()
            senderDevice = 1
            ciphertext = content { text = "pushed $n" }.toByteString()
        }
    }

    /** Serves the mailbox in pages of [pageSize]; records server-delivery acks. */
    private fun mailboxServer(pipe: LocalFramePipe, mailbox: List<ServerFrame>, pageSize: Int, acked: MutableList<Ulid>) =
        serverScope.launch {
            var offset = 0
            for (raw in pipe.server.incoming) {
                val frame = ClientFrame.parseFrom(raw)
                when {
                    frame.hasSync() -> {
                        val page = mailbox.drop(offset).take(pageSize)
                        offset += page.size
                        page.forEach { pipe.server.send(it.toByteArray()) }
                        val more = offset < mailbox.size
                        pipe.server.send(serverFrame { sync = syncCursor { streamPos = "$offset"; hasMore = more } }.toByteArray())
                    }
                    frame.hasAck() && frame.ack.kind == AckBatch.Kind.SERVER_DELIVERY ->
                        synchronized(acked) { acked += WireIds.unpackIds(frame.ack.messageIds) }
                }
                if (frame.seq != 0) pipe.server.send(serverFrame { ackSeq += frame.seq }.toByteArray())
            }
        }

    @Test
    fun shortLivedSocketDrainsStoresAndAcknowledgesEveryPage(): Unit = runBlocking {
        val pipe = LocalFramePipe()
        val acked = mutableListOf<Ulid>()
        val mailbox = (1..250).map { delivery(it) }
        mailboxServer(pipe, mailbox, pageSize = 100, acked)
        val fetcher = PendingEnvelopeFetcher({ pipe.client }, PlainCodec, engine, clock, pageSize = 100)

        val stored = withTimeout(20_000) { fetcher.fetch() }

        assertEquals(250, stored)
        assertEquals(mailbox.map { it.deliver.id }, acked.map { it.toByteString() })
        assertTrue("socket closed after the fetch", !pipe.client.isOpen)
        val chat = db.chatDao().findDirectChat(Fixtures.PEER)!!
        assertEquals(250, db.chatDao().get(chat.id)!!.unreadCount)
    }

    private class RecordingWakeLock : WakeLockHolder {
        val events = mutableListOf<String>()

        override fun acquire(timeoutMillis: Long) {
            events += "acquire:$timeoutMillis"
        }

        override fun release() {
            events += "release"
        }
    }

    @Test
    fun wakeHoldsAThreeSecondWakelockAndSkipsTheFetchWhenAttached(): Unit = runBlocking {
        val lock = RecordingWakeLock()
        var fetches = 0
        val gate = CompletableDeferred<Unit>()
        val pipe = LocalFramePipe()
        mailboxServer(pipe, emptyList(), 100, mutableListOf())
        val fetcher = PendingEnvelopeFetcher(
            {
                fetches++
                gate.await()
                pipe.client
            },
            PlainCodec,
            engine,
            clock,
        )
        var attached = false
        val handler = PushWakeHandler({ attached }, fetcher, lock, SingleAetherDispatchers(Dispatchers.Default))
        val first = handler.onWake()!!
        assertNull("concurrent wake-ups coalesce", handler.onWake())
        gate.complete(Unit)
        first.join()
        assertEquals(listOf("acquire:3000", "release"), lock.events)
        assertEquals(1, fetches)

        attached = true
        handler.onWake()!!.join()
        assertEquals(1, fetches)
    }

    @Test
    fun managerPrefersTheFirstAvailableTransportAndPublishesRotations(): Unit = runBlocking {
        class FakeProvider(override val kind: PushKind, val available: Boolean, val token: String?) : PushProvider {
            var unregistered = false

            override fun isAvailable() = available

            override suspend fun register() = token?.let { PushRegistration(kind, it) }

            override fun unregister() {
                unregistered = true
            }
        }
        val fcm = FakeProvider(PushKind.FCM, available = false, token = "fcm")
        val up = FakeProvider(PushKind.UNIFIED_PUSH, available = true, token = null)
        val published = Channel<PushRegistration?>(Channel.UNLIMITED)
        val tokens = PushTokens()
        val manager = PushManager(listOf(fcm, up), tokens) { published.send(it) }
        assertEquals(PushKind.UNIFIED_PUSH, manager.active()?.kind)
        val job = manager.start(this)
        tokens.report(PushRegistration(PushKind.UNIFIED_PUSH, "https://push.example/abc"))
        assertEquals("https://push.example/abc", withTimeout(5_000) { published.receive() }?.address)
        job.cancel()
    }

    @Test
    fun notificationsCoverNewMessagesOnly(): Unit = runBlocking {
        val notified = Channel<List<IncomingMessage>>(Channel.UNLIMITED)
        val job = NotificationDispatcher(engine) { notified.send(it) }.start(this)
        val message = fx.ulids.next()
        val reactionFrame = serverFrame {
            deliver = encryptedMessage {
                id = fx.ulids.next().toByteString()
                senderUser = Ulid.parse(Fixtures.PEER).toByteString()
                senderDevice = 1
                ciphertext = content { reaction = reaction { targetId = message.toByteString(); emoji = "x" } }.toByteString()
            }
        }
        kotlinx.coroutines.yield()
        engine.processBatch(listOf(delivery(1, message), reactionFrame)) {}
        val batch = withTimeout(5_000) { notified.receive() }
        assertEquals(listOf(message), batch.map { it.messageId })
        job.cancel()
    }

    @Test
    fun aFailedNotificationDoesNotStopLaterOnes(): Unit = runBlocking {
        val notified = Channel<List<IncomingMessage>>(Channel.UNLIMITED)
        var first = true
        val job = NotificationDispatcher(engine) { batch ->
            if (first) {
                first = false
                error("the notification channel is gone")
            }
            notified.send(batch)
        }.start(this)
        kotlinx.coroutines.yield()
        engine.processBatch(listOf(delivery(1, fx.ulids.next()))) {}
        val later = fx.ulids.next()
        engine.processBatch(listOf(delivery(2, later))) {}
        assertEquals(listOf(later), withTimeout(5_000) { notified.receive() }.map { it.messageId })
        job.cancel()
    }
}
