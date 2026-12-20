package com.aether.core.sync.transparency

import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.crypto.primitives.Ed25519KeyPair
import com.aether.core.crypto.transparency.KeyTransparencyVerifier
import com.aether.core.crypto.transparency.KtVerification
import com.aether.core.crypto.transparency.SignedLogHead
import com.aether.core.crypto.util.MerkleTree
import java.io.IOException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class KeyTransparencyMonitorTest {
    private val clock = FakeClock(1_800_000_000_000)

    private fun identity(b: Int) = IdentityKey(ByteArray(32) { b.toByte() }, ByteArray(32) { (b + 1).toByte() })

    /** An honest (or not) log server over explicit leaves. */
    private inner class Log(var key: Ed25519KeyPair = Ed25519.generateKeyPair()) : KtProofSource, KtConsistencySource {
        val leaves = mutableListOf<Pair<String, IdentityKey>>()
        var down = false
        var gone = false
        val requests = mutableListOf<Pair<String, Long>>()

        fun hashes() = leaves.map { (u, k) -> MerkleTree.leafHash(KeyTransparencyVerifier.leafData(u, k)) }

        override suspend fun fetch(user: String, since: Long): KtAnswer? {
            requests += user to since
            if (down) throw IOException("offline")
            if (gone) return null
            val h = hashes()
            val index = leaves.indexOfLast { it.first == user }
            val size = h.size.toLong()
            val head = SignedLogHead.sign(key.privateKey, size, size, MerkleTree.rootOfLeafHashes(h), clock.nowMillis())
            val consistency = if (since in 1 until h.size) MerkleTree.consistencyProof(h, since.toInt()) else emptyList()
            return KtAnswer(key.publicKey, head.serialize(), index.toLong(), MerkleTree.inclusionProof(h, index), consistency)
        }

        val consistencyRequests = mutableListOf<Pair<Long, Long>>()

        override suspend fun consistency(from: Long, to: Long): List<ByteArray> {
            consistencyRequests += from to to
            if (down) throw IOException("offline")
            return if (from == to) emptyList() else MerkleTree.consistencyProof(hashes().take(to.toInt()), from.toInt())
        }

        /** The head this log signs now, as a contact who checked against it would gossip it. */
        fun head(size: Int = leaves.size): ByteArray {
            val root = MerkleTree.rootOfLeafHashes(hashes().take(size))
            return SignedLogHead.sign(key.privateKey, size.toLong(), size.toLong(), root, clock.nowMillis()).serialize()
        }
    }

    private fun filler(log: Log, from: Int, n: Int) = repeat(n) { log.leaves += "u${from + it}" to identity(10 + from + it) }

    @Test
    fun `logged identities verify, the trusted head only moves forward and results are published`() = runTest {
        val log = Log().apply { leaves += "alice" to identity(1) }
        val monitor = KeyTransparencyMonitor(log, InMemorySecureBlobStore(), clock)
        val seen = mutableListOf<KtCheck>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { monitor.checks.toList(seen) }

        assertEquals(KtVerification.Verified(1), monitor.check("alice", identity(1)))
        repeat(6) { log.leaves += "u$it" to identity(10 + it) }
        log.leaves += "bob" to identity(2)
        assertEquals(KtVerification.Verified(8), monitor.check("bob", identity(2)))
        assertEquals(listOf("alice" to 0L, "bob" to 1L), log.requests, "asks for consistency from the trusted size")
        assertEquals(listOf("alice", "bob"), seen.map { it.user })
        job.cancel()
    }

    @Test
    fun `a substituted key, a forked log or a new log key is reported`() = runTest {
        val log = Log().apply { leaves += "alice" to identity(1) }
        val monitor = KeyTransparencyMonitor(log, InMemorySecureBlobStore(), clock)
        monitor.check("alice", identity(1))

        // The server hands out a key that is not the one it logged for bob.
        log.leaves += "bob" to identity(2)
        assertEquals(KtVerification.Failed(KtVerification.Reason.NOT_INCLUDED), monitor.check("bob", identity(9)))

        // Rewriting history: the first leaf changes, so the old head is no longer a prefix.
        log.leaves[0] = "alice" to identity(5)
        log.leaves += "carol" to identity(3)
        assertEquals(KtVerification.Failed(KtVerification.Reason.INCONSISTENT_LOG), monitor.check("carol", identity(3)))

        log.leaves[0] = "alice" to identity(1)
        log.key = Ed25519.generateKeyPair()
        assertEquals(KtVerification.Failed(KtVerification.Reason.BAD_SIGNATURE), monitor.check("carol", identity(3)))
    }

    @Test
    fun `no log or no network gives no verdict`() = runTest {
        val log = Log().apply { leaves += "alice" to identity(1) }
        val monitor = KeyTransparencyMonitor(log, InMemorySecureBlobStore(), clock)
        log.gone = true
        assertNull(monitor.check("alice", identity(1)))
        log.gone = false
        log.down = true
        assertNull(monitor.check("alice", identity(1)))
    }

    @Test
    fun `a contact's head that extends or precedes ours verifies, and a newer one becomes the trusted head`() = runTest {
        val log = Log().apply { leaves += "alice" to identity(1) }
        filler(log, 0, 3)
        val monitor = KeyTransparencyMonitor(log, InMemorySecureBlobStore(), clock, consistency = log)
        val seen = mutableListOf<KtCheck>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { monitor.checks.toList(seen) }
        monitor.check("alice", identity(1))

        val older = log.head(size = 2)
        filler(log, 3, 5)
        assertEquals(KtVerification.Verified(9), monitor.gossip("bob", log.head()))
        assertEquals(KtVerification.Verified(9), monitor.gossip("carol", older))
        assertEquals(listOf(4L to 9L, 2L to 9L), log.consistencyRequests, "the second proof runs against the adopted head")
        log.requests.clear()
        monitor.check("alice", identity(1))
        assertEquals(listOf("alice" to 9L), log.requests)
        assertEquals(listOf(false, true, true, false), seen.map { it.gossip })
        assertEquals(listOf("alice", "bob", "carol", "alice"), seen.map { it.user })
        job.cancel()
    }

    @Test
    fun `a split view is caught as a forked head or a second root for one size`() = runTest {
        val key = Ed25519.generateKeyPair()
        val mine = Log(key).apply { leaves += "alice" to identity(1) }
        filler(mine, 0, 3)
        val monitor = KeyTransparencyMonitor(mine, InMemorySecureBlobStore(), clock, consistency = mine)
        monitor.check("alice", identity(1))

        // The gateway shows bob a log in which alice's first key was never there.
        val bobs = Log(key).apply { leaves += "alice" to identity(7) }
        filler(bobs, 0, 3)
        assertEquals(KtVerification.Failed(KtVerification.Reason.EQUIVOCATION), monitor.gossip("bob", bobs.head()))
        assertEquals(emptyList<Pair<Long, Long>>(), mine.consistencyRequests, "two roots for one size need no proof")

        filler(bobs, 3, 4)
        assertEquals(KtVerification.Failed(KtVerification.Reason.INCONSISTENT_LOG), monitor.gossip("bob", bobs.head()))
        mine.requests.clear()
        monitor.check("alice", identity(1))
        assertEquals(listOf("alice" to 4L), mine.requests, "a conflicting head is never adopted")
    }

    @Test
    fun `heads that are not signed by the pinned log, junk and an unknown log give no verdict`() = runTest {
        val log = Log().apply { leaves += "alice" to identity(1) }
        val blobs = InMemorySecureBlobStore()
        val monitor = KeyTransparencyMonitor(log, blobs, clock, consistency = log)
        assertNull(monitor.gossip("bob", log.head()), "nothing trusted yet")
        monitor.check("alice", identity(1))

        val forged = Log().apply { leaves += "alice" to identity(4) }
        assertNull(monitor.gossip("mallory", forged.head()))
        assertNull(monitor.gossip("mallory", byteArrayOf(1, 2, 3)))
        log.leaves += "bob" to identity(2)
        log.down = true
        assertNull(monitor.gossip("bob", log.head()), "no proof without the network")
    }

    @Test
    fun `each contact is sent the head once, then again only a day later and only if it changed`() = runTest {
        val log = Log().apply { leaves += "alice" to identity(1) }
        val monitor = KeyTransparencyMonitor(log, InMemorySecureBlobStore(), clock, consistency = log)
        assertNull(monitor.headFor(listOf("bob")), "nothing trusted yet")
        monitor.check("alice", identity(1))

        val first = monitor.headFor(listOf("bob"))
        assertEquals(1L, SignedLogHead.deserialize(requireNotNull(first)).treeSize)
        assertNull(monitor.headFor(listOf("bob")))
        assertEquals(1L, monitor.headFor(listOf("bob", "carol"))?.let { SignedLogHead.deserialize(it).treeSize })

        clock.advanceBy(DAY)
        assertNull(monitor.headFor(listOf("bob")), "unchanged head")
        log.leaves += "dave" to identity(3)
        monitor.check("dave", identity(3))
        assertNull(monitor.headFor(listOf("bob")), "changed, but bob's day restarted when it was found unchanged")
        clock.advanceBy(DAY)
        assertEquals(2L, monitor.headFor(listOf("bob"))?.let { SignedLogHead.deserialize(it).treeSize })

        val withoutGossip = KeyTransparencyMonitor(log, InMemorySecureBlobStore(), clock)
        withoutGossip.check("alice", identity(1))
        assertNull(withoutGossip.headFor(listOf("bob")), "a gateway without consistency proofs gets no gossip")
    }

    @Test
    fun `received heads are checked off the receive path`() = runTest {
        val log = Log().apply { leaves += "alice" to identity(1) }
        val monitor = KeyTransparencyMonitor(log, InMemorySecureBlobStore(), clock, consistency = log)
        monitor.check("alice", identity(1))
        val seen = mutableListOf<KtCheck>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { monitor.checks.toList(seen) }
        val runner = launch(UnconfinedTestDispatcher(testScheduler)) { monitor.runGossip() }

        log.down = true
        log.leaves += "bob" to identity(2)
        monitor.received("bob", log.head())
        log.down = false
        monitor.received("carol", log.head())
        monitor.received("eve", ByteArray(4_096))
        assertEquals(listOf("carol"), seen.map { it.user }, "a failed proof fetch does not stop the loop")
        runner.cancel()
        collector.cancel()
    }

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
