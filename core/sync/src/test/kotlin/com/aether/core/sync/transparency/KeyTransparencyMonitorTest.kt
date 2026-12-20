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
    private inner class Log(var key: Ed25519KeyPair = Ed25519.generateKeyPair()) : KtProofSource {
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
    }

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
}
