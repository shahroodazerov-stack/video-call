package com.aether.core.sync.crdt

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.ChecklistDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.PinDao
import com.aether.core.database.dao.PollDao
import com.aether.core.database.dao.ReactionDao
import com.aether.core.database.entity.ChecklistItemEntity
import com.aether.core.database.entity.PinnedMessageEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.ChecklistOp
import com.aether.core.proto.wire.Content
import com.aether.core.sync.chat.DisappearingTimerPolicy
import com.aether.core.sync.chat.SystemNotices
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.inbound.OperationApplier
import com.google.protobuf.ByteString
import java.time.Instant

/**
 * Phase 070 — conflict-free application of remote operations. Every operation's HLC is recovered from its id
 * ([HybridLogicalClock.of]) and merged into the local clock; the DAOs then apply last-writer-wins by HLC:
 *
 * - **Edits**: only the author may edit; stale (HLC ≤ current) and post-revoke edits are dropped.
 * - **Revokes**: only the author (or a group admin flag from the author's own device); terminal, wins over edits.
 * - **Reactions**: one per user (exclusive), newest HLC wins; removal deletes only older states.
 * - **Poll votes**: whole-ballot LWW per voter.
 * - **Checklists**: per-field LWW registers (text, checked, position, tombstone) merged by `ChecklistItemEntity.merge`,
 *   so concurrent check/rename/reorder on different fields all survive.
 *
 * Within one sync batch operations are applied in [OpStamp] order (HLC, then operation ULID), which makes the result
 * independent of arrival order inside the batch.
 * - **Pins**: LWW per (chat, message) by the HLC carried in the `Pin` operation; unpins leave tombstones (Phase 109).
 * - **Disappearing timer**: one LWW register per chat (`chats.disappearing_timer_hlc`); only participants allowed by
 *   [DisappearingTimerPolicy] may set it, and only to a value the UI offers.
 */
class CrdtOperationApplier(
    private val messages: MessageDao,
    private val reactions: ReactionDao,
    private val polls: PollDao,
    private val checklists: ChecklistDao,
    private val hlc: HybridLogicalClock,
    private val pins: PinDao? = null,
    private val chats: ChatDao? = null,
    private val groups: GroupDao? = null,
    /** Tells this account's own changes (synced from its other devices) from everyone else's, for notices. */
    private val selfUserId: (suspend () -> String?)? = null,
) : OperationApplier {
    override suspend fun apply(chatId: Ulid, operationId: Ulid, item: Opened.Decrypted, receivedAt: Instant): Boolean {
        val stamp = HybridLogicalClock.of(operationId)
        hlc.observe(stamp)
        val at = Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp))
        val content = item.content
        return when {
            content.hasReaction() -> applyReaction(content, item.senderUser, at, stamp)
            content.hasEdit() -> applyEdit(content, item.senderUser, at, stamp)
            content.hasRevoke() -> applyRevoke(content, item.senderUser, at, stamp)
            content.hasPollVote() -> applyVote(content, item.senderUser, at, stamp)
            content.hasChecklist() -> applyChecklist(content.checklist, item.senderUser, at, stamp)
            content.hasPin() -> applyPin(chatId, content, item.senderUser)
            content.hasDisappearingTimer() -> applyTimer(chatId, operationId, content.disappearingTimer.seconds, item.senderUser, at, stamp)
            else -> false
        }
    }

    private suspend fun applyReaction(content: Content, sender: String, at: Instant, stamp: Long): Boolean {
        val target = content.reaction.targetId.ulid() ?: return false
        if (messages.get(target) == null) return false
        return if (content.reaction.remove) {
            reactions.remove(target, sender, content.reaction.emoji, stamp) > 0
        } else {
            reactions.react(ReactionEntity(target, sender, content.reaction.emoji, at, isPending = false, hlc = stamp), exclusive = true)
        }
    }

    /** Pins carry their HLC explicitly (gap G5); LWW against the stored pin and unpin tombstone. */
    private suspend fun applyPin(chatId: Ulid, content: Content, sender: String): Boolean {
        val dao = pins ?: return false
        val target = content.pin.targetId.ulid() ?: return false
        val message = messages.get(target) ?: return false
        if (message.chatId != chatId || message.isRevoked) return false
        val stamp = content.pin.hlc.takeIf { it > 0 } ?: return false
        hlc.observe(stamp)
        return if (content.pin.unpin) {
            dao.unpin(chatId, target, stamp) > 0
        } else {
            val pin = PinnedMessageEntity(chatId, target, sender, Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp)), stamp)
            dao.pin(pin)
            dao.isPinned(chatId, target)
        }
    }

    private suspend fun applyTimer(chatId: Ulid, id: Ulid, wireSeconds: Int, sender: String, at: Instant, stamp: Long): Boolean {
        val dao = chats ?: return false
        val seconds = wireSeconds.toUInt().toLong().takeIf { it > 0 }
        if (!DisappearingTimerPolicy.isValid(seconds)) return false
        if (!DisappearingTimerPolicy.mayChange(dao, groups, chatId, sender)) return false
        if (dao.setDisappearingTimer(chatId, seconds, stamp, at) == 0) return false
        val own = selfUserId?.invoke() == sender
        SystemNotices.timerChanged(messages, id, chatId, sender, own, seconds, at)
        return true
    }

    private suspend fun applyEdit(content: Content, sender: String, at: Instant, stamp: Long): Boolean {
        val target = content.edit.targetId.ulid() ?: return false
        val current = messages.get(target) ?: return false
        if (current.senderUserId != sender) return false
        return messages.applyEdit(target, content.edit.text, at, stamp)
    }

    private suspend fun applyRevoke(content: Content, sender: String, at: Instant, stamp: Long): Boolean {
        val target = content.revoke.targetId.ulid() ?: return false
        val current = messages.get(target) ?: return false
        if (current.senderUserId != sender && !content.revoke.byAdmin) return false
        if (current.isRevoked) return false
        messages.revoke(target, at, stamp)
        return true
    }

    private suspend fun applyVote(content: Content, sender: String, at: Instant, stamp: Long): Boolean {
        val poll = content.pollVote.pollId.ulid() ?: return false
        return polls.castVote(poll, sender, content.pollVote.optionIndexesList.toSet(), at, stamp, pending = false)
    }

    private suspend fun applyChecklist(op: ChecklistOp, sender: String, at: Instant, stamp: Long): Boolean {
        val checklist = op.checklistId.ulid() ?: return false
        if (messages.get(checklist) == null) return false
        val updates: List<ChecklistItemEntity> = when (op.op) {
            ChecklistOp.Op.ADD_ITEM -> listOf(
                blank(checklist, op.itemId, sender, at).copy(
                    text = op.text,
                    textHlc = stamp,
                    position = position(op.itemId),
                    positionHlc = stamp,
                ),
            )
            ChecklistOp.Op.RENAME_ITEM -> listOf(blank(checklist, op.itemId, sender, at).copy(text = op.text, textHlc = stamp))
            ChecklistOp.Op.CHECK, ChecklistOp.Op.UNCHECK -> listOf(
                blank(checklist, op.itemId, sender, at).copy(
                    isChecked = op.op == ChecklistOp.Op.CHECK,
                    checkedBy = sender,
                    checkedHlc = stamp,
                ),
            )
            ChecklistOp.Op.REMOVE_ITEM -> listOf(blank(checklist, op.itemId, sender, at).copy(isDeleted = true, deletedHlc = stamp))
            ChecklistOp.Op.REORDER -> op.orderList.mapIndexed { index, itemId ->
                blank(checklist, itemId, sender, at).copy(position = position(index), positionHlc = stamp)
            }
            else -> emptyList()
        }
        if (updates.isEmpty()) return false
        // Fields this op does not touch carry HLC 0, so the field-wise merge keeps the stored values for them.
        checklists.merge(updates)
        return true
    }

    private fun blank(checklist: Ulid, itemId: Int, sender: String, at: Instant) = ChecklistItemEntity(
        id = itemUlid(checklist, itemId),
        messageId = checklist,
        text = "",
        textHlc = 0,
        position = position(itemId),
        createdBy = sender,
        createdAt = at,
    )

    private fun ByteString.ulid(): Ulid? = runCatching { toUlidOrNull() }.getOrNull()

    companion object {
        private const val POSITION_DIGITS = 10
        private const val ITEM_ID_BYTES = 4

        /** Fractional-index key for a slot (fixed width so it sorts lexicographically). */
        fun position(slot: Int): String = slot.toUInt().toString().padStart(POSITION_DIGITS, '0')

        /** Stable row id for wire item [itemId] of [checklist]: the checklist id with its last 4 bytes = item id. */
        fun itemUlid(checklist: Ulid, itemId: Int): Ulid {
            val bytes = checklist.toBytes()
            for (i in 0 until ITEM_ID_BYTES) {
                bytes[Ulid.BYTES - ITEM_ID_BYTES + i] = (itemId shr (Byte.SIZE_BITS * (ITEM_ID_BYTES - 1 - i))).toByte()
            }
            return Ulid.fromBytes(bytes)
        }
    }
}
