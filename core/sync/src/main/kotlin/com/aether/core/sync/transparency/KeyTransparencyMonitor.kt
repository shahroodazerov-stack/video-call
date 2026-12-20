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
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.channels.BufferOverflow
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

/** `GET /v1/kt/{user}?since=N` (Rust gateway). 404 (no log, or the account is not in it) and 503 mean "no answer". */
class HttpKtApi(private val http: AuthenticatedHttp) : KtProofSource {
    @Serializable
    private data class Body(
        @SerialName("log_key") val logKey: String,
        @SerialName("head") val head: String,
        @SerialName("leaf_index") val leafIndex: Long,
        @SerialName("inclusion") val inclusion: List<String>,
        @SerialName("consistency") val consistency: List<String>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun fetch(user: String, since: Long): KtAnswer? {
        val response = try {
            http.execute(HttpRequest.get(http.url("/v1/kt/$user?since=$since"), category = TrafficCategory.SYNC))
        } catch (e: ApiException) {
            if (e.status == NOT_FOUND || e.status == UNAVAILABLE) return null
            throw e
        }
        return try {
            val b = json.decodeFromString(Body.serializer(), response.body.decodeToString())
            val d = Base64.getDecoder()
            KtAnswer(d.decode(b.logKey), d.decode(b.head), b.leafIndex, b.inclusion.map(d::decode), b.consistency.map(d::decode))
        } catch (e: IllegalArgumentException) {
            throw IOException("malformed key-transparency answer", e)
        }
    }

    private companion object {
        const val NOT_FOUND = 404
        const val UNAVAILABLE = 503
    }
}

/** A key-transparency check of [user]'s identity. */
class KtCheck(val user: String, val result: KtVerification)

/**
 * Checks contacts' identity keys against the gateway's key-transparency log (gap G13): the identity this device
 * is about to trust must be in an append-only log whose signed heads only ever extend the last head this device
 * accepted, so a server that hands one user a substituted key has to put it in the log everyone else audits, or fork
 * the log, which the next check detects ([KeyTransparencyVerifier]).
 *
 * The log key is pinned on first use; a different key later is reported as [KtVerification.Reason.BAD_SIGNATURE].
 * Results (verified and failed) are published on [checks] for the security audit log. Network failures and gateways
 * without a log produce no result: the check is advisory and never blocks a session.
 */
class KeyTransparencyMonitor(
    private val source: KtProofSource,
    private val blobs: SecureBlobStore,
    private val clock: Clock,
) {
    private val mutex = Mutex()
    private val state = BlobKtStateStore(blobs)
    private val _checks = MutableSharedFlow<KtCheck>(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val checks: SharedFlow<KtCheck> = _checks.asSharedFlow()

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
        const val TAG = "KeyTransparency"
    }
}
