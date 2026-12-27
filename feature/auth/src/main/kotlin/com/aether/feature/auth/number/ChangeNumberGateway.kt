package com.aether.feature.auth.number

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.wipe
import com.aether.core.crypto.twostep.RegistrationLockKey
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.PhoneVerification
import javax.inject.Inject
import kotlinx.coroutines.withContext

/** What changing the number needs from the account layer (faked in tests). */
interface ChangeNumberGateway {
    suspend fun requestCode(phoneE164: String): PhoneVerification

    /** Moves the account to the verified number; [pin] is the Two-Step PIN, needed when the account has one. */
    suspend fun confirm(verification: PhoneVerification, code: String, pin: CharArray?)
}

class AccountChangeNumberGateway @Inject constructor(
    private val accounts: AccountManager,
    private val dispatchers: AetherDispatchers,
) : ChangeNumberGateway {
    override suspend fun requestCode(phoneE164: String): PhoneVerification = accounts.requestPhoneChange(phoneE164)

    override suspend fun confirm(verification: PhoneVerification, code: String, pin: CharArray?) {
        // The lock token is salted with the number, so the same PIN gives a new token for the new one.
        val current = accounts.phoneNumber()
        val tokens = if (pin != null && current != null) {
            withContext(dispatchers.default) {
                RegistrationLockKey.derive(pin, current) to RegistrationLockKey.derive(pin, verification.phoneE164)
            }
        } else {
            null
        }
        try {
            accounts.changePhone(verification, code, tokens?.first, tokens?.second)
        } finally {
            tokens?.first?.wipe()
            tokens?.second?.wipe()
        }
    }
}
