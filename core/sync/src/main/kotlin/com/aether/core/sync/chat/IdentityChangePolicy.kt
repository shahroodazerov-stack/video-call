package com.aether.core.sync.chat

import com.aether.core.crypto.identity.IdentityChangedEvent
import com.aether.core.database.prefs.SecurityPreferences
import com.aether.core.database.prefs.SecurityPreferencesRepository
import javax.inject.Inject
import kotlinx.coroutines.flow.first

/**
 * Applies the Security settings to a peer's replaced identity key:
 *  - "Safety number change alerts" decides whether the change is announced in the chat with them (the peer always
 *    stops showing as verified: a verification covers one key);
 *  - "Hold messages on verified key change" off means a previously verified peer's new key is accepted at once, so
 *    queued sends are not held for approval.
 */
class IdentityChangePolicy @Inject constructor(
    private val preferences: SecurityPreferencesRepository,
    private val notices: IdentityChangeNotices,
    private val safety: SafetyNumberRepository,
) {
    suspend fun handle(event: IdentityChangedEvent) {
        val settings: SecurityPreferences = preferences.preferences.first()
        notices.record(event, notify = settings.safetyNumberChangeAlerts)
        if (event.wasVerified && !settings.blockSendOnVerifiedChange) safety.approveNewIdentity(event.address.name)
    }
}
