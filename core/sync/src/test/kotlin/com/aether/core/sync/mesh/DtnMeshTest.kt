package com.aether.core.sync.mesh

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.database.AetherDatabase
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.sync.engine.InboundSource
import com.aether.core.sync.engine.PlaintextOpener
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.outbox.OutboundEnvelopeSealer
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.outbox.SealResult
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DtnMeshTest {
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val network = FakeMeshNetwork()
    private val aliceId = Ulid.parse(Fixtures.SELF)
    private val carrierId = Ulid.parse(Fixtures.PEER)
    private val charlieId = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FDZ")
    private val databases = mutableListOf<AetherDatabase>()

    @After
    fun tearDown() {
        scope.cancel()
        databases.forEach { it.close() }
    }

    private fun credentials(user: Ulid, device: Int = 1) = object : DeviceCredentials {
        override suspend fun userId() = user
        override suspend fun deviceId() = device
        override suspend fun sign(message: ByteArray) = ByteArray(64)
    }

    private fun sealer(sender: Ulid) = OutboundEnvelopeSealer { payload ->
        SealResult.Sealed(
            payload.recipients.map { recipient ->
                encryptedMessage {
                    id = payload.envelopeId.toByteString()
                    senderUser = sender.toByteString()
                    senderDevice = 1
                    this.recipient = Ulid.parse(recipient).toByteString()
                    recipientDevice = 1
                    ciphertext = com.google.protobuf.ByteString.copyFrom(payload.content)
                }
            },
        )
    }

    private inner class DtnNode(val user: Ulid, val endpoint: String, val dtn: DtnStore = DtnStore()) {
        val db = inMemoryDatabase(clock).also { databases += it }
        val transport = network.join(endpoint)
        private val idle = object : InboundSource {
            override val deliveries = Channel<ServerFrame>()
            override val syncReplies = Channel<ServerFrame>()
            override suspend fun request(frame: ClientFrame): ServerFrame = error("unused")
        }
        val engine = SyncEngine(
            idle,
            PlaintextOpener,
            ContentApplier(db.chatDao(), db.userDao(), db.messageDao()),
            db.syncStateDao(),
            TestTransactions(db),
            { error("offline DTN mesh never acks to relay") },
            clock,
            SingleAetherDispatchers(Dispatchers.Default),
        )
        val messenger = MeshMessenger(
            transport = transport,
            sealer = sealer(user),
            engine = engine,
            credentials = credentials(user, 1),
            blobs = null,
            ids = UlidGenerator(clock),
            allowed = { it.device == 1 },
            nowMillis = clock::nowMillis,
            dtn = dtn,
        ).also { it.start(scope) }
    }

    private suspend fun eventually(what: String, condition: suspend () -> Boolean) = withTimeout(10_000) {
        while (!condition()) delay(20)
        assertTrue(what, condition())
    }

    private fun envelope(to: Ulid, text: String, id: Ulid = fx.ulids.next()) =
        OutboxPayload.Envelope(id, listOf(to.toString()), content { this.text = text }.toByteArray(), selfSync = false)

    @Test
    fun offlineMultiHopDeliversFromAliceThroughCarrierToCharlie(): Unit = runBlocking {
        val alice = DtnNode(aliceId, "alice")
        val carrier = DtnNode(carrierId, "carrier")
        val charlie = DtnNode(charlieId, "charlie")

        // Phase 1: Alice meets Carrier B offline (Charlie is out of radio range).
        network.connect("alice", "carrier")
        eventually("alice-carrier hello") {
            alice.messenger.peers.value["carrier"]?.user == carrierId &&
                carrier.messenger.peers.value["alice"]?.user == aliceId
        }

        val msg = envelope(charlieId, "سلام از آفلاین — blackout multi-hop")
        val result = alice.messenger.sendDtn(msg, maxHops = 3)
        assertTrue(result is MeshSendResult.Carried)
        eventually("carrier stored bundle") { carrier.dtn.size() == 1 }
        // Carrier B must never decrypt or store the message in its own chat DB.
        assertNull(carrier.db.messageDao().get(msg.envelopeId))

        // Phase 2: Alice walks away; later Carrier B walks near Charlie.
        network.disconnect("alice", "carrier")
        eventually("alice disconnected") { carrier.messenger.peers.value.isEmpty() }

        network.connect("carrier", "charlie")
        eventually("charlie received multi-hop message") {
            charlie.db.messageDao().get(msg.envelopeId) != null
        }
        assertEquals("سلام از آفلاین — blackout multi-hop", charlie.db.messageDao().get(msg.envelopeId)?.body)
        // Carrier never loops or re-processes already-seen bundles.
        assertNull(carrier.db.messageDao().get(msg.envelopeId))
    }

    @Test
    fun maxHopsAndDuplicateSuppressionPreventRoutingLoops(): Unit = runBlocking {
        val alice = DtnNode(aliceId, "alice")
        val carrier = DtnNode(carrierId, "carrier")
        val charlie = DtnNode(charlieId, "charlie")

        // maxHops = 1 means Alice -> Carrier is the single permitted hop; Carrier must NOT re-forward to Charlie.
        network.connect("alice", "carrier")
        eventually("alice-carrier") { carrier.messenger.peers.value["alice"]?.user == aliceId }

        val msg = envelope(charlieId, "hop-capped")
        val res = alice.messenger.sendDtn(msg, maxHops = 1)
        assertTrue(res is MeshSendResult.Carried)
        delay(200)
        assertEquals("carrier must drop bundle at hop limit", 0, carrier.dtn.size())

        network.connect("carrier", "charlie")
        eventually("carrier-charlie") { charlie.messenger.peers.value["carrier"]?.user == carrierId }
        delay(200)
        assertNull("charlie should not receive hop-capped bundle", charlie.db.messageDao().get(msg.envelopeId))
    }

    @Test
    fun carrierDrainsStoredBundlesToWanWhenConnectivityReturns(): Unit = runBlocking {
        val alice = DtnNode(aliceId, "alice")
        val carrier = DtnNode(carrierId, "carrier")

        network.connect("alice", "carrier")
        eventually("alice-carrier") { carrier.messenger.peers.value["alice"]?.user == aliceId }

        val msg = envelope(charlieId, "deliver when carrier hits bridge")
        alice.messenger.sendDtn(msg, maxHops = 4)
        eventually("carrier holds bundle") { carrier.dtn.size() == 1 }

        val uploaded = mutableListOf<DtnBundle>()
        val drained = carrier.messenger.drainDtnToWan { bundle ->
            uploaded += bundle
            true
        }
        assertEquals(1, drained)
        assertEquals(1, uploaded.size)
        assertEquals(charlieId, uploaded.single().recipientUser)
        assertEquals(0, carrier.dtn.size())
    }

    @Test
    fun platformDtnTransportExchangesFramesOverNativeSocketsWithoutPlayServices(): Unit = runBlocking {
        val server = PlatformDtnMeshTransport(context = null, bindAddress = InetAddress.getLoopbackAddress(), tcpPort = 0)
        val client = PlatformDtnMeshTransport(context = null, bindAddress = InetAddress.getLoopbackAddress(), tcpPort = 0)
        server.start()
        client.start()
        try {
            assertTrue(server.boundTcpPort > 0)
            val dtnServer = DtnStore()
            val dtnClient = DtnStore()
            val dbA = inMemoryDatabase(clock).also { databases += it }
            val dbB = inMemoryDatabase(clock).also { databases += it }
            val idle = object : InboundSource {
                override val deliveries = Channel<ServerFrame>()
                override val syncReplies = Channel<ServerFrame>()
                override suspend fun request(frame: ClientFrame): ServerFrame = error("unused")
            }
            val engineA = SyncEngine(
                idle,
                PlaintextOpener,
                ContentApplier(dbA.chatDao(), dbA.userDao(), dbA.messageDao()),
                dbA.syncStateDao(),
                TestTransactions(dbA),
                {},
                clock,
                SingleAetherDispatchers(Dispatchers.Default),
            )
            val engineB = SyncEngine(
                idle,
                PlaintextOpener,
                ContentApplier(dbB.chatDao(), dbB.userDao(), dbB.messageDao()),
                dbB.syncStateDao(),
                TestTransactions(dbB),
                {},
                clock,
                SingleAetherDispatchers(Dispatchers.Default),
            )
            val meshA = MeshMessenger(
                server,
                sealer(aliceId),
                engineA,
                credentials(aliceId),
                null,
                UlidGenerator(clock),
                { true },
                clock::nowMillis,
                dtnServer,
            ).also { it.start(scope) }
            val meshB = MeshMessenger(
                client,
                sealer(carrierId),
                engineB,
                credentials(carrierId),
                null,
                UlidGenerator(clock),
                { true },
                clock::nowMillis,
                dtnClient,
            ).also { it.start(scope) }

            val endpoint = client.connectTcpPeer("127.0.0.1", server.boundTcpPort)
            assertNotNull(endpoint)
            eventually("native TCP mesh hello") {
                meshA.peers.value.values.any { it.user == carrierId } &&
                    meshB.peers.value.values.any { it.user == aliceId }
            }

            val msg = envelope(charlieId, "no play services needed")
            assertTrue(meshA.sendDtn(msg) is MeshSendResult.Carried)
            eventually("carrier received DTN bundle over native TCP socket") { dtnClient.size() == 1 }
            assertFalse(dtnClient.isSeen(fx.ulids.next()))
            assertFalse(client.send("unknown-endpoint", byteArrayOf(1, 2, 3)))
            assertFalse(client.send(endpoint!!, ByteArray(0)))
            assertNull(client.connectBluetooth("00:11:22:33:44:55"))
        } finally {
            client.stop()
            server.stop()
        }
    }

    @Test
    fun dtnStoreEnforcesFifoByteAndCountCapsExpiryAndDeduplication(): Unit = runBlocking {
        val store = DtnStore(maxBundles = 2, maxTotalBytes = 100, maxBundleBytes = 64, maxSeenIds = 4)
        val b1 = DtnBundle(fx.ulids.next(), charlieId, 1, expiresAtMillis = 5000L, hopCount = 0, maxHops = 3, ByteArray(40) { 1 })
        val b2 = DtnBundle(fx.ulids.next(), charlieId, 1, expiresAtMillis = 5000L, hopCount = 0, maxHops = 3, ByteArray(40) { 2 })
        val b3 = DtnBundle(fx.ulids.next(), charlieId, 1, expiresAtMillis = 9000L, hopCount = 0, maxHops = 3, ByteArray(40) { 3 })

        assertTrue(store.admit(b1, nowMillis = 1000L))
        assertFalse("duplicate bundle id rejected", store.admit(b1, nowMillis = 1000L))
        assertTrue(store.admit(b2, nowMillis = 1000L))
        assertEquals(2, store.size())
        assertEquals(80, store.totalBytes())

        // Adding b3 evicts oldest (b1) due to maxBundles & maxTotalBytes
        assertTrue(store.admit(b3, nowMillis = 1000L))
        assertEquals(2, store.size())
        assertEquals(80, store.totalBytes())
        assertEquals(2, store.bundlesForPeer("peer-1", nowMillis = 1000L).size)
        store.markSentTo(b2.bundleId, "peer-1")
        assertEquals(1, store.bundlesForPeer("peer-1", nowMillis = 1000L).size)

        // Advancing past b2's expiry evicts b2 automatically
        assertEquals(1, store.bundlesForPeer("peer-2", nowMillis = 6000L).size)
        assertEquals(1, store.size())

        // Invalid shapes / expired / exhausted hops rejected
        assertFalse(store.admit(DtnBundle(fx.ulids.next(), charlieId, 1, 1000L, 0, 2, ByteArray(10)), nowMillis = 1000L))
        assertFalse(store.admit(DtnBundle(fx.ulids.next(), charlieId, 1, 9000L, 2, 2, ByteArray(10)), nowMillis = 1000L))
        assertFalse(store.admit(DtnBundle(fx.ulids.next(), charlieId, 1, 9000L, 0, 2, ByteArray(0)), nowMillis = 1000L))
        assertFalse(store.admit(DtnBundle(fx.ulids.next(), charlieId, 1, 9000L, 0, 2, ByteArray(65)), nowMillis = 1000L))

        // MeshFrame.decode rejects malformed DTN frames cleanly
        assertNull(MeshFrame.decode(byteArrayOf()))
        assertNull(MeshFrame.decode(byteArrayOf(MeshFrame.DTN_BUNDLE, 1, 2, 3)))
        assertNull(MeshFrame.decode(byteArrayOf(99, 1, 2, 3)))

        store.clear()
        assertEquals(0, store.size())
        assertEquals(0, store.totalBytes())
    }
}
