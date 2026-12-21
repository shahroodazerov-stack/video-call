package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.fingerprint.SafetyNumber
import com.aether.core.crypto.fingerprint.SafetyNumberService
import com.aether.core.crypto.fingerprint.VerificationResult
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.ProtocolAddress
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/** Safety-number display and verification for a contact (identity of their primary device). */
interface SafetyNumberRepository {
    suspend fun safetyNumber(userId: String): SafetyNumber?

    suspend fun verifyScanned(userId: String, payload: ByteArray): VerificationResult

    suspend fun setVerified(userId: String, verified: Boolean)
}

@Singleton
class IdentitySafetyNumberRepository @Inject constructor(
    private val identities: IdentityStore,
    private val addressing: ChatAddressing,
    private val notices: IdentityChangeNotices,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) : SafetyNumberRepository {
    private suspend fun service() = SafetyNumberService(identities, addressing.selfUserId(), clock)

    private fun address(userId: String) = ProtocolAddress(userId, PRIMARY_DEVICE)

    override suspend fun safetyNumber(userId: String): SafetyNumber? = withContext(dispatchers.default) {
        service().safetyNumberFor(address(userId))
    }

    override suspend fun verifyScanned(userId: String, payload: ByteArray): VerificationResult = withContext(dispatchers.default) {
        val (result, _) = service().verifyScanned(address(userId), payload)
        if (result == VerificationResult.VERIFIED) notices.verificationChanged(userId, true, Instant.ofEpochMilli(clock.nowMillis()))
        result
    }

    override suspend fun setVerified(userId: String, verified: Boolean) = withContext(dispatchers.default) {
        service().setVerified(address(userId), verified)
        notices.verificationChanged(userId, verified, Instant.ofEpochMilli(clock.nowMillis()))
    }

    private companion object {
        const val PRIMARY_DEVICE = 1
    }
}
