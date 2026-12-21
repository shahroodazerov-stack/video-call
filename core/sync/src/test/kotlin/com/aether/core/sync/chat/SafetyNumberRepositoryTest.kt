package com.aether.core.sync.chat

import com.aether.core.crypto.fingerprint.SafetyNumber
import com.aether.core.crypto.fingerprint.VerificationResult
import com.aether.core.crypto.identity.Direction
import com.aether.core.crypto.identity.IdentityKeyPair
import com.aether.core.crypto.identity.PersistentIdentityStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.identity.VerificationStatus
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SafetyNumberRepositoryTest {
    private val h = ChatHarness()
    private val identities = PersistentIdentityStore.inMemory(h.clock)
    private val peer = IdentityKeyPair.generate(SecureRandom())
    private val notices = IdentityChangeNotices(h.transactions, h.db.chatDao(), h.db.messageDao(), h.db.userDao(), h.fx.ulids)
    private val repo = IdentitySafetyNumberRepository(identities, h.addressing, notices, h.clock, h.dispatchers, h.db.deviceDao()) {
        h.outbox
    }

    @After
    fun tearDown() = h.close()

    private suspend fun seed() {
        h.fx.seedChat(h.db)
        identities.createLocalIdentity()
        identities.saveIdentity(ProtocolAddress(Fixtures.PEER, 1), peer.publicKey)
    }

    @Test
    fun safetyNumberIsSymmetricAndAbsentForUnknownPeers(): Unit = runBlocking {
        seed()
        val ours = repo.safetyNumber(Fixtures.PEER)
        assertNotNull(ours)
        val theirs = SafetyNumber.create(Fixtures.PEER, peer.publicKey, Fixtures.SELF, identities.getIdentityKeyPair().publicKey)
        assertEquals(theirs.displayText, ours!!.displayText)
        assertEquals(60, ours.displayText.length)
        assertNull(repo.safetyNumber("01HZZZZZZZZZZZZZZZZZZZZZZY"))
    }

    @Test
    fun scanningThePeersCodeVerifiesTheContact(): Unit = runBlocking {
        seed()
        assertEquals(VerificationResult.NOT_A_SAFETY_NUMBER, repo.verifyScanned(Fixtures.PEER, byteArrayOf(1, 2, 3)))
        val stranger = IdentityKeyPair.generate(SecureRandom())
        val wrong = SafetyNumber.create(Fixtures.PEER, stranger.publicKey, Fixtures.SELF, identities.getIdentityKeyPair().publicKey)
        assertEquals(VerificationResult.MISMATCH, repo.verifyScanned(Fixtures.PEER, wrong.qrPayload()))
        assertFalse(h.db.userDao().get(Fixtures.PEER)!!.identityVerified)

        val theirs = SafetyNumber.create(Fixtures.PEER, peer.publicKey, Fixtures.SELF, identities.getIdentityKeyPair().publicKey)
        assertEquals(VerificationResult.VERIFIED, repo.verifyScanned(Fixtures.PEER, theirs.qrPayload()))
        assertTrue(h.db.userDao().get(Fixtures.PEER)!!.identityVerified)
        assertEquals(VerificationStatus.VERIFIED, identities.getIdentity(ProtocolAddress(Fixtures.PEER, 1))!!.status)
    }

    @Test
    fun manualToggleUpdatesStoreAndUserRow(): Unit = runBlocking {
        seed()
        repo.setVerified(Fixtures.PEER, true)
        assertTrue(h.db.userDao().get(Fixtures.PEER)!!.identityVerified)
        repo.setVerified(Fixtures.PEER, false)
        assertFalse(h.db.userDao().get(Fixtures.PEER)!!.identityVerified)
        assertEquals(VerificationStatus.DEFAULT, identities.getIdentity(ProtocolAddress(Fixtures.PEER, 1))!!.status)
    }

    @Test
    fun aVerifiedContactsNewKeyIsHeldUntilAccepted(): Unit = runBlocking {
        seed()
        repo.setVerified(Fixtures.PEER, true)
        assertFalse(repo.needsApproval(Fixtures.PEER))

        val reinstalled = IdentityKeyPair.generate(SecureRandom())
        identities.saveIdentity(ProtocolAddress(Fixtures.PEER, 1), reinstalled.publicKey)
        assertTrue("sends wait for the user", repo.needsApproval(Fixtures.PEER))
        assertFalse(
            identities.isTrustedIdentity(ProtocolAddress(Fixtures.PEER, 1), reinstalled.publicKey, Direction.SENDING),
        )

        repo.approveNewIdentity(Fixtures.PEER)
        assertFalse(repo.needsApproval(Fixtures.PEER))
        assertTrue(identities.isTrustedIdentity(ProtocolAddress(Fixtures.PEER, 1), reinstalled.publicKey, Direction.SENDING))
    }

    @Test
    fun scanningTheNewCodeAcceptsAChangedKey(): Unit = runBlocking {
        seed()
        repo.setVerified(Fixtures.PEER, true)
        val reinstalled = IdentityKeyPair.generate(SecureRandom())
        identities.saveIdentity(ProtocolAddress(Fixtures.PEER, 1), reinstalled.publicKey)
        assertTrue(repo.needsApproval(Fixtures.PEER))

        val fresh = SafetyNumber.create(Fixtures.PEER, reinstalled.publicKey, Fixtures.SELF, identities.getIdentityKeyPair().publicKey)
        assertEquals(VerificationResult.VERIFIED, repo.verifyScanned(Fixtures.PEER, fresh.qrPayload()))
        assertFalse("a matching scan accepts the new key", repo.needsApproval(Fixtures.PEER))
    }
}
