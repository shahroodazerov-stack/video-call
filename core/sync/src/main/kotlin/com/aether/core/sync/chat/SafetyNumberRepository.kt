package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.fingerprint.SafetyNumber
import com.aether.core.crypto.fingerprint.SafetyNumberService
import com.aether.core.crypto.fingerprint.VerificationResult
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.database.dao.DeviceDao
import com.aether.core.sync.outbox.OutboxProcessor
import java.time.Instant
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/** Safety-number display and verification for a contact (identity of their primary device). */
interface SafetyNumberRepository {
    suspend fun safetyNumber(userId: String): SafetyNumber?

    suspend fun verifyScanned(userId: String, payload: ByteArray): VerificationResult

    suspend fun setVerified(userId: String, verified: Boolean)

    /**
     * Whether sends to [userId] are held because their identity key changed after it had been verified: nothing is
     * encrypted to the new key until the user accepts it ([approveNewIdentity]).
     */
    suspend fun needsApproval(userId: String): Boolean

    /** Accepts [userId]'s new key on every device and resumes the held sends. */
    suspend fun approveNewIdentity(userId: String)
}

@Singleton
class IdentitySafetyNumberRepository @Inject constructor(
    private val identities: IdentityStore,
    private val addressing: ChatAddressing,
    private val notices: IdentityChangeNotices,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val devices: DeviceDao,
    private val outbox: Provider<OutboxProcessor>,
) : SafetyNumberRepository {
    private suspend fun service() = SafetyNumberService(identities, addressing.selfUserId(), clock)

    private fun address(userId: String) = ProtocolAddress(userId, PRIMARY_DEVICE)

    override suspend fun safetyNumber(userId: String): SafetyNumber? = withContext(dispatchers.default) {
        service().safetyNumberFor(address(userId))
    }

    override suspend fun verifyScanned(userId: String, payload: ByteArray): VerificationResult = withContext(dispatchers.default) {
        val (result, _) = service().verifyScanned(address(userId), payload)
        if (result == VerificationResult.VERIFIED) {
            approveAll(userId)
            notices.verificationChanged(userId, true, Instant.ofEpochMilli(clock.nowMillis()))
        }
        result
    }

    override suspend fun setVerified(userId: String, verified: Boolean) = withContext(dispatchers.default) {
        service().setVerified(address(userId), verified)
        // Marking the current key verified also accepts it on the contact's other devices.
        if (verified) approveAll(userId)
        notices.verificationChanged(userId, verified, Instant.ofEpochMilli(clock.nowMillis()))
    }

    private suspend fun addresses(userId: String): List<ProtocolAddress> =
        (devices.activeDevices(userId).map { it.deviceId } + PRIMARY_DEVICE).distinct().map { ProtocolAddress(userId, it) }

    override suspend fun needsApproval(userId: String): Boolean = withContext(dispatchers.default) {
        addresses(userId).any { identities.getIdentity(it)?.approved == false }
    }

    override suspend fun approveNewIdentity(userId: String) = withContext(dispatchers.default) {
        approveAll(userId)
        outbox.get().expedite()
    }

    private suspend fun approveAll(userId: String) {
        addresses(userId).forEach { address -> identities.getIdentity(address)?.let { identities.approve(address, it.identityKey) } }
    }

    private companion object {
        const val PRIMARY_DEVICE = 1
    }
}
