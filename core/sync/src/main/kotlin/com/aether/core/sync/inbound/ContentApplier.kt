package com.aether.core.sync.inbound

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.PollDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.ChecklistOp
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.MediaAttachment
import com.aether.core.sync.calls.CallKeyInbox
import com.aether.core.sync.calls.ReceivedCallKey
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.crdt.OpStamp
import com.aether.core.sync.selfsync.SelfSyncApplier
import com.google.protobuf.ByteString
import java.time.Instant

/** Applies one decrypted envelope to the database; called inside the sync engine's batch transaction. */
fun interface InboundApplier {
    /** Returns true if the envelope changed local state (false for duplicates and stale operations). */
    suspend fun apply(item: Opened.Decrypted, receivedAt: Instant): Boolean

    /** Order in which one batch is applied (default: arrival order). */
    fun order(items: List<Opened.Decrypted>): List<Opened.Decrypted> = items
}

/**
 * Turns received `Content` into rows. New messages go through `MessageDao.insertIncoming` (duplicates by ULID are
 * ignored, so mailbox redeliveries are harmless). Operations on existing messages (reactions, edits, revokes,
 * votes, checklist ops) are delegated to [operations].
 */
class ContentApplier(
    private val chats: ChatDao,
    private val users: UserDao,
    private val messages: MessageDao,
    private val operations: OperationApplier? = null,
    /** Receives `Content.call_key` envelopes, which are handed to the calling engine and never stored. */
    private val callKeys: CallKeyInbox? = null,
    private val polls: PollDao? = null,
    /**
     * Account state from the user's other devices (Phase 166); [selfUserId] gates it to envelopes this account sent,
     * and also tells mentions of us (or `@everyone`) from mentions of others (`null` = any mention).
     */
    private val selfSync: SelfSyncApplier? = null,
    private val selfUserId: (suspend () -> String?)? = null,
) : InboundApplier {
    override suspend fun apply(item: Opened.Decrypted, receivedAt: Instant): Boolean {
        val content = item.content
        if (!content.callKey.isEmpty) {
            callKeys?.deliver(ReceivedCallKey(item.senderUser, item.senderDevice, content.callKey.toByteArray()))
            return false
        }
        val id = item.envelope.id.toUlidOrNull() ?: return false
        if (content.hasSelfSync()) {
            // Never resolveChat here: a self-sync envelope belongs to no conversation.
            val fromSelf = selfUserId?.invoke()?.let { it == item.senderUser } == true
            return if (fromSelf) selfSync?.apply(content.selfSync, id) ?: false else false
        }
        val selfId = selfUserId?.invoke()
        val fromSelf = selfId != null && selfId == item.senderUser
        if (!fromSelf && isBlockedDirect(item)) return false
        val chatId = if (fromSelf) resolveOwnChat(item) else resolveChat(item)
        val cleared = !content.resendOf.isEmpty && clearPlaceholder(content, item.senderUser)
        return when {
            content.isOnlyResendNotice() -> cleared
            content.isOperation() -> operations?.apply(chatId, id, item, receivedAt) ?: false
            else -> insertMessage(item, id, chatId, selfId, receivedAt)
        }
    }

    private suspend fun insertMessage(item: Opened.Decrypted, id: Ulid, chatId: Ulid, selfId: String?, receivedAt: Instant): Boolean {
        val content = item.content
        val fromSelf = selfId != null && selfId == item.senderUser
        val serverTs = item.envelope.serverTs.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        val message = MessageEntity(
            id = id,
            chatId = chatId,
            senderUserId = item.senderUser,
            senderDeviceId = item.senderDevice,
            // A copy of what this account sent from another device: shown as sent, never unread or notified.
            isOutgoing = fromSelf,
            type = content.messageType(),
            body = content.text.takeIf { it.isNotEmpty() },
            status = if (fromSelf) MessageStatus.SENT else MessageStatus.RECEIVED,
            timestamp = content.sentAt.takeIf { it > 0 }?.let(Instant::ofEpochMilli) ?: serverTs ?: receivedAt,
            serverTimestamp = serverTs,
            receivedAt = receivedAt,
            replyToMessageId = runCatching { content.reply.messageId.toUlidOrNull() }.getOrNull(),
            threadRootId = runCatching { content.threadRoot.toUlidOrNull() }.getOrNull(),
            expireTimerSeconds = content.expireTimerS.takeIf { it > 0 }?.toLong(),
            forwardCount = forwardCountOf(content.flags),
            isViewOnce = content.flags and (Content.Flag.VIEW_ONCE_VALUE or Content.Flag.BURN_AFTER_READING_VALUE) != 0,
            isSilent = content.flags and Content.Flag.SILENT_CONTENT_VALUE != 0,
            hlc = HybridLogicalClock.of(id),
        )
        val mentionsSelf = !fromSelf && content.mentionsList.any { m ->
            selfId == null || m.userId.isEmpty || runCatching { m.userId.toUlidOrNull()?.toString() }.getOrNull() == selfId
        }
        val bundle = InboundContent.bundle(message, content, receivedAt)
        val inserted = messages.insertIncoming(bundle, countAsUnread = !fromSelf, mentionsSelf = mentionsSelf)
        if (inserted && content.hasPoll()) polls?.let { InboundContent.createPoll(it, id, content.poll, receivedAt) }
        return inserted
    }

    /** The message that could not be read is here (or its author has nothing to send again): its placeholder goes. */
    private suspend fun clearPlaceholder(content: Content, author: String): Boolean {
        val id = runCatching { content.resendOf.toUlidOrNull() }.getOrNull() ?: return false
        val row = messages.get(id)?.takeIf { it.systemEvent == SystemEvent.MESSAGE_PENDING && it.senderUserId == author } ?: return false
        messages.deleteForMe(listOf(row.id))
        return true
    }

    private fun Content.isOnlyResendNotice(): Boolean =
        !resendOf.isEmpty && toBuilder().clearResendOf().clearKtHead().build() == Content.getDefaultInstance()

    private fun forwardCountOf(flags: Int): Int = when {
        flags and Content.Flag.FREQUENTLY_FORWARDED_VALUE != 0 -> InboundContent.FREQUENT_FORWARD_COUNT
        flags and Content.Flag.FORWARDED_VALUE != 0 -> 1
        else -> 0
    }

    /**
     * New messages first (arrival order), then operations and self-sync ops sorted by (HLC, operation ULID): an
     * operation never runs before a message it targets from the same batch, and concurrent operations resolve
     * independently of arrival.
     */
    override fun order(items: List<Opened.Decrypted>): List<Opened.Decrypted> {
        val (ops, plain) = items.partition { it.content.isOperation() || it.content.hasSelfSync() }
        return plain + ops.sortedBy { item -> item.envelope.id.toUlidOrNullSafe()?.let(OpStamp::of) }
    }

    private fun ByteString.toUlidOrNullSafe(): Ulid? = runCatching { toUlidOrNull() }.getOrNull()

    /**
     * One-to-one traffic (messages, reactions, edits, typing) from a blocked user is dropped before it can create
     * or touch a chat. Traffic of a group we know still applies: blocking a member doesn't remove them from shared groups.
     */
    private suspend fun isBlockedDirect(item: Opened.Decrypted): Boolean {
        val group = item.envelope.groupId.toUlidOrNullSafe()
        if (group != null && chats.get(group) != null) return false
        return users.get(item.senderUser)?.isBlocked == true
    }

    private suspend fun resolveChat(item: Opened.Decrypted): Ulid {
        ensureUser(item.senderUser, item.envelope.serverTs)
        val group = runCatching { item.envelope.groupId.toUlidOrNull() }.getOrNull()
        val at = Instant.ofEpochMilli(item.envelope.serverTs)
        if (group != null) {
            if (chats.get(group) == null) chats.insert(ChatEntity(id = group, type = ChatType.GROUP, createdAt = at, updatedAt = at))
            return group
        }
        // A stranger's first message opens a message request rather than an inbox chat; an existing chat (one we
        // started, or already accepted) is reused as it is.
        val stranger = users.get(item.senderUser)?.isContact != true
        return chats.getOrCreateDirectChat(item.senderUser) {
            ChatEntity(
                id = directChatId(item.envelope.id.toUlidOrNull()),
                type = ChatType.DIRECT,
                peerUserId = item.senderUser,
                createdAt = at,
                updatedAt = at,
                isRequest = stranger,
            )
        }.id
    }

    /**
     * The chat of a copy this account sent from another device: the group it was sent to, the 1:1 chat with
     * `Content.sync_destination`, or else the note-to-self chat (a copy with neither was sent to no one else).
     */
    private suspend fun resolveOwnChat(item: Opened.Decrypted): Ulid {
        val group = runCatching { item.envelope.groupId.toUlidOrNull() }.getOrNull()
        if (group != null) return resolveChat(item)
        val at = Instant.ofEpochMilli(item.envelope.serverTs)
        val peer = runCatching { item.content.syncDestination.toUlidOrNull()?.toString() }.getOrNull()
        if (peer != null) {
            ensureUser(peer, item.envelope.serverTs)
            val id = directChatId(item.envelope.id.toUlidOrNull())
            return chats.getOrCreateDirectChat(peer) {
                ChatEntity(id = id, type = ChatType.DIRECT, peerUserId = peer, createdAt = at, updatedAt = at)
            }.id
        }
        chats.findNoteToSelf()?.let { return it.id }
        val noteId = directChatId(item.envelope.id.toUlidOrNull())
        val note = ChatEntity(id = noteId, type = ChatType.NOTE_TO_SELF, createdAt = at, updatedAt = at)
        chats.insert(note)
        return note.id
    }

    /** A sender we have never seen gets a minimal row (display name = id) until contact sync fills it in. */
    private suspend fun ensureUser(userId: String, serverTs: Long) {
        if (users.get(userId) != null) return
        val at = Instant.ofEpochMilli(serverTs)
        users.upsert(UserEntity(id = userId, displayName = userId, isContact = false, createdAt = at, updatedAt = at))
    }

    /** New direct chats take the first message's ULID as their id (unique, time-ordered). */
    private fun directChatId(messageId: Ulid?): Ulid = requireNotNull(messageId)

    private fun Content.isOperation(): Boolean = hasReaction() || hasEdit() || hasRevoke() || hasPollVote() || hasPin() ||
        hasDisappearingTimer() || isChecklistChange()

    private fun Content.isChecklistChange(): Boolean = hasChecklist() && checklist.op != ChecklistOp.Op.CREATE

    private fun Content.messageType(): MessageType = when {
        hasPoll() -> MessageType.POLL
        hasChecklist() -> MessageType.CHECKLIST
        hasLocation() -> if (location.live) MessageType.LIVE_LOCATION else MessageType.LOCATION
        hasContact() -> MessageType.CONTACT_CARD
        hasCalendar() -> MessageType.CALENDAR_EVENT
        attachmentsCount > 0 -> when (getAttachments(0).kind) {
            MediaAttachment.Kind.IMAGE -> MessageType.IMAGE
            MediaAttachment.Kind.VIDEO -> MessageType.VIDEO
            MediaAttachment.Kind.VOICE_NOTE, MediaAttachment.Kind.AUDIO -> MessageType.VOICE_NOTE
            MediaAttachment.Kind.STICKER -> MessageType.STICKER
            MediaAttachment.Kind.VIDEO_CIRCLE -> MessageType.VIDEO_CIRCLE
            MediaAttachment.Kind.GIF -> MessageType.GIF
            else -> MessageType.DOCUMENT
        }
        else -> MessageType.TEXT
    }
}

/** Applies a non-message operation (Phase 070 conflict resolution). */
fun interface OperationApplier {
    suspend fun apply(chatId: Ulid, operationId: Ulid, item: Opened.Decrypted, receivedAt: Instant): Boolean
}
