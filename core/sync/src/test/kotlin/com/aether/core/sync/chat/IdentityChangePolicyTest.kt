package com.aether.core.sync.chat

import com.aether.core.crypto.identity.IdentityChangedEvent
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.database.prefs.SecurityPreferences
import com.aether.core.database.prefs.SecurityPreferencesRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class IdentityChangePolicyTest {
    private val notices = mockk<IdentityChangeNotices> { coEvery { record(any(), any()) } returns true }
    private val safety = mockk<SafetyNumberRepository>(relaxed = true)

    private fun key(seed: Int) = IdentityKey(ByteArray(32) { seed.toByte() }, ByteArray(32) { (seed + 1).toByte() })

    private fun event(wasVerified: Boolean) = IdentityChangedEvent(ProtocolAddress("peer", 1), key(0), key(2), wasVerified, 0L)

    private fun policy(settings: SecurityPreferences): IdentityChangePolicy {
        val repository = mockk<SecurityPreferencesRepository> { every { preferences } returns flowOf(settings) }
        return IdentityChangePolicy(repository, notices, safety)
    }

    @Test
    fun `defaults announce the change and hold sends to a verified peer`() = runTest {
        val change = event(wasVerified = true)
        policy(SecurityPreferences()).handle(change)
        coVerify { notices.record(change, notify = true) }
        coVerify(exactly = 0) { safety.approveNewIdentity(any()) }
    }

    @Test
    fun `alerts off records silently`() = runTest {
        val change = event(wasVerified = false)
        policy(SecurityPreferences(safetyNumberChangeAlerts = false)).handle(change)
        coVerify { notices.record(change, notify = false) }
    }

    @Test
    fun `hold off accepts a verified peer's new key at once`() = runTest {
        policy(SecurityPreferences(blockSendOnVerifiedChange = false)).handle(event(wasVerified = true))
        coVerify { safety.approveNewIdentity("peer") }
    }

    @Test
    fun `hold off leaves unverified peers alone`() = runTest {
        policy(SecurityPreferences(blockSendOnVerifiedChange = false)).handle(event(wasVerified = false))
        coVerify(exactly = 0) { safety.approveNewIdentity(any()) }
    }
}
