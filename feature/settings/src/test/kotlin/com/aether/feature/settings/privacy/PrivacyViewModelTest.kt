package com.aether.feature.settings.privacy

import app.cash.turbine.test
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.database.prefs.PrivacySetting
import com.aether.feature.settings.testing.MainDispatcherExtension
import com.aether.feature.settings.testing.TestStores
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(MainDispatcherExtension::class)
class PrivacyViewModelTest {
    private val now = Instant.parse("2026-01-01T00:00:00Z")

    private fun user(id: String, name: String, self: Boolean = false) =
        UserEntity(id = id, displayName = name, isContact = true, isSelf = self, createdAt = now, updatedAt = now)

    @Test
    fun `state lists every setting and contacts without self`() = runTest {
        val dao = mockk<UserDao> {
            every { observeContacts() } returns flowOf(listOf(user("me", "Me", true), user("a", "Ada")))
            every { observeBlocked() } returns flowOf(listOf(user("b", "Bea")))
        }
        val repo = PrivacyPreferencesRepository(
            TestStores.store(backgroundScope, PrivacyPreferences.serializer(), PrivacyPreferences(), PrivacyPreferences::sanitized),
        )
        val vm = PrivacyViewModel(repo, dao) { id, blocked -> dao.setBlocked(id, blocked, Instant.EPOCH) > 0 }
        vm.state.test {
            var state = awaitItem()
            while (state.loading) state = awaitItem()
            assertEquals(PrivacySetting.entries, state.audiences.map { it.setting })
            assertEquals(listOf("a"), state.contacts.map { it.id })
            assertEquals(listOf("b"), state.blocked.map { it.id })

            vm.setExceptions(PrivacySetting.ProfilePhoto, setOf("a"))
            while (state.audiences.first { it.setting == PrivacySetting.ProfilePhoto }.rule != AudienceRule.MyContactsExcept) {
                state = awaitItem()
            }
            assertEquals(setOf("a"), state.audiences.first { it.setting == PrivacySetting.ProfilePhoto }.exceptions)
            assertFalse(state.loading)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
