package com.aether.core.designsystem.tactile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class TactileWaveformSynthTest {

    @ParameterizedTest
    @EnumSource(TactileSound::class)
    fun `synthesized buffers are 16 to 26 ms ultra-quiet under -18 dBFS and click-free at boundaries`(sound: TactileSound) {
        val sampleRate = TactileWaveformSynth.DEFAULT_SAMPLE_RATE
        val samples = TactileWaveformSynth.synthesize(sound, sampleRate)
        val durationMs = samples.size * 1000.0 / sampleRate

        assertTrue(durationMs in 15.9..26.5, "$sound duration=$durationMs ms")
        assertEquals(0, samples.first().toInt(), "$sound must start at zero crossing")
        assertEquals(0, samples.last().toInt(), "$sound must end at zero crossing")

        val peakDb = TactileWaveformSynth.peakDbfs(samples)
        assertTrue(peakDb < -18.0, "$sound peak $peakDb dBFS must be < -18 dBFS")
        assertTrue(peakDb > -40.0, "$sound peak $peakDb dBFS must remain audible")
    }

    @Test
    fun `every tactile sound has a distinct acoustic waveform`() {
        val buffers = TactileSound.entries.map { TactileWaveformSynth.synthesize(it).toList() }
        assertEquals(TactileSound.entries.size, buffers.toSet().size)
    }

    @Test
    fun `synthesis scales sample count cleanly with custom sample rates`() {
        val at22k = TactileWaveformSynth.synthesize(TactileSound.CrystalPop, sampleRate = 22_050)
        val at44k = TactileWaveformSynth.synthesize(TactileSound.CrystalPop, sampleRate = 44_100)
        assertEquals(at22k.size * 2.0, at44k.size.toDouble(), 2.0)
    }

    @Test
    fun `invalid sample rate throws IllegalArgumentException`() {
        assertThrows<IllegalArgumentException> { TactileWaveformSynth.synthesize(TactileSound.CeramicClick, sampleRate = 0) }
        assertThrows<IllegalArgumentException> { TactileWaveformSynth.synthesize(TactileSound.CeramicClick, sampleRate = -8000) }
    }

    @Test
    fun `peakDbfs handles empty silent and full-scale buffers`() {
        assertEquals(Double.NEGATIVE_INFINITY, TactileWaveformSynth.peakDbfs(ShortArray(0)))
        assertEquals(Double.NEGATIVE_INFINITY, TactileWaveformSynth.peakDbfs(ShortArray(16)))
        assertEquals(0.0, TactileWaveformSynth.peakDbfs(shortArrayOf(0, Short.MAX_VALUE, 0)), 0.01)
    }

    @Test
    fun `no-op and disabled sound effects safely ignore play and release`() {
        NoOpAetherSoundEffects.play(TactileSound.CeramicClick)
        NoOpAetherSoundEffects.release()

        val disabled = AndroidAetherSoundEffects(enabled = false)
        TactileSound.entries.forEach { disabled.play(it) }
        disabled.release()
        disabled.release()
        assertFalse(TactileWaveformSynth.synthesize(TactileSound.DetentTick).all { it == 0.toShort() })
    }
}
