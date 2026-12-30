package com.aether.core.sync.account

import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.http.TrafficCategory
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Key material a (re-)registering device presents (`registrationBody` of `backend/internal/auth/http.go`). */
class DeviceRegistrationRequest(
    val identityKey: ByteArray,
    val identityAgreementKey: ByteArray,
    val identityAgreementSignature: ByteArray,
    val authKey: ByteArray,
    val registrationId: Int,
)

/** The server's answer to a successful registration. */
data class RegisteredDevice(val userId: String, val deviceId: Int)

/** Single-use PoW challenge returned by `POST /v1/auth/anonymous/challenge`. */
class AnonymousChallenge(
    val challenge: ByteArray,
    val difficultyBits: Int,
    val expiresInSeconds: Long,
)

/**
 * Proof-of-work solver and verifier matching `backend-rs/crates/auth` (`ANONYMOUS_POW_DIFFICULTY_BITS`):
 * `SHA-256("AETHER-ANON-POW-V1" || challenge || authKey || nonce_be)` with at least `difficultyBits` leading zero bits.
 */
object AnonymousPow {
    private val DOMAIN = "AETHER-ANON-POW-V1".toByteArray(Charsets.US_ASCII)
    private const val EXPECTED_KEY_BYTES = 32
    private const val MAX_DIFFICULTY_BITS = 32
    private const val NONCE_BYTES = 8
    private const val BITS_PER_BYTE = 8
    private const val INT_EXTRA_BITS = 24
    private const val BYTE_MASK = 0xFF

    fun verify(challenge: ByteArray, authKey: ByteArray, powNonce: Long, difficultyBits: Int): Boolean {
        if (challenge.size != EXPECTED_KEY_BYTES || authKey.size != EXPECTED_KEY_BYTES) return false
        if (difficultyBits < 0 || difficultyBits > MAX_DIFFICULTY_BITS) return false
        val md = MessageDigest.getInstance("SHA-256")
        md.update(DOMAIN)
        md.update(challenge)
        md.update(authKey)
        md.update(longToBigEndian(powNonce))
        return leadingZeroBits(md.digest()) >= difficultyBits
    }

    fun solve(challenge: ByteArray, authKey: ByteArray, difficultyBits: Int): Long {
        require(challenge.size == EXPECTED_KEY_BYTES && authKey.size == EXPECTED_KEY_BYTES) {
            "challenge and authKey must be 32 bytes"
        }
        require(difficultyBits in 0..MAX_DIFFICULTY_BITS) { "difficultyBits out of range: $difficultyBits" }
        val prefix = ByteArray(DOMAIN.size + challenge.size + authKey.size)
        System.arraycopy(DOMAIN, 0, prefix, 0, DOMAIN.size)
        System.arraycopy(challenge, 0, prefix, DOMAIN.size, challenge.size)
        System.arraycopy(authKey, 0, prefix, DOMAIN.size + challenge.size, authKey.size)
        val md = MessageDigest.getInstance("SHA-256")
        val nonceBuf = ByteArray(NONCE_BYTES)
        var nonce = 0L
        while (true) {
            writeBigEndian(nonce, nonceBuf)
            md.reset()
            md.update(prefix)
            md.update(nonceBuf)
            if (leadingZeroBits(md.digest()) >= difficultyBits) return nonce
            nonce++
        }
    }

    private fun longToBigEndian(value: Long): ByteArray = ByteArray(NONCE_BYTES).also { writeBigEndian(value, it) }

    private fun writeBigEndian(value: Long, dst: ByteArray) {
        for (i in 0 until NONCE_BYTES) {
            dst[i] = (value ushr ((NONCE_BYTES - 1 - i) * BITS_PER_BYTE)).toByte()
        }
    }

    private fun leadingZeroBits(digest: ByteArray): Int {
        var bits = 0
        for (byte in digest) {
            val v = byte.toInt() and BYTE_MASK
            if (v == 0) {
                bits += BITS_PER_BYTE
            } else {
                bits += Integer.numberOfLeadingZeros(v) - INT_EXTRA_BITS
                break
            }
        }
        return bits
    }
}

/**
 * The phase-009 account endpoints of the gateway (`backend/internal/auth`). Registration endpoints are anonymous and
 * go straight to the HTTP stack; device-registry and push endpoints use the device's bearer token ([authed]).
 * Non-2xx answers surface as [ApiException] with the backend's error code (`bad_code`, `rate_limited`,
 * `identity_mismatch`, `device_limit`, `otp_unavailable`, ...).
 */
class HttpAccountApi(
    private val clientSource: suspend () -> AetherHttpClient,
    private val config: NetworkConfig,
    private val authed: AuthenticatedHttp,
) : LinkGateway {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    suspend fun startPhone(phone: String): PhoneVerification {
        val reply = anonymous("v1/auth/phone/start", PhoneStart(phone), PhoneStart.serializer(), PhoneStarted.serializer())
        return PhoneVerification(reply.sessionId, reply.expiresIn, phone)
    }

    /**
     * Completes phone registration. [registrationLock] is the 32-byte Two-Step Verification token; it is required
     * (HTTP 423, `registration_locked`) when the number's account has a registration lock.
     */
    suspend fun verifyPhone(
        sessionId: String,
        code: String,
        registration: DeviceRegistrationRequest,
        registrationLock: ByteArray? = null,
    ): RegisteredDevice {
        val r = registration.wire()
        val body = PhoneVerify(
            sessionId,
            code,
            r.identityKey,
            r.agreementKey,
            r.agreementSignature,
            r.authKey,
            r.registrationId,
            registrationLock?.let(::enc),
        )
        return anonymous("v1/auth/phone/verify", body, PhoneVerify.serializer(), Registered.serializer()).toDevice()
    }

    suspend fun startPasskeyRegistration(): PasskeyCreationOptions {
        val reply = anonymous("v1/auth/passkey/register/start", Empty(), Empty.serializer(), PasskeyRegisterStarted.serializer())
        return PasskeyCreationOptions(b64(reply.challenge), reply.rpId, reply.userId, b64(reply.userHandle))
    }

    suspend fun finishPasskeyRegistration(
        options: PasskeyCreationOptions,
        attestation: PasskeyAttestation,
        registration: DeviceRegistrationRequest,
    ): RegisteredDevice {
        val r = registration.wire()
        val body = PasskeyRegisterFinish(
            challenge = enc(options.challenge),
            credentialId = enc(attestation.credentialId),
            clientDataJson = enc(attestation.clientDataJson),
            attestationObject = enc(attestation.attestationObject),
            identityKey = r.identityKey,
            identityAgreementKey = r.agreementKey,
            identityAgreementSignature = r.agreementSignature,
            authKey = r.authKey,
            registrationId = r.registrationId,
        )
        return anonymous("v1/auth/passkey/register/finish", body, PasskeyRegisterFinish.serializer(), Registered.serializer()).toDevice()
    }

    suspend fun startPasskeyLogin(): PasskeyAssertionOptions {
        val reply = anonymous("v1/auth/passkey/login/start", Empty(), Empty.serializer(), PasskeyLoginStarted.serializer())
        return PasskeyAssertionOptions(b64(reply.challenge), reply.rpId)
    }

    suspend fun finishPasskeyLogin(
        options: PasskeyAssertionOptions,
        assertion: PasskeyAssertion,
        registration: DeviceRegistrationRequest,
    ): RegisteredDevice {
        val r = registration.wire()
        val body = PasskeyLoginFinish(
            challenge = enc(options.challenge),
            credentialId = enc(assertion.credentialId),
            clientDataJson = enc(assertion.clientDataJson),
            authenticatorData = enc(assertion.authenticatorData),
            signature = enc(assertion.signature),
            identityKey = r.identityKey,
            identityAgreementKey = r.agreementKey,
            identityAgreementSignature = r.agreementSignature,
            authKey = r.authKey,
            registrationId = r.registrationId,
        )
        return anonymous("v1/auth/passkey/login/finish", body, PasskeyLoginFinish.serializer(), Registered.serializer()).toDevice()
    }

    /** `POST /v1/auth/anonymous/challenge`: single-use PoW challenge for phone-less blackout registration. */
    suspend fun startAnonymousRegistration(): AnonymousChallenge {
        val reply = anonymous(
            "v1/auth/anonymous/challenge",
            Empty(),
            Empty.serializer(),
            AnonymousChallengeReply.serializer(),
        )
        return AnonymousChallenge(
            challenge = b64(reply.challenge),
            difficultyBits = reply.difficultyBits,
            expiresInSeconds = reply.expiresIn,
        )
    }

    /** `POST /v1/auth/anonymous/register`: creates a phone-less account using the solved PoW nonce. */
    suspend fun finishAnonymousRegistration(
        challenge: ByteArray,
        powNonce: Long,
        registration: DeviceRegistrationRequest,
        username: String? = null,
        deliveryKey: ByteArray? = null,
    ): RegisteredDevice {
        val r = registration.wire()
        val body = AnonymousRegisterBody(
            challenge = enc(challenge),
            powNonce = powNonce,
            username = username?.trim()?.takeIf { it.isNotEmpty() },
            deliveryKey = deliveryKey?.let(::enc),
            identityKey = r.identityKey,
            identityAgreementKey = r.agreementKey,
            identityAgreementSignature = r.agreementSignature,
            authKey = r.authKey,
            registrationId = r.registrationId,
        )
        return anonymous(
            "v1/auth/anonymous/register",
            body,
            AnonymousRegisterBody.serializer(),
            Registered.serializer(),
        ).toDevice()
    }

    /** `POST /v1/auth/passcode/register`: creates an account using the server's join passcode (Argon2id verified server-side). */
    suspend fun finishPasscodeRegistration(
        passcode: String,
        registration: DeviceRegistrationRequest,
        username: String? = null,
        deliveryKey: ByteArray? = null,
    ): RegisteredDevice {
        val r = registration.wire()
        val body = PasscodeRegisterBody(
            passcode = passcode,
            username = username?.trim()?.takeIf { it.isNotEmpty() },
            deliveryKey = deliveryKey?.let(::enc),
            identityKey = r.identityKey,
            identityAgreementKey = r.agreementKey,
            identityAgreementSignature = r.agreementSignature,
            authKey = r.authKey,
            registrationId = r.registrationId,
        )
        return anonymous(
            "v1/auth/passcode/register",
            body,
            PasscodeRegisterBody.serializer(),
            Registered.serializer(),
        ).toDevice()
    }

    /** `GET /v1/devices` (authenticated). */
    override suspend fun listDevices(selfDeviceId: Int): List<LinkedDevice> {
        val response = authed.execute(HttpRequest.get(authed.url("v1/devices"), category = TrafficCategory.SYNC))
        return decode(response, DeviceList.serializer()).devices.map {
            LinkedDevice(
                it.deviceId,
                it.registrationId,
                it.createdAt,
                it.lastSeenAt,
                isThisDevice = it.deviceId == selfDeviceId,
                encryptedName = it.encryptedName?.let(::b64),
            )
        }
    }

    /** `DELETE /v1/devices/{id}`: the primary removes a companion, a companion removes itself. */
    override suspend fun removeDevice(deviceId: Int) {
        authed.execute(HttpRequest("DELETE", authed.url("v1/devices/$deviceId"), category = TrafficCategory.SYNC))
    }

    /** `PUT /v1/devices/self/push` with `kind` = `fcm` | `unifiedpush`. */
    suspend fun setPushEndpoint(kind: String, address: String) {
        val body = json.encodeToString(PushBody.serializer(), PushBody(kind, address)).toByteArray()
        authed.execute(
            HttpRequest("PUT", authed.url(PUSH_PATH), body = body, contentType = AuthenticatedHttp.JSON, category = TrafficCategory.SYNC),
        )
    }

    /** `DELETE /v1/devices/self/push`. */
    suspend fun clearPushEndpoint() {
        authed.execute(HttpRequest("DELETE", authed.url(PUSH_PATH), category = TrafficCategory.SYNC))
    }

    /** `POST /v1/account/phone/start` (primary only): sends a code to the number the account is moving to. */
    suspend fun startPhoneChange(phone: String): PhoneVerification {
        val body = json.encodeToString(PhoneStart.serializer(), PhoneStart(phone)).toByteArray()
        val response = authed.execute(
            HttpRequest(
                "POST",
                authed.url("$CHANGE_PATH/start"),
                body = body,
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
        val reply = decode(response, PhoneStarted.serializer())
        return PhoneVerification(reply.sessionId, reply.expiresIn, phone)
    }

    /**
     * `POST /v1/account/phone/verify` (primary only). A locked account sends the lock tokens of the current and the
     * new number; HTTP 423 means they are missing or wrong, and the code stays usable. 409: the number is taken.
     */
    suspend fun verifyPhoneChange(sessionId: String, code: String, currentLock: ByteArray?, newLock: ByteArray?) {
        val change = PhoneChange(sessionId, code, currentLock?.let(::enc), newLock?.let(::enc))
        val body = json.encodeToString(PhoneChange.serializer(), change).toByteArray()
        authed.execute(
            HttpRequest(
                "POST",
                authed.url("$CHANGE_PATH/verify"),
                body = body,
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
    }

    /** `PUT /v1/account/registration-lock` (primary device only); `null` clears the lock. */
    suspend fun setRegistrationLock(token: ByteArray?) {
        val request = if (token == null) {
            HttpRequest("DELETE", authed.url(LOCK_PATH), category = TrafficCategory.SYNC)
        } else {
            val body = json.encodeToString(LockBody.serializer(), LockBody(enc(token))).toByteArray()
            HttpRequest("PUT", authed.url(LOCK_PATH), body = body, contentType = AuthenticatedHttp.JSON, category = TrafficCategory.SYNC)
        }
        authed.execute(request)
    }

    /** `POST /v1/account/delete/challenge` (primary only): a single-use nonce this device signs to delete the account. */
    suspend fun startAccountDeletion(): ByteArray {
        val response = authed.execute(
            HttpRequest(
                "POST",
                authed.url("$DELETE_PATH/challenge"),
                body = EMPTY_JSON,
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
        return b64(decode(response, DeletionChallenge.serializer()).nonce)
    }

    /**
     * `DELETE /v1/account`: deletes the account with the signed deletion challenge ([AccountDeletionProof]) and, when the
     * account has a registration lock, the Two-Step Verification token (HTTP 423 `registration_locked` without it, 429
     * `rate_limited` for a second attempt within the throttle window). A retry after a lost 204 also answers 204.
     */
    suspend fun deleteAccount(nonce: ByteArray, signature: ByteArray, registrationLock: ByteArray?) {
        val body = DeleteAccountBody(enc(nonce), enc(signature), registrationLock?.let(::enc))
        authed.execute(
            HttpRequest(
                "DELETE",
                authed.url(ACCOUNT_PATH),
                body = json.encodeToString(DeleteAccountBody.serializer(), body).toByteArray(),
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
    }

    /** `POST /v1/account/passkeys/start`: a creation challenge for adding a passkey to this account. */
    suspend fun startPasskeyAdd(): PasskeyCreationOptions {
        val response = authed.execute(
            HttpRequest(
                "POST",
                authed.url("$PASSKEYS_PATH/start"),
                body = EMPTY_JSON,
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
        val reply = decode(response, PasskeyRegisterStarted.serializer())
        return PasskeyCreationOptions(b64(reply.challenge), reply.rpId, reply.userId, b64(reply.userHandle))
    }

    /** `POST /v1/account/passkeys/finish`. */
    suspend fun finishPasskeyAdd(challenge: ByteArray, attestation: PasskeyAttestation) {
        val body = PasskeyAddFinish(
            challenge = enc(challenge),
            credentialId = enc(attestation.credentialId),
            clientDataJson = enc(attestation.clientDataJson),
            attestationObject = enc(attestation.attestationObject),
        )
        authed.execute(
            HttpRequest(
                "POST",
                authed.url("$PASSKEYS_PATH/finish"),
                body = json.encodeToString(PasskeyAddFinish.serializer(), body).toByteArray(),
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
    }

    /** `GET /v1/account/passkeys`: passkeys added to the account (the registration passkey is not listed). */
    suspend fun listPasskeys(): List<AccountPasskey> {
        val response = authed.execute(HttpRequest.get(authed.url(PASSKEYS_PATH), category = TrafficCategory.SYNC))
        return decode(response, PasskeyList.serializer()).passkeys.map {
            AccountPasskey(b64(it.credentialId), it.createdAt, it.lastUsedAt)
        }
    }

    /** `DELETE /v1/account/passkeys/{credential}`. */
    suspend fun removePasskey(credentialId: ByteArray) {
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(credentialId)
        authed.execute(HttpRequest("DELETE", authed.url("$PASSKEYS_PATH/$id"), category = TrafficCategory.SYNC))
    }

    /** `PUT /v1/account/username`: claims the handle; returns it normalized. 409 `username_taken`, 400 `invalid_username`. */
    suspend fun claimUsername(username: String): String {
        val body = json.encodeToString(UsernameBody.serializer(), UsernameBody(username)).toByteArray()
        val response = authed.execute(
            HttpRequest(
                "PUT",
                authed.url(USERNAME_PATH),
                body = body,
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
        return decode(response, UsernameBody.serializer()).username
    }

    /** `DELETE /v1/account/username`. */
    suspend fun releaseUsername() {
        authed.execute(HttpRequest("DELETE", authed.url(USERNAME_PATH), category = TrafficCategory.SYNC))
    }

    /** `GET /v1/usernames/{username}`: the account id holding the handle, or null when it is unclaimed. */
    suspend fun lookupUsername(username: String): String? {
        val name = URLEncoder.encode(username, "UTF-8")
        val response = authed.executeOrNull(HttpRequest.get(authed.url("v1/usernames/$name"), category = TrafficCategory.SYNC))
        return response?.let { decode(it, UsernameOwner.serializer()).userId }
    }

    /** `POST /v1/devices/link-code` (primary only): a single-use code that lets one companion join this account. */
    override suspend fun mintLinkCode(): ByteArray {
        val response = authed.execute(
            HttpRequest(
                "POST",
                authed.url("v1/devices/link-code"),
                body = EMPTY_JSON,
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
        return b64(decode(response, LinkCode.serializer()).code)
    }

    /** `PUT /v1/provisioning/{id}` (primary only): parks the sealed provisioning envelope for the companion. */
    override suspend fun putProvisioning(provisioningId: ByteArray, envelope: ByteArray) {
        val body = json.encodeToString(Envelope.serializer(), Envelope(enc(envelope))).toByteArray()
        authed.execute(
            HttpRequest(
                "PUT",
                authed.url(provisioningPath(provisioningId)),
                body = body,
                contentType = AuthenticatedHttp.JSON,
                category = TrafficCategory.SYNC,
            ),
        )
    }

    /** `GET /v1/provisioning/{id}` (anonymous, single use): the envelope once the primary has parked it, else null. */
    override suspend fun takeProvisioning(provisioningId: ByteArray): ByteArray? {
        val request = HttpRequest.get(config.url(provisioningPath(provisioningId)), category = TrafficCategory.SYNC)
        val response = clientSource().execute(request)
        if (response.code == HTTP_NOT_FOUND) return null
        if (!response.isSuccessful) throw ApiException(response.code, errorCode(response), null)
        return b64(decode(response, Envelope.serializer()).envelope)
    }

    /** `POST /v1/devices/link` (anonymous): registers this device as a companion with the primary's link code. */
    suspend fun linkWithCode(code: ByteArray, registration: DeviceRegistrationRequest, encryptedName: ByteArray?): RegisteredDevice {
        val r = registration.wire()
        val body = LinkDevice(
            enc(code),
            r.identityKey,
            r.agreementKey,
            r.agreementSignature,
            r.authKey,
            r.registrationId,
            encryptedName?.let(::enc),
        )
        return anonymous("v1/devices/link", body, LinkDevice.serializer(), Registered.serializer()).toDevice()
    }

    private fun provisioningPath(id: ByteArray) = "v1/provisioning/" + Base64.getUrlEncoder().withoutPadding().encodeToString(id)

    private suspend fun <B, R> anonymous(path: String, body: B, bodySerializer: KSerializer<B>, replySerializer: KSerializer<R>): R {
        val request = HttpRequest(
            method = "POST",
            url = config.url(path),
            body = json.encodeToString(bodySerializer, body).toByteArray(),
            contentType = AuthenticatedHttp.JSON,
            category = TrafficCategory.SYNC,
        )
        val response = clientSource().execute(request)
        if (!response.isSuccessful) {
            throw ApiException(response.code, errorCode(response), response.header("retry-after")?.toLongOrNull()?.times(MILLIS))
        }
        return decode(response, replySerializer)
    }

    private fun <R> decode(response: HttpResponse, serializer: KSerializer<R>): R = try {
        json.decodeFromString(serializer, response.body.decodeToString())
    } catch (e: SerializationException) {
        throw IOException("malformed account API response", e)
    } catch (e: IllegalArgumentException) {
        throw IOException("malformed account API response", e)
    }

    private fun errorCode(response: HttpResponse): String? = try {
        json.decodeFromString(ErrorBody.serializer(), response.body.decodeToString()).code
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private class WireRegistration(
        val identityKey: String,
        val agreementKey: String,
        val agreementSignature: String,
        val authKey: String,
        val registrationId: Int,
    )

    private fun DeviceRegistrationRequest.wire() = WireRegistration(
        enc(identityKey),
        enc(identityAgreementKey),
        enc(identityAgreementSignature),
        enc(authKey),
        registrationId,
    )

    private fun Registered.toDevice() = RegisteredDevice(userId, deviceId)

    @Serializable
    private class LinkCode(val code: String)

    @Serializable
    private class Envelope(val envelope: String)

    @Serializable
    private class LinkDevice(
        val code: String,
        @SerialName("identity_key") val identityKey: String,
        @SerialName("identity_agreement_key") val identityAgreementKey: String,
        @SerialName("identity_agreement_signature") val identityAgreementSignature: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("registration_id") val registrationId: Int,
        @SerialName("encrypted_name") val encryptedName: String? = null,
    )

    @Serializable
    private class Empty

    @Serializable
    private class ErrorBody(val code: String? = null)

    @Serializable
    private class PhoneStart(val phone: String)

    @Serializable
    private class PhoneStarted(@SerialName("session_id") val sessionId: String, @SerialName("expires_in") val expiresIn: Int = 0)

    @Serializable
    private class PhoneVerify(
        @SerialName("session_id") val sessionId: String,
        val code: String,
        @SerialName("identity_key") val identityKey: String,
        @SerialName("identity_agreement_key") val identityAgreementKey: String,
        @SerialName("identity_agreement_signature") val identityAgreementSignature: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("registration_id") val registrationId: Int,
        @SerialName("registration_lock") val registrationLock: String? = null,
    )

    @Serializable
    private class PhoneChange(
        @SerialName("session_id") val sessionId: String,
        val code: String,
        @SerialName("registration_lock") val registrationLock: String? = null,
        @SerialName("new_registration_lock") val newRegistrationLock: String? = null,
    )

    @Serializable
    private class Registered(@SerialName("user_id") val userId: String, @SerialName("device_id") val deviceId: Int)

    @Serializable
    private class PasskeyRegisterStarted(
        val challenge: String,
        @SerialName("rp_id") val rpId: String,
        @SerialName("user_id") val userId: String,
        @SerialName("user_handle") val userHandle: String,
    )

    @Serializable
    private class PasskeyLoginStarted(val challenge: String, @SerialName("rp_id") val rpId: String)

    @Serializable
    private class PasskeyRegisterFinish(
        val challenge: String,
        @SerialName("credential_id") val credentialId: String,
        @SerialName("client_data_json") val clientDataJson: String,
        @SerialName("attestation_object") val attestationObject: String,
        @SerialName("identity_key") val identityKey: String,
        @SerialName("identity_agreement_key") val identityAgreementKey: String,
        @SerialName("identity_agreement_signature") val identityAgreementSignature: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("registration_id") val registrationId: Int,
    )

    @Serializable
    private class PasskeyLoginFinish(
        val challenge: String,
        @SerialName("credential_id") val credentialId: String,
        @SerialName("client_data_json") val clientDataJson: String,
        @SerialName("authenticator_data") val authenticatorData: String,
        val signature: String,
        @SerialName("identity_key") val identityKey: String,
        @SerialName("identity_agreement_key") val identityAgreementKey: String,
        @SerialName("identity_agreement_signature") val identityAgreementSignature: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("registration_id") val registrationId: Int,
    )

    @Serializable
    private class AnonymousChallengeReply(
        val challenge: String,
        @SerialName("difficulty_bits") val difficultyBits: Int,
        @SerialName("expires_in") val expiresIn: Long,
    )

    @Serializable
    private class AnonymousRegisterBody(
        val challenge: String,
        @SerialName("pow_nonce") val powNonce: Long,
        val username: String? = null,
        @SerialName("delivery_key") val deliveryKey: String? = null,
        @SerialName("identity_key") val identityKey: String,
        @SerialName("identity_agreement_key") val identityAgreementKey: String,
        @SerialName("identity_agreement_signature") val identityAgreementSignature: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("registration_id") val registrationId: Int,
    )

    @Serializable
    private class PasscodeRegisterBody(
        val passcode: String,
        val username: String? = null,
        @SerialName("delivery_key") val deliveryKey: String? = null,
        @SerialName("identity_key") val identityKey: String,
        @SerialName("identity_agreement_key") val identityAgreementKey: String,
        @SerialName("identity_agreement_signature") val identityAgreementSignature: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("registration_id") val registrationId: Int,
    )

    @Serializable
    private class DeviceList(val devices: List<DeviceJson> = emptyList())

    @Serializable
    private class DeviceJson(
        @SerialName("device_id") val deviceId: Int,
        @SerialName("registration_id") val registrationId: Int,
        @SerialName("created_at") val createdAt: String = "",
        @SerialName("last_seen_at") val lastSeenAt: String = "",
        @SerialName("encrypted_name") val encryptedName: String? = null,
    )

    @Serializable
    private class PushBody(val kind: String, val address: String)

    @Serializable
    private class DeletionChallenge(val nonce: String)

    @Serializable
    private class DeleteAccountBody(
        val nonce: String,
        val signature: String,
        @SerialName("registration_lock") val registrationLock: String? = null,
    )

    @Serializable
    private class LockBody(val token: String)

    @Serializable
    private class UsernameBody(val username: String)

    @Serializable
    private class UsernameOwner(@SerialName("user_id") val userId: String)

    @Serializable
    private class PasskeyAddFinish(
        val challenge: String,
        @SerialName("credential_id") val credentialId: String,
        @SerialName("client_data_json") val clientDataJson: String,
        @SerialName("attestation_object") val attestationObject: String,
    )

    @Serializable
    private class PasskeyList(val passkeys: List<PasskeyJson> = emptyList())

    @Serializable
    private class PasskeyJson(
        @SerialName("credential_id") val credentialId: String,
        @SerialName("created_at") val createdAt: String = "",
        @SerialName("last_used_at") val lastUsedAt: String? = null,
    )

    companion object {
        private const val PUSH_PATH = "v1/devices/self/push"
        private const val LOCK_PATH = "v1/account/registration-lock"
        private const val CHANGE_PATH = "v1/account/phone"
        private const val PASSKEYS_PATH = "v1/account/passkeys"
        private const val USERNAME_PATH = "v1/account/username"
        private const val ACCOUNT_PATH = "v1/account"
        private const val DELETE_PATH = "v1/account/delete"
        private val EMPTY_JSON = "{}".toByteArray()
        private const val MILLIS = 1_000L
        private const val HTTP_NOT_FOUND = 404

        /** The gateway accepts standard or URL-safe base64, padded or not, and answers with standard base64. */
        private fun enc(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

        private fun b64(text: String): ByteArray = try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            Base64.getUrlDecoder().decode(text.trimEnd('='))
        }
    }
}
