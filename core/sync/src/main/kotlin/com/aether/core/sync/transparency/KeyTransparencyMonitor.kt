package com.aether.core.sync.transparency

import com.aether.core.common.ConstantTime
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.crypto.transparency.BlobKtStateStore
import com.aether.core.crypto.transparency.IdentityKeyProof
import com.aether.core.crypto.transparency.KeyTransparencyVerifier
import com.aether.core.crypto.transparency.KtVerification
import com.aether.core.crypto.transparency.SignedLogHead
import com.aether.core.crypto.util.MerkleTree
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One gateway answer: the log's key, its signed head and the proofs for one account. */
class KtAnswer(
    val logKey: ByteArray,
    val head: ByteArray,
    val leafIndex: Long,
    val inclusion: List<ByteArray>,
    val consistency: List<ByteArray>,
)

fun interface KtProofSource {
    /** Proofs for [user]'s current identity, consistent from [since] leaves; null when the gateway keeps no log. */
    suspend fun fetch(user: String, since: Long): KtAnswer?
}

fun interface KtConsistencySource {
    /** RFC 6962 consistency proof from the tree of [from] leaves to the tree of [to]; null when the gateway has none. */
    suspend fun consistency(from: Long, to: Long): List<ByteArray>?
}

/**
 * `GET /v1/kt/{user}?since=N` and `GET /v1/kt/consistency?from=A&to=B` (Rust gateway). 404 (no log, or the account
 * is not in it) and 503 mean "no answer".
 */
class HttpKtApi(private val http: AuthenticatedHttp) : KtProofSource, KtConsistencySource {
    @Serializable
    private data class Body(
        @SerialName("log_key") val logKey: String,
        @SerialName("head") val head: String,
        @SerialName("leaf_index") val leafIndex: Long,
        @SerialName("inclusion") val inclusion: List<String>,
        @SerialName("consistency") val consistency: List<String>,
    )

    @Serializable
    private data class Consistency(@SerialName("consistency") val consistency: List<String>)

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun fetch(user: String, since: Long): KtAnswer? {
        val response = get("/v1/kt/$user?since=$since") ?: return null
        return try {
            val b = json.decodeFromString(Body.serializer(), response.body.decodeToString())
            val d = Base64.getDecoder()
            KtAnswer(d.decode(b.logKey), d.decode(b.head), b.leafIndex, b.inclusion.map(d::decode), b.consistency.map(d::decode))
        } catch (e: IllegalArgumentException) {
            throw IOException("malformed key-transparency answer", e)
        }
    }

    override suspend fun consistency(from: Long, to: Long): List<ByteArray>? {
        val response = get("/v1/kt/consistency?from=$from&to=$to") ?: return null
        return try {
            json.decodeFromString(Consistency.serializer(), response.body.decodeToString()).consistency.map(Base64.getDecoder()::decode)
        } catch (e: IllegalArgumentException) {
            throw IOException("malformed key-transparency consistency proof", e)
        }
    }

    private suspend fun get(path: String) = try {
        http.execute(HttpRequest.get(http.url(path), category = TrafficCategory.SYNC))
    } catch (e: ApiException) {
        if (e.status != NOT_FOUND && e.status != UNAVAILABLE) throw e
        null
    }

    private companion object {
        const val NOT_FOUND = 404
        const val UNAVAILABLE = 503
    }
}

/** A key-transparency check of [user]'s identity, or of a log head [user] gossiped ([gossip]). */
class KtCheck(val user: String, val result: KtVerification, val gossip: Boolean = false)

/** Log-head gossip between contacts, piggybacked on 1:1 messages (`Content.kt_head`). */
interface KtHeadGossip {
    /** The serialized head to attach to a message for [peers], or null when none of them is due one. */
    suspend fun headFor(peers: Collection<String>): ByteArray?

    /** A head [user] sent; checked later, off the receive path. Never suspends. */
    fun received(user: String, head: ByteArray)
}

/**
 * Checks contacts' identity keys against the gateway's key-transparency log (gap G13): the identity this device
 * is about to trust must be in an append-only log whose signed heads only ever extend the last head this device
 * accepted, so a server that hands one user a substituted key has to put it in the log everyone else audits, or fork
 * the log, which the next check detects ([KeyTransparencyVerifier]).
 *
 * The log key is pinned on first use; a different key later is reported as [KtVerification.Reason.BAD_SIGNATURE].
 * Results (verified and failed) are published on [checks] for the security audit log. Network failures and gateways
 * without a log produce no result: the check is advisory and never blocks a session.
 *
 * Head gossip closes the remaining hole, a gateway that keeps each user on a consistent but *different* log (a split
 * view): each device sends its newest trusted head to a contact ([headFor], at most once a day per contact and only when
 * it changed) and checks the heads contacts send ([received], drained by [runGossip]). Both heads are signed by the
 * pinned log key, so the same tree size with two roots proves the fork outright, and otherwise the gateway must produce a
 * consistency proof between the two sizes that verifies against both signed roots. A newer head that checks out becomes
 * the trusted head.
 */
class KeyTransparencyMonitor(
    private val source: KtProofSource,
    private val blobs: SecureBlobStore,
    private val clock: Clock,
    private val consistency: KtConsistencySource? = null,
) : KtHeadGossip {
    private val mutex = Mutex()
    private val state = BlobKtStateStore(blobs)
    private val _checks = MutableSharedFlow<KtCheck>(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val inbox = Channel<Pair<String, ByteArray>>(GOSSIP_INBOX, BufferOverflow.DROP_OLDEST)
    private val gossiped = ConcurrentHashMap<String, Gossiped>()

    private class Gossiped(val epoch: Long, val atMillis: Long)

    val checks: SharedFlow<KtCheck> = _checks.asSharedFlow()

    override suspend fun headFor(peers: Collection<String>): ByteArray? {
        if (consistency == null) return null
        val now = clock.nowMillis()
        // Cheap test first (this runs for every send): nobody is due within a day of their last head.
        val candidates = peers.filter { peer -> gossiped[peer].let { it == null || now - it.atMillis >= GOSSIP_INTERVAL_MS } }
        if (candidates.isEmpty()) return null
        // Not under the mutex: a gossip check holding it may be waiting on the network, and sends must not.
        val head = state.lastTrustedHead() ?: return null
        val due = candidates.filter { peer -> gossiped[peer].let { it == null || it.epoch != head.epoch } }
        // Peers that already hold this head are not due again for another day; the others get it now.
        candidates.forEach { gossiped[it] = Gossiped(head.epoch, now) }
        return if (due.isEmpty()) null else head.serialize()
    }

    override fun received(user: String, head: ByteArray) {
        if (consistency != null && head.size <= MAX_HEAD_BYTES) inbox.trySend(user to head)
    }

    /** Checks gossiped heads as they arrive; run it in the process scope. */
    suspend fun runGossip() {
        for ((user, head) in inbox) gossip(user, head)
    }

    /** Compares a head [user] gossiped with the trusted head; null when no verdict could be reached. */
    suspend fun gossip(user: String, bytes: ByteArray): KtVerification? = mutex.withLock {
        val pinned = blobs.read(LOG_KEY_BLOB) ?: return@withLock null
        val head = try {
            SignedLogHead.deserialize(bytes)
        } catch (_: CryptoException) {
            return@withLock null
        }
        // An unsigned or foreign head proves nothing about this log: ignore it rather than raise an alarm a peer forged.
        if (head.rootHash.size != HASH_BYTES || !head.verifySignature(pinned)) return@withLock null
        val trusted = state.lastTrustedHead() ?: return@withLock null
        val result = compare(trusted, head) ?: return@withLock null
        if (result is KtVerification.Failed) SafeLogger.e(TAG) { "gossiped key-transparency head conflicts: ${result.reason}" }
        _checks.tryEmit(KtCheck(user, result, gossip = true))
        result
    }

    private suspend fun compare(trusted: SignedLogHead, head: SignedLogHead): KtVerification? {
        if (head.treeSize == trusted.treeSize || head.epoch == trusted.epoch) {
            val same = head.treeSize == trusted.treeSize && head.epoch == trusted.epoch &&
                ConstantTime.equals(head.rootHash, trusted.rootHash)
            return if (same) KtVerification.Verified(trusted.epoch) else KtVerification.Failed(KtVerification.Reason.EQUIVOCATION)
        }
        val (older, newer) = if (head.treeSize < trusted.treeSize) head to trusted else trusted to head
        if (older.epoch > newer.epoch) return KtVerification.Failed(KtVerification.Reason.EQUIVOCATION)
        val proof = try {
            consistency?.consistency(older.treeSize, newer.treeSize)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "key-transparency consistency proof unavailable" }
            null
        } ?: return null
        val consistent = proof.all { it.size == HASH_BYTES } &&
            MerkleTree.verifyConsistency(older.treeSize, newer.treeSize, older.rootHash, newer.rootHash, proof)
        if (!consistent) return KtVerification.Failed(KtVerification.Reason.INCONSISTENT_LOG)
        if (newer === head && clock.nowMillis() - head.timestampMillis <= MAX_HEAD_AGE_MS) state.saveTrustedHead(head)
        return KtVerification.Verified(newer.epoch)
    }

    /** Checks [identity] for [user]; null when no verdict could be reached. */
    suspend fun check(user: String, identity: IdentityKey): KtVerification? = mutex.withLock {
        val since = state.lastTrustedHead()?.treeSize ?: 0L
        val answer = try {
            source.fetch(user, since)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "key-transparency proof unavailable" }
            null
        } ?: return@withLock null
        val result = verify(user, identity, answer)
        if (result is KtVerification.Failed) SafeLogger.e(TAG) { "key-transparency check failed: ${result.reason}" }
        _checks.tryEmit(KtCheck(user, result))
        result
    }

    private suspend fun verify(user: String, identity: IdentityKey, answer: KtAnswer): KtVerification {
        if (answer.logKey.size != Ed25519.PUBLIC_KEY_BYTES) return KtVerification.Failed(KtVerification.Reason.BAD_SIGNATURE)
        val pinned = blobs.read(LOG_KEY_BLOB) ?: answer.logKey.also { blobs.write(LOG_KEY_BLOB, it) }
        if (!ConstantTime.equals(pinned, answer.logKey)) return KtVerification.Failed(KtVerification.Reason.BAD_SIGNATURE)
        val head = try {
            SignedLogHead.deserialize(answer.head)
        } catch (_: CryptoException) {
            return KtVerification.Failed(KtVerification.Reason.BAD_SIGNATURE)
        }
        if (answer.inclusion.any { it.size != HASH_BYTES } || answer.consistency.any { it.size != HASH_BYTES }) {
            return KtVerification.Failed(KtVerification.Reason.NOT_INCLUDED)
        }
        val proof = IdentityKeyProof(head, answer.leafIndex, answer.inclusion, answer.consistency)
        return KeyTransparencyVerifier(pinned, state, clock).verify(user, identity, proof)
    }

    private companion object {
        const val LOG_KEY_BLOB = "kt_log_key"
        const val HASH_BYTES = 32
        const val BUFFER = 64
        const val GOSSIP_INBOX = 16
        const val GOSSIP_INTERVAL_MS = 24 * 60 * 60 * 1000L
        const val MAX_HEAD_AGE_MS = 7 * GOSSIP_INTERVAL_MS
        const val MAX_HEAD_BYTES = 256
        const val TAG = "KeyTransparency"
    }
}
