package com.aether.core.sync.sealed

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.crypto.sealed.SenderCertificate
import com.aether.core.crypto.sealed.ServerCertificate
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.sync.engine.InboundSource
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.groups.Device
import com.aether.core.sync.groups.GroupNetwork
import com.aether.core.sync.groups.testCompressor
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.inbound.SessionEnvelopeOpener
import com.aether.core.sync.mesh.FakeMeshNetwork
import com.aether.core.sync.mesh.MeshMessenger
import com.aether.core.sync.mesh.MeshSendResult
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.outbox.SealResult
import com.aether.core.sync.outbox.SessionEnvelopeSealer
import com.aether.core.sync.testing.TestTransactions
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SealedSenderDeliveryTest {
    private val network = GroupNetwork()
    private val clock = network.clock
    private val alice = network.device("alice")
    private val alice2 = network.device("alice", userId = alice.userId, deviceId = 2)
    private val bob = network.device("bob")

    private val root = Ed25519.generateKeyPair()
    private val serverKey = Ed25519.generateKeyPair()
    private val serverCert = ServerCertificate.issue(root.privateKey, 1, serverKey.publicKey)

    /** The gateway as seen by one device; [issue] can be swapped to misbehave. */
    private inner class Gateway(val device: Device) : SenderCertificateSource {
        var calls = 0
        var trustRoot: ByteArray = root.publicKey
        var issue: suspend () -> IssuedSenderCertificate? = {
            val expires = clock.nowMillis() + DAY
            val cert = SenderCertificate.issue(
                serverKey.privateKey,
                serverCert,
                device.userId,
                device.address.deviceId,
                device.identity.getIdentityKeyPair().publicKey,
                expires,
            )
            IssuedSenderCertificate(cert.serialize(), trustRoot, expires)
        }

        override suspend fun fetch(): IssuedSenderCertificate? {
            calls++
            return issue()
        }
    }

    private inner class Endpoint(val device: Device) {
        val gateway = Gateway(device)
        val certificates = SenderCertificates(gateway, InMemorySecureBlobStore(), device.identity, device.credentials, clock)
        val envelopes = SealedSenderEnvelopes(certificates, device.identity, device.sessions, clock)
        val sealer = SessionEnvelopeSealer(device.sessions, device.db.deviceDao(), device.credentials, testCompressor, envelopes)
        val opener = SessionEnvelopeOpener(device.sessions, testCompressor, envelopes)
    }

    @Test
    fun `restart reuses only a fresh certificate bound to this device`() = runBlocking {
        val blobs = InMemorySecureBlobStore()
        val gateway = Gateway(alice)
        fun restart(device: Device) = SenderCertificates(gateway, blobs, device.identity, device.credentials, clock)
        assertNotNull(restart(alice).current())
        gateway.issue = { null }
        assertNotNull(restart(alice).current())
        assertEquals(1, gateway.calls)
        assertNull(restart(alice2).current())
        assertNull(restart(bob).current())
        assertEquals(3, gateway.calls)
        clock.advanceBy(DAY - SenderCertificates.RENEW_BEFORE_MS)
        assertNull(restart(alice).current())
        clock.advanceBy(SenderCertificates.RENEW_BEFORE_MS + 1)
        assertNull(restart(alice).current())
        assertEquals(5, gateway.calls)
    }

    @Test
    fun `stored certificate cannot establish or replace the pin`() = runBlocking {
        val blobs = InMemorySecureBlobStore()
        val gateway = Gateway(alice)
        fun restart() = SenderCertificates(gateway, blobs, alice.identity, alice.credentials, clock)
        assertNotNull(restart().current())
        gateway.issue = { null }
        blobs.delete("sealed_sender_trust_root")
        assertNull(restart().current())
        blobs.write("sealed_sender_trust_root", Ed25519.generateKeyPair().publicKey)
        assertNull(restart().current())
        assertEquals(3, gateway.calls)
    }

    private fun mesh(endpoint: Endpoint, radio: FakeMeshNetwork, allowed: () -> Boolean): MeshMessenger {
        val device = endpoint.device
        val db = device.db
        val source = object : InboundSource {
            override val deliveries = Channel<ServerFrame>()
            override val syncReplies = Channel<ServerFrame>()

            override suspend fun request(frame: ClientFrame): ServerFrame = error("offline")
        }
        val engine = SyncEngine(
            source,
            endpoint.opener,
            ContentApplier(db.chatDao(), db.userDao(), db.messageDao()),
            db.syncStateDao(),
            TestTransactions(db),
            { error("no relay ack on mesh") },
            clock,
            SingleAetherDispatchers(Dispatchers.Default),
        )
        return MeshMessenger(
            radio.join(device.userId),
            endpoint.sealer,
            engine,
            device.credentials,
            null,
            UlidGenerator(clock),
            allowed = { allowed() && it.device == 1 },
            nowMillis = clock::nowMillis,
        )
    }

    @Test
    fun `sealed envelopes cross a confirmed software bearer until revoked`() = exerciseMesh(true)

    @Test
    fun `identified pairwise envelopes use the confirmed peer session`() = exerciseMesh(false)

    private fun exerciseMesh(useCertificate: Boolean) = runBlocking {
        network.connectAll()
        val radio = FakeMeshNetwork()
        val source = Endpoint(alice)
        val destination = Endpoint(bob)
        if (!useCertificate) source.gateway.issue = { null }
        assertEquals(useCertificate, source.certificates.current() != null)
        assertNotNull(destination.certificates.current())
        var trusted = true
        val a = mesh(source, radio) { trusted }
        val b = mesh(destination, radio) { trusted }
        val jobs = listOf(a.start(this, bob.userId), b.start(this, alice.userId))
        try {
            radio.connect(alice.userId, bob.userId)
            withTimeout(10_000) {
                while (a.peers.value.isEmpty() || b.peers.value.isEmpty()) delay(20)
            }
            val payload = OutboxPayload.Envelope(
                envelopeId = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAV"),
                recipients = listOf(bob.userId),
                content = Content.newBuilder().setText("سلام Mina").setSentAt(clock.nowMillis()).build().toByteArray(),
                selfSync = false,
            )
            assertTrue(a.send(payload) is MeshSendResult.Queued)
            withTimeout(10_000) {
                while (bob.db.messageDao().get(payload.envelopeId) == null) delay(20)
            }
            assertEquals("سلام Mina", bob.db.messageDao().get(payload.envelopeId)?.body)
            trusted = false
            assertEquals(MeshSendResult.NoReachablePeer, a.send(payload))
            assertEquals(1, source.gateway.calls)
            assertEquals(1, destination.gateway.calls)
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private fun message(text: String) = OutboxPayload.Envelope(
        envelopeId = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAV"),
        recipients = listOf(bob.userId),
        content = Content.newBuilder().setSentAt(text.length.toLong()).build().toByteArray(),
    )

    private suspend fun seal(from: Endpoint, text: String = "hello"): List<EncryptedMessage> =
        (from.sealer.seal(message(text)) as SealResult.Sealed).envelopes

    /** What the relay does with an accepted envelope: strip the sender of sealed ones, stamp the acceptance time. */
    private fun relay(e: EncryptedMessage, from: Device): EncryptedMessage = e.toBuilder().apply {
        if (type == EncryptedMessage.Type.UNIDENTIFIED_SENDER) {
            clearSenderUser()
            clearSenderDevice()
        } else {
            senderUser = com.google.protobuf.ByteString.copyFrom(Ulid.parse(from.userId).toBytes())
            senderDevice = from.address.deviceId
        }
        serverTs = clock.nowMillis()
    }.build()

    @Test
    fun `messages to other accounts are sealed and open with the certified sender`() = runBlocking {
        network.connectAll()
        val a = Endpoint(alice)
        val b = Endpoint(bob)
        val out = seal(a)
        val bobUser = Ulid.parse(bob.userId).toBytes().toList()
        val toBob = out.single { it.recipient.toByteArray().toList() == bobUser }
        assertEquals(EncryptedMessage.Type.UNIDENTIFIED_SENDER, toBob.type)
        val toSelf = out.single { it.recipientDevice == 2 }
        assertTrue("copies to the sender's own devices stay identified", toSelf.type != EncryptedMessage.Type.UNIDENTIFIED_SENDER)

        val opened = b.opener.open(relay(toBob, alice))
        assertTrue("$opened", opened is Opened.Decrypted)
        opened as Opened.Decrypted
        assertEquals(alice.userId, opened.senderUser)
        assertEquals(1, opened.senderDevice)
        assertEquals(5L, opened.content.sentAt)
        assertEquals("the receiver pinned the trust root on first use", 1, b.gateway.calls)
        // Further messages reuse the cached certificate.
        seal(a, "again")
        assertEquals(1, a.gateway.calls)
    }

    @Test
    fun `a mailbox older than the certificate still opens at its acceptance time`() = runBlocking {
        network.connectAll()
        val a = Endpoint(alice)
        val b = Endpoint(bob)
        val queued = relay(seal(a).single { it.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER }, alice)
        b.certificates.trustRoot()
        clock.advanceBy(3 * DAY)
        assertTrue(b.opener.open(queued) is Opened.Decrypted)

        val again = relay(seal(a).single { it.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER }, alice)
        val expired = again.toBuilder().setServerTs(clock.nowMillis() + 2 * DAY).build()
        val failed = b.opener.open(expired)
        assertTrue("$failed", failed is Opened.Failed && failed.reason.startsWith("UNSEAL_"))
    }

    @Test
    fun `without a usable certificate messages go out identified`() = runBlocking {
        network.connectAll()
        val off = Endpoint(alice).apply { gateway.issue = { null } }
        assertTrue(seal(off).none { it.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER })

        val down = Endpoint(alice).apply { gateway.issue = { throw IOException("offline") } }
        assertTrue(seal(down).none { it.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER })
        seal(down)
        assertEquals("failures back off instead of hammering the gateway", 1, down.gateway.calls)
        clock.advanceBy(SenderCertificates.RETRY_MS + 1)
        down.gateway.issue = Gateway(alice).issue
        assertTrue(seal(down).any { it.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER })
    }

    @Test
    fun `a substituted trust root or a certificate for another device is never used`() = runBlocking {
        network.connectAll()
        val a = Endpoint(alice)
        assertNotNull(a.certificates.current())
        clock.advanceBy(DAY)
        a.gateway.trustRoot = Ed25519.generateKeyPair().publicKey
        assertNull("pinned root differs", a.certificates.current())
        assertTrue(seal(a).none { it.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER })

        val c = Endpoint(alice).apply { gateway.issue = Gateway(alice2).issue }
        assertNull("certificate names device 2", c.certificates.current())
        assertFalse(seal(c).any { it.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER })
    }

    @Test
    fun `a sealed envelope forged by another certificate holder is rejected`() = runBlocking {
        network.connectAll()
        val b = Endpoint(bob)
        val a = Endpoint(alice)
        // A validly signed certificate claiming alice's device 1 but binding another identity: the inner message comes
        // from that other identity's session, which bob's session with alice:1 does not accept.
        val impostor = Endpoint(alice2)
        a.certificates.current()
        val forged = SenderCertificate.issue(
            serverKey.privateKey,
            serverCert,
            alice.userId,
            1,
            alice2.identity.getIdentityKeyPair().publicKey,
            clock.nowMillis() + DAY,
        )
        val inner = alice2.sessions.encrypt(bob.address, "x".toByteArray())
        val sealed = impostor.envelopes.seal(bob.address, forged, inner)!!
        val envelope = EncryptedMessage.newBuilder().setType(EncryptedMessage.Type.UNIDENTIFIED_SENDER)
            .setCiphertext(com.google.protobuf.ByteString.copyFrom(sealed)).setServerTs(clock.nowMillis()).build()
        assertTrue(b.opener.open(envelope) is Opened.Failed)
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
