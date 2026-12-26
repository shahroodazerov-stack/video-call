package com.aether.feature.chat.conversation

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.feature.chat.R
import com.aether.feature.chat.model.MessageUiModel

/** Long-press menu entries (Phases 092–109). */
enum class MessageActionId(@StringRes val label: Int, val icon: AetherIcon, val destructive: Boolean = false) {
    MORE_REACTIONS(R.string.chat_reactions_more, AetherIcon.More),
    REPLY(R.string.chat_action_reply, AetherIcon.Reply),
    REPLY_PRIVATELY(R.string.chat_action_reply_privately, AetherIcon.Reply),
    THREAD(R.string.chat_action_thread, AetherIcon.Chats),
    FORWARD(R.string.chat_action_forward, AetherIcon.Forward),
    COPY(R.string.chat_action_copy, AetherIcon.Copy),
    EDIT(R.string.chat_action_edit, AetherIcon.Draw),
    INFO(R.string.chat_action_info, AetherIcon.TickSent),
    HISTORY(R.string.chat_action_history, AetherIcon.Undo),
    STAR(R.string.chat_action_star, AetherIcon.Star),
    UNSTAR(R.string.chat_action_unstar, AetherIcon.Star),
    PIN(R.string.chat_action_pin, AetherIcon.Pin),
    UNPIN(R.string.chat_action_unpin, AetherIcon.Pin),
    REMIND(R.string.chat_action_remind, AetherIcon.TickQueued),
    RETRY(R.string.chat_action_retry, AetherIcon.TickFailed),
    SELECT(R.string.chat_action_select, AetherIcon.TickSent),
    REPORT(R.string.chat_action_report, AetherIcon.TickFailed, destructive = true),
    DELETE(R.string.chat_action_delete, AetherIcon.Delete, destructive = true),
}

/** Batch actions of the multi-select bar (Phase 096). */
@Immutable
data class SelectionCapabilities(val canCopy: Boolean, val canForward: Boolean, val canRevoke: Boolean, val allStarred: Boolean)

/** Pure menu rules, unit-tested. */
object MessageActions {
    fun forMessage(
        message: MessageUiModel,
        isPinned: Boolean,
        inThread: Boolean = false,
        inGroup: Boolean = false,
    ): List<MessageActionId> = buildList {
        val live = !message.isRevoked
        val secret = message.isViewOnce
        if (live) add(MessageActionId.MORE_REACTIONS)
        if (live) add(MessageActionId.REPLY)
        if (canReplyPrivately(message, inGroup)) add(MessageActionId.REPLY_PRIVATELY)
        if (live && !inThread) add(MessageActionId.THREAD)
        if (live && !secret) add(MessageActionId.FORWARD)
        if (live && !secret && message.copyableText != null) add(MessageActionId.COPY)
        if (message.canEdit) add(MessageActionId.EDIT)
        if (live && message.isOutgoing && !inThread) add(MessageActionId.INFO)
        if (message.isEdited && live) add(MessageActionId.HISTORY)
        if (live) add(if (message.isStarred) MessageActionId.UNSTAR else MessageActionId.STAR)
        if (live && !inThread) add(if (isPinned) MessageActionId.UNPIN else MessageActionId.PIN)
        if (live && !secret) add(MessageActionId.REMIND)
        if (message.isFailed) add(MessageActionId.RETRY)
        if (!inThread) add(MessageActionId.SELECT)
        if (live && !message.isOutgoing && message.senderId != null) add(MessageActionId.REPORT)
        add(MessageActionId.DELETE)
    }

    private fun canReplyPrivately(message: MessageUiModel, inGroup: Boolean) =
        inGroup && !message.isRevoked && !message.isViewOnce &&
            !message.isOutgoing && message.senderId != null && message.copyableText != null

    /** "Delete for everyone": your own messages, or anyone's in a group you administer ([canModerate]). */
    fun canRevoke(messages: Collection<MessageUiModel>, canModerate: Boolean = false): Boolean =
        messages.isNotEmpty() && messages.all { (it.isOutgoing || canModerate) && !it.isRevoked }

    fun selection(messages: Collection<MessageUiModel>, canModerate: Boolean = false): SelectionCapabilities {
        val live = messages.filter { !it.isRevoked }
        return SelectionCapabilities(
            canCopy = live.any { !it.isViewOnce && it.copyableText != null },
            canForward = live.isNotEmpty() && live.size == messages.size && live.none { it.isViewOnce },
            canRevoke = canRevoke(messages, canModerate),
            allStarred = messages.isNotEmpty() && messages.all { it.isStarred },
        )
    }
}
