package com.aether.core.sync.engine

import android.database.sqlite.SQLiteDiskIOException
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.serverFrame
import com.aether.core.proto.wire.serverReceipt
import com.aether.core.proto.wire.syncCursor
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.inbound.InboundApplier
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.PassThroughSealer
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReattachCoordinatorTest {
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val db = inMemoryDatabase(clock)
    private val dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined)
    private var online = false
    private val sent = mutableListOf<ClientFrame>()
    private val syncRequests = mutableListOf<ClientFrame>()

    @Volatile private var failingCatchUps = 0

    private val outbox = OutboxProcessor(
        TestTransactions(db), db.outboxDao(), db.messageDao(), HybridLogicalClock(clock), PassThroughSealer(),
        { _, frame ->
            if (!online) throw java.io.IOException("offline")
            sent += frame
            serverFrame { receipt = serverReceipt { messageId = frame.send.id } }
        },
        clock, dispatchers,
    )

    private val source = object : InboundSource {
        override val deliveries = Channel<ServerFrame>(Channel.UNLIMITED)
        override val syncReplies = Channel<ServerFrame>(Channel.UNLIMITED)

        override suspend fun request(frame: ClientFrame): ServerFrame {
            if (failingCatchUps > 0) {
                failingCatchUps--
                throw SQLiteDiskIOException("disk I/O error")
            }
            syncRequests += frame
            syncReplies.send(serverFrame { sync = syncCursor { streamPos = "${syncRequests.size}" } })
            return serverFrame { }
        }
    }

    private val engine = SyncEngine(
        source,
        { error("no deliveries") },
        InboundApplier { _, _ -> false },
        db.syncStateDao(),
        TestTransactions(db),
        {},
        clock,
        dispatchers,
    )

    @After
    fun tearDown() = db.close()

    @Test
    fun everyAttachExpeditesTheOutboxAndCatchesUp(): Unit = runBlocking {
        val sessions = MutableStateFlow<Any?>(null)
        val chat = fx.seedChat(db)
        outbox.enqueueMessage(fx.outgoing(chat.id, "queued offline"), listOf(Fixtures.PEER), byteArrayOf(1))
        outbox.drain()
        assertEquals(1, db.outboxDao().observePendingCount().first())

        val jobs = listOf(engine.start(this), ReattachCoordinator(sessions.filterNotNull(), outbox, engine).start(this), outbox.start(this))
        online = true
        sessions.value = Any()
        // Polls with one-shot queries: Room's invalidation-driven re-emission needs the (paused) Robolectric looper.
        withTimeout(5_000) { while (db.outboxDao().observeForChat(chat.id).first().isNotEmpty()) delay(10) }
        assertEquals(1, sent.size)
        withTimeout(5_000) { while (syncRequests.size < 1) delay(10) }

        // A fast reconnect: the gap (null) is conflated away, the new session object still counts.
        sessions.value = null
        sessions.value = Any()
        withTimeout(5_000) { while (syncRequests.size < 2) delay(10) }
        assertEquals(listOf("", "1"), syncRequests.map { it.sync.streamPos })
        assertEquals(1, sent.size)
        jobs.forEach { it.cancel() }
    }

    @Test
    fun aCatchUpThatFailsOnStorageDoesNotStopLaterAttaches(): Unit = runBlocking {
        val sessions = MutableStateFlow<Any?>(null)
        failingCatchUps = 1
        val jobs = listOf(engine.start(this), ReattachCoordinator(sessions.filterNotNull(), outbox, engine).start(this))
        sessions.value = Any()
        withTimeout(5_000) { while (failingCatchUps > 0) delay(10) }

        sessions.value = Any()
        withTimeout(5_000) { while (syncRequests.isEmpty()) delay(10) }
        assertEquals(1, syncRequests.size)
        jobs.forEach { it.cancel() }
    }
}
