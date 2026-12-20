package com.aether.core.crypto.group

import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.DuplicateMessageException
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.InvalidSignatureException
import com.aether.core.crypto.NoSessionException
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.primitives.AesGcm
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.crypto.primitives.Hkdf
import com.aether.core.crypto.primitives.HmacSha256
import com.aether.core.crypto.primitives.wipeAll
import com.aether.core.crypto.session.Redelivery
import com.aether.core.crypto.session.RedeliveryOwner
import com.aether.core.crypto.session.RedeliveryStash
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Phase 048 — Sender Keys: O(1) group encryption. Each member owns a chain per group
 * (distribution id): message key seed = HMAC(CK, 0x01), CK' = HMAC(CK, 0x02); every message is
 * AES-256-GCM encrypted and Ed25519-signed with the chain's signing key. Receivers tolerate up to
 * [MAX_FORWARD] skipped iterations and cache at most [SenderKeyRecord.MAX_SKIPPED] keys.
 */
class GroupCipher(
    private val store: SenderKeyStore,
    private val localAddress: ProtocolAddress,
    private val random: SecureRandom = CryptoRandom.secure,
    /** Wall clock for [RedeliveryStash] ages. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val locks = ConcurrentHashMap<Pair<ProtocolAddress, UUID>, Mutex>()

    private suspend fun <T> locked(sender: ProtocolAddress, id: UUID, block: suspend () -> T): T =
        locks.computeIfAbsent(sender to id) { Mutex() }.withLock { block() }

    /** Our current SKDM for [distributionId], creating our chain on first use. */
    suspend fun createDistributionMessage(distributionId: UUID): SenderKeyDistributionMessage = locked(localAddress, distributionId) {
        val record = store.loadSenderKey(localAddress, distributionId)
        val own = record?.states?.firstOrNull { it.isOwn } ?: newOwnState().also {
            store.storeSenderKey(localAddress, distributionId, (record ?: SenderKeyRecord(emptyList())).withState(it))
        }
        own.toDistribution(distributionId)
    }

    /** Starts a new epoch: fresh chain key and signing key; the previous own chain is destroyed. */
    suspend fun rotate(distributionId: UUID): SenderKeyDistributionMessage = locked(localAddress, distributionId) {
        store.loadSenderKey(localAddress, distributionId)?.states?.forEach { it.destroy() }
        val fresh = newOwnState()
        store.storeSenderKey(localAddress, distributionId, SenderKeyRecord(listOf(fresh)))
        fresh.toDistribution(distributionId)
    }

    suspend fun processDistributionMessage(sender: ProtocolAddress, message: SenderKeyDistributionMessage) =
        locked(sender, message.distributionId) {
            val record = store.loadSenderKey(sender, message.distributionId) ?: SenderKeyRecord(emptyList())
            // An epoch we already track is never replaced: a replayed SKDM must not rewind the chain
            // and re-enable consumed message keys.
            if (record.state(message.keyId) != null) return@locked
            val state = SenderKeyState(message.keyId, message.iteration, message.chainKey.copyOf(), message.signingPublic.copyOf(), null)
            store.storeSenderKey(sender, message.distributionId, record.withState(state))
            store.indexSender(sender, message.distributionId, message.keyId)
        }

    suspend fun encrypt(distributionId: UUID, plaintext: ByteArray): ByteArray = locked(localAddress, distributionId) {
        val record = store.loadSenderKey(localAddress, distributionId) ?: throw NoSessionException("no own sender key")
        val state = record.states.firstOrNull { it.isOwn }?.copy() ?: throw NoSessionException("no own sender key")
        val iteration = state.iteration
        val seed = HmacSha256.mac(state.chainKey, MK_CONST)
        advance(state)
        val header = SenderKeyMessage.header(distributionId, state.keyId, iteration)
        val ciphertext = seal(seed, plaintext, header)
        val unsigned = SenderKeyMessage(distributionId, state.keyId, iteration, ciphertext, ByteArray(0))
        val signature = Ed25519.sign(checkNotNull(state.signingPrivate), unsigned.signedPart())
        store.storeSenderKey(localAddress, distributionId, record.replacing(state))
        SenderKeyMessage(distributionId, state.keyId, iteration, ciphertext, signature).serialize()
    }

    /**
     * Decrypts a message from [sender]. Inside a [Redelivery] context the plaintext is stashed with the advanced chain,
     * and a redelivered copy of an already-decrypted envelope is answered from that stash (see [Redelivery]).
     */
    suspend fun decrypt(sender: ProtocolAddress, bytes: ByteArray): ByteArray {
        val message = SenderKeyMessage.deserialize(bytes)
        val redelivery = coroutineContext[Redelivery]
        return locked(sender, message.distributionId) {
            val record = store.loadSenderKey(sender, message.distributionId) ?: throw NoSessionException("no sender key for sender")
            if (redelivery != null && !record.stash.isEmpty()) {
                record.stash.find(redelivery.tag, bytes)?.let { stashed ->
                    redelivery.batch.register(settler, sender to message.distributionId, redelivery.tag)
                    return@locked stashed
                }
            }
            val state = record.state(message.keyId)?.copy() ?: throw NoSessionException("unknown sender key epoch")
            if (!Ed25519.verify(state.signingPublic, message.signedPart(), message.signature)) {
                throw InvalidSignatureException("sender key message signature")
            }
            val seed = messageSeed(state, message.iteration)
            val plaintext = try {
                open(seed, message.ciphertext, message.header)
            } finally {
                wipeAll(seed)
            }
            val advanced = record.replacing(state)
            if (redelivery == null) {
                store.storeSenderKey(sender, message.distributionId, advanced)
            } else {
                val stash = advanced.stash.with(redelivery.tag, bytes, plaintext, clock())
                store.storeSenderKey(sender, message.distributionId, advanced.withStash(stash))
                redelivery.batch.register(settler, sender to message.distributionId, redelivery.tag)
            }
            plaintext
        }
    }

    private val settler = RedeliveryOwner { key, tags ->
        val (sender, distributionId) = key as Pair<*, *>
        if (sender !is ProtocolAddress || distributionId !is UUID) return@RedeliveryOwner
        locked(sender, distributionId) {
            val record = store.loadSenderKey(sender, distributionId) ?: return@locked
            val next = record.stash.without(tags)
            if (next.size != record.stash.size) store.storeSenderKey(sender, distributionId, record.withStash(next))
        }
    }

    /**
     * Decrypts a message whose envelope names no sender (the relay was asked not to stamp one): the sender is the
     * device whose chain [SenderKeyMessage.keyId] we hold and whose signing key verifies the message. A candidate
     * that does not verify is skipped without touching its state, so a chain-id collision cannot corrupt a chain.
     *
     * Chains installed before the sender index existed are found through [fallback] (the devices that may write to
     * the distribution); a hit is indexed, so each such chain takes the slow path once.
     *
     * @throws NoSessionException when no chain we hold produced the message.
     */
    suspend fun decryptUnidentified(
        bytes: ByteArray,
        fallback: suspend () -> Collection<ProtocolAddress> = { emptyList() },
    ): Pair<ProtocolAddress, ByteArray> {
        val message = SenderKeyMessage.deserialize(bytes)
        val indexed = store.sendersOf(message.distributionId, message.keyId)
        var failure: CryptoException? = null
        for (sender in indexed) {
            try {
                return sender to decrypt(sender, bytes)
            } catch (e: InvalidSignatureException) {
                failure = e
            } catch (e: NoSessionException) {
                // A stale index entry: the chain was dropped or replaced.
                failure = failure ?: e
            }
        }
        for (sender in fallback().filter { it !in indexed }) {
            val plaintext = try {
                decrypt(sender, bytes)
            } catch (e: InvalidSignatureException) {
                failure = e
                continue
            } catch (_: NoSessionException) {
                continue
            }
            store.indexSender(sender, message.distributionId, message.keyId)
            return sender to plaintext
        }
        throw failure ?: NoSessionException("no sender holds this sender key chain")
    }

    /** Drops everything we hold from [sender] in this group (member removed or left). */
    suspend fun forgetSender(sender: ProtocolAddress, distributionId: UUID) = locked(sender, distributionId) {
        store.loadSenderKey(sender, distributionId)?.states?.forEach {
            store.unindexSender(sender, distributionId, it.keyId)
            it.destroy()
        }
        store.deleteSenderKey(sender, distributionId)
    }

    private fun messageSeed(state: SenderKeyState, target: Int): ByteArray {
        if (target < state.iteration) {
            return state.skipped.remove(target) ?: throw DuplicateMessageException(target)
        }
        if (target - state.iteration > MAX_FORWARD) throw InvalidMessageException("sender key iteration too far ahead")
        while (state.iteration < target) {
            state.skipped[state.iteration] = HmacSha256.mac(state.chainKey, MK_CONST)
            advance(state)
            while (state.skipped.size > SenderKeyRecord.MAX_SKIPPED) {
                state.skipped.remove(state.skipped.keys.first())?.let { wipeAll(it) }
            }
        }
        val seed = HmacSha256.mac(state.chainKey, MK_CONST)
        advance(state)
        return seed
    }

    private fun advance(state: SenderKeyState) {
        val next = HmacSha256.mac(state.chainKey, CK_CONST)
        wipeAll(state.chainKey)
        state.chainKey = next
        state.iteration += 1
    }

    private fun seal(seed: ByteArray, plaintext: ByteArray, header: ByteArray): ByteArray {
        val (key, nonce) = Hkdf.deriveSplit(seed, null, INFO, 32, 12)
        return AesGcm.encrypt(key, nonce, plaintext, header).also { wipeAll(key, seed) }
    }

    private fun open(seed: ByteArray, ciphertext: ByteArray, header: ByteArray): ByteArray {
        val (key, nonce) = Hkdf.deriveSplit(seed, null, INFO, 32, 12)
        return try {
            AesGcm.decrypt(key, nonce, ciphertext, header)
        } finally {
            wipeAll(key)
        }
    }

    private fun newOwnState(): SenderKeyState {
        val signing = Ed25519.generateKeyPair(random)
        val keyId = random.nextInt(Int.MAX_VALUE - 1) + 1
        return SenderKeyState(keyId, 0, CryptoRandom.bytes(32, random), signing.publicKey, signing.privateKey)
    }

    private fun SenderKeyState.toDistribution(id: UUID) =
        SenderKeyDistributionMessage(id, keyId, iteration, chainKey.copyOf(), signingPublic.copyOf())

    companion object {
        const val MAX_FORWARD = 2000
        private const val INFO = "Aether_SenderKey_Message"
        private val MK_CONST = byteArrayOf(0x01)
        private val CK_CONST = byteArrayOf(0x02)
    }
}
