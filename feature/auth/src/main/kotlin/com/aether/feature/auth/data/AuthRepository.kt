package com.aether.feature.auth.data

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.crypto.twostep.RegistrationLockKey
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.PhoneVerification
import com.aether.core.sync.account.WebAuthnJson
import com.aether.feature.auth.passkey.PasskeyCeremony
import javax.inject.Inject
import kotlinx.coroutines.withContext

/** What the sign-up flow needs from the account layer (faked in tests). */
interface AuthRepository {
    suspend fun requestCode(phoneE164: String): PhoneVerification

    /** Registers this phone as the primary device; [registrationLock] is required for a Two-Step-locked account. */
    suspend fun verifyCode(verification: PhoneVerification, code: String, registrationLock: ByteArray?)

    /** The registration-lock token for [pin] on [phoneE164] (Argon2id; runs on a background dispatcher). */
    suspend fun registrationLockToken(pin: CharArray, phoneE164: String): ByteArray

    /** Creates a new passkey-backed account (no phone number). */
    suspend fun createPasskeyAccount(ceremony: PasskeyCeremony)

    /** Moves an existing account onto this device by signing in with one of its passkeys. */
    suspend fun recoverWithPasskey(ceremony: PasskeyCeremony)

    /** Adds a passkey to the just-registered phone account for passwordless re-authentication. */
    suspend fun enrollPasskey(ceremony: PasskeyCeremony)

    /** Creates a phone-less blackout account via lightweight proof-of-work (zero SMS, zero Play Services). */
    suspend fun createAnonymousAccount()

    /** Creates an account using the server join passcode and the user's chosen display name. */
    suspend fun registerWithPasscode(passcode: String, displayName: String)
}

class AccountAuthRepository @Inject constructor(
    private val accounts: AccountManager,
    private val dispatchers: AetherDispatchers,
) : AuthRepository {
    override suspend fun requestCode(phoneE164: String): PhoneVerification = accounts.requestOtp(phoneE164)

    override suspend fun verifyCode(verification: PhoneVerification, code: String, registrationLock: ByteArray?) {
        accounts.verifyOtp(verification, code, registrationLock = registrationLock)
    }

    override suspend fun registrationLockToken(pin: CharArray, phoneE164: String): ByteArray =
        withContext(dispatchers.default) { RegistrationLockKey.derive(pin, phoneE164) }

    override suspend fun createPasskeyAccount(ceremony: PasskeyCeremony) {
        val options = accounts.beginPasskeyRegistration()
        val response = ceremony.create(WebAuthnJson.creationOptions(options))
        accounts.completePasskeyRegistration(options, WebAuthnJson.attestation(response))
    }

    override suspend fun recoverWithPasskey(ceremony: PasskeyCeremony) {
        val options = accounts.beginPasskeyRecovery()
        val response = ceremony.get(WebAuthnJson.requestOptions(options))
        accounts.completePasskeyRecovery(options, WebAuthnJson.assertion(response))
    }

    override suspend fun enrollPasskey(ceremony: PasskeyCeremony) {
        val options = accounts.beginPasskeyEnrollment()
        val response = ceremony.create(WebAuthnJson.creationOptions(options))
        accounts.completePasskeyEnrollment(options, WebAuthnJson.attestation(response))
    }

    override suspend fun createAnonymousAccount() {
        accounts.registerAnonymous()
    }

    override suspend fun registerWithPasscode(passcode: String, displayName: String) {
        accounts.registerWithPasscode(passcode = passcode, displayName = displayName)
    }
}
