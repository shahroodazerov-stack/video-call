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
import com.aether.core.proto.wire.serverFrame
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
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** In-memory radio: transports deliver each other's payloads once [connect]ed. */
class FakeMeshNetwork {
    private val nodes = HashMap<String, FakeMeshTransport>()
    private val links = HashSet<Pair<String, String>>()

    fun join(id: String) = FakeMeshTransport(id, this).also { nodes[id] = it }

    fun connect(a: String, b: String) {
        links += a to b
        links += b to a
        nodes.getValue(a).inbox.trySend(MeshEvent.Connected(b))
        nodes.getValue(b).inbox.trySend(MeshEvent.Connected(a))
    }

    fun disconnect(a: String, b: String) {
        links -= a to b
        links -= b to a
        nodes.getValue(a).inbox.trySend(MeshEvent.Disconnected(b))
        nodes.getValue(b).inbox.trySend(MeshEvent.Disconnected(a))
    }

    internal fun deliver(from: String, to: String, bytes: ByteArray): Boolean {
        if (from to to !in links) return false
        return nodes.getValue(to).inbox.trySend(MeshEvent.Received(from, bytes.copyOf())).isSuccess
    }
}

class FakeMeshTransport(val id: String, private val network: FakeMeshNetwork) : MeshTransport {
    internal val inbox = Channel<MeshEvent>(Channel.UNLIMITED)
    val sentFrames = mutableListOf<ByteArray>()
    override val events = inbox.receiveAsFlow()

    override suspend fun start() = Unit

    override suspend fun stop() = Unit

    override suspend fun send(endpointId: String, bytes: ByteArray): Boolean {
        require(bytes.size <= MeshTransport.MAX_PAYLOAD)
        sentFrames += bytes
        return network.deliver(id, endpointId, bytes)
    }
}

@RunWith(RobolectricTestRunner::class)
class MeshMessengerTest {
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val network = FakeMeshNetwork()
    private val self = Ulid.parse(Fixtures.SELF)
    private val peer = Ulid.parse(Fixtures.PEER)
    private val databases = mutableListOf<AetherDatabase>()
    private val receivedBlobs = mutableListOf<Pair<ByteArray, ByteArray>>()

    @Volatile private var blobStoreFailures = 0

    @After
    fun tearDown() {
        scope.cancel()
        databases.forEach { it.close() }
    }

    private fun credentials(user: Ulid, device: Int) = object : DeviceCredentials {
        override suspend fun userId() = user

        override suspend fun deviceId() = device

        override suspend fun sign(message: ByteArray) = ByteArray(64)
    }

    /** Test sealer: the "ciphertext" is the plaintext content, one envelope per recipient's device 1. */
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

    private inner class Device(val user: Ulid, val endpoint: String) {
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
            { error("mesh never acknowledges to the server") },
            clock,
            SingleAetherDispatchers(Dispatchers.Default),
        )
        val messenger = MeshMessenger(
            transport,
            sealer(user),
            engine,
            credentials(user, 1),
            { id, bytes ->
                if (blobStoreFailures > 0) {
                    blobStoreFailures--
                    throw IOException("no space left on device")
                }
                synchronized(receivedBlobs) { receivedBlobs += id to bytes }
            },
            UlidGenerator(clock),
            allowed = { it.device == 1 },
            nowMillis = clock::nowMillis,
        ).also { it.start(scope) }
    }

    private suspend fun eventually(what: String, condition: suspend () -> Boolean) = withTimeout(10_000) {
        while (!condition()) delay(20)
        assertTrue(what, condition())
    }

    private fun envelope(to: Ulid, text: String, id: Ulid = fx.ulids.next()) =
        OutboxPayload.Envelope(id, listOf(to.toString()), content { this.text = text }.toByteArray(), selfSync = false)

    @Test
    fun reconnectDoesNotResetDeviceAllowance() {
        val quota = MeshQuota()
        val device = MeshPeer("a", peer, 1)
        repeat(MeshQuota.MAX_FRAMES) { assertTrue(quota.admit(device, 1, 0)) }
        assertFalse(quota.admit(device.copy(endpointId = "b"), 1, MeshQuota.WINDOW_MS - 1))
        assertTrue(quota.admit(device.copy(device = 2), 1, 0))
        assertTrue(quota.admit(device, 1, MeshQuota.WINDOW_MS))
        quota.clear()
        repeat(MeshQuota.MAX_BYTES / MeshTransport.MAX_PAYLOAD) {
            assertTrue(quota.admit(device, MeshTransport.MAX_PAYLOAD, 0))
        }
        assertFalse(quota.admit(device, MeshTransport.MAX_PAYLOAD, 0))
    }

    @Test
    fun textCrossesTheMeshAndDuplicatesAreIgnored(): Unit = runBlocking {
        val alice = Device(peer, "a")
        val bob = Device(self, "b")
        assertEquals(MeshSendResult.NoReachablePeer, alice.messenger.send(envelope(self, "too early")))
        network.connect("a", "b")
        eventually("hello exchanged") { alice.messenger.peers.value["b"]?.user == self && bob.messenger.peers.value["a"]?.user == peer }

        val message = envelope(self, "hello over bluetooth")
        val result = alice.messenger.send(message)
        assertEquals(listOf("b"), (result as MeshSendResult.Queued).peers.map { it.endpointId })
        eventually("stored on bob") { bob.db.messageDao().get(message.envelopeId) != null }
        assertEquals("hello over bluetooth", bob.db.messageDao().get(message.envelopeId)!!.body)

        alice.messenger.send(message)
        delay(200)
        val chat = bob.db.chatDao().findDirectChat(Fixtures.PEER)!!
        assertEquals("duplicate delivery ignored", 1, bob.db.chatDao().get(chat.id)!!.unreadCount)

        network.disconnect("a", "b")
        eventually("peer forgotten") { alice.messenger.peers.value.isEmpty() }

        // The later relay delivery must be acknowledged even when the local copy is already visible.
        val replay = (sealer(peer).seal(message) as SealResult.Sealed).envelopes.single()
        var acknowledged = false
        bob.engine.processBatch(listOf(serverFrame { deliver = replay })) { ids ->
            acknowledged = ids == listOf(message.envelopeId.toByteString())
        }
        assertTrue(acknowledged)
        assertEquals(1, bob.db.chatDao().get(chat.id)!!.unreadCount)
        assertEquals("hello over bluetooth", bob.db.messageDao().get(message.envelopeId)!!.body)
    }

    @Test
    fun voiceNoteBlobIsChunkedReassembledAndBounded(): Unit = runBlocking {
        val alice = Device(peer, "a")
        val bob = Device(self, "b")
        network.connect("a", "b")
        eventually("connected") { alice.messenger.peers.value.isNotEmpty() && bob.messenger.peers.value.isNotEmpty() }
        val blob = ByteArray(100_000) { (it * 31).toByte() }
        val mediaId = ByteArray(16) { 7 }
        val message = envelope(self, "voice note")

        assertTrue(alice.messenger.send(message, MeshBlob(mediaId, blob)) is MeshSendResult.Queued)
        eventually("blob reassembled") { synchronized(receivedBlobs) { receivedBlobs.isNotEmpty() } }
        assertArrayEquals(mediaId, receivedBlobs.single().first)
        assertArrayEquals(blob, receivedBlobs.single().second)
        assertTrue("blob was chunked", alice.transport.sentFrames.count { it[0] == MeshFrame.BLOB_CHUNK } >= 4)
        eventually("message stored") { bob.db.messageDao().get(message.envelopeId) != null }

        val tooBig = MeshBlob(mediaId, ByteArray(MeshMessenger.MAX_BLOB_BYTES + 1))
        assertEquals(MeshSendResult.TooLarge, alice.messenger.send(envelope(self, "x"), tooBig))
    }

    @Test
    fun aVoiceNoteThatCannotBeStoredDoesNotStopLaterMessages(): Unit = runBlocking {
        val alice = Device(peer, "a")
        val bob = Device(self, "b")
        network.connect("a", "b")
        eventually("connected") { alice.messenger.peers.value.isNotEmpty() && bob.messenger.peers.value.isNotEmpty() }
        blobStoreFailures = 1

        val voice = envelope(self, "voice note")
        assertTrue(alice.messenger.send(voice, MeshBlob(ByteArray(16) { 3 }, ByteArray(2_000) { 1 })) is MeshSendResult.Queued)
        val later = envelope(self, "still listening")
        assertTrue(alice.messenger.send(later) is MeshSendResult.Queued)

        eventually("later message stored") { bob.db.messageDao().get(later.envelopeId) != null }
        assertEquals(0, blobStoreFailures)
    }

    @Test
    fun envelopesWhoseSenderContradictsTheHelloAreDropped(): Unit = runBlocking {
        val mallory = Device(Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZZ"), "m")
        val bob = Device(self, "b")
        network.connect("m", "b")
        eventually("connected") { bob.messenger.peers.value["m"] != null }
        val forged = encryptedMessage {
            id = fx.ulids.next().toByteString()
            senderUser = peer.toByteString()
            senderDevice = 1
            recipient = self.toByteString()
            recipientDevice = 1
            ciphertext = content { text = "pretending to be the peer" }.toByteString()
        }
        mallory.transport.send("b", MeshFrame.encode(MeshFrame.Envelope(forged.toByteArray())))
        mallory.transport.send("b", byteArrayOf(9, 9, 9))
        delay(300)
        assertNull(bob.db.messageDao().get(Ulid.fromBytes(forged.id.toByteArray())))
    }

    @Test
    fun framesRoundTripAndRejectGarbage() {
        val hello = MeshFrame.Hello(self, 3)
        assertEquals(hello, MeshFrame.decode(MeshFrame.encode(hello)))
        val chunk = MeshFrame.BlobChunk(self, 1, 2, byteArrayOf(1, 2), byteArrayOf(5, 6, 7))
        val decoded = MeshFrame.decode(MeshFrame.encode(chunk)) as MeshFrame.BlobChunk
        assertEquals(1, decoded.index)
        assertArrayEquals(byteArrayOf(5, 6, 7), decoded.data)
        assertNull(MeshFrame.decode(byteArrayOf()))
        assertNull(MeshFrame.decode(byteArrayOf(MeshFrame.HELLO, 1, 2)))
        assertNull(MeshFrame.decode(MeshFrame.encode(MeshFrame.BlobChunk(self, 2, 2, byteArrayOf(1), byteArrayOf()))))
    }
}
