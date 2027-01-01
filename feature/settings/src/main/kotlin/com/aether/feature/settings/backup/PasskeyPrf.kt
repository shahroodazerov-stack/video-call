package com.aether.feature.settings.backup

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.GetCredentialUnknownException
import com.aether.core.common.privacy.MaximumPrivacy
import com.aether.core.crypto.backup.KdfDescriptor
import com.aether.core.crypto.primitives.Sha
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** WebAuthn relying party the account passkeys belong to; `:app` binds it from its build configuration. */
interface BackupRelyingParty {
    /** RP ID, e.g. the account domain; must match the passkeys' `rpId` and the app's Digital Asset Links. */
    val rpId: String
}

/** Credential id and PRF output extracted from an assertion. The caller wipes [output]. */
class PrfAssertion(val credentialId: String, val output: ByteArray) {
    override fun toString() = "PrfAssertion($credentialId, [REDACTED])"
}

/** Thrown when the chosen passkey or provider does not support the WebAuthn PRF extension. */
class PrfUnsupportedException : IllegalStateException("passkey does not support the PRF extension")

/**
 * Builds and parses the WebAuthn JSON for the PRF extension (`hmac-secret`). The PRF input is bound to the backup's
 * KDF salt, so the same passkey yields the same secret on any device that restores the backup.
 */
object PasskeyPrfJson {
    private const val CHALLENGE_BYTES = 32
    private const val TIMEOUT_MILLIS = 120_000
    private const val MIN_OUTPUT_BYTES = 32
    private val PRF_DOMAIN = "Aether-Backup-PRF-v1".toByteArray(Charsets.US_ASCII)
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val json = Json { ignoreUnknownKeys = true }

    fun prfInput(descriptor: KdfDescriptor): ByteArray = Sha.sha256(PRF_DOMAIN, descriptor.salt)

    fun requestJson(rpId: String, challenge: ByteArray, prfInput: ByteArray, allowCredentialId: String?): String {
        require(challenge.size >= CHALLENGE_BYTES) { "challenge too short" }
        val request = buildJsonObject {
            put("challenge", encoder.encodeToString(challenge))
            put("rpId", rpId)
            put("timeout", TIMEOUT_MILLIS)
            put("userVerification", "required")
            if (allowCredentialId != null) {
                put(
                    "allowCredentials",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "public-key")
                                put("id", allowCredentialId)
                            },
                        )
                    },
                )
            }
            putJsonObject("extensions") {
                putJsonObject("prf") {
                    putJsonObject("eval") { put("first", encoder.encodeToString(prfInput)) }
                }
            }
        }
        return request.toString()
    }

    /** Extracts `clientExtensionResults.prf.results.first`; throws [PrfUnsupportedException] when absent. */
    fun parseAssertion(responseJson: String): PrfAssertion {
        val root = json.parseToJsonElement(responseJson).jsonObject
        val credentialId = root["id"]?.jsonPrimitive?.content ?: throw PrfUnsupportedException()
        val first = (root["clientExtensionResults"] as? JsonObject)
            ?.get("prf")?.let { it as? JsonObject }
            ?.get("results")?.let { it as? JsonObject }
            ?.get("first")?.jsonPrimitive?.content
            ?: throw PrfUnsupportedException()
        val output = runCatching { decoder.decode(first) }.getOrNull() ?: throw PrfUnsupportedException()
        if (output.size < MIN_OUTPUT_BYTES) throw PrfUnsupportedException()
        return PrfAssertion(credentialId, output)
    }
}

/** Runs the platform passkey sheet for a PRF assertion. Must be called with an Activity context. */
class PasskeyPrfClient(private val credentialManager: (Context) -> CredentialManager = CredentialManager::create) {
    @RequiresApi(Build.VERSION_CODES.P)
    suspend fun assert(activityContext: Context, requestJson: String): String {
        if (MaximumPrivacy.on) throw GetCredentialUnknownException()
        val response = credentialManager(activityContext).getCredential(
            context = activityContext,
            request = GetCredentialRequest(listOf(GetPublicKeyCredentialOption(requestJson = requestJson))),
        )
        val credential = response.credential
        check(credential is PublicKeyCredential) { "unexpected credential type" }
        return credential.authenticationResponseJson
    }
}
