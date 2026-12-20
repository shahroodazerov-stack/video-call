package com.aether.feature.home.data

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.DraftEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.database.relation.ChatListItem
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.sync.chat.ChatActivity
import com.aether.feature.home.model.ActivityKind
import com.aether.feature.home.model.ChatKind
import com.aether.feature.home.model.ChatPreview
import com.aether.feature.home.model.LiveActivity
import com.aether.feature.home.model.NoticeKind
import com.aether.feature.home.model.PreviewKind
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatRowMapperTest {
    private val zone = ZoneId.of("Europe/London")
    private val mapper = ChatRowMapper(zone, Locale.US)
    private val now = Instant.parse("2026-12-17T15:00:00Z")
    private val chatId = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD")

    private fun chat(type: ChatType = ChatType.DIRECT, at: Instant = now.minusSeconds(600)) = ChatEntity(
        id = chatId,
        type = type,
        peerUserId = if (type == ChatType.DIRECT) "ada" else null,
        title = if (type == ChatType.GROUP) "Design crew" else null,
        lastMessageAt = at,
        unreadCount = 2,
        createdAt = at,
        updatedAt = at,
    )

    private fun message(outgoing: Boolean, type: MessageType = MessageType.TEXT, body: String? = "Hello\nsecond line") = MessageEntity(
        id = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KE"),
        chatId = chatId,
        senderUserId = if (outgoing) "me" else "grace",
        isOutgoing = outgoing,
        type = type,
        body = body,
        status = if (outgoing) MessageStatus.DELIVERED else MessageStatus.RECEIVED,
        timestamp = now,
    )

    private val ada = UserEntity(id = "ada", displayName = "Ada Lovelace", createdAt = now, updatedAt = now)
    private val grace = UserEntity(id = "grace", displayName = "Grace", createdAt = now, updatedAt = now)

    private fun item(chat: ChatEntity, last: MessageEntity?, draft: DraftEntity? = null) =
        ChatListItem(chat, if (chat.type == ChatType.DIRECT) ada else null, last, draft, null, null)

    @Test
    fun `direct chats use the peer name, the first line of text and delivery ticks`() {
        val row = mapper.map(item(chat(), message(outgoing = true)), now, null, emptyMap(), "me")
        assertEquals("Ada Lovelace", row.title)
        assertEquals(ChatKind.Direct, row.kind)
        assertEquals(ChatPreview.Message(PreviewKind.Text, "Hello", fromSelf = true, sender = null), row.preview)
        assertEquals(MessageTickStatus.Delivered, row.tick)
        assertEquals(2, row.unread)
        assertEquals("2:50 PM", row.timeLabel.replace('\u202F', ' '))
    }

    @Test
    fun `group previews and activity carry the member's name`() {
        val group = chat(ChatType.GROUP)
        val activity = PeerActivity("grace", ChatActivity.RECORDING_VOICE)
        val item = item(group, message(outgoing = false, MessageType.IMAGE, "Palette"))
        val row = mapper.map(item, now, activity, mapOf("grace" to grace), "me")
        assertEquals("Design crew", row.title)
        assertEquals(ChatPreview.Message(PreviewKind.Photo, "Palette", fromSelf = false, sender = "Grace"), row.preview)
        assertEquals(LiveActivity(ActivityKind.RecordingVoice, "Grace"), row.activity)
        assertNull(row.tick)
        assertEquals(setOf("grace"), ChatRowMapper.nameIds(listOf(item(group, message(false))), emptyMap()))
    }

    @Test
    fun `a disappearing-timer notice previews as the change, with its author and no tick`() {
        val notice = message(outgoing = false, MessageType.SYSTEM, body = null)
            .copy(systemEvent = SystemEvent.DISAPPEARING_TIMER, systemValue = 3_600L)
        val group = mapper.map(item(chat(ChatType.GROUP), notice), now, null, mapOf("grace" to grace), "me")
        assertEquals(ChatPreview.Notice(NoticeKind.TimerOn, fromSelf = false, sender = "Grace"), group.preview)
        val off = notice.copy(isOutgoing = true, senderUserId = "me", status = MessageStatus.SENT, systemValue = null)
        val mine = mapper.map(item(chat(), off), now, null, emptyMap(), "me")
        assertEquals(ChatPreview.Notice(NoticeKind.TimerOff, fromSelf = true, sender = null), mine.preview)
        assertNull(mine.tick)
        val added = notice.copy(systemEvent = SystemEvent.MEMBERS_ADDED, systemValue = null, systemArgs = "bob,me")
        val joined = mapper.map(item(chat(ChatType.GROUP), added), now, null, mapOf("grace" to grace), "me")
        assertEquals(ChatPreview.Notice(NoticeKind.AddedYou, fromSelf = false, sender = "Grace"), joined.preview)
    }

    @Test
    fun `own activity from another device, revoked messages and drafts`() {
        val own = PeerActivity("me", ChatActivity.TYPING)
        val revoked = message(outgoing = true).copy(isRevoked = true)
        val draft = DraftEntity(chatId = chatId, text = "  half a thought ", updatedAt = now)
        val row = mapper.map(item(chat(), revoked, draft), now, own, emptyMap(), "me")
        assertNull(row.activity)
        assertEquals(ChatPreview.Deleted, row.preview)
        assertNull(row.tick)
        assertEquals("half a thought", row.draft)
    }

    @Test
    fun `activity is looked up by presence scope and skips this account and idle peers`() {
        val direct = item(chat(), null)
        val group = item(chat(ChatType.GROUP), null)
        val all = mapOf(
            "ada" to mapOf("ada" to ChatActivity.TYPING),
            chatId.toString() to mapOf("me" to ChatActivity.TYPING, "zed" to ChatActivity.RECORDING_VIDEO, "bob" to ChatActivity.IDLE),
        )
        assertEquals("ada", ChatRowMapper.scopeKey(direct))
        assertEquals(PeerActivity("ada", ChatActivity.TYPING), ChatRowMapper.activityOf(direct, all, "me"))
        assertEquals(PeerActivity("zed", ChatActivity.RECORDING_VIDEO), ChatRowMapper.activityOf(group, all, "me"))
        assertNull(ChatRowMapper.activityOf(direct, all - "ada", "me"))
        val row = mapper.map(group, now, PeerActivity("bob", ChatActivity.IDLE), emptyMap(), "me")
        assertNull(row.activity)
    }

    @Test
    fun `mute and pin state follow the chat`() {
        val muted = chat().copy(mutedUntil = now.plusSeconds(60), pinnedAt = now)
        val row = mapper.map(item(muted, null), now, null, emptyMap(), "me")
        assertTrue(row.muted)
        assertTrue(row.pinned)
        assertEquals(ChatPreview.Empty, row.preview)
        assertFalse(mapper.map(item(chat().copy(mutedUntil = now.minusSeconds(1)), null), now, null, emptyMap(), "me").muted)
    }

    @Test
    fun `time labels are time today, weekday this week, date before`() {
        assertEquals("Mon", mapper.timeLabel(Instant.parse("2026-12-14T09:00:00Z"), now))
        assertEquals("12/1/26", mapper.timeLabel(Instant.parse("2026-12-01T09:00:00Z"), now))
        assertEquals("Wed", mapper.timeLabel(Instant.parse("2026-12-16T23:30:00Z"), now))
    }
}
