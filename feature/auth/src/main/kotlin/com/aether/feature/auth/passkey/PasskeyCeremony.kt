package com.aether.feature.auth.passkey

import android.content.Context
import android.os.Build
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.aether.core.common.privacy.MaximumPrivacy
import java.io.IOException

/** The platform passkey UI. Implementations hold an Activity context for the duration of one ceremony. */
interface PasskeyCeremony {
    /** Runs passkey creation for WebAuthn creation options JSON; returns the registration response JSON. */
    suspend fun create(requestJson: String): String

    /** Runs passkey sign-in for WebAuthn request options JSON; returns the authentication response JSON. */
    suspend fun get(requestJson: String): String
}

/** The user dismissed the passkey sheet: not an error worth showing. */
class PasskeyCancelledException : IOException("passkey ceremony cancelled")

/** No passkey for Aether on this device / in the user's password manager. */
class NoPasskeyException : IOException("no passkey available")

/** Passkeys need API 28+; Credential Manager reports anything else as a failed ceremony. */
class PasskeyFailedException(cause: Throwable) : IOException("passkey ceremony failed", cause)

/** Credential Manager implementation; [activityContext] must be an Activity (the sheet is anchored to it). */
class CredentialManagerCeremony(
    private val activityContext: Context,
    private val manager: CredentialManager = CredentialManager.create(activityContext),
) : PasskeyCeremony {
    override suspend fun create(requestJson: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || MaximumPrivacy.on) throw NoPasskeyException()
        val response = try {
            manager.createCredential(activityContext, CreatePublicKeyCredentialRequest(requestJson))
        } catch (_: CreateCredentialCancellationException) {
            throw PasskeyCancelledException()
        } catch (e: CreateCredentialException) {
            throw PasskeyFailedException(e)
        }
        return (response as? CreatePublicKeyCredentialResponse)?.registrationResponseJson
            ?: throw PasskeyFailedException(IllegalStateException("unexpected credential type"))
    }

    override suspend fun get(requestJson: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || MaximumPrivacy.on) throw NoPasskeyException()
        val response = try {
            manager.getCredential(activityContext, GetCredentialRequest(listOf(GetPublicKeyCredentialOption(requestJson))))
        } catch (_: GetCredentialCancellationException) {
            throw PasskeyCancelledException()
        } catch (_: NoCredentialException) {
            throw NoPasskeyException()
        } catch (e: GetCredentialException) {
            throw PasskeyFailedException(e)
        }
        return (response.credential as? PublicKeyCredential)?.authenticationResponseJson
            ?: throw PasskeyFailedException(IllegalStateException("unexpected credential type"))
    }
}
