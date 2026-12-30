package com.aether.feature.calls.ui

import kotlin.math.PI
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The call bubble shakes by these numbers. */
class LoudnessTest {
    private fun tone(amplitude: Double): ByteArray {
        val pcm = ByteArray(2 * SAMPLES)
        repeat(SAMPLES) { i ->
            val value = (amplitude * Short.MAX_VALUE * sin(2 * PI * 200 * i / 48_000)).toInt()
            pcm[2 * i] = value.toByte()
            pcm[2 * i + 1] = (value shr 8).toByte()
        }
        return pcm
    }

    @Test
    fun silenceAndNoSamplesAreStill() {
        assertEquals(0f, Loudness.of(ByteArray(0)))
        assertEquals(0f, Loudness.of(ByteArray(960)))
        assertEquals(0f, Loudness.of(tone(0.001)))
    }

    @Test
    fun louderSpeechShakesMoreAndNeverPastTheLimit() {
        val whisper = Loudness.of(tone(0.02))
        val talk = Loudness.of(tone(0.1))
        val shout = Loudness.of(tone(1.0))
        assertTrue(whisper in 0.05f..0.5f, "whisper $whisper")
        assertTrue(talk > whisper && talk < 1f, "talk $talk")
        assertEquals(1f, shout)
    }

    @Test
    fun aSyllableIsFollowedQuicklyAndForgottenSlowly() {
        val frame = 1f / 60f
        val up = Loudness.follow(0f, 1f, frame)
        val down = 1f - Loudness.follow(1f, 0f, frame)
        assertTrue(up > 3 * down, "rise $up, fall $down")
        assertEquals(1f, Loudness.follow(0f, 1f, seconds = 5f))
    }

    private companion object {
        const val SAMPLES = 960
    }
}
