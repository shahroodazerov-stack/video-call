package com.aether.feature.groups.location

import androidx.compose.ui.geometry.Offset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MapLensTest {
    @Test
    fun `the middle is magnified and nothing leaves the bubble`() {
        assertEquals(Offset.Zero, MapLens.bend(Offset.Zero))
        assertTrue(MapLens.bend(Offset(0.1f, 0f)).x > 0.1f)
        assertTrue(MapLens.bend(Offset(3f, 4f)).getDistance() < 1f)
    }

    @Test
    fun `places keep their direction and their order`() {
        val near = MapLens.bend(Offset(0.3f, 0.4f))
        val far = MapLens.bend(Offset(0.6f, 0.8f))
        assertEquals(4f / 3f, near.y / near.x, 1e-4f)
        assertTrue(far.getDistance() > near.getDistance())
    }
}
