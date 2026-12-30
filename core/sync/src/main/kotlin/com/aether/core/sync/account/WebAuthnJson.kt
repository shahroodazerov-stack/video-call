package com.aether.core.sync.account

import java.io.IOException
import java.util.Base64
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * WebAuthn Level 3 JSON as used by `androidx.credentials` (`CreatePublicKeyCredentialRequest.requestJson`,
 * `GetPublicKeyCredentialOption.requestJson` and the `*ResponseJson` answers), built from and parsed into the
 * gateway's account types. Shared by the auth flow (account creation/recovery) and the security settings (adding a
 * passkey). Binary fields are base64url without padding.
 */
object WebAuthnJson {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
    private const val ES256 = -7
    private const val ED25519 = -8
    private const val TIMEOUT_MS = 120_000L
    private const val RP_NAME = "پیام‌رسان"

    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decode(text: String): ByteArray = try {
        Base64.getUrlDecoder().decode(text.trimEnd('='))
    } catch (e: IllegalArgumentException) {
        throw IOException("malformed base64url field", e)
    }

    /** `PublicKeyCredentialCreationOptions` for a discoverable, user-verified passkey. */
    fun creationOptions(options: PasskeyCreationOptions, displayName: String = RP_NAME): String = json.encodeToString(
        CreationOptions.serializer(),
        CreationOptions(
            challenge = encode(options.challenge),
            rp = RelyingParty(id = options.rpId, name = RP_NAME),
            user = User(id = encode(options.userHandle), name = options.userId, displayName = displayName),
            pubKeyCredParams = listOf(CredParam(alg = ES256), CredParam(alg = ED25519)),
            timeout = TIMEOUT_MS,
            attestation = "none",
            authenticatorSelection = Selection(residentKey = "required", userVerification = "required"),
        ),
    )

    /** `PublicKeyCredentialRequestOptions` for a discoverable-credential sign-in (no allow-list: any account passkey). */
    fun requestOptions(options: PasskeyAssertionOptions): String = json.encodeToString(
        RequestOptions.serializer(),
        RequestOptions(challenge = encode(options.challenge), rpId = options.rpId, timeout = TIMEOUT_MS, userVerification = "required"),
    )

    fun attestation(registrationResponseJson: String): PasskeyAttestation {
        val response = parse(registrationResponseJson, RegistrationResponse.serializer())
        return PasskeyAttestation(
            credentialId = decode(response.rawId),
            clientDataJson = decode(response.response.clientDataJSON),
            attestationObject = decode(response.response.attestationObject),
        )
    }

    fun assertion(authenticationResponseJson: String): PasskeyAssertion {
        val response = parse(authenticationResponseJson, AuthenticationResponse.serializer())
        return PasskeyAssertion(
            credentialId = decode(response.rawId),
            clientDataJson = decode(response.response.clientDataJSON),
            authenticatorData = decode(response.response.authenticatorData),
            signature = decode(response.response.signature),
        )
    }

    private fun <T> parse(text: String, serializer: KSerializer<T>): T = try {
        json.decodeFromString(serializer, text)
    } catch (e: SerializationException) {
        throw IOException("malformed passkey response", e)
    } catch (e: IllegalArgumentException) {
        throw IOException("malformed passkey response", e)
    }

    @Serializable
    private class CreationOptions(
        val challenge: String,
        val rp: RelyingParty,
        val user: User,
        val pubKeyCredParams: List<CredParam>,
        val timeout: Long,
        val attestation: String,
        val authenticatorSelection: Selection,
    )

    @Serializable
    private class RequestOptions(val challenge: String, val rpId: String, val timeout: Long, val userVerification: String)

    @Serializable
    private class RelyingParty(val id: String, val name: String)

    @Serializable
    private class User(val id: String, val name: String, val displayName: String)

    @Serializable
    private class CredParam(val type: String = "public-key", val alg: Int)

    @Serializable
    private class Selection(val residentKey: String, val userVerification: String)

    @Serializable
    private class RegistrationResponse(val rawId: String, val response: AttestationResponse)

    @Serializable
    private class AttestationResponse(
        @SerialName("clientDataJSON") val clientDataJSON: String,
        val attestationObject: String,
    )

    @Serializable
    private class AuthenticationResponse(val rawId: String, val response: AssertionResponse)

    @Serializable
    private class AssertionResponse(
        @SerialName("clientDataJSON") val clientDataJSON: String,
        val authenticatorData: String,
        val signature: String,
    )
}
