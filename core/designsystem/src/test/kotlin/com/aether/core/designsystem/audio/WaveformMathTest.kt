package com.aether.core.designsystem.audio

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WaveformMathTest {

    @Test
    fun `resample keeps peaks and normalises`() {
        val out = WaveformMath.resample(listOf(0.1f, 0.5f, 0.2f, 0.25f), 2)
        assertArrayEquals(floatArrayOf(1f, 0.5f), out, 1e-6f)
    }

    @Test
    fun `resample upsamples by nearest neighbour`() {
        val out = WaveformMath.resample(listOf(1f, 0.5f), 4)
        assertArrayEquals(floatArrayOf(1f, 1f, 0.5f, 0.5f), out, 1e-6f)
    }

    @Test
    fun `silence and empty inputs show minimum bars`() {
        assertArrayEquals(FloatArray(3) { WaveformMath.MIN_BAR }, WaveformMath.resample(emptyList(), 3), 0f)
        assertArrayEquals(FloatArray(2) { WaveformMath.MIN_BAR }, WaveformMath.resample(listOf(0f, 0f, 0f), 2), 0f)
        assertEquals(0, WaveformMath.resample(listOf(1f), 0).size)
    }

    @Test
    fun `bar count fits width`() {
        assertEquals(20, WaveformMath.barCount(100f, 3f, 2f))
        assertEquals(0, WaveformMath.barCount(0f, 3f, 2f))
        assertEquals(1, WaveformMath.barCount(2f, 3f, 2f))
    }

    @Test
    fun `seek fraction mirrors in rtl and clamps`() {
        assertEquals(0.25f, WaveformMath.fractionAt(25f, 100f, rtl = false))
        assertEquals(0.75f, WaveformMath.fractionAt(25f, 100f, rtl = true))
        assertEquals(1f, WaveformMath.fractionAt(140f, 100f, rtl = false))
        assertEquals(0f, WaveformMath.fractionAt(-5f, 100f, rtl = false))
    }

    @Test
    fun `live window right aligns newest samples`() {
        val out = WaveformMath.liveWindow(listOf(0.5f, 0.9f, 0.3f), 5)
        assertArrayEquals(floatArrayOf(WaveformMath.MIN_BAR, WaveformMath.MIN_BAR, 0.5f, 0.9f, 0.3f), out, 1e-6f)
        assertArrayEquals(floatArrayOf(0.9f, 0.3f), WaveformMath.liveWindow(listOf(0.5f, 0.9f, 0.3f), 2), 1e-6f)
    }

    @Test
    fun `speed cycles 1x 1_5x 2x`() {
        assertEquals(PlaybackSpeed.Fast, PlaybackSpeed.Normal.next())
        assertEquals(PlaybackSpeed.Double, PlaybackSpeed.Fast.next())
        assertEquals(PlaybackSpeed.Normal, PlaybackSpeed.Double.next())
    }

    @Test
    fun `bars rise under the finger and duck beside it`() {
        assertEquals(1f, WaveformMath.swellAt(0f), 1e-6f)
        assertEquals(WaveformMath.swellAt(0.8f), WaveformMath.swellAt(-0.8f), 1e-6f)
        assertTrue(WaveformMath.swellAt(1.5f) < 0f)
        assertEquals(0f, WaveformMath.swellAt(6f), 1e-3f)
    }
}
