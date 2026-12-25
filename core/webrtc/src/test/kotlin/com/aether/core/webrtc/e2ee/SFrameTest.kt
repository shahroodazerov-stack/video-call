package com.aether.core.webrtc.e2ee

import com.aether.core.common.hexToBytes
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class SFrameTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @ParameterizedTest
    @CsvSource(
        "0, 0, 00",
        "7, 7, 77",
        "1, 2, 12",
        "8, 0, 8008",
        "0, 8, 0808",
        "255, 255, 88ffff",
        "256, 1, 910100",
        "65536, 4294967296, ac0100000100000000",
        "9223372036854775807, 0, f07fffffffffffffff",
    )
    fun `header encoding follows RFC 9605`(kid: Long, ctr: Long, expected: String) {
        val header = SFrameHeader(kid, ctr)
        assertEquals(expected, hex(header.encode()))
        val (decoded, length) = SFrameHeader.decode(header.encode() + byteArrayOf(1, 2, 3))
        assertEquals(header, decoded)
        assertEquals(expected.length / 2, length)
    }

    @Test
    fun `truncated headers are rejected`() {
        assertThrows<SFrameException> { SFrameHeader.decode(byteArrayOf()) }
        assertThrows<SFrameException> { SFrameHeader.decode(byteArrayOf(0x90.toByte(), 0x01)) }
    }

    private fun pair(): Pair<SFrameCipher, SFrameCipher> {
        val base = ByteArray(32) { it.toByte() }
        return SFrameCipher().apply { addKey(5, base) } to SFrameCipher().apply { addKey(5, base) }
    }

    @Test
    fun `round trip with incrementing counters`() {
        val (alice, bob) = pair()
        val frames = (0 until 20).map { alice.encrypt(5, "frame $it".toByteArray()) }
        frames.forEachIndexed { i, frame ->
            assertEquals(i.toLong(), SFrameHeader.decode(frame).first.counter)
            assertEquals("frame $i", String(bob.decrypt(frame)))
        }
        assertEquals(1 + 16 + "frame 0".length, frames[0].size, "header(1) + tag(16) + payload")
    }

    @Test
    fun `identical plaintexts never produce identical ciphertexts`() {
        val (alice, _) = pair()
        assertNotEquals(hex(alice.encrypt(5, ByteArray(10))), hex(alice.encrypt(5, ByteArray(10))))
    }

    @Test
    fun `tampering with header, body or metadata fails authentication`() {
        val (alice, bob) = pair()
        val frame = alice.encrypt(5, "hello".toByteArray(), metadata = byteArrayOf(9))
        val flippedBody = frame.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows<SFrameException> { bob.decrypt(flippedBody, byteArrayOf(9)) }
        assertThrows<SFrameException> { bob.decrypt(frame, byteArrayOf(8)) }
        val otherCounter = SFrameHeader(5, 1).encode() + frame.copyOfRange(1, frame.size)
        assertThrows<SFrameException> { bob.decrypt(otherCounter, byteArrayOf(9)) }
        assertEquals("hello", String(bob.decrypt(frame, byteArrayOf(9))), "failed attempts do not poison the window")
    }

    @Test
    fun `replays are rejected but reordering within the window is accepted`() {
        val (alice, bob) = pair()
        val frames = (0 until 70).map { alice.encrypt(5, byteArrayOf(it.toByte())) }
        bob.decrypt(frames[10])
        bob.decrypt(frames[3])
        assertThrows<SFrameException> { bob.decrypt(frames[3]) }
        bob.decrypt(frames[69])
        assertThrows<SFrameException> { bob.decrypt(frames[4]) }
        bob.decrypt(frames[60])
    }

    @Test
    fun `wrong or unknown key cannot decrypt`() {
        val alice = SFrameCipher().apply { addKey(5, ByteArray(32) { 1 }) }
        val eve = SFrameCipher().apply { addKey(5, ByteArray(32) { 2 }) }
        val frame = alice.encrypt(5, "secret".toByteArray())
        assertThrows<SFrameException> { eve.decrypt(frame) }
        assertThrows<SFrameException> { SFrameCipher().decrypt(frame) }
        assertThrows<SFrameException> { alice.encrypt(6, ByteArray(1)) }
        eve.removeKey(5)
        assertFalse(eve.hasKey(5))
    }

    @Test
    fun `media keys of a call link are of no use without the link`() {
        val linkKey = ByteArray(32) { 9 }
        val alice = CallMediaKeyRing("alice", linkKey)
        val bob = CallMediaKeyRing("bob", linkKey)
        val intruder = CallMediaKeyRing("server")
        val sent = alice.rotateLocal()
        listOf(bob, intruder).forEach { it.installRemote("alice", sent.keyIndex, sent.material) }
        val used = alice.ratchetLocal().material
        assertArrayEquals(used, bob.ratchetRemote("alice")!!.material)
        assertFalse(used.contentEquals(intruder.ratchetRemote("alice")!!.material))
    }

    @Test
    fun `key ring ratchet is one-way and deterministic for both sides`() {
        val alice = CallMediaKeyRing("alice")
        val bob = CallMediaKeyRing("bob")
        val k0 = alice.rotateLocal()
        bob.installRemote("alice", k0.keyIndex, k0.material)
        val k1 = alice.ratchetLocal()
        val bobView = bob.ratchetRemote("alice")!!
        assertEquals(k1.keyIndex, bobView.keyIndex)
        assertArrayEquals(k1.material, bobView.material)
        assertFalse(k0.material.contentEquals(k1.material))
        assertArrayEquals(CallMediaKeyRing.ratchet(k0.material), k1.material)
    }

    @Test
    fun `key ring indices wrap around the ring and listeners see every key`() {
        val ring = CallMediaKeyRing("me")
        val seen = mutableListOf<Int>()
        ring.addListener { seen += it.keyIndex }
        repeat(CallMediaKeyRing.RING_SIZE + 2) { ring.rotateLocal() }
        assertEquals((0 until 16).toList() + listOf(0, 1), seen)
        val late = mutableListOf<String>()
        ring.addListener { late += it.participantId }
        assertEquals(listOf("me"), late, "late listeners get current keys")
        assertThrows<IllegalArgumentException> { ring.installRemote("me", 0, ByteArray(32)) }
        assertThrows<IllegalArgumentException> { ring.installRemote("x", 16, ByteArray(32)) }
    }

    @Test
    fun `key envelope codec round trips and rejects garbage`() {
        val envelope = CallKeyEnvelope("0102030405060708090a0b0c0d0e0f10".hexToBytes(), 3, ByteArray(32) { 7 })
        val decoded = CallKeyEnvelope.decode(envelope.encode())
        assertArrayEquals(envelope.callId, decoded.callId)
        assertEquals(3, decoded.keyIndex)
        assertArrayEquals(envelope.material, decoded.material)
        assertFalse(envelope.toString().contains("7"))
        assertThrows<SFrameException> { CallKeyEnvelope.decode(byteArrayOf(2, 0, 0)) }
        assertThrows<SFrameException> { CallKeyEnvelope.decode(envelope.encode().copyOf(20)) }
    }

    @Test
    fun `sframe key ids pack participant tag and ring index`() {
        assertEquals(0x35L, CallMediaKeyRing.sframeKeyId(3, 5))
        assertTrue(CallMediaKeyRing.sframeKeyId(1000, 15) > 7, "large ids use the extended header")
    }

    @Test
    fun `a peer key claiming to be our own is ignored and later keys still install`() {
        val ring = CallMediaKeyRing("alice")
        val own = ring.rotateLocal()
        val callId = byteArrayOf(1, 2, 3)
        val spoof = IncomingCallKey("alice", CallKeyEnvelope(callId, 3, ByteArray(CallMediaKeyRing.KEY_BYTES) { 9 }))
        val bob = IncomingCallKey("bob", CallKeyEnvelope(callId, 1, ByteArray(CallMediaKeyRing.KEY_BYTES) { 7 }))

        assertFalse(ring.acceptRemote(spoof))
        assertArrayEquals(own.material, ring.current("alice")?.material)
        assertTrue(ring.acceptRemote(bob))
        assertEquals(1, ring.current("bob")?.keyIndex)
    }
}
