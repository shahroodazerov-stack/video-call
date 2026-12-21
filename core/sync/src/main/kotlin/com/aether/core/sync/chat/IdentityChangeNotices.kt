package com.aether.core.sync.chat

import com.aether.core.common.id.UlidGenerator
import com.aether.core.crypto.identity.IdentityChangedEvent
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.model.SystemEvent
import java.time.Instant
import java.util.Base64
import javax.inject.Inject

/**
 * Writes "Your safety number with X changed" into the 1:1 chat with a peer whose identity key was replaced, so the
 * change is visible where the user talks to them and not only in Settings. A peer's devices share one account
 * identity, so the same change is reported once per device address: it is recorded once per new key.
 */
class IdentityChangeNotices @Inject constructor(
    private val transaction: DatabaseTransactionRunner,
    private val chats: ChatDao,
    private val messages: MessageDao,
    private val ulids: UlidGenerator,
) {
    /** Returns whether a notice was written (there is a chat with the peer and this key was not recorded yet). */
    suspend fun record(event: IdentityChangedEvent): Boolean = transaction {
        val chat = chats.findDirectChat(event.address.name) ?: return@transaction false
        val key = Base64.getEncoder().withoutPadding().encodeToString(event.current.serialize())
        if (messages.latestNotice(chat.id, SystemEvent.SECURITY_CODE_CHANGED)?.systemArgs == key) return@transaction false
        val notice = SystemNotices.Notice(ulids.next(), chat.id, event.address.name, own = false, at = Instant.ofEpochMilli(event.atMillis))
        SystemNotices.record(messages, notice, SystemEvent.SECURITY_CODE_CHANGED, value = if (event.wasVerified) 1 else 0, args = key)
        true
    }
}
