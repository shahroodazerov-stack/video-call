package com.aether.core.designsystem.tactile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TactileTiltMathTest {

    @Test
    fun `center touch produces zero tilt without negative zero`() {
        val (rotX, rotY) = TactileTiltMath.tiltForTouch(
            x = 100f,
            y = 50f,
            width = 200f,
            height = 100f,
            maxTiltDegrees = 5.5f,
        )
        assertEquals(0f, rotX)
        assertEquals(0f, rotY)
        assertEquals(0, rotX.toRawBits())
        assertEquals(0, rotY.toRawBits())
    }

    @Test
    fun `edge touches tilt the pressed edge away from the viewer`() {
        val maxTilt = 6f
        // Top center -> positive rotationX depresses top edge inward
        assertEquals(maxTilt to 0f, TactileTiltMath.tiltForTouch(100f, 0f, 200f, 100f, maxTilt))
        // Bottom center -> negative rotationX depresses bottom edge inward
        assertEquals(-maxTilt to 0f, TactileTiltMath.tiltForTouch(100f, 100f, 200f, 100f, maxTilt))
        // Right center -> positive rotationY depresses right edge inward
        assertEquals(0f to maxTilt, TactileTiltMath.tiltForTouch(200f, 50f, 200f, 100f, maxTilt))
        // Left center -> negative rotationY depresses left edge inward
        assertEquals(0f to -maxTilt, TactileTiltMath.tiltForTouch(0f, 50f, 200f, 100f, maxTilt))
    }

    @Test
    fun `quarter point touches scale linearly and symmetrically`() {
        val (topLeftX, topLeftY) = TactileTiltMath.tiltForTouch(50f, 25f, 200f, 100f, 8f)
        assertEquals(4f, topLeftX, 0.001f)
        assertEquals(-4f, topLeftY, 0.001f)

        val (bottomRightX, bottomRightY) = TactileTiltMath.tiltForTouch(150f, 75f, 200f, 100f, 8f)
        assertEquals(-4f, bottomRightX, 0.001f)
        assertEquals(4f, bottomRightY, 0.001f)
    }

    @Test
    fun `out of bounds touches are clamped strictly to maxTiltDegrees`() {
        val maxTilt = 5.5f
        val (rotX1, rotY1) = TactileTiltMath.tiltForTouch(-500f, -300f, 200f, 100f, maxTilt)
        assertEquals(maxTilt, rotX1, 0.001f)
        assertEquals(-maxTilt, rotY1, 0.001f)

        val (rotX2, rotY2) = TactileTiltMath.tiltForTouch(999f, 999f, 200f, 100f, maxTilt)
        assertEquals(-maxTilt, rotX2, 0.001f)
        assertEquals(maxTilt, rotY2, 0.001f)
    }

    @Test
    fun `invalid or non-finite inputs safely return zero tilt`() {
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(10f, 10f, 0f, 100f, 5f))
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(10f, 10f, 100f, -1f, 5f))
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(10f, 10f, 100f, 100f, 0f))
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(10f, 10f, 100f, 100f, -3f))
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(Float.NaN, 10f, 100f, 100f, 5f))
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(10f, Float.POSITIVE_INFINITY, 100f, 100f, 5f))
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(10f, 10f, Float.NaN, 100f, 5f))
        assertEquals(0f to 0f, TactileTiltMath.tiltForTouch(10f, 10f, 100f, 100f, Float.POSITIVE_INFINITY))
    }

    @Test
    fun `default tactile press spec has expected calibrated defaults`() {
        val spec = TactilePressSpec()
        assertTrue(spec.pressedScale in 0.9f..0.99f)
        assertTrue(spec.maxTiltDegrees > 0f)
        assertTrue(spec.rippleMaxRadiusDp > 0f)
    }
}
