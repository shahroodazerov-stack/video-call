package com.aether.core.designsystem.sheet

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReactionSwellTest {
    @Test
    fun `the bubble under the finger swells most`() {
        val swells = (0 until 6).map { ReactionSwell.at(it, finger = 2.5f) }
        assertEquals(2, swells.indices.maxBy { swells[it] })
        assertEquals(swells[1], swells[3], 1e-6f)
        assertTrue(swells[5] < 0.05f)
    }

    @Test
    fun `a finger picks only inside the row`() {
        assertEquals(0, ReactionSwell.pick(0.2f, count = 6))
        assertEquals(5, ReactionSwell.pick(5.9f, count = 6))
        assertEquals(-1, ReactionSwell.pick(6f, count = 6))
        assertEquals(-1, ReactionSwell.pick(-0.1f, count = 6))
    }
}
