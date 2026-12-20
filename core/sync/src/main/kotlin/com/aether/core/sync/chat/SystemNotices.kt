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
        val row = MessageEntity(
            id = id,
            chatId = chatId,
            senderUserId = actor,
            isOutgoing = own,
            type = MessageType.SYSTEM,
            status = if (own) MessageStatus.SENT else MessageStatus.RECEIVED,
            timestamp = at,
            systemEvent = SystemEvent.DISAPPEARING_TIMER,
            systemValue = seconds,
        )
        messages.insertIncoming(MessageBundle(row), countAsUnread = false, mentionsSelf = false)
    }
}
