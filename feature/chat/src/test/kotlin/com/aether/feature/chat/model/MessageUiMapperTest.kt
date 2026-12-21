package com.aether.feature.chat.model

import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.entity.PollOptionEntity
import com.aether.core.database.entity.PollVoteEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.TransferState
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.database.relation.PollWithOptionsAndVotes
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.sync.share.CalendarEvent
import com.aether.core.sync.share.Ics
import com.aether.feature.chat.testing.ulid
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MessageUiMapperTest {
    private val now = Instant.parse("2026-06-01T12:00:00Z")
    private val mapper = MessageUiMapper("me") { now }

    private fun row(
        entity: MessageEntity,
        reactions: List<ReactionEntity> = emptyList(),
        poll: PollWithOptionsAndVotes? = null,
    ) = MessageWithRelations(entity, null, emptyList(), reactions, null, emptyList(), null, null, emptyList(), poll, emptyList(), null)

    private fun photo(state: TransferState, localPath: String? = null) = AttachmentEntity(
        id = ulid(3),
        messageId = ulid(1),
        position = 0,
        kind = AttachmentKind.IMAGE,
        mimeType = "image/webp",
        sizeBytes = 1_000,
        remoteId = "r1",
        localPath = localPath,
        transferState = state,
        createdAt = now,
        updatedAt = now,
    )

    @Test
    fun `a photo the server dropped is marked expired unless a local copy exists`() {
        fun mapped(a: AttachmentEntity) = mapper.map(
            MessageWithRelations(
                entity(type = MessageType.IMAGE, outgoing = false, body = null),
                null,
                listOf(a),
                emptyList(),
                null,
                emptyList(),
                null,
                null,
                emptyList(),
                null,
                emptyList(),
                null,
            ),
        ).attachments.single()
        assertTrue(mapped(photo(TransferState.EXPIRED)).expired)
        assertFalse(mapped(photo(TransferState.EXPIRED, localPath = "/files/p.webp")).expired)
        assertFalse(mapped(photo(TransferState.REMOTE)).expired)
    }

    private fun entity(
        type: MessageType = MessageType.TEXT,
        outgoing: Boolean = true,
        status: MessageStatus = MessageStatus.SENT,
        body: String? = "hi",
        at: Instant = now.minusSeconds(60),
        viewOnce: Boolean = false,
        viewedAt: Instant? = null,
    ) = MessageEntity(
        id = ulid(1),
        chatId = ulid(2),
        senderUserId = if (outgoing) "me" else "alice",
        isOutgoing = outgoing,
        type = type,
        body = body,
        status = status,
        timestamp = at,
        isViewOnce = viewOnce,
        viewedAt = viewedAt,
    )

    @Test
    fun `status maps to queued sent delivered read failed ticks, incoming has none`() {
        assertEquals(MessageTickStatus.Queued, mapper.map(row(entity(status = MessageStatus.QUEUED))).tick)
        assertEquals(MessageTickStatus.Queued, mapper.map(row(entity(status = MessageStatus.SCHEDULED))).tick)
        assertEquals(MessageTickStatus.Sent, mapper.map(row(entity(status = MessageStatus.SENT))).tick)
        assertEquals(MessageTickStatus.Delivered, mapper.map(row(entity(status = MessageStatus.DELIVERED))).tick)
        assertEquals(MessageTickStatus.Read, mapper.map(row(entity(status = MessageStatus.PLAYED))).tick)
        assertEquals(MessageTickStatus.Failed, mapper.map(row(entity(status = MessageStatus.FAILED))).tick)
        assertNull(mapper.map(row(entity(outgoing = false, status = MessageStatus.RECEIVED))).tick)
    }

    @Test
    fun `edit allowed for own text inside 48 hours only`() {
        assertTrue(mapper.map(row(entity())).canEdit)
        assertFalse(mapper.map(row(entity(at = now.minus(Duration.ofHours(49))))).canEdit)
        assertFalse(mapper.map(row(entity(outgoing = false))).canEdit)
        assertFalse(mapper.map(row(entity(type = MessageType.POLL))).canEdit)
    }

    @Test
    fun `reactions group by emoji with self flag, most popular first`() {
        val reactions = listOf(
            ReactionEntity(ulid(1), "alice", "👍", now),
            ReactionEntity(ulid(1), "bob", "👍", now),
            ReactionEntity(ulid(1), "me", "🔥", now.minusSeconds(5)),
        )
        val pills = mapper.map(row(entity(), reactions)).reactions
        assertEquals(listOf("👍", "🔥"), pills.map { it.emoji })
        assertEquals(2, pills[0].count)
        assertFalse(pills[0].includesSelf)
        assertTrue(pills[1].includesSelf)
    }

    @Test
    fun `view once consumed once viewed`() {
        assertFalse(mapper.map(row(entity(viewOnce = true))).viewOnceConsumed)
        assertTrue(mapper.map(row(entity(viewOnce = true, viewedAt = now))).viewOnceConsumed)
    }

    @Test
    fun `quiz poll marks the correct option and own votes`() {
        val pollId = ulid(5)
        val poll = PollWithOptionsAndVotes(
            PollEntity(id = pollId, messageId = ulid(1), question = "2+2?", isQuiz = true, correctOptionIndex = 1, createdAt = now),
            listOf(PollOptionEntity(pollId, 0, "3"), PollOptionEntity(pollId, 1, "4")),
            listOf(PollVoteEntity(pollId, 1, "me", now), PollVoteEntity(pollId, 0, "bob", now)),
        )
        val ui = mapper.map(row(entity(type = MessageType.POLL, body = "2+2?"), poll = poll)).poll!!
        assertTrue(ui.isQuiz)
        assertEquals(listOf(false, true), ui.options.map { it.isCorrect })
        assertEquals(listOf(false, true), ui.options.map { it.selectedBySelf })
        assertTrue(ui.hasVoted)
        assertEquals(2, ui.totalVoters)
        assertEquals(0.5f, ui.options[1].fraction)
    }

    @Test
    fun `markdown is parsed for text but not for polls`() {
        assertFalse(mapper.map(row(entity(body = "**bold**"))).markdown.isPlainText)
        assertTrue(mapper.map(row(entity(type = MessageType.POLL, body = "**q**"))).markdown.blocks.isEmpty())
    }

    @Test
    fun `calendar invites render as event cards with their title, never the raw ics`() {
        val start = Instant.parse("2026-12-20T18:00:00Z")
        val event = CalendarEvent("u1", "Book club", start, start.plusSeconds(7_200), location = "Chiado")
        val ics = Ics.build(event, now)
        val ui = mapper.map(row(entity(type = MessageType.CALENDAR_EVENT, body = ics)))
        assertEquals(MessageKind.EVENT, ui.kind)
        assertEquals("Book club", ui.body)
        assertEquals("Book club", ui.event?.title)
        assertEquals("Chiado", ui.event?.location)
        assertFalse(ui.canEdit)
    }
}
