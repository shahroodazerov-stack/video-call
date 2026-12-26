package com.aether.feature.chat.conversation

import com.aether.feature.chat.conversation.components.PinnedCycler
import com.aether.feature.chat.testing.message
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MessageActionsTest {
    @Test
    fun `reply privately is offered for another member's message in a group only`() {
        val theirs = message(1).copy(isOutgoing = false, senderId = "bob")
        assertTrue(MessageActionId.REPLY_PRIVATELY in MessageActions.forMessage(theirs, false, inGroup = true))
        assertFalse(MessageActionId.REPLY_PRIVATELY in MessageActions.forMessage(theirs, false))
        assertFalse(MessageActionId.REPLY_PRIVATELY in MessageActions.forMessage(theirs.copy(isOutgoing = true), false, inGroup = true))
    }

    @Test
    fun `info is offered for your own messages only`() {
        val own = message(1).copy(isOutgoing = true)
        assertTrue(MessageActionId.INFO in MessageActions.forMessage(own, false))
        assertFalse(MessageActionId.INFO in MessageActions.forMessage(own.copy(isOutgoing = false), false))
    }

    @Test
    fun `incoming text offers reactions reply thread forward copy star pin remind select report delete`() {
        val actions = MessageActions.forMessage(message(1), isPinned = false)
        assertEquals(
            listOf(
                MessageActionId.MORE_REACTIONS, MessageActionId.REPLY, MessageActionId.THREAD, MessageActionId.FORWARD,
                MessageActionId.COPY, MessageActionId.STAR, MessageActionId.PIN, MessageActionId.REMIND,
                MessageActionId.SELECT, MessageActionId.REPORT, MessageActionId.DELETE,
            ),
            actions,
        )
    }

    @Test
    fun `own editable edited starred pinned failed message`() {
        val m = message(1, outgoing = true, canEdit = true, edited = true, starred = true, failed = true)
        val actions = MessageActions.forMessage(m, isPinned = true)
        assertTrue(MessageActionId.EDIT in actions)
        assertTrue(MessageActionId.HISTORY in actions)
        assertTrue(MessageActionId.UNSTAR in actions)
        assertTrue(MessageActionId.UNPIN in actions)
        assertTrue(MessageActionId.RETRY in actions)
        assertFalse(MessageActionId.REPORT in actions)
        assertFalse(MessageActionId.STAR in actions)
    }

    @Test
    fun `revoked tombstones only allow select and delete`() {
        assertEquals(listOf(MessageActionId.SELECT, MessageActionId.DELETE), MessageActions.forMessage(message(1, revoked = true), false))
    }

    @Test
    fun `view once cannot be forwarded copied or reminded`() {
        val actions = MessageActions.forMessage(message(1, viewOnce = true), false)
        assertFalse(MessageActionId.FORWARD in actions)
        assertFalse(MessageActionId.COPY in actions)
        assertFalse(MessageActionId.REMIND in actions)
    }

    @Test
    fun `thread rows hide thread pin and select`() {
        val actions = MessageActions.forMessage(message(1), isPinned = false, inThread = true)
        assertFalse(MessageActionId.THREAD in actions)
        assertFalse(MessageActionId.PIN in actions)
        assertFalse(MessageActionId.SELECT in actions)
    }

    @Test
    fun `delete for everyone only for own live messages`() {
        assertTrue(MessageActions.canRevoke(listOf(message(1, outgoing = true), message(2, outgoing = true))))
        assertFalse(MessageActions.canRevoke(listOf(message(1, outgoing = true), message(2))))
        assertFalse(MessageActions.canRevoke(listOf(message(1, outgoing = true, revoked = true))))
        assertFalse(MessageActions.canRevoke(emptyList()))
        assertTrue(MessageActions.canRevoke(listOf(message(1, outgoing = true), message(2)), canModerate = true))
        assertFalse(MessageActions.canRevoke(listOf(message(1, revoked = true)), canModerate = true))
    }

    @Test
    fun `selection capabilities`() {
        val caps = MessageActions.selection(listOf(
            message(1, outgoing = true, starred = true),
            message(2, outgoing = true, starred = true),
        ))
        assertTrue(caps.canCopy)
        assertTrue(caps.canForward)
        assertTrue(caps.canRevoke)
        assertTrue(caps.allStarred)
        val mixed = MessageActions.selection(listOf(message(1), message(2, viewOnce = true)))
        assertFalse(mixed.canForward)
        assertFalse(mixed.canRevoke)
        assertFalse(mixed.allStarred)
    }

    @Test
    fun `pinned banner cycles through every pin and wraps`() {
        assertEquals(1, PinnedCycler.next(0, 3))
        assertEquals(2, PinnedCycler.next(1, 3))
        assertEquals(0, PinnedCycler.next(2, 3))
        assertEquals(0, PinnedCycler.current(5, 1))
        assertEquals(1, PinnedCycler.current(4, 3))
        assertEquals(0, PinnedCycler.next(0, 0))
    }
}
