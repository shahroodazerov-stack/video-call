package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.database.relation.MessageBundle
import java.time.Instant

/**
 * Timeline notices (`SYSTEM` rows) for chat changes every participant should see, such as a new disappearing
 * timer. They are written where the change is applied, on every device, and never sent: the text is rendered from
 * [MessageEntity.systemEvent] in the reader's language. They move the chat summary but never count as unread.
 */
object SystemNotices {
    /** Records that [actor] set the chat's disappearing timer to [seconds] (`null` = off); [id] is the change's id. */
    suspend fun timerChanged(messages: MessageDao, id: Ulid, chatId: Ulid, actor: String, own: Boolean, seconds: Long?, at: Instant) {
        record(messages, Notice(id, chatId, actor, own, at), SystemEvent.DISAPPEARING_TIMER, value = seconds)
    }

    /**
     * Records [event] by [Notice.actor]; [value] and [args] are the event's arguments (see [SystemEvent]). A notice
     * whose id is already stored (a redelivered change) is not written twice.
     */
    suspend fun record(messages: MessageDao, notice: Notice, event: SystemEvent, value: Long? = null, args: String? = null) {
        val row = MessageEntity(
            id = notice.id,
            chatId = notice.chatId,
            senderUserId = notice.actor,
            isOutgoing = notice.own,
            type = MessageType.SYSTEM,
            status = if (notice.own) MessageStatus.SENT else MessageStatus.RECEIVED,
            timestamp = notice.at,
            systemEvent = event,
            systemValue = value,
            systemArgs = args,
        )
        messages.insertIncoming(MessageBundle(row), countAsUnread = false, mentionsSelf = false)
    }

    /** Packs member ids for `system_args`. */
    fun members(ids: Collection<String>): String = ids.joinToString(SEPARATOR)

    /** Unpacks [members]. */
    fun membersOf(args: String?): List<String> = args?.split(SEPARATOR)?.filter { it.isNotEmpty() }.orEmpty()

    /** Where and by whom: [id] is the change's id (the operation's, or a fresh one for a local change). */
    data class Notice(val id: Ulid, val chatId: Ulid, val actor: String, val own: Boolean, val at: Instant)

    private const val SEPARATOR = ","
}
