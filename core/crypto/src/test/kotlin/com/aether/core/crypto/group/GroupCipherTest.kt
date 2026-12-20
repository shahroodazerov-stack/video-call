package com.aether.core.crypto.group

import com.aether.core.crypto.DuplicateMessageException
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.InvalidSignatureException
import com.aether.core.crypto.NoSessionException
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.testing.TestParty
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class GroupCipherTest {
    private val groupId = UUID.randomUUID()

    private class Member(name: String) {
        val party = TestParty(name, oneTimeCount = 5)
        val cipher = GroupCipher(PersistentSenderKeyStore.inMemory(), party.address)
        val coordinator = GroupSessionCoordinator(cipher, party.sessions)
    }

    private suspend fun connect(members: List<Member>) {
        for (a in members) {
            for (b in members) {
                if (a !== b && !a.party.sessions.hasSession(b.party.address)) {
                    a.party.startSessionWith(b.party)
                    // Complete the handshake both ways so either side can send.
                    b.party.sessions.decrypt(a.party.address, a.party.sessions.encrypt(b.party.address, "hello".toByteArray()).serialize())
                }
            }
        }
    }

    private suspend fun distributeAll(members: List<Member>) {
        for (sender in members) {
            val others = members.filter { it !== sender }
            sender.coordinator.distribute(groupId, others.map { it.party.address }).forEach { fan ->
                deliver(members, sender, fan)
            }
        }
    }

    private suspend fun deliver(members: List<Member>, sender: Member, fan: SenderKeyFanOut) {
        val recipient = members.first { it.party.address == fan.recipient }
        recipient.coordinator.receiveDistribution(sender.party.address, fan.message.serialize())
    }

    @Test
    fun `members exchange group messages through sender keys`() = runTest {
        val members = listOf(Member("a"), Member("b"), Member("c"))
        connect(members)
        distributeAll(members)
        val (a, b, c) = members
        val ct = a.cipher.encrypt(groupId, "hello group".toByteArray())
        assertEquals("hello group", String(b.cipher.decrypt(a.party.address, ct)))
        assertEquals("hello group", String(c.cipher.decrypt(a.party.address, ct)))
        val fromC = c.cipher.encrypt(groupId, "from c".toByteArray())
        assertEquals("from c", String(a.cipher.decrypt(c.party.address, fromC)))
    }

    @Test
    fun `out of order, duplicates, tampering and forged signatures`() = runTest {
        val a = GroupCipher(PersistentSenderKeyStore.inMemory(), ProtocolAddress("a", 1))
        val b = GroupCipher(PersistentSenderKeyStore.inMemory(), ProtocolAddress("b", 1))
        val aAddr = ProtocolAddress("a", 1)
        b.processDistributionMessage(aAddr, a.createDistributionMessage(groupId))
        val msgs = (0 until 30).map { a.encrypt(groupId, "m$it".toByteArray()) }
        msgs.withIndex().shuffled(java.util.Random(7)).forEach { (i, m) -> assertEquals("m$i", String(b.decrypt(aAddr, m))) }
        assertThrows<DuplicateMessageException> { runBlocking { b.decrypt(aAddr, msgs[3]) } }
        val next = a.encrypt(groupId, "next".toByteArray())
        val flipped = next.copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }
        assertThrows<InvalidSignatureException> { runBlocking { b.decrypt(aAddr, flipped) } }
        val sigFlip = next.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows<InvalidSignatureException> { runBlocking { b.decrypt(aAddr, sigFlip) } }
        assertEquals("next", String(b.decrypt(aAddr, next)))
    }

    @Test
    fun `too far ahead iteration is rejected`() = runTest {
        val aAddr = ProtocolAddress("a", 1)
        val a = GroupCipher(PersistentSenderKeyStore.inMemory(), aAddr)
        val b = GroupCipher(PersistentSenderKeyStore.inMemory(), ProtocolAddress("b", 1))
        b.processDistributionMessage(aAddr, a.createDistributionMessage(groupId))
        repeat(GroupCipher.MAX_FORWARD + 1) { a.encrypt(groupId, byteArrayOf()) }
        assertThrows<InvalidMessageException> { runBlocking { b.decrypt(aAddr, a.encrypt(groupId, byteArrayOf(1))) } }
    }

    @Test
    fun `replayed older distribution message cannot rewind a chain`() = runTest {
        val aAddr = ProtocolAddress("a", 1)
        val a = GroupCipher(PersistentSenderKeyStore.inMemory(), aAddr)
        val b = GroupCipher(PersistentSenderKeyStore.inMemory(), ProtocolAddress("b", 1))
        val skdm = a.createDistributionMessage(groupId)
        b.processDistributionMessage(aAddr, skdm)
        val m0 = a.encrypt(groupId, "zero".toByteArray())
        b.decrypt(aAddr, m0)
        b.processDistributionMessage(aAddr, SenderKeyDistributionMessage.deserialize(skdm.serialize()))
        assertThrows<DuplicateMessageException> { runBlocking { b.decrypt(aAddr, m0) } }
    }

    @Test
    fun `removal rotates epochs so the removed member cannot decrypt and is no longer accepted`() = runTest {
        val members = listOf(Member("a"), Member("b"), Member("c"), Member("evicted"))
        connect(members)
        distributeAll(members)
        val (a, b, c, evicted) = members
        val before = a.cipher.encrypt(groupId, "before".toByteArray())
        assertEquals("before", String(evicted.cipher.decrypt(a.party.address, before)))
        val remaining = listOf(a, b, c)
        val oldKeyId = a.cipher.createDistributionMessage(groupId).keyId
        for (m in remaining) {
            m.coordinator.onMembershipChanged(
                groupId, MembershipChange.MEMBER_REMOVED, listOf(evicted.party.address),
                remaining.filter { it !== m }.map { it.party.address },
            ).forEach { fan ->
                deliver(remaining, m, fan)
            }
        }
        assertNotEquals(oldKeyId, a.cipher.createDistributionMessage(groupId).keyId)
        val after = a.cipher.encrypt(groupId, "after".toByteArray())
        assertEquals("after", String(b.cipher.decrypt(a.party.address, after)))
        assertEquals("after", String(c.cipher.decrypt(a.party.address, after)))
        assertThrows<NoSessionException> { runBlocking { evicted.cipher.decrypt(a.party.address, after) } }
        // The evicted member's old chain is gone everywhere: its messages are rejected.
        val injected = evicted.cipher.encrypt(groupId, "spoof".toByteArray())
        assertThrows<NoSessionException> { runBlocking { b.cipher.decrypt(evicted.party.address, injected) } }
    }

    @Test
    fun `group size is capped at 1024`() = runTest {
        val a = Member("a")
        val tooMany = (1..1024).map { ProtocolAddress("m$it", 1) }
        assertThrows<IllegalArgumentException> { runBlocking { a.coordinator.distribute(groupId, tooMany) } }
    }

    @Test
    fun `record serialization round trip`() = runTest {
        val store = PersistentSenderKeyStore.inMemory()
        val a = GroupCipher(store, ProtocolAddress("a", 1))
        a.createDistributionMessage(groupId)
        a.encrypt(groupId, byteArrayOf(1))
        val rec = store.loadSenderKey(ProtocolAddress("a", 1), groupId)!!
        assertEquals(1, SenderKeyRecord.deserialize(rec.serialize()).states.single().currentIteration)
    }

    @Test
    fun `a message without a named sender is attributed by its chain and signature`() = runTest {
        val store = PersistentSenderKeyStore.inMemory()
        val receiver = GroupCipher(store, ProtocolAddress("r", 1))
        val aAddr = ProtocolAddress("a", 1)
        val cAddr = ProtocolAddress("c", 2)
        val a = GroupCipher(PersistentSenderKeyStore.inMemory(), aAddr)
        val c = GroupCipher(PersistentSenderKeyStore.inMemory(), cAddr)
        val fromA = a.createDistributionMessage(groupId)
        // c's chain claims a's chain id and is indexed first: a collision (or a forgery) must neither win attribution
        // nor corrupt a's chain.
        val fromC = c.createDistributionMessage(groupId)
        val colliding = SenderKeyDistributionMessage(groupId, fromA.keyId, 0, fromC.chainKey, fromC.signingPublic)
        receiver.processDistributionMessage(cAddr, colliding)
        receiver.processDistributionMessage(aAddr, fromA)
        assertEquals(listOf(cAddr, aAddr), store.sendersOf(groupId, fromA.keyId))
        repeat(3) { i ->
            val (sender, plaintext) = receiver.decryptUnidentified(a.encrypt(groupId, "a$i".toByteArray()))
            assertEquals(aAddr, sender)
            assertEquals("a$i", String(plaintext))
        }
        // c's real chain id was never distributed to us, and a forged signature is not attributed to anyone.
        assertThrows<NoSessionException> { runBlocking { receiver.decryptUnidentified(c.encrypt(groupId, "c0".toByteArray())) } }
        val forged = a.encrypt(groupId, "forged".toByteArray()).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows<InvalidSignatureException> { runBlocking { receiver.decryptUnidentified(forged) } }
        receiver.forgetSender(aAddr, groupId)
        // Only the colliding chain is left under that id, and it does not verify a's messages.
        assertThrows<InvalidSignatureException> { runBlocking { receiver.decryptUnidentified(a.encrypt(groupId, "gone".toByteArray())) } }
        assertEquals(listOf(cAddr), store.sendersOf(groupId, fromA.keyId))
    }

    @Test
    fun `the sender index survives a reload and ignores a replayed distribution`() = runTest {
        val blobs = InMemorySecureBlobStore()
        val aAddr = ProtocolAddress("a", 3)
        val a = GroupCipher(PersistentSenderKeyStore.inMemory(), aAddr)
        val skdm = a.createDistributionMessage(groupId)
        val first = GroupCipher(PersistentSenderKeyStore(blobs), ProtocolAddress("r", 1))
        first.processDistributionMessage(aAddr, skdm)
        first.processDistributionMessage(aAddr, skdm)
        val reloaded = PersistentSenderKeyStore(blobs)
        assertEquals(listOf(aAddr), reloaded.sendersOf(groupId, skdm.keyId))
        val (sender, _) = GroupCipher(reloaded, ProtocolAddress("r", 1)).decryptUnidentified(a.encrypt(groupId, "hi".toByteArray()))
        assertEquals(aAddr, sender)
    }

    @Test
    fun `a chain installed before the sender index is found through the fallback once`() = runTest {
        val store = PersistentSenderKeyStore.inMemory()
        val receiver = GroupCipher(store, ProtocolAddress("r", 1))
        val aAddr = ProtocolAddress("a", 2)
        val bAddr = ProtocolAddress("b", 1)
        val a = GroupCipher(PersistentSenderKeyStore.inMemory(), aAddr)
        val b = GroupCipher(PersistentSenderKeyStore.inMemory(), bAddr)
        val skdm = a.createDistributionMessage(groupId)
        receiver.processDistributionMessage(aAddr, skdm)
        receiver.processDistributionMessage(bAddr, b.createDistributionMessage(groupId))
        store.unindexSender(aAddr, groupId, skdm.keyId)
        val first = a.encrypt(groupId, "one".toByteArray())
        assertThrows<NoSessionException> { runBlocking { receiver.decryptUnidentified(first) } }
        var asked = 0
        val (sender, plaintext) = receiver.decryptUnidentified(first) { listOf(bAddr, ProtocolAddress("z", 1), aAddr).also { asked++ } }
        assertEquals(aAddr to "one", sender to String(plaintext))
        assertEquals(listOf(aAddr), store.sendersOf(groupId, skdm.keyId))
        receiver.decryptUnidentified(a.encrypt(groupId, "two".toByteArray())) { error("indexed now").also { asked++ } }
        assertEquals(1, asked)
    }
}
