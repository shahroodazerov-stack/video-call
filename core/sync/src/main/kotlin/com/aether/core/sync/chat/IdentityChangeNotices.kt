package com.aether.core.sync.chat

import com.aether.core.common.id.UlidGenerator
import com.aether.core.crypto.identity.IdentityChangedEvent
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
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
    private val users: UserDao,
    private val ulids: UlidGenerator,
) {
    /**
     * Records a replaced key: the peer is no longer shown as verified (a verification covers one key), and the chat
     * with them gets a notice unless [notify] is off (Settings → Security → "Safety number change alerts").
     * Returns whether a notice was written (there is a chat and this key is new to it).
     */
    suspend fun record(event: IdentityChangedEvent, notify: Boolean = true): Boolean = transaction {
        users.setIdentityVerified(event.address.name, false, Instant.ofEpochMilli(event.atMillis))
        if (!notify) return@transaction false
        val chat = chats.findDirectChat(event.address.name) ?: return@transaction false
        val key = Base64.getEncoder().withoutPadding().encodeToString(event.current.serialize())
        if (messages.latestNotice(chat.id, SystemEvent.SECURITY_CODE_CHANGED)?.systemArgs == key) return@transaction false
        val notice = SystemNotices.Notice(ulids.next(), chat.id, event.address.name, own = false, at = Instant.ofEpochMilli(event.atMillis))
        SystemNotices.record(messages, notice, SystemEvent.SECURITY_CODE_CHANGED, value = if (event.wasVerified) 1 else 0, args = key)
        true
    }

    /** The local user marked [userId]'s safety number as [verified] (or not): stored, and noted in the chat with them. */
    suspend fun verificationChanged(userId: String, verified: Boolean, at: Instant) = transaction {
        users.setIdentityVerified(userId, verified, at)
        val chat = chats.findDirectChat(userId) ?: return@transaction
        val notice = SystemNotices.Notice(ulids.next(), chat.id, userId, own = true, at = at)
        SystemNotices.record(messages, notice, SystemEvent.IDENTITY_VERIFIED, value = if (verified) 1 else 0)
    }
}
