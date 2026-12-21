package com.aether.feature.settings.privacy

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.UserDao
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.database.prefs.PrivacySetting
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** A contact that can be excluded from an audience. */
@Immutable
data class ContactOption(val id: String, val displayName: String, val username: String?)

@Immutable
data class AudienceRowUi(val setting: PrivacySetting, val rule: AudienceRule, val exceptions: ImmutableSet<String>)

@Immutable
data class PrivacyUiState(
    val audiences: ImmutableList<AudienceRowUi> = persistentListOf(),
    val contacts: ImmutableList<ContactOption> = persistentListOf(),
    val contactNames: ImmutableMap<String, String> = persistentMapOf(),
    val silenceUnknownCallers: Boolean = false,
    val protectIpAddressInCalls: Boolean = false,
    val suspiciousLinkWarnings: Boolean = true,
    /** Users this account blocked (Phase 168): their 1:1 messages and calls are dropped, their stories hidden. */
    val blocked: ImmutableList<ContactOption> = persistentListOf(),
    val loading: Boolean = true,
)

@HiltViewModel
class PrivacyViewModel @Inject constructor(
    private val repository: PrivacyPreferencesRepository,
    private val userDao: UserDao,
    private val clock: Clock,
) : ViewModel() {

    val state: StateFlow<PrivacyUiState> = combine(
        repository.preferences,
        userDao.observeContacts(),
        userDao.observeBlocked(),
    ) { prefs, contacts, blocked ->
        val options = contacts.filterNot { it.isSelf }.map { ContactOption(it.id, it.displayName, it.username) }
        prefs.toUiState(options).copy(blocked = blocked.map { ContactOption(it.id, it.displayName, it.username) }.toImmutableList())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), PrivacyUiState())

    fun setRule(setting: PrivacySetting, rule: AudienceRule) {
        viewModelScope.launch { repository.setRule(setting, rule) }
    }

    fun setExceptions(setting: PrivacySetting, userIds: Set<String>) {
        viewModelScope.launch { repository.setExceptions(setting, userIds) }
    }

    fun setSilenceUnknownCallers(enabled: Boolean) {
        viewModelScope.launch { repository.setSilenceUnknownCallers(enabled) }
    }

    fun setProtectIpAddressInCalls(enabled: Boolean) {
        viewModelScope.launch { repository.setProtectIpAddressInCalls(enabled) }
    }

    fun setSuspiciousLinkWarnings(enabled: Boolean) {
        viewModelScope.launch { repository.setSuspiciousLinkWarnings(enabled) }
    }

    fun unblock(userId: String) {
        viewModelScope.launch { userDao.setBlocked(userId, false, Instant.ofEpochMilli(clock.nowMillis())) }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

internal fun PrivacyPreferences.toUiState(contacts: List<ContactOption>): PrivacyUiState = PrivacyUiState(
    audiences = PrivacySetting.entries.map { setting ->
        val audience = audience(setting)
        AudienceRowUi(setting, audience.rule, audience.exceptions.toImmutableSet())
    }.toImmutableList(),
    contacts = contacts.toImmutableList(),
    contactNames = contacts.associate { it.id to it.displayName }.toImmutableMap(),
    silenceUnknownCallers = silenceUnknownCallers,
    protectIpAddressInCalls = protectIpAddressInCalls,
    suspiciousLinkWarnings = suspiciousLinkWarnings,
    loading = false,
)
