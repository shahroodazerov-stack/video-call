package com.aether.core.crypto.session

import com.aether.core.common.ConstantTime
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.NoSessionException
import com.aether.core.crypto.UntrustedIdentityException
import com.aether.core.crypto.identity.Direction
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.PreKeyStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.pqxdh.Pqxdh
import com.aether.core.crypto.pqxdh.PreKeyBundle
import com.aether.core.crypto.primitives.Hkdf
import com.aether.core.crypto.primitives.wipeAll
import com.aether.core.crypto.ratchet.DoubleRatchet
import com.aether.core.crypto.ratchet.RatchetResult
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Phase 046 — 1:1 session orchestration: PQXDH bootstrap + header-encrypted Double Ratchet.
 *
 * Every operation on a peer device runs under that device's [Mutex], so concurrent decryption (socket,
 * push wake-up, catch-up sync) and multi-device fan-out can never interleave a load→ratchet→store cycle
 * and corrupt chain indices. Each cycle persists the successor state with one atomic store write;
 * a failed decryption leaves the stored session untouched.
 */
class SessionManager(
    private val identityStore: IdentityStore,
    private val preKeyStore: PreKeyStore,
    private val sessionStore: SessionStore,
    private val clock: Clock,
    private val random: SecureRandom = SecureRandom(),
) {
    private val ratchet = DoubleRatchet(random)
    private val locks = ConcurrentHashMap<ProtocolAddress, Mutex>()

    private fun lockFor(address: ProtocolAddress): Mutex = locks.computeIfAbsent(address) { Mutex() }

    suspend fun <T> withSessionLock(address: ProtocolAddress, block: suspend () -> T): T = lockFor(address).withLock { block() }

    suspend fun hasSession(address: ProtocolAddress): Boolean = withSessionLock(address) { sessionStore.loadSession(address) != null }

    suspend fun remoteIdentity(address: ProtocolAddress): IdentityKey? =
        withSessionLock(address) { sessionStore.loadSession(address)?.current?.remoteIdentity }

    /** Whether [encrypt] would accept the identity this session was made with. */
    suspend fun isTrusted(address: ProtocolAddress): Boolean = withSessionLock(address) {
        val session = sessionStore.loadSession(address)?.current ?: return@withSessionLock false
        identityStore.isTrustedIdentity(address, session.remoteIdentity, Direction.SENDING)
    }

    suspend fun deleteSession(address: ProtocolAddress) = withSessionLock(address) { sessionStore.deleteSession(address) }

    /** Initiator: runs PQXDH against [bundle] (recipient may be offline) and stores the new session. */
    suspend fun processPreKeyBundle(address: ProtocolAddress, bundle: PreKeyBundle) = withSessionLock(address) {
        bundle.verifySignatures()
        identityStore.saveIdentity(address, bundle.identityKey)
        if (!identityStore.isTrustedIdentity(address, bundle.identityKey, Direction.SENDING)) {
            throw UntrustedIdentityException("identity changed and requires approval")
        }
        val local = identityStore.getIdentityKeyPair()
        val pqxdh = Pqxdh.initiate(local, bundle, random)
        val header = checkNotNull(pqxdh.header)
        val (rk, hka, nhkb) = sessionKeys(pqxdh.sharedSecret)
        val state = ratchet.initAliceHE(rk, bundle.signedPreKey, hka, nhkb)
        wipeAll(rk, hka, nhkb, pqxdh.sharedSecret)
        val session = SessionState(
            state, bundle.identityKey, pqxdh.associatedData, header, header.ephemeralKey, bundle.registrationId, clock.nowMillis(),
        )
        val existing = sessionStore.loadSession(address)
        sessionStore.storeSession(address, existing?.promote(session) ?: SessionRecord(session))
    }

    suspend fun encrypt(address: ProtocolAddress, plaintext: ByteArray): CiphertextMessage = withSessionLock(address) {
        val record = sessionStore.loadSession(address) ?: throw NoSessionException("no session")
        val session = record.current
        if (!identityStore.isTrustedIdentity(address, session.remoteIdentity, Direction.SENDING)) {
            throw UntrustedIdentityException("identity not trusted for sending")
        }
        val result = ratchet.encrypt(session.ratchet, plaintext, session.associatedData)
        sessionStore.storeSession(address, record.advanced(0, session.withRatchet(result.state)))
        val pending = session.pendingPreKey
        if (pending != null) {
            CiphertextMessage.PreKey(identityStore.getLocalRegistrationId(), pending, result.output)
        } else {
            CiphertextMessage.Whisper(result.output)
        }
    }

    suspend fun decrypt(address: ProtocolAddress, message: ByteArray): ByteArray = decrypt(address, CiphertextMessage.deserialize(message))

    /**
     * Decrypts [message] from [address]. Inside a [Redelivery] context the plaintext is also stashed with the new
     * ratchet state, and a redelivered copy of an already-decrypted envelope is answered from that stash.
     */
    suspend fun decrypt(address: ProtocolAddress, message: CiphertextMessage): ByteArray = withSessionLock(address) {
        val record = sessionStore.loadSession(address)
        val redelivery = coroutineContext[Redelivery]
        if (redelivery != null && record != null && !record.stash.isEmpty()) {
            record.stash.find(redelivery.tag, message.serialize())?.let { stashed ->
                redelivery.batch.register(settler, address, redelivery.tag)
                SafeLogger.i(TAG) { "redelivered envelope answered from the stash" }
                return@withSessionLock stashed
            }
        }
        when (message) {
            is CiphertextMessage.Whisper -> decryptWhisper(address, record ?: throw NoSessionException("no session"), message)
            is CiphertextMessage.PreKey -> decryptPreKey(address, record, message)
        }
    }

    private val settler = RedeliveryOwner { key, tags ->
        val address = key as ProtocolAddress
        withSessionLock(address) {
            val record = sessionStore.loadSession(address) ?: return@withSessionLock
            if (record.stash.isEmpty()) return@withSessionLock
            val next = record.stash.without(tags)
            if (next.size != record.stash.size) sessionStore.storeSession(address, record.withStash(next))
        }
    }

    /** Stores [record] after a successful decryption, stashing [plaintext] when a [Redelivery] context is active. */
    private suspend fun storeDecrypted(address: ProtocolAddress, record: SessionRecord, ciphertext: () -> ByteArray, plaintext: ByteArray) {
        val redelivery = coroutineContext[Redelivery]
        if (redelivery == null) {
            sessionStore.storeSession(address, record)
            return
        }
        sessionStore.storeSession(address, record.withStash(record.stash.with(redelivery.tag, ciphertext(), plaintext, clock.nowMillis())))
        redelivery.batch.register(settler, address, redelivery.tag)
    }

    private suspend fun decryptWhisper(address: ProtocolAddress, record: SessionRecord, message: CiphertextMessage.Whisper): ByteArray {
        val ratchetMessage = message.ratchetMessage
        val candidates = listOf(record.current) + record.archived
        var lastError: InvalidMessageException? = null
        candidates.forEachIndexed { index, session ->
            val result = try {
                ratchet.decrypt(session.ratchet, ratchetMessage, session.associatedData)
            } catch (e: InvalidMessageException) {
                lastError = e
                null
            }
            if (result != null) {
                val updated = session.withRatchet(result.state, clearPending = true)
                storeDecrypted(address, record.advanced(index, updated), message::serialize, result.output)
                return result.output
            }
        }
        throw lastError ?: InvalidMessageException("no session could decrypt")
    }

    private suspend fun decryptPreKey(address: ProtocolAddress, existing: SessionRecord?, message: CiphertextMessage.PreKey): ByteArray {
        val header = message.header
        // Retransmitted PreKey message for a session we already built: decrypt with that session.
        val sameBase = existing?.let { rec ->
            (listOf(rec.current) + rec.archived).indexOfFirst { ConstantTime.equals(it.baseKey, header.ephemeralKey) }
        } ?: -1
        if (sameBase >= 0) return decryptWithExisting(address, checkNotNull(existing), sameBase, message)

        if (!identityStore.isTrustedIdentity(address, header.identityKey, Direction.RECEIVING)) {
            throw UntrustedIdentityException("identity not trusted for receiving")
        }
        val local = identityStore.getIdentityKeyPair()
        val spk = preKeyStore.loadSignedPreKey(header.signedPreKeyId)
        val opk = header.oneTimePreKeyId?.let { preKeyStore.loadOneTimePreKey(it) }
        val kyber = preKeyStore.loadKyberPreKey(header.kyberPreKeyId)
        val pqxdh = Pqxdh.respond(local, header, spk, opk, kyber)
        val (rk, hka, nhkb) = sessionKeys(pqxdh.sharedSecret)
        val state = ratchet.initBobHE(rk, spk.keyPair, hka, nhkb)
        wipeAll(rk, hka, nhkb, pqxdh.sharedSecret)
        val result: RatchetResult = ratchet.decrypt(state, message.ratchetMessage, pqxdh.associatedData)
        val session = SessionState(
            result.state, header.identityKey, pqxdh.associatedData, null, header.ephemeralKey, message.registrationId, clock.nowMillis(),
        )
        storeDecrypted(address, existing?.promote(session) ?: SessionRecord(session), message::serialize, result.output)
        identityStore.saveIdentity(address, header.identityKey)
        opk?.let { preKeyStore.removeOneTimePreKey(it.id) }
        preKeyStore.markKyberPreKeyUsed(kyber.id)
        SafeLogger.i(TAG) { "session established from prekey message" }
        return result.output
    }

    private suspend fun decryptWithExisting(
        address: ProtocolAddress,
        record: SessionRecord,
        index: Int,
        message: CiphertextMessage.PreKey,
    ): ByteArray {
        val session = if (index == 0) record.current else record.archived[index - 1]
        val result = ratchet.decrypt(session.ratchet, message.ratchetMessage, session.associatedData)
        storeDecrypted(address, record.advanced(index, session.withRatchet(result.state)), message::serialize, result.output)
        return result.output
    }

    /** SK → (root key, shared header key A, next header key B) for the header-encrypted ratchet. */
    private fun sessionKeys(sk: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val parts = Hkdf.deriveSplit(sk, null, INFO_SESSION, 32, 32, 32)
        return Triple(parts[0], parts[1], parts[2])
    }

    private companion object {
        const val TAG = "SessionManager"
        const val INFO_SESSION = "Aether_Session_Init_HE"
    }
}
