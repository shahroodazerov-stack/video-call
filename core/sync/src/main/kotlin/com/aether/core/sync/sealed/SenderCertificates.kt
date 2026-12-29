package com.aether.core.sync.sealed

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.crypto.sealed.SenderCertificate
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import com.aether.core.network.relay.DeviceCredentials
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A sender certificate as the gateway issued it, before any validation. */
class IssuedSenderCertificate(val certificate: ByteArray, val trustRoot: ByteArray, val expiresAtMillis: Long) {
    override fun toString(): String = "IssuedSenderCertificate(expiresAt=$expiresAtMillis)"
}

fun interface SenderCertificateSource {
    /** A fresh certificate for this device, or null when the gateway does not offer sealed sender. */
    suspend fun fetch(): IssuedSenderCertificate?
}

/** `GET /v1/certificate/sender`; 503 (not configured) and 409 (no agreement key published yet) mean "not now". */
class HttpSenderCertificateApi(private val http: AuthenticatedHttp) : SenderCertificateSource {
    @Serializable
    private data class Body(
        @SerialName("certificate") val certificate: String,
        @SerialName("trust_root") val trustRoot: String,
        @SerialName("expires_at") val expiresAt: Long,
    )

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun fetch(): IssuedSenderCertificate? {
        val response = try {
            http.execute(HttpRequest.get(http.url(PATH), category = TrafficCategory.SYNC))
        } catch (e: ApiException) {
            // 404: a gateway without sealed sender; 409/503: not for this account or not configured yet.
            if (e.status in NOT_OFFERED) return null
            throw e
        }
        return try {
            val body = json.decodeFromString(Body.serializer(), response.body.decodeToString())
            val b64 = Base64.getDecoder()
            IssuedSenderCertificate(b64.decode(body.certificate), b64.decode(body.trustRoot), body.expiresAt)
        } catch (e: IllegalArgumentException) {
            throw IOException("malformed sender certificate answer", e)
        }
    }

    private companion object {
        const val PATH = "/v1/certificate/sender"
        val NOT_OFFERED = setOf(404, 409, 503)
    }
}

/**
 * This device's sealed-sender certificate and the gateway's pinned trust root.
 *
 * The trust root is pinned on first use (it is generated once per deployment and never rotates; the server key under
 * it may). A different root later disables sealed sender instead of being accepted, so a substituted root cannot
 * vouch for forged senders. Every fetched certificate must chain to the pinned root and name exactly this account,
 * device and identity key before it is used. A restored certificate must pass the same checks. Renew [RENEW_BEFORE_MS] before
 * they expire; failures back off for [RETRY_MS] so sending never stalls on the endpoint, it just goes out identified.
 */
class SenderCertificates(
    private val source: SenderCertificateSource,
    private val blobs: SecureBlobStore,
    private val identity: IdentityStore,
    private val credentials: DeviceCredentials,
    private val clock: Clock,
) {
    private val mutex = Mutex()

    @Volatile private var cached: SenderCertificate? = null

    @Volatile private var retryAt = 0L
    private var restored = false

    /** A certificate valid for at least [MIN_VALIDITY_MS], or null when sealed sender is unavailable right now. */
    suspend fun current(): SenderCertificate? {
        fresh(clock.nowMillis())?.let { return it }
        return mutex.withLock {
            val now = clock.nowMillis()
            fresh(now)?.let { return@withLock it }
            if (!restored) {
                restore(now)
                restored = true
                fresh(now)?.let { return@withLock it }
            }
            if (now >= retryAt) {
                runCatching { refresh(now) }.onFailure { e ->
                    if (e !is IOException && e !is CryptoException) throw e
                    SafeLogger.w(TAG, e) { "sender certificate unavailable" }
                    retryAt = now + RETRY_MS
                }
            }
            cached?.takeIf { it.expiresAtMillis - now > MIN_VALIDITY_MS }
        }
    }

    /** The pinned trust root, fetching a certificate first if none was pinned yet; null when unavailable. */
    suspend fun trustRoot(): ByteArray? = blobs.read(ROOT_BLOB) ?: run {
        current()
        blobs.read(ROOT_BLOB)
    }

    private fun fresh(now: Long): SenderCertificate? = cached?.takeIf { it.expiresAtMillis - now > RENEW_BEFORE_MS }

    private suspend fun refresh(now: Long) {
        val issued = source.fetch()
        if (issued == null) {
            retryAt = now + RETRY_MS
            return
        }
        if (issued.trustRoot.size != Ed25519.PUBLIC_KEY_BYTES) throw MalformedDataException("trust root size")
        val pinned = blobs.read(ROOT_BLOB) ?: issued.trustRoot.also { blobs.write(ROOT_BLOB, it) }
        if (!pinned.contentEquals(issued.trustRoot)) {
            SafeLogger.e(TAG) { "the gateway presented a different sealed-sender trust root; sealed sender stays off" }
            retryAt = now + ROOT_MISMATCH_RETRY_MS
            return
        }
        cached = validated(issued.certificate, pinned, now)
        retryAt = 0
        try {
            blobs.write(CERTIFICATE_BLOB, issued.certificate)
        } catch (_: IOException) {
            SafeLogger.w(TAG) { "sender certificate could not be cached" }
        }
    }

    // The cache never establishes trust. Missing pins and stale or mismatched
    // certificates go through ordinary issuance, with no additional grace.
    private suspend fun restore(now: Long) {
        try {
            val pinned = blobs.read(ROOT_BLOB) ?: return
            if (pinned.size != Ed25519.PUBLIC_KEY_BYTES) return
            val encoded = blobs.read(CERTIFICATE_BLOB) ?: return
            cached = validated(encoded, pinned, now).takeIf { it.expiresAtMillis - now > RENEW_BEFORE_MS }
        } catch (_: IOException) {
            SafeLogger.w(TAG) { "sender certificate cache unavailable" }
        } catch (_: CryptoException) {
            SafeLogger.d(TAG) { "sender certificate needs renewal" }
        }
    }

    private suspend fun validated(encoded: ByteArray, pinned: ByteArray, now: Long): SenderCertificate {
        val certificate = SenderCertificate.deserialize(encoded)
        certificate.validate(pinned, now)
        val mine = certificate.senderAccountId == credentials.userId().toString() &&
            certificate.senderDeviceId == credentials.deviceId() &&
            certificate.senderIdentity == identity.getIdentityKeyPair().publicKey
        if (!mine) throw MalformedDataException("sender certificate names another device")
        return certificate
    }

    companion object {
        const val RENEW_BEFORE_MS = 6 * 3_600_000L
        const val MIN_VALIDITY_MS = 10 * 60_000L
        const val RETRY_MS = 5 * 60_000L
        const val ROOT_MISMATCH_RETRY_MS = 3_600_000L
        private const val CERTIFICATE_BLOB = "sealed_sender_certificate"
        private const val ROOT_BLOB = "sealed_sender_trust_root"
        private const val TAG = "SenderCertificates"
    }
}
