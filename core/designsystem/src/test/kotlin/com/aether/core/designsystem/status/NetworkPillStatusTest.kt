package com.aether.core.designsystem.status

import com.aether.core.designsystem.theme.AetherColorSchemes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NetworkPillStatusTest {

    @Test
    fun `only healthy collapses the pill`() {
        assertFalse(NetworkPillStatus.Healthy.isVisible)
        NetworkPillStatus.entries.filter { it != NetworkPillStatus.Healthy }.forEach { assertTrue(it.isVisible) }
    }

    @Test
    fun `every visible status has a distinct label`() {
        val labels = NetworkPillStatus.entries.filter { it.isVisible }.map { it.labelRes }
        assertEquals(labels.size, labels.toSet().size)
        assertTrue(labels.none { it == 0 })
    }

    @Test
    fun `transitional states pulse and terminal states do not`() {
        assertTrue(NetworkPillStatus.Connecting.pulsing)
        assertTrue(NetworkPillStatus.Reconnecting.pulsing)
        assertFalse(NetworkPillStatus.Offline.pulsing)
        assertFalse(NetworkPillStatus.SurvivalMode2G.pulsing)
    }

    @Test
    fun `tones map to semantic colors`() {
        val c = AetherColorSchemes.night
        assertEquals(c.error, NetworkPillStatus.Offline.toneColor(c))
        assertEquals(c.alert, NetworkPillStatus.SurvivalMode2G.toneColor(c))
        assertEquals(c.inkSecondary, NetworkPillStatus.Connecting.toneColor(c))
    }
}
