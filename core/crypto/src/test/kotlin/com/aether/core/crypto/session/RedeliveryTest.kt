package com.aether.core.crypto.session

import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.group.GroupCipher
import com.aether.core.crypto.group.PersistentSenderKeyStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.testing.TestParty
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Rework 031: an envelope redelivered after a crash between "chain advanced" and "message stored" still opens. */
class RedeliveryTest {
    private val tag1 = ByteArray(16) { 1 }
    private val tag2 = ByteArray(16) { 2 }

    private suspend fun <T> receiving(tag: ByteArray, batch: RedeliveryBatch, block: suspend () -> T): T =
        withContext(Redelivery(tag, batch)) { block() }

    private suspend fun pair(): Pair<TestParty, TestParty> {
        val alice = TestParty("alice")
        val bob = TestParty("bob")
        alice.startSessionWith(bob)
        return alice to bob
    }

    @Test
    fun `a redelivered prekey and ratchet message open again until the batch settles`() = runTest {
        val (alice, bob) = pair()
        val first = alice.sessions.encrypt(bob.address, "first".toByteArray()).serialize()
        val second = alice.sessions.encrypt(bob.address, "second".toByteArray()).serialize()
        val crashed = RedeliveryBatch()
        // The device decrypts both and dies before its database commit: nothing is settled.
        receiving(tag1, crashed) { assertEquals("first", String(bob.sessions.decrypt(alice.address, first))) }
        receiving(tag2, crashed) { assertEquals("second", String(bob.sessions.decrypt(alice.address, second))) }
        assertEquals(2, bob.sessionStore.loadSession(alice.address)!!.stash.size)

        // After the restart the relay redelivers both (never acknowledged).
        val retry = RedeliveryBatch()
        receiving(tag1, retry) { assertEquals("first", String(bob.sessions.decrypt(alice.address, first))) }
        receiving(tag2, retry) { assertEquals("second", String(bob.sessions.decrypt(alice.address, second))) }
        retry.settle()
        assertTrue(bob.sessionStore.loadSession(alice.address)!!.stash.isEmpty())
        // Settled: the consumed keys are gone again, and the session still works.
        assertThrows<CryptoException> { runBlocking { receiving(tag2, RedeliveryBatch()) { bob.sessions.decrypt(alice.address, second) } } }
        val third = alice.sessions.encrypt(bob.address, "third".toByteArray()).serialize()
        assertEquals("third", String(bob.sessions.decrypt(alice.address, third)))
    }

    @Test
    fun `a replay under another envelope id or outside a receive batch is still a duplicate`() = runTest {
        val (alice, bob) = pair()
        val message = alice.sessions.encrypt(bob.address, "once".toByteArray()).serialize()
        receiving(tag1, RedeliveryBatch()) { bob.sessions.decrypt(alice.address, message) }
        val otherId = RedeliveryBatch()
        assertThrows<CryptoException> { runBlocking { receiving(tag2, otherId) { bob.sessions.decrypt(alice.address, message) } } }
        assertThrows<CryptoException> { runBlocking { bob.sessions.decrypt(alice.address, message) } }
        // The same tag with a different ciphertext is not answered from the stash either.
        val other = alice.sessions.encrypt(bob.address, "other".toByteArray()).serialize()
        assertEquals("other", String(receiving(tag1, RedeliveryBatch()) { bob.sessions.decrypt(alice.address, other) }))
    }

    @Test
    fun `sender key messages are stashed and settled the same way`() = runTest {
        val groupId = UUID.randomUUID()
        val aAddr = ProtocolAddress("a", 1)
        val a = GroupCipher(PersistentSenderKeyStore.inMemory(), aAddr)
        val store = PersistentSenderKeyStore.inMemory()
        val b = GroupCipher(store, ProtocolAddress("b", 1))
        b.processDistributionMessage(aAddr, a.createDistributionMessage(groupId))
        val message = a.encrypt(groupId, "group".toByteArray())
        receiving(tag1, RedeliveryBatch()) { b.decrypt(aAddr, message) }
        val retry = RedeliveryBatch()
        assertEquals("group", String(receiving(tag1, retry) { b.decryptUnidentified(message).second }))
        assertThrows<CryptoException> { runBlocking { receiving(tag2, RedeliveryBatch()) { b.decrypt(aAddr, message) } } }
        retry.settle()
        assertTrue(store.loadSenderKey(aAddr, groupId)!!.stash.isEmpty())
        assertThrows<CryptoException> { runBlocking { receiving(tag1, RedeliveryBatch()) { b.decrypt(aAddr, message) } } }
    }

    @Test
    fun `the stash stays bounded and drops stale entries`() {
        var stash = RedeliveryStash.EMPTY
        repeat(RedeliveryStash.MAX_ENTRIES + 10) { i ->
            stash = stash.with(byteArrayOf(i.toByte(), 1), byteArrayOf(i.toByte()), ByteArray(10), 1_000L)
        }
        assertEquals(RedeliveryStash.MAX_ENTRIES, stash.size)
        stash = stash.with(tag1, byteArrayOf(9), ByteArray(RedeliveryStash.MAX_BYTES - 5), 1_000L)
        assertTrue(stash.size <= 1, "byte budget evicts the oldest entries")
        stash = stash.with(tag2, byteArrayOf(8), ByteArray(4), 1_000L + RedeliveryStash.MAX_AGE_MILLIS + 1)
        assertEquals(1, stash.size)
        assertArrayEquals(ByteArray(4), stash.find(tag2, byteArrayOf(8)))
        assertEquals(null, stash.find(tag2, byteArrayOf(7)))
        assertEquals(0, stash.without(listOf(tag2.copyOf())).size)
    }

    @Test
    fun `records written before the stash existed still load`() = runTest {
        val (alice, bob) = pair()
        bob.sessions.decrypt(alice.address, alice.sessions.encrypt(bob.address, "hi".toByteArray()).serialize())
        val v2 = bob.sessionStore.loadSession(alice.address)!!.serialize()
        // Version 1 = the same layout without the trailing (empty) stash count.
        val v1 = v2.copyOf(v2.size - Int.SIZE_BYTES).also { it[0] = 1 }
        val loaded = SessionRecord.deserialize(v1)
        assertTrue(loaded.stash.isEmpty())
        assertArrayEquals(v2, loaded.serialize())
        assertThrows<CryptoException> { SessionRecord.deserialize(v1.copyOf().also { it[0] = 9 }) }
    }
}
