package com.aether.feature.chat.conversation

import com.aether.feature.chat.model.TimelineItem
import com.aether.feature.chat.testing.item
import com.aether.feature.chat.testing.message
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArrivalsTest {
    private val arrivals = Arrivals()

    private fun rows(vararg newestFirst: Int): List<TimelineItem?> = newestFirst.map { item(message(it)) }

    private fun lands(n: Int): Boolean = arrivals.lands(message(n).id)

    @Test
    fun `what was there when the chat opened stays put`() {
        arrivals.see(emptyList())
        arrivals.see(rows(3, 2, 1))
        assertFalse(lands(3))
    }

    @Test
    fun `new messages land once each`() {
        arrivals.see(rows(3, 2, 1))
        arrivals.see(rows(5, 4, 3, 2, 1))
        arrivals.see(rows(5, 4, 3, 2, 1))
        assertTrue(lands(4))
        assertTrue(lands(5))
        assertFalse(lands(5))
        assertFalse(lands(3))
    }

    @Test
    fun `a jump to another place in the history is not an arrival`() {
        arrivals.see(rows(9, 8, 7))
        arrivals.see(rows(90, 89, 88))
        assertFalse(lands(90))
    }

    @Test
    fun `a deleted newest message brings nobody in`() {
        arrivals.see(rows(3, 2, 1))
        arrivals.see(rows(2, 1))
        assertFalse(lands(2))
    }

    @Test
    fun `the others make room only when messages come or go`() {
        arrivals.see(rows(3, 2, 1))
        assertEquals(0, arrivals.moves)
        arrivals.see(rows(3, 2, 1))
        assertEquals(0, arrivals.moves)
        arrivals.see(rows(4, 3, 2, 1))
        assertEquals(1, arrivals.moves)
        arrivals.see(rows(4, 2, 1))
        assertEquals(2, arrivals.moves)
        arrivals.see(rows(90, 89, 88))
        assertEquals(2, arrivals.moves)
    }
}
