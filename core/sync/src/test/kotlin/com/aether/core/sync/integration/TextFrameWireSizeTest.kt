package com.aether.core.sync.integration

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.SystemClock
import com.aether.core.crypto.identity.LocalKeyBootstrapper
import com.aether.core.crypto.identity.PersistentIdentityStore
import com.aether.core.crypto.identity.PersistentPreKeyStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.pqxdh.PreKeyBundleFactory
import com.aether.core.crypto.session.PersistentSessionStore
import com.aether.core.crypto.session.SessionManager
import com.aether.core.network.codec.FrameHeader
import com.aether.core.network.codec.WireFrameCodec
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.network.codec.ZstdDictionarySource
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.clientFrame
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.sync.outbox.EnvelopeBurst
import com.aether.core.sync.testing.Fixtures
import com.google.protobuf.ByteString
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Measures the relay frame of one 100-character text message exactly as `SessionEnvelopeSealer` produces it on an
 * established 1:1 session: `Content` → chat_v1 dictionary codec → Double Ratchet (header encryption) →
 * `EncryptedMessage` → `ClientFrame` → `WireFrameCodec`, both for an isolated message and for the offline burst that
 * `OutboxProcessor` seals as one envelope. Prints the byte breakdown that LOW_BANDWIDTH_BENCHMARKS.md quotes. An isolated
 * frame does not meet the 140-byte target (the compact ratchet format still adds 60 bytes and the relay frame 48, see gap
 * G8), so that test
 * pins the measured upper bound; the burst test asserts the 140-byte budget per message.
 */
@RunWith(RobolectricTestRunner::class)
class TextFrameWireSizeTest {
    private val clock = SystemClock()
    private val dictionary = File("../network/src/main/assets/zdict/chat_v1.zdict").readBytes()
    private val compressor = ZstdDictionaryCompressor(ZstdDictionarySource { v -> dictionary.takeIf { v == FrameHeader.DICT_CHAT_V1 } })
    private val codec = WireFrameCodec(compressor)

    @After
    fun tearDown() = compressor.close()

    private class Keys(user: String, clock: SystemClock) {
        private val blobs = InMemorySecureBlobStore()
        private val identity = PersistentIdentityStore(blobs, clock)
        private val preKeys = PersistentPreKeyStore(blobs)
        private val bootstrapper = LocalKeyBootstrapper(identity, preKeys, clock)
        val sessions = SessionManager(identity, preKeys, PersistentSessionStore(blobs), clock)
        val address = ProtocolAddress(user, 1)

        suspend fun bootstrap() = bootstrapper.bootstrap(5)

        suspend fun bundle() = PreKeyBundleFactory(identity, preKeys).create(1, emptySet())
    }

    private class Measurement(val content: Int, val plaintext: Int, val ciphertext: Int, val frame: Int)

    /** Alice and Bob with an established session (PQXDH done, one reply received): sends are plain ratchet messages. */
    private suspend fun conversation(): Keys {
        val alice = Keys(Fixtures.SELF, clock)
        val bob = Keys(Fixtures.PEER, clock)
        alice.bootstrap()
        bob.bootstrap()
        alice.sessions.processPreKeyBundle(bob.address, bob.bundle())
        bob.sessions.decrypt(alice.address, alice.sessions.encrypt(bob.address, "hi".toByteArray()))
        alice.sessions.decrypt(bob.address, bob.sessions.encrypt(alice.address, "hey".toByteArray()))
        return alice
    }

    private fun seal(body: ByteArray, envelopeId: Ulid): Measurement = runBlocking {
        val alice = conversation()
        val plaintext = compressor.encode(body)
        val ciphertext = alice.sessions.encrypt(ProtocolAddress(Fixtures.PEER, 1), plaintext).serialize()
        val frame = clientFrame {
            seq = FIRST_SEQ
            send = encryptedMessage {
                id = envelopeId.toByteString()
                recipient = Ulid.parse(Fixtures.PEER).toByteString()
                recipientDevice = 1
                type = EncryptedMessage.Type.CIPHERTEXT
                this.ciphertext = ByteString.copyFrom(ciphertext)
            }
        }
        Measurement(body.size, plaintext.size, ciphertext.size, codec.encode(frame).size)
    }

    private fun textContent(text: String): ByteArray = content { this.text = text }.toByteArray()

    @Test
    fun hundredCharacterTextFrameSize() {
        val results = MESSAGES.map { text ->
            assertEquals(100, text.length)
            seal(textContent(text), Ulid.parse(MESSAGE_ID))
        }
        results.forEachIndexed { i, m ->
            println(
                "wire-size[$i]: content=${m.content} B, after codec=${m.plaintext} B, ratchet ciphertext=${m.ciphertext} B, " +
                    "ClientFrame on the wire=${m.frame} B (+4 B stream length prefix)",
            )
        }
        val frames = results.map { it.frame }.sorted()
        println("wire-size summary: min=${frames.first()} B, median=${frames[frames.size / 2]} B, max=${frames.last()} B")
        assertTrue("isolated 100-char frame grew past the documented bound: $frames", frames.last() <= SINGLE_FRAME_BOUND)
    }

    @Test
    fun hundredCharacterMessagesInAnOfflineBurst() {
        val ids = MESSAGES.indices.map { i -> Ulid.parse(MESSAGE_ID.dropLast(1) + "ABCDE"[i]) }
        val burst = EnvelopeBurst.encode(MESSAGES.mapIndexed { i, text -> EnvelopeBurst.Item(ids[i], textContent(text)) })
        val m = seal(burst, EnvelopeBurst.burstId(ids))
        val perMessage = m.frame.toDouble() / MESSAGES.size
        println(
            "wire-size burst: ${MESSAGES.size} messages, burst plaintext=${m.content} B, after codec=${m.plaintext} B, " +
                "ratchet ciphertext=${m.ciphertext} B, ClientFrame on the wire=${m.frame} B, " +
                "per message=${"%.1f".format(perMessage)} B",
        )
        assertTrue("burst per-message cost $perMessage B", perMessage < BUDGET_BYTES)
    }

    private companion object {
        const val FIRST_SEQ = 1

        /** Master prompt section 7: a 100-character encrypted text frame under 140 bytes. */
        const val BUDGET_BYTES = 140

        /** Largest isolated frame measured for [MESSAGES] (190 B; 217 B before the compact ratchet header), gap G8. */
        const val SINGLE_FRAME_BOUND = 190
        const val MESSAGE_ID = "01JFZ8Q4V6Y3W2X1N0M9K8J7H6"

        /** Realistic 100-character chat lines (ASCII; length asserted). */
        val MESSAGES = listOf(
            "hey are you still coming tonight? we're meeting at 8 near the station, the one with the blue door ok",
            "running a bit late, be there in 20 min. can you send me the address again please, my map is so slow!",
            "what time does the train leave tomorrow morning? I think it's 7:45 but let me check the ticket again",
            "ok I'll bring the documents and the charger. the signal here is really bad, messages might be slow!!",
            "did you eat already? we can get something on the way to the market before it closes at nine tonight!",
        )
    }
}
