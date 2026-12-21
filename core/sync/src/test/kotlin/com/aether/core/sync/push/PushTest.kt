package com.aether.core.sync.push

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.proto.wire.reaction
import com.aether.core.proto.wire.serverFrame
import com.aether.core.proto.wire.serverReceipt
import com.aether.core.proto.wire.syncCursor
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.engine.BackgroundCatchUp
import com.aether.core.sync.engine.InboundSource
import com.aether.core.sync.engine.PlaintextOpener
import com.aether.core.sync.engine.RelayLink
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.PassThroughSealer
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import com.google.protobuf.ByteString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
        {},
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

    private class RecordingWakeLock : WakeLockHolder {
        val events = mutableListOf<String>()

        override fun acquire(timeoutMillis: Long) {
            events += "acquire:$timeoutMillis"
        }

        override fun release() {
            events += "release"
        }
    }

    /** A relay whose mailbox is [mailbox]; it is empty once caught up. */
    private inner class FakeRelay(val mailbox: List<ServerFrame> = emptyList()) : RelayLink, InboundSource {
        val events = mutableListOf<String>()
        val up = CompletableDeferred<Unit>()
        val acked = mutableListOf<ByteString>()
        override val deliveries = Channel<ServerFrame>(Channel.UNLIMITED)
        override val syncReplies = Channel<ServerFrame>(Channel.UNLIMITED)
        val sync = SyncEngine(
            this, PlaintextOpener, ContentApplier(db.chatDao(), db.userDao(), db.messageDao()), db.syncStateDao(), TestTransactions(db),
            { synchronized(acked) { acked += it } }, clock, dispatchers,
        )
        val outbox = OutboxProcessor(
            TestTransactions(db), db.outboxDao(), db.messageDao(), HybridLogicalClock(clock), PassThroughSealer(),
            { _, frame ->
                events += "sent"
                serverFrame { receipt = serverReceipt { messageId = frame.send.id } }
            },
            clock, dispatchers,
        )
        var registered = true
        val catchUp = BackgroundCatchUp(this, sync, outbox, { registered }, quietMillis = 50)

        override suspend fun revive() {
            events += "revive"
        }

        override suspend fun awaitUp() = up.await()

        override suspend fun request(frame: ClientFrame): ServerFrame {
            events += "sync"
            mailbox.forEach { deliveries.send(it) }
            syncReplies.send(serverFrame { sync = syncCursor { streamPos = "1" } })
            return serverFrame {}
        }
    }

    @Test
    fun aPushChecksTheConnectionAndKeepsThePhoneAwakeUntilEverythingIsStored(): Unit = runBlocking {
        val lock = RecordingWakeLock()
        val relay = FakeRelay((1..250).map { delivery(it) })
        relay.sync.start(serverScope)
        val handler = PushWakeHandler(relay.catchUp, lock, SingleAetherDispatchers(Dispatchers.Default))

        val first = handler.onWake()
        assertSame("a second push joins the first", first, handler.onWake())
        assertEquals(listOf("acquire:18000"), lock.events)
        relay.up.complete(Unit)
        withTimeout(20_000) { first.join() }

        assertEquals(listOf("revive", "sync"), relay.events)
        assertEquals(listOf("acquire:18000", "release"), lock.events)
        assertEquals(250, db.chatDao().get(db.chatDao().findDirectChat(Fixtures.PEER)!!.id)!!.unreadCount)
        assertEquals(250, relay.acked.size)
    }

    @Test
    fun catchingUpAlsoSendsWhatWasWaiting(): Unit = runBlocking {
        val relay = FakeRelay()
        relay.sync.start(serverScope)
        relay.up.complete(Unit)
        val chat = fx.seedChat(db)
        relay.outbox.enqueueMessage(fx.outgoing(chat.id, "written on a train"), listOf(Fixtures.PEER), byteArrayOf(1))
        assertTrue(withTimeout(20_000) { relay.catchUp.run(10_000) })
        assertEquals(listOf("revive", "sync", "sent"), relay.events)
    }

    @Test
    fun catchingUpGivesUpInTimeAndDoesNothingWithoutAnAccount(): Unit = runBlocking {
        val offline = FakeRelay()
        assertFalse(offline.catchUp.run(200))
        assertFalse(offline.catchUp.awaitLink(50))
        val signedOut = FakeRelay().apply { registered = false }
        assertTrue(signedOut.catchUp.run(200))
        assertEquals(emptyList<String>(), signedOut.events)
    }

    @Test
    fun aProviderThatFailsToRegisterDoesNotEndTheManager(): Unit = runBlocking {
        val broken = object : PushProvider {
            override val kind = PushKind.FCM

            override fun isAvailable() = true

            override suspend fun register(): PushRegistration? = error("FIS_AUTH_ERROR")

            override fun unregister() = Unit
        }
        val published = Channel<PushRegistration?>(Channel.UNLIMITED)
        val tokens = PushTokens()
        val job = PushManager(listOf(broken), tokens) { published.send(it) }.start(this)
        kotlinx.coroutines.yield()
        tokens.report(PushRegistration(PushKind.FCM, "later"))
        assertEquals("later", withTimeout(5_000) { published.receive() }?.address)
        job.cancel()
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
