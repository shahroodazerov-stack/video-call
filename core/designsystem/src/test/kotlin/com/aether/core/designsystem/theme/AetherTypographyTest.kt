package com.aether.core.designsystem.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.lerp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AetherTypographyTest {

    private fun AetherTypography.allStyles(): List<TextStyle> = listOf(
        display, headline, title, titleSmall, body, bodyEmphasis, bodySmall, label, labelSmall, caption,
        timestamp, callTimer, code, safetyNumber, telemetry,
    )

    @Test
    fun `fluid ratio is identity at 100 percent and tightens monotonically to 200 percent`() {
        assertEquals(1.45f, FluidLineHeight.ratio(1.45f, 1f), 1e-6f)
        var previous = Float.MAX_VALUE
        for (step in 0..20) {
            val scale = 1f + step * 0.05f
            val ratio = FluidLineHeight.ratio(1.45f, scale)
            assertTrue(ratio <= previous, "ratio must not grow with font scale")
            assertTrue(ratio >= FluidLineHeight.MIN_RATIO)
            previous = ratio
        }
        assertEquals(FluidLineHeight.ratio(1.45f, 2f), FluidLineHeight.ratio(1.45f, 3f), 1e-6f)
    }

    @Test
    fun `small font scales keep the base ratio`() {
        assertEquals(1.3f, FluidLineHeight.ratio(1.3f, 0.85f), 1e-6f)
    }

    @Test
    fun `base ratio below the clip-safe minimum is rejected`() {
        assertThrows<IllegalArgumentException> { FluidLineHeight.ratio(1.0f, 1f) }
    }

    @Test
    fun `every style uses em line heights that never fall below the clip-safe floor at 200 percent`() {
        val typography = AetherTypography.forFontScale(2f)
        typography.allStyles().forEach { style ->
            assertTrue(style.lineHeight.isEm, "line height must be em-relative: $style")
            assertTrue(style.lineHeight.value >= FluidLineHeight.MIN_RATIO)
            assertEquals(false, style.platformStyle?.paragraphStyle?.includeFontPadding)
        }
    }

    @Test
    fun `numbers that count use tabular numerals and resting text does not`() {
        val typography = AetherTypography.forFontScale()
        listOf(typography.callTimer, typography.safetyNumber, typography.telemetry).forEach {
            assertEquals(TabularNumerals, it.fontFeatureSettings)
        }
        assertNull(typography.body.fontFeatureSettings)
        assertNull(typography.timestamp.fontFeatureSettings)
    }

    @Test
    fun `code uses JetBrains Mono and Persian UI roles use Vazirmatn`() {
        val typography = AetherTypography.forFontScale()
        assertEquals(AetherFonts.JetBrainsMono, typography.code.fontFamily)
        assertEquals(AetherFonts.Vazirmatn, typography.telemetry.fontFamily)
        assertEquals(AetherFonts.Vazirmatn, typography.body.fontFamily)
        assertEquals(typography.body, typography.toMaterialTypography().bodyLarge)
    }

    @Test
    fun everyMaterialStylePairInterpolatesSoAnimatedTextFieldLabelsDoNotCrash() {
        // OutlinedTextField lerps its label between bodyLarge and bodySmall; mixing sp and em letter spacing throws.
        val m3 = AetherTypography.forFontScale(1f).toMaterialTypography()
        val styles = listOf(
            m3.displayLarge, m3.displayMedium, m3.displaySmall, m3.headlineLarge, m3.headlineMedium, m3.headlineSmall,
            m3.titleLarge, m3.titleMedium, m3.titleSmall, m3.bodyLarge, m3.bodyMedium, m3.bodySmall,
            m3.labelLarge, m3.labelMedium, m3.labelSmall,
        )
        styles.forEach { a -> styles.forEach { b -> lerp(a, b, 0.5f) } }
        assertTrue(styles.all { it.letterSpacing.isEm })
    }
}
