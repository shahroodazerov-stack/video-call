package com.aether.feature.settings.security

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.exceptions.CreateCredentialUnknownException
import com.aether.core.common.privacy.MaximumPrivacy
import kotlinx.coroutines.flow.Flow

/** A passkey registered for the account (server-side WebAuthn credential). */
data class PasskeyRecord(
    val credentialId: String,
    val label: String,
    val createdAtMillis: Long,
    val lastUsedAtMillis: Long?,
)

/**
 * Account passkeys live on the server (WebAuthn relying party), not on the device: `androidx.credentials` can create
 * and use passkeys but cannot enumerate them. `:app` binds this to the account API with a Room-backed cache.
 */
interface PasskeyGateway {
    val passkeys: Flow<List<PasskeyRecord>>

    /** WebAuthn `PublicKeyCredentialCreationOptions` JSON with a fresh server challenge. */
    suspend fun registrationOptionsJson(): String

    /** Sends the authenticator's `registrationResponseJson` for server-side verification and storage. */
    suspend fun completeRegistration(registrationResponseJson: String)

    suspend fun revoke(credentialId: String)
}

/** Runs the platform passkey-creation UI (passkeys need API 28+). Must be called with an Activity context. */
class PasskeyCreator(private val credentialManager: (Context) -> CredentialManager = CredentialManager::create) {
    @RequiresApi(Build.VERSION_CODES.P)
    suspend fun create(activityContext: Context, requestJson: String): String {
        if (MaximumPrivacy.on) throw CreateCredentialUnknownException()
        val response = credentialManager(activityContext).createCredential(
            context = activityContext,
            request = CreatePublicKeyCredentialRequest(requestJson = requestJson, preferImmediatelyAvailableCredentials = false),
        )
        check(response is CreatePublicKeyCredentialResponse) { "unexpected credential type" }
        return response.registrationResponseJson
    }
}
