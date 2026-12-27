package com.aether.core.webrtc.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CameraChoiceTest {
    private val phone = listOf("back-main", "front", "back-wide")
    private val isFront = { name: String -> name.startsWith("front") }

    @Test
    fun `flipping goes between the main cameras of both sides, not through every lens`() {
        assertEquals("front", CameraChoice.pick(phone, true, isFront))
        assertEquals("back-main", CameraChoice.opposite(phone, true, isFront))
        assertEquals("front", CameraChoice.opposite(phone, false, isFront))
    }

    @Test
    fun `a device with one side only still has a camera but nothing to flip to`() {
        val tablet = listOf("front")
        assertEquals("front", CameraChoice.pick(tablet, false, isFront))
        assertNull(CameraChoice.opposite(tablet, true, isFront))
        assertNull(CameraChoice.pick(emptyList(), true, isFront))
    }
}
