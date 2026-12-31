package com.aether.core.webrtc.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class EngineConfigTest {
    @Test
    fun `default field trials enable opus RED and are deterministic`() {
        val trials = FieldTrials.aetherDefaults().asString()
        assertTrue(trials.startsWith("WebRTC-Audio-Red-For-Opus/Enabled/"))
        assertTrue(trials.endsWith("/"))
        assertEquals(trials, FieldTrials.aetherDefaults().asString())
        assertEquals(10, trials.split('/').filter { it.isNotEmpty() }.size / 2)
    }

    @Test
    fun `field trial override replaces group without reordering`() {
        val trials = FieldTrials.empty().with("A", "Enabled").with("B", "Enabled").with("A", "Disabled").asString()
        assertEquals("A/Disabled/B/Enabled/", trials)
    }

    @Test
    fun `field trial names cannot contain separators`() {
        assertThrows<IllegalArgumentException> { FieldTrials.empty().with("A/B", "Enabled") }
    }

    @Test
    fun `apm constraints request AEC3 AGC2 NS and high pass by default`() {
        val constraints = AudioProcessingConfig().sourceConstraints().toMap()
        assertEquals("true", constraints["googEchoCancellation"])
        assertEquals("true", constraints["googAutoGainControl"])
        assertEquals("true", constraints["googNoiseSuppression"])
        assertEquals("true", constraints["googHighpassFilter"])
    }

    @Test
    fun `hardware effects only used when preferred and supported`() {
        val config = AudioProcessingConfig(preferHardwareEchoCanceler = true)
        assertTrue(config.useHardwareAec(deviceSupportsAec = true))
        assertFalse(config.useHardwareAec(deviceSupportsAec = false))
        assertFalse(AudioProcessingConfig().useHardwareAec(deviceSupportsAec = true))
        assertFalse(AudioProcessingConfig().useHardwareNs(deviceSupportsNs = true))
    }
}
