package com.aether.core.designsystem.bubble

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleShapeMathTest {

    @Test
    fun `chamferFactor is 1 at or below 8dp and 0 at or above 22dp`() {
        assertEquals(1f, BubbleShapeMath.chamferFactor(0f), 1e-5f)
        assertEquals(1f, BubbleShapeMath.chamferFactor(8f), 1e-5f)
        assertEquals(1f, BubbleShapeMath.chamferFactor(-2f), 1e-5f)
        assertEquals(0f, BubbleShapeMath.chamferFactor(22f), 1e-5f)
        assertEquals(0f, BubbleShapeMath.chamferFactor(28f), 1e-5f)
        assertEquals(0f, BubbleShapeMath.chamferFactor(Float.NaN), 1e-5f)
    }

    @Test
    fun `chamferFactor tapers smoothly and monotonically from chamfered to rounded`() {
        assertEquals(0.5f, BubbleShapeMath.chamferFactor(15f), 1e-5f)
        assertTrue(BubbleShapeMath.chamferFactor(14f) > 0.5f)
        assertTrue(BubbleShapeMath.chamferFactor(16f) < 0.5f)
        var previous = BubbleShapeMath.chamferFactor(8f)
        for (dp in 9..22) {
            val current = BubbleShapeMath.chamferFactor(dp.toFloat())
            assertTrue(current < previous, "expected monotonic decrease at ${dp}dp: $current < $previous")
            previous = current
        }
    }

    @Test
    fun `cornerHandleRatio interpolates between circular arc and crisp crystal facet`() {
        val round = BubbleShapeMath.cornerHandleRatio(0f)
        val mid = BubbleShapeMath.cornerHandleRatio(0.5f)
        val chamfered = BubbleShapeMath.cornerHandleRatio(1f)
        assertEquals(0.55228475f, round, 1e-5f)
        assertEquals(0.08f, chamfered, 1e-5f)
        assertTrue(mid < round && mid > chamfered)
        assertEquals(round, BubbleShapeMath.cornerHandleRatio(-1f), 1e-5f)
        assertEquals(chamfered, BubbleShapeMath.cornerHandleRatio(3f), 1e-5f)
        assertEquals(round, BubbleShapeMath.cornerHandleRatio(Float.NaN), 1e-5f)
    }

    @Test
    fun `radiusScaleFactor clamps oversized corners without distorting valid geometry`() {
        assertEquals(1f, BubbleShapeMath.radiusScaleFactor(100f, 60f, 20f, 20f, 20f, 20f), 1e-5f)
        assertEquals(0.5f, BubbleShapeMath.radiusScaleFactor(40f, 100f, 40f, 40f, 20f, 20f), 1e-5f)
        assertEquals(0.5f, BubbleShapeMath.radiusScaleFactor(100f, 40f, 40f, 20f, 20f, 40f), 1e-5f)
        assertEquals(0.25f, BubbleShapeMath.radiusScaleFactor(20f, 100f, 10f, 10f, 40f, 40f), 1e-5f)
        assertEquals(0.25f, BubbleShapeMath.radiusScaleFactor(100f, 20f, 10f, 40f, 40f, 10f), 1e-5f)
        assertEquals(0f, BubbleShapeMath.radiusScaleFactor(0f, 50f, 10f, 10f, 10f, 10f), 1e-5f)
        assertEquals(0f, BubbleShapeMath.radiusScaleFactor(50f, -1f, 10f, 10f, 10f, 10f), 1e-5f)
    }
}
