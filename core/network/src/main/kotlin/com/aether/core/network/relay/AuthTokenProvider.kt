package com.aether.core.network.relay

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.network.http.AetherHttpStack
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.NetworkConfig
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Supplies the relay bearer token (an EdDSA JWT bound to this device). */
fun interface AuthTokenProvider {
    /** Returns a valid token; [forceRefresh] after the server rejected the cached one. */
    suspend fun token(forceRefresh: Boolean): String
}

/** This device's registration and its Ed25519 device-auth key (held by the auth layer, never exported). */
interface DeviceCredentials {
    /** Account id (26-char ULID). */
    suspend fun userId(): Ulid

    suspend fun deviceId(): Int

    /** Ed25519 signature over [message] with the device auth key registered at `/v1/devices`. */
    suspend fun sign(message: ByteArray): ByteArray

    /** The server says this registration does not exist any more. */
    fun onUnknownDevice() = Unit
}

class AuthenticationException(message: String) : IOException(message)

/**
 * A device access token with its subject and expiry, as persisted by [AuthTokenCache]. The subject lets a cache
 * entry written for a previous registration (other account or device) be ignored instead of replayed.
 */
class CachedAuthToken(val userId: Ulid, val deviceId: Int, val token: String, val expiresAtMillis: Long) {
    override fun toString(): String = "CachedAuthToken(device=$deviceId, expiresAt=$expiresAtMillis, token=[REDACTED])"
}

/**
 * Optional persistence for device tokens (bound by the account layer, encrypted at rest) so a process restart does not
 * cost a challenge–response round trip before the relay can reconnect.
 */
interface AuthTokenCache {
    suspend fun loadToken(): CachedAuthToken?

    suspend fun storeToken(token: CachedAuthToken)

    suspend fun clearToken()
}

/**
 * The gateway's challenge–response token flow (`backend/internal/auth`):
 * `POST /v1/auth/challenge {user_id, device_id}` → `{nonce}`; the device signs
 * `"AETHER-AUTH-V1" ‖ nonce ‖ user id (16 bytes) ‖ device id (1 byte)` and exchanges it at
 * `POST /v1/auth/token {user_id, device_id, nonce, signature}` → `{access_token, expires_in}`.
 * Tokens are cached (in memory and, when an [AuthTokenCache] is bound, encrypted on disk) until one minute before
 * expiry, and only for the registration they were issued to.
 */
class DeviceTokenAuthenticator(
    private val http: AetherHttpStack,
    private val config: NetworkConfig,
    private val credentials: DeviceCredentials,
    private val clock: Clock,
    private val persistent: AuthTokenCache? = null,
) : AuthTokenProvider {
    private val mutex = Mutex()
    private var cached: CachedAuthToken? = null
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class DeviceRef(@SerialName("user_id") val userId: String, @SerialName("device_id") val deviceId: Int)

    @Serializable
    private data class Challenge(val nonce: String, @SerialName("expires_in") val expiresIn: Int = 0)

    @Serializable
    private data class TokenRequest(
        @SerialName("user_id") val userId: String,
        @SerialName("device_id") val deviceId: Int,
        val nonce: String,
        val signature: String,
    )

    @Serializable
    private data class TokenResponse(@SerialName("access_token") val accessToken: String, @SerialName("expires_in") val expiresIn: Long)

    override suspend fun token(forceRefresh: Boolean): String = mutex.withLock {
        val user = credentials.userId()
        val device = credentials.deviceId()
        if (!forceRefresh) {
            usable(cached, user, device)?.let { return@withLock it.token }
            usable(persistent?.loadToken(), user, device)?.let {
                cached = it
                return@withLock it.token
            }
        }
        val ref = DeviceRef(user.toString(), device)
        val asked = post("v1/auth/challenge", json.encodeToString(DeviceRef.serializer(), ref), credentials::onUnknownDevice)
        val challenge = parse<Challenge>("v1/auth/challenge", asked)
        val nonce = decodeNonce(challenge.nonce)
        val signature = credentials.sign(authMessage(nonce, user, device))
        val body = json.encodeToString(
            TokenRequest.serializer(),
            TokenRequest(ref.userId, device, challenge.nonce, Base64.getEncoder().encodeToString(signature)),
        )
        val response = parse<TokenResponse>("v1/auth/token", post("v1/auth/token", body))
        if (response.accessToken.isEmpty() || response.expiresIn <= 0) {
            throw AuthenticationException("v1/auth/token returned an unusable token")
        }
        val fresh = CachedAuthToken(
            userId = user,
            deviceId = device,
            token = response.accessToken,
            expiresAtMillis = clock.nowMillis() + (response.expiresIn * MILLIS - REFRESH_MARGIN_MS).coerceAtLeast(0),
        )
        cached = fresh
        persistent?.storeToken(fresh)
        response.accessToken
    }

    private fun usable(token: CachedAuthToken?, user: Ulid, device: Int): CachedAuthToken? =
        token?.takeIf { it.userId == user && it.deviceId == device && clock.nowMillis() < it.expiresAtMillis }

    /**
     * A gateway (or a captive portal in front of it) answering 200 with an unexpected body is a failed exchange, not a
     * programming error: surface it as an [IOException] so callers retry with backoff instead of crashing.
     */
    private inline fun <reified T> parse(path: String, body: String): T = try {
        json.decodeFromString<T>(body)
    } catch (_: SerializationException) {
        throw AuthenticationException("$path returned a malformed body")
    } catch (_: IllegalArgumentException) {
        throw AuthenticationException("$path returned a malformed body")
    }

    private fun decodeNonce(encoded: String): ByteArray {
        val nonce = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            throw AuthenticationException("v1/auth/challenge returned a malformed nonce")
        }
        if (nonce.size < MIN_NONCE_BYTES) throw AuthenticationException("v1/auth/challenge returned a short nonce")
        return nonce
    }

    private suspend fun post(path: String, body: String, onUnauthorized: () -> Unit = {}): String {
        val response = http.client().execute(
            HttpRequest("POST", config.url(path), body = body.toByteArray(), contentType = "application/json"),
        )
        if (response.code == UNAUTHORIZED) onUnauthorized()
        if (!response.isSuccessful) throw AuthenticationException("$path failed with ${response.code}")
        return response.body.decodeToString()
    }

    companion object {
        private val DOMAIN = "AETHER-AUTH-V1".toByteArray()
        private const val MILLIS = 1_000L
        private const val UNAUTHORIZED = 401
        private const val REFRESH_MARGIN_MS = 60_000L
        private const val MIN_NONCE_BYTES = 16

        /** Bit-for-bit `auth.DeviceAuthMessage` of the Go backend. */
        fun authMessage(nonce: ByteArray, user: Ulid, deviceId: Int): ByteArray {
            require(deviceId in 1..MAX_DEVICE_ID)
            return DOMAIN + nonce + user.toBytes() + byteArrayOf(deviceId.toByte())
        }

        private const val MAX_DEVICE_ID = 255
    }
}
