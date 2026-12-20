package com.aether.core.sync.transparency

import com.aether.core.common.id.Ulid
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.groups.GroupNetwork
import com.aether.core.sync.groups.testCompressor
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.inbound.SessionEnvelopeOpener
import com.aether.core.sync.outbox.EnvelopeBurst
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.outbox.SealResult
import com.aether.core.sync.outbox.SessionEnvelopeSealer
import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** `Content.kt_head` end to end: the sealer attaches a due head, the opener hands it on and the message is unchanged. */
@RunWith(RobolectricTestRunner::class)
class KtHeadGossipDeliveryTest {
    private val network = GroupNetwork()
    private val alice = network.device("alice")
    private val alice2 = network.device("alice", userId = alice.userId, deviceId = 2)
    private val bob = network.device("bob")
    private val head = ByteArray(124) { it.toByte() }

    private class Gossip(var due: Boolean = true, val head: ByteArray = ByteArray(0)) : KtHeadGossip {
        val asked = mutableListOf<List<String>>()
        val got = mutableListOf<Pair<String, ByteArray>>()

        override suspend fun headFor(peers: Collection<String>): ByteArray? {
            asked += peers.toList()
            return head.takeIf { due }.also { due = false }
        }

        override fun received(user: String, head: ByteArray) {
            got += user to head
        }
    }

    private fun payload(content: ByteArray, recipients: List<String> = listOf(bob.userId)) = OutboxPayload.Envelope(
        envelopeId = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAV"),
        recipients = recipients,
        content = content,
    )

    private fun text(t: String) = Content.newBuilder().setText(t).setSentAt(SENT_AT).build().toByteArray()

    private fun relayed(e: EncryptedMessage) = e.toBuilder()
        .setSenderUser(ByteString.copyFrom(Ulid.parse(alice.userId).toBytes()))
        .setSenderDevice(1)
        .build()

    @Test
    fun `a due head rides on one message to the peer and reaches the receiver's monitor`() = runBlocking {
        network.connectAll()
        val sent = Gossip(head = head)
        val sealer = SessionEnvelopeSealer(alice.sessions, alice.db.deviceDao(), alice.credentials, testCompressor, ktGossip = sent)
        val received = Gossip()
        val opener = SessionEnvelopeOpener(bob.sessions, testCompressor, ktGossip = received)
        val bobUser = Ulid.parse(bob.userId).toBytes().toList()

        val first = (sealer.seal(payload(text("hello"))) as SealResult.Sealed).envelopes
        assertEquals("the own device is not a gossip peer", listOf(listOf(bob.userId)), sent.asked)
        val opened = opener.open(relayed(first.single { it.recipient.toByteArray().toList() == bobUser })) as Opened.Decrypted
        assertEquals("hello", opened.content.text)
        assertEquals(SENT_AT, opened.content.sentAt)
        assertArrayEquals(head, opened.content.ktHead.toByteArray())
        assertEquals(listOf(alice.userId), received.got.map { it.first })
        assertArrayEquals(head, received.got.single().second)

        val second = (sealer.seal(payload(text("again"))) as SealResult.Sealed).envelopes
        val plain = opener.open(relayed(second.single { it.recipient.toByteArray().toList() == bobUser })) as Opened.Decrypted
        assertTrue(plain.content.ktHead.isEmpty)
        assertEquals(1, received.got.size)
    }

    @Test
    fun `bursts and messages only to the own devices carry no head`() = runBlocking {
        network.connectAll()
        val sent = Gossip(head = head)
        val sealer = SessionEnvelopeSealer(alice.sessions, alice.db.deviceDao(), alice.credentials, testCompressor, ktGossip = sent)
        val ids = listOf(Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAA"), Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAB"))
        val burst = EnvelopeBurst.encode(ids.map { EnvelopeBurst.Item(it, text("x")) })
        assertEquals("bob and the own second device", 2, (sealer.seal(payload(burst)) as SealResult.Sealed).envelopes.size)
        val toSelf = (sealer.seal(payload(text("note to self"), recipients = emptyList())) as SealResult.Sealed).envelopes
        assertEquals(listOf(alice2.address.deviceId), toSelf.map { it.recipientDevice })
        assertEquals(emptyList<List<String>>(), sent.asked)
    }

    private companion object {
        const val SENT_AT = 1_700_000_000_000L
    }
}
