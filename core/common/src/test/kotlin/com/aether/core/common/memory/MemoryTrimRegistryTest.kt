package com.aether.core.common.memory

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MemoryTrimRegistryTest {
    @AfterEach
    fun tearDown() = MemoryTrimRegistry.clearForTests()

    @Test
    fun `registers deduplicates unregisters and dispatches trim levels`() {
        val seenA = mutableListOf<MemoryTrimLevel>()
        val seenB = mutableListOf<MemoryTrimLevel>()
        val a = MemoryTrimmable { seenA += it }
        val b = MemoryTrimmable { seenB += it }

        MemoryTrimRegistry.register(a)
        MemoryTrimRegistry.register(a)
        MemoryTrimRegistry.register(b)
        assertEquals(2, MemoryTrimRegistry.registeredCount())

        assertEquals(2, MemoryTrimRegistry.trim(MemoryTrimLevel.UI_HIDDEN))
        assertEquals(listOf(MemoryTrimLevel.UI_HIDDEN), seenA)
        assertEquals(listOf(MemoryTrimLevel.UI_HIDDEN), seenB)

        MemoryTrimRegistry.unregister(a)
        assertEquals(1, MemoryTrimRegistry.registeredCount())
        assertEquals(1, MemoryTrimRegistry.trim(MemoryTrimLevel.CRITICAL))
        assertEquals(listOf(MemoryTrimLevel.UI_HIDDEN), seenA)
        assertEquals(listOf(MemoryTrimLevel.UI_HIDDEN, MemoryTrimLevel.CRITICAL), seenB)
    }

    @Test
    fun `failing participant does not block remaining participants or eco mode broadcasts`() {
        val ecoEvents = mutableListOf<Boolean>()
        val trimEvents = mutableListOf<MemoryTrimLevel>()
        val broken = object : MemoryTrimmable {
            override fun onTrimMemory(level: MemoryTrimLevel) = error("boom")
            override fun onEcoModeChanged(eco: Boolean) = error("eco boom")
        }
        val healthy = object : MemoryTrimmable {
            override fun onTrimMemory(level: MemoryTrimLevel) {
                trimEvents += level
            }

            override fun onEcoModeChanged(eco: Boolean) {
                ecoEvents += eco
            }
        }
        MemoryTrimRegistry.register(broken)
        MemoryTrimRegistry.register(healthy)

        assertFalse(MemoryTrimRegistry.isEcoMode())
        assertEquals(2, MemoryTrimRegistry.setEcoMode(true))
        assertTrue(MemoryTrimRegistry.isEcoMode())
        assertEquals(listOf(true), ecoEvents)

        assertEquals(2, MemoryTrimRegistry.trim(MemoryTrimLevel.MODERATE))
        assertEquals(listOf(MemoryTrimLevel.MODERATE), trimEvents)

        assertEquals(2, MemoryTrimRegistry.setEcoMode(false))
        assertFalse(MemoryTrimRegistry.isEcoMode())
        assertEquals(listOf(true, false), ecoEvents)
    }
}
