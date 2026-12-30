package com.aether.core.designsystem.controls

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DrumMathTest {
    @Test
    fun `the row in the middle faces you`() {
        assertEquals(0f, DrumMath.angle(0f))
        assertEquals(0f, DrumMath.shift(0f), 1e-6f)
        assertEquals(1f, DrumMath.presence(0f), 1e-6f)
    }

    @Test
    fun `rows turn away evenly, move together and fade`() {
        for (rows in 1..3) {
            assertEquals(-DrumMath.angle(rows.toFloat()), DrumMath.angle(-rows.toFloat()))
            assertTrue(DrumMath.shift(rows.toFloat()) < 0f, "rows below the middle move up")
            assertTrue(DrumMath.presence(rows.toFloat()) < DrumMath.presence(rows - 1f))
        }
        assertEquals(88f, DrumMath.angle(40f))
    }

    @Test
    fun `an endless drum starts in its middle on the right row`() {
        val start = DrumMath.start(index = 7, count = 24, cycles = 200)
        assertEquals(7, start % 24)
        assertEquals(100, start / 24)
    }
}
