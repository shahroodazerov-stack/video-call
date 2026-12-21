package com.aether.app.platform

import com.aether.core.crypto.secure.SecureWindowController
import com.aether.core.database.dao.ChatDao
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Phase 180 — feeds the per-chat screen-security toggles (Room, this device only) into the
 * [SecureWindowController] that owns FLAG_SECURE, and forgets them when the registered session ends.
 */
@Singleton
class SecureChatsSync @Inject constructor(
    private val chats: ChatDao,
    private val secureWindow: SecureWindowController,
) {
    suspend fun run() {
        try {
            chats.observeScreenSecureIds()
                .map { ids -> ids.mapTo(HashSet()) { it.toString() } }
                .distinctUntilChanged()
                .collect { secureWindow.setSecureChats(it) }
        } finally {
            secureWindow.setSecureChats(emptySet())
        }
    }
}
