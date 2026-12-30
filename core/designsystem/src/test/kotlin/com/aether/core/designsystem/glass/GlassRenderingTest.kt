package com.aether.core.designsystem.glass

import androidx.compose.ui.graphics.Color
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GlassRenderingTest {

    @Test
    fun `blur is used only on API 31 plus with a backdrop source`() {
        assertEquals(GlassMode.Blur, GlassRendering.mode(31, hasBackdropSource = true, softwareEmulatedGpu = false))
        assertEquals(GlassMode.Blur, GlassRendering.mode(35, hasBackdropSource = true, softwareEmulatedGpu = false))
        assertEquals(GlassMode.TranslucentFallback, GlassRendering.mode(34, hasBackdropSource = true, softwareEmulatedGpu = true))
        assertEquals(GlassMode.TranslucentFallback, GlassRendering.mode(30, hasBackdropSource = true, softwareEmulatedGpu = false))
        assertEquals(GlassMode.TranslucentFallback, GlassRendering.mode(26, hasBackdropSource = true, softwareEmulatedGpu = false))
        assertEquals(GlassMode.TranslucentFallback, GlassRendering.mode(34, hasBackdropSource = false, softwareEmulatedGpu = false))
        assertEquals(
            GlassMode.TranslucentFallback,
            GlassRendering.mode(34, hasBackdropSource = true, blurAllowed = false, softwareEmulatedGpu = false),
        )
    }

    @Test
    fun `fallback tint raises opacity but keeps hue`() {
        val tint = Color(0xFF141821).copy(alpha = 0.82f)
        val fallback = GlassRendering.fallbackTint(tint, GlassSpec())
        assertEquals(0.94f, fallback.alpha, 0.005f)
        assertEquals(tint.red, fallback.red, 0.001f)
        val opaque = Color.White
        assertEquals(1f, GlassRendering.fallbackTint(opaque, GlassSpec()).alpha)
    }

    @Test
    fun `noise tile is deterministic and grey`() {
        val a = NoiseTexture.generatePixels(16, seed = 7)
        val b = NoiseTexture.generatePixels(16, seed = 7)
        val c = NoiseTexture.generatePixels(16, seed = 8)
        assertTrue(a.contentEquals(b))
        assertFalse(a.contentEquals(c))
        a.forEach { argb ->
            val r = argb shr 16 and 0xFF
            val g = argb shr 8 and 0xFF
            val bl = argb and 0xFF
            assertTrue(r == g && g == bl && (r == 0 || r == 0xFF))
        }
        val alphas = a.map { it ushr 24 }.toSet()
        assertTrue(alphas.size > 32, "noise must spread across alpha values")
    }

    @Test
    fun `specular rim uses champagne highlight on dark and warm alabaster on light`() {
        val gold = Color(0xFFD8BF92)
        val darkRim = GlassRendering.specularRimColor(gold, isDark = true, highlightAlpha = 0.24f)
        assertEquals(gold.red, darkRim.red, 0.001f)
        assertEquals(0.24f, darkRim.alpha, 0.001f)

        val lightRim = GlassRendering.specularRimColor(gold, isDark = false, highlightAlpha = 0.24f)
        assertTrue(lightRim.red > 0.98f && lightRim.green > 0.97f)
        assertTrue(lightRim.alpha in 0.4f..0.56f)

        val clamped = GlassRendering.specularRimColor(gold, isDark = true, highlightAlpha = 2f)
        assertEquals(1f, clamped.alpha, 0.001f)
    }
}
