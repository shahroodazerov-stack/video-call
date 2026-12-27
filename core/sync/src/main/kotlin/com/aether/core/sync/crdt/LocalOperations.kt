package com.aether.core.sync.crdt

import com.aether.core.common.id.Ulid
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.PinDao
import com.aether.core.database.dao.ReactionDao
import com.aether.core.database.entity.PinnedMessageEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.disappearingTimer
import com.aether.core.proto.wire.edit
import com.aether.core.proto.wire.pin
import com.aether.core.proto.wire.reaction
import com.aether.core.proto.wire.revoke
import com.aether.core.sync.chat.SystemNotices
import com.aether.core.sync.outbox.OutboxProcessor
import java.time.Instant

/**
 * Local side of the CRDT: applies the user's own edit/revoke/reaction/pin immediately (optimistic, SSOT) and queues
 * the operation in the same transaction (an empty recipient list still self-syncs to the user's other devices). The operation id is
 * minted by the [HybridLogicalClock], so the stamp the
 * local DAOs store is exactly the stamp every peer recovers from the id.
 */
class LocalOperations(
    private val transaction: DatabaseTransactionRunner,
    private val hlc: HybridLogicalClock,
    private val outbox: OutboxProcessor,
    private val messages: MessageDao,
    private val reactions: ReactionDao,
    private val pins: PinDao,
    /** Needed only by [setDisappearingTimer]. */
    private val chats: ChatDao? = null,
    private val selfUserId: suspend () -> String,
) {
    suspend fun react(
        chatId: Ulid,
        messageId: Ulid,
        emoji: String,
        recipients: List<String>,
        remove: Boolean = false,
        groupId: Ulid? = null,
    ): Boolean {
        val id = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(id)
        val self = selfUserId()
        val body = content {
            reaction = reaction {
                targetId = messageId.toByteString()
                this.emoji = emoji
                this.remove = remove
            }
        }
        return transaction {
            val applied = if (remove) {
                reactions.remove(messageId, self, emoji, stamp) > 0
            } else {
                reactions.react(ReactionEntity(messageId, self, emoji, at(stamp), isPending = true, hlc = stamp), exclusive = true)
            }
            if (applied) queue(OutboxKind.REACTION, chatId, messageId, recipients, body.toByteArray(), id, groupId)
            applied
        }.also { outbox.wake() }
    }

    suspend fun edit(chatId: Ulid, messageId: Ulid, newText: String, recipients: List<String>, groupId: Ulid? = null): Boolean {
        val id = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(id)
        val body = content {
            edit = edit {
                targetId = messageId.toByteString()
                text = newText
            }
        }
        return transaction {
            val applied = messages.applyEdit(messageId, newText, at(stamp), stamp)
            if (applied && !outbox.amend(messageId, newText)) {
                queue(OutboxKind.EDIT, chatId, messageId, recipients, body.toByteArray(), id, groupId)
            }
            applied
        }.also { outbox.wake() }
    }

    suspend fun revoke(chatId: Ulid, messageId: Ulid, recipients: List<String>, groupId: Ulid? = null): Boolean {
        val id = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(id)
        return transaction {
            val current = messages.get(messageId) ?: return@transaction false
            if (current.isRevoked) return@transaction false
            val body = content {
                revoke = revoke {
                    targetId = messageId.toByteString()
                    byAdmin = !current.isOutgoing
                }
            }
            val unsent = outbox.withdraw(messageId)
            messages.revoke(messageId, at(stamp), stamp, byAdmin = !current.isOutgoing)
            val stuckTick = current.isOutgoing && current.status in UNSENT_LOOKING
            if (stuckTick) messages.setStatus(messageId, MessageStatus.SENT)
            if (!unsent) queue(OutboxKind.REVOKE, chatId, messageId, recipients, body.toByteArray(), id, groupId)
            true
        }.also { outbox.wake() }
    }

    /**
     * Pins [messageId] (Phase 109) and syncs the pin to every participant as a `Pin` operation carrying its HLC
     * (gap G5). Returns the pins evicted by the 5-per-chat cap; peers apply the same cap deterministically.
     */
    suspend fun pin(chatId: Ulid, messageId: Ulid, recipients: List<String> = emptyList(), groupId: Ulid? = null): List<Ulid> {
        val id = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(id)
        val pin = PinnedMessageEntity(chatId = chatId, messageId = messageId, pinnedBy = selfUserId(), pinnedAt = at(stamp), hlc = stamp)
        return transaction {
            val evicted = pins.pin(pin)
            queue(OutboxKind.PIN, chatId, messageId, recipients, pinBody(messageId, unpin = false, stamp), id, groupId)
            evicted
        }.also { outbox.wake() }
    }

    /** Unpins [messageId] locally and on every participant's device; the unpin leaves an LWW tombstone. */
    suspend fun unpin(chatId: Ulid, messageId: Ulid, recipients: List<String> = emptyList(), groupId: Ulid? = null): Boolean {
        val id = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(id)
        return transaction {
            val removed = pins.unpin(chatId, messageId, stamp) > 0
            if (removed) queue(OutboxKind.PIN, chatId, messageId, recipients, pinBody(messageId, unpin = true, stamp), id, groupId)
            removed
        }.also { outbox.wake() }
    }

    /**
     * Sets the chat's disappearing timer (`null` = off) for every participant: applied here with a fresh HLC and
     * sent as a `DisappearingTimer` operation, which peers apply last-writer-wins on the same stamp. Returns false if
     * a newer change already holds (nothing is sent then).
     */
    suspend fun setDisappearingTimer(chatId: Ulid, seconds: Long?, recipients: List<String>, groupId: Ulid? = null): Boolean {
        val dao = requireNotNull(chats) { "LocalOperations was built without a ChatDao" }
        val id = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(id)
        val body = content { disappearingTimer = disappearingTimer { this.seconds = (seconds ?: 0L).toInt() } }
        val self = selfUserId()
        return transaction {
            val applied = dao.setDisappearingTimer(chatId, seconds, stamp, at(stamp)) > 0
            if (applied) {
                SystemNotices.timerChanged(messages, id, chatId, self, own = true, seconds, at(stamp))
                queue(OutboxKind.DISAPPEARING_TIMER, chatId, null, recipients, body.toByteArray(), id, groupId)
            }
            applied
        }.also { outbox.wake() }
    }

    private fun pinBody(messageId: Ulid, unpin: Boolean, stamp: Long): ByteArray = content {
        pin = pin {
            targetId = messageId.toByteString()
            this.unpin = unpin
            hlc = stamp
        }
    }.toByteArray()

    private suspend fun queue(
        kind: OutboxKind,
        chatId: Ulid,
        target: Ulid?,
        recipients: List<String>,
        body: ByteArray,
        id: Ulid,
        groupId: Ulid?,
    ) {
        outbox.enqueue(outbox.newOperation(kind, chatId, target, recipients, body, groupId = groupId, operationId = id))
    }

    private companion object {
        /** A deleted bubble must not keep a queued clock or a failed mark: there is nothing left to send or retry. */
        val UNSENT_LOOKING = setOf(MessageStatus.QUEUED, MessageStatus.SENDING, MessageStatus.FAILED)
    }

    private fun at(stamp: Long): Instant = Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp))
}
