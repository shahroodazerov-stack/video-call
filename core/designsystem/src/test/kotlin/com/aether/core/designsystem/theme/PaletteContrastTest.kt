package com.aether.core.designsystem.theme

import androidx.compose.ui.graphics.Color
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** WCAG verification of every handcrafted palette (Phase 021 gate). */
class PaletteContrastTest {

    private fun assertContrast(scheme: AetherColorScheme, role: String, fg: Color, bg: Color, level: WcagLevel) {
        val ratio = ContrastMath.contrastRatio(fg, bg)
        assertTrue(ratio >= level.minimumRatio, "${scheme.palette}: $role ${"%.2f".format(ratio)} < ${level.minimumRatio} ($level)")
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `primary ink is AAA on canvas and surfaces`(scheme: AetherColorScheme) {
        assertContrast(scheme, "ink/canvas", scheme.ink, scheme.canvas, WcagLevel.AAA)
        assertContrast(scheme, "ink/surface", scheme.ink, scheme.surface, WcagLevel.AAA)
        assertContrast(scheme, "ink/glass", scheme.ink, scheme.surfaceGlass.copy(alpha = 1f), WcagLevel.AAA)
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `secondary ink is AA on canvas and surfaces`(scheme: AetherColorScheme) {
        assertContrast(scheme, "inkSecondary/canvas", scheme.inkSecondary, scheme.canvas, WcagLevel.AA)
        assertContrast(scheme, "inkSecondary/surface", scheme.inkSecondary, scheme.surface, WcagLevel.AA)
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `bubble text is AA across the full outgoing gradient and AAA on incoming`(scheme: AetherColorScheme) {
        listOf(scheme.outgoingBubbleStart, scheme.outgoingBubbleEnd).forEach { stop ->
            assertContrast(scheme, "onOutgoing", scheme.onOutgoingBubble, stop, WcagLevel.AA)
            assertContrast(scheme, "onOutgoingSecondary", scheme.onOutgoingBubbleSecondary, stop, WcagLevel.AA)
            assertContrast(scheme, "tickRead", scheme.tickRead, stop, WcagLevel.UiComponent)
        }
        assertContrast(scheme, "onIncoming", scheme.onIncomingBubble, scheme.incomingBubble, WcagLevel.AAA)
        assertContrast(scheme, "onIncomingSecondary", scheme.onIncomingBubbleSecondary, scheme.incomingBubble, WcagLevel.AA)
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `accent alert and error pairings are AA and visible on canvas`(scheme: AetherColorScheme) {
        assertContrast(scheme, "onAccent", scheme.onAccent, scheme.accent, WcagLevel.AA)
        assertContrast(scheme, "onAlert", scheme.onAlert, scheme.alert, WcagLevel.AA)
        assertContrast(scheme, "onError", scheme.onError, scheme.error, WcagLevel.AA)
        assertContrast(scheme, "accent/canvas", scheme.accent, scheme.canvas, WcagLevel.UiComponent)
        assertContrast(scheme, "online/canvas", scheme.online, scheme.canvas, WcagLevel.UiComponent)
        assertContrast(scheme, "error/canvas", scheme.error, scheme.canvas, WcagLevel.UiComponent)
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `blending with arbitrary dynamic seeds preserves WCAG guarantees`(scheme: AetherColorScheme) {
        seeds().forEach { seed ->
            val blended = DynamicColorBlending.blend(scheme, seed, strength = 1f)
            listOf(blended.outgoingBubbleStart, blended.outgoingBubbleEnd).forEach { stop ->
                assertContrast(blended, "blended onOutgoing", blended.onOutgoingBubble, stop, WcagLevel.AA)
                assertContrast(blended, "blended tickRead", blended.tickRead, stop, WcagLevel.UiComponent)
            }
            assertContrast(blended, "blended ink", blended.ink, blended.canvas, WcagLevel.AAA)
            assertContrast(blended, "blended onAccent", blended.onAccent, blended.accent, WcagLevel.AA)
            assertEquals(scheme.meshColors.size, blended.meshColors.size)
        }
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `3d ceramic and gemstone material tokens are well formed and ruby danger meets UI contrast`(scheme: AetherColorScheme) {
        assertEquals(1f, scheme.specularHighlight.alpha)
        assertEquals(1f, scheme.causticGlow.alpha)
        assertEquals(1f, scheme.rubyDanger.alpha)
        assertTrue(scheme.ceramicBevelLight.alpha in 0.1f..0.95f, "${scheme.palette}: bevelLight alpha")
        assertTrue(scheme.ceramicBevelShadow.alpha in 0.1f..0.95f, "${scheme.palette}: bevelShadow alpha")
        assertContrast(scheme, "rubyDanger/canvas", scheme.rubyDanger, scheme.canvas, WcagLevel.UiComponent)
        assertContrast(scheme, "white/rubyDanger", Color.White, scheme.rubyDanger, WcagLevel.UiComponent)
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `zero strength blend is identity apart from contrast repair`(scheme: AetherColorScheme) {
        val blended = DynamicColorBlending.blend(scheme, seeds().first(), strength = 0f)
        assertEquals(scheme, blended)
    }

    @ParameterizedTest
    @MethodSource("schemes")
    fun `full strength dynamic blend pulls causticGlow toward seed primary`(scheme: AetherColorScheme) {
        val seed = seeds().first()
        val blended = DynamicColorBlending.blend(scheme, seed, strength = 1f)
        assertEquals(seed.primary, blended.causticGlow)
    }

    companion object {
        @JvmStatic
        fun schemes(): List<AetherColorScheme> = AetherColorSchemes.all

        fun seeds(): List<DynamicSeed> = listOf(
            DynamicSeed(Color(0xFFFFB4AB), Color(0xFF93000A), Color(0xFFE7C365), Color(0xFF1A1110)),
            DynamicSeed(Color(0xFF3F6900), Color(0xFFBEF178), Color(0xFF00696E), Color(0xFFFDFCF5)),
            DynamicSeed(Color(0xFFFFFF00), Color(0xFFFFFF99), Color(0xFF00FFFF), Color(0xFF808080)),
            DynamicSeed(Color(0xFF6750A4), Color(0xFFEADDFF), Color(0xFF7D5260), Color(0xFFFEF7FF)),
        )
    }
}
