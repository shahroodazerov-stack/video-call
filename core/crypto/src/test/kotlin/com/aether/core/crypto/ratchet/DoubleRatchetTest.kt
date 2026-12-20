package com.aether.core.crypto.ratchet

import com.aether.core.crypto.DuplicateMessageException
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.NoSessionException
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.crypto.primitives.X25519
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DoubleRatchetTest {
    private val ratchet = DoubleRatchet()
    private val ad = "AD".toByteArray()

    /** Holds both parties' states and routes messages, persisting through serialize() on each step. */
    inner class Pair(he: Boolean) {
        var alice: RatchetState
        var bob: RatchetState

        init {
            val sk = CryptoRandom.bytes(32)
            val bobKp = X25519.generateKeyPair()
            if (he) {
                val hka = CryptoRandom.bytes(32)
                val nhkb = CryptoRandom.bytes(32)
                alice = ratchet.initAliceHE(sk, bobKp.publicKey, hka, nhkb)
                bob = ratchet.initBobHE(sk, bobKp, hka, nhkb)
            } else {
                alice = ratchet.initAlice(sk, bobKp.publicKey)
                bob = ratchet.initBob(sk, bobKp)
            }
        }

        fun aliceSends(text: String): ByteArray = ratchet.encrypt(alice, text.toByteArray(), ad).also { alice = reload(it.state) }.output
        fun bobSends(text: String): ByteArray = ratchet.encrypt(bob, text.toByteArray(), ad).also { bob = reload(it.state) }.output
        fun bobReceives(msg: ByteArray): String = String(ratchet.decrypt(bob, msg, ad).also { bob = reload(it.state) }.output)
        fun aliceReceives(msg: ByteArray): String = String(ratchet.decrypt(alice, msg, ad).also { alice = reload(it.state) }.output)

        private fun reload(s: RatchetState) = RatchetState.deserialize(s.serialize())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `ping pong conversation with DH ratchet steps`(he: Boolean) {
        val p = Pair(he)
        repeat(5) { round ->
            assertEquals("a$round", p.bobReceives(p.aliceSends("a$round")))
            assertEquals("a$round-2", p.bobReceives(p.aliceSends("a$round-2")))
            assertEquals("b$round", p.aliceReceives(p.bobSends("b$round")))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `bob cannot send before receiving`(he: Boolean) {
        val p = Pair(he)
        assertThrows<NoSessionException> { p.bobSends("x") }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `out of order across chains uses skipped keys`(he: Boolean) {
        val p = Pair(he)
        val a1 = p.aliceSends("a1")
        val a2 = p.aliceSends("a2")
        val a3 = p.aliceSends("a3")
        assertEquals("a3", p.bobReceives(a3))
        assertEquals(2, p.bob.skippedKeyCount)
        assertEquals("b1", p.aliceReceives(p.bobSends("b1")))
        val a4 = p.aliceSends("a4")
        assertEquals("a4", p.bobReceives(a4))
        assertEquals("a1", p.bobReceives(a1))
        assertEquals("a2", p.bobReceives(a2))
        assertEquals(0, p.bob.skippedKeyCount)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `replay is rejected as duplicate`(he: Boolean) {
        val p = Pair(he)
        val a1 = p.aliceSends("a1")
        val a2 = p.aliceSends("a2")
        p.bobReceives(a1)
        p.bobReceives(a2)
        assertThrows<DuplicateMessageException> { p.bobReceives(a1) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `tampering is rejected and leaves state usable`(he: Boolean) {
        val p = Pair(he)
        val a1 = p.aliceSends("a1")
        val before = p.bob.serialize()
        for (i in a1.indices step 7) {
            val bad = a1.copyOf().also { it[i] = (it[i].toInt() xor 0x04).toByte() }
            assertThrows<InvalidMessageException> { p.bobReceives(bad) }
            assertArrayEquals(before, p.bob.serialize())
        }
        assertEquals("a1", p.bobReceives(a1))
        assertThrows<InvalidMessageException> { ratchet.decrypt(p.alice, p.bobSends("x"), "other-ad".toByteArray()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `more than MAX_SKIP missing messages is refused`(he: Boolean) {
        val p = Pair(he)
        repeat(DoubleRatchet.MAX_SKIP + 1) { p.aliceSends("drop") }
        val last = p.aliceSends("last")
        assertThrows<InvalidMessageException> { p.bobReceives(last) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `exactly MAX_SKIP gap is accepted and the cache stays bounded`(he: Boolean) {
        val p = Pair(he)
        val first = p.aliceSends("first")
        repeat(DoubleRatchet.MAX_SKIP - 1) { p.aliceSends("skip") }
        assertEquals("tail", p.bobReceives(p.aliceSends("tail")))
        assertEquals(DoubleRatchet.MAX_SKIP, p.bob.skippedKeyCount)
        assertEquals("b", p.aliceReceives(p.bobSends("b")))
        repeat(5) { p.aliceSends("skip2") }
        p.bobReceives(p.aliceSends("tail2"))
        assertTrue(p.bob.skippedKeyCount <= DoubleRatchet.MAX_SKIPPED_TOTAL)
        // The oldest keys (including "first") were evicted.
        assertThrows<InvalidMessageException> { p.bobReceives(first) }
    }

    @org.junit.jupiter.api.Test
    fun `header encryption hides ratchet keys and counters`() {
        val p = Pair(true)
        val m1 = p.aliceSends("same")
        val m2 = p.aliceSends("same")
        val ratchetKey = p.alice.localRatchetKey
        assertFalse(containsSub(m1, ratchetKey))
        assertFalse(containsSub(m2, ratchetKey))
        assertEquals(m1.size, m2.size)
        val plain = Pair(false)
        assertTrue(containsSub(plain.aliceSends("x"), plain.alice.localRatchetKey))
    }

    @org.junit.jupiter.api.Test
    fun `mode mismatch is rejected`() {
        val he = Pair(true)
        val plain = Pair(false)
        assertThrows<InvalidMessageException> { plain.bobReceives(he.aliceSends("x")) }
    }

    private fun containsSub(h: ByteArray, n: ByteArray) = (0..h.size - n.size).any { i -> n.indices.all { h[i + it] == n[it] } }

    @org.junit.jupiter.api.Test
    fun `header-encrypted messages use the compact format and fit its overhead`() {
        val p = Pair(true)
        val msg = p.aliceSends("hello")
        assertEquals(DoubleRatchet.VERSION_COMPACT, msg[0])
        assertEquals(DoubleRatchet.COMPACT_OVERHEAD_BYTES + "hello".length, msg.size)
        assertEquals("hello", p.bobReceives(msg))
    }

    @org.junit.jupiter.api.Test
    fun `every flipped bit of a compact message is rejected without touching the state`() {
        val p = Pair(true)
        assertEquals("a0", p.bobReceives(p.aliceSends("a0")))
        val msg = p.aliceSends("payload")
        for (i in msg.indices) {
            for (bit in 0 until 8) {
                val bad = msg.copyOf().also { it[i] = (it[i].toInt() xor (1 shl bit)).toByte() }
                assertThrows<InvalidMessageException>("byte $i bit $bit") { ratchet.decrypt(p.bob, bad, ad) }
            }
        }
        assertThrows<InvalidMessageException> { ratchet.decrypt(p.bob, msg.copyOf(msg.size - 1), ad) }
        assertThrows<InvalidMessageException> { ratchet.decrypt(p.bob, msg, "other AD".toByteArray()) }
        assertEquals("payload", p.bobReceives(msg))
    }

    @org.junit.jupiter.api.Test
    fun `counters past one varint byte round trip, out of order`() {
        val p = Pair(true)
        val sent = (0 until 300).map { p.aliceSends("m$it") }
        assertEquals(DoubleRatchet.COMPACT_OVERHEAD_BYTES + 1 + "m299".length, sent[299].size)
        assertEquals("m299", p.bobReceives(sent[299]))
        assertEquals("m130", p.bobReceives(sent[130]))
        assertEquals("m0", p.bobReceives(sent[0]))
        assertEquals("b", p.aliceReceives(p.bobSends("b")))
        assertEquals("next", p.bobReceives(p.aliceSends("next")))
        assertEquals("m5", p.bobReceives(sent[5]))
    }

    @org.junit.jupiter.api.Test
    fun `v1 header-encrypted messages from rc1 senders still decrypt, mixed with compact ones`() {
        val p = Pair(true)
        val legacy = ratchet.encryptV1HeaderEncrypted(p.alice, "old".toByteArray(), ad).also { p.alice = it.state }.output
        assertEquals(DoubleRatchet.VERSION, legacy[0])
        assertEquals(DoubleRatchet.MODE_HE, legacy[1])
        val compact = p.aliceSends("new")
        assertEquals("new", p.bobReceives(compact))
        assertEquals("old", p.bobReceives(legacy))
        assertEquals("reply", p.aliceReceives(p.bobSends("reply")))
        assertThrows<InvalidMessageException> { ratchet.decrypt(Pair(false).bob, compact, ad) }
    }

    @org.junit.jupiter.api.Test
    fun `compact header varints are canonical and bounded`() {
        val dh = ByteArray(X25519.KEY_BYTES) { 7 }
        for (value in listOf(0, 1, 127, 128, 16_383, 16_384, Int.MAX_VALUE)) {
            val bytes = CompactHeader.serialize(RatchetHeader(dh, value, 3))
            val (header, length) = checkNotNull(CompactHeader.parsePrefix(bytes + byteArrayOf(9, 9)))
            assertEquals(value, header.pn)
            assertEquals(3, header.n)
            assertEquals(bytes.size, length)
        }
        assertEquals(null, CompactHeader.parsePrefix(dh + byteArrayOf(0x80.toByte(), 0x00, 0x01)))
        assertEquals(null, CompactHeader.parsePrefix(dh + byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x0f, 0)))
        assertEquals(null, CompactHeader.parsePrefix(dh + byteArrayOf(0x80.toByte())))
    }
}
