package com.aether.core.designsystem.matter

import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.HapticEvent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FragileBubbleTest {
    private val felt = mutableListOf<HapticEvent>()
    private val haptics = object : AetherHaptics {
        override fun perform(event: HapticEvent) {
            felt += event
        }

        override fun cancel() = Unit
    }

    @Test
    fun `without motion a bubble is gone at once but can still be felt`() = runTest {
        val bubble = FragileBubble(haptics, still = true)
        assertFalse(bubble.burst)
        bubble.burst(0.3f, -0.4f)
        assertTrue(bubble.burst)
        assertEquals(0.3f to -0.4f, bubble.popX to bubble.popY)
        assertEquals(listOf(HapticEvent.BubblePop), felt)
    }

    @Test
    fun `a new one is whole and full size`() = runTest {
        val bubble = FragileBubble(haptics, still = true)
        bubble.burst()
        bubble.blow()
        assertFalse(bubble.burst)
        assertEquals(1f, bubble.size)
    }
}
