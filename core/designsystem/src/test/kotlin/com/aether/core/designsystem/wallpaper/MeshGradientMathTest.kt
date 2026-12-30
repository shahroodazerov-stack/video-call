package com.aether.core.designsystem.wallpaper

import androidx.compose.ui.geometry.Offset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MeshGradientMathTest {

    @Test
    fun `control points stay inside the canvas for a long period`() {
        var t = 0f
        while (t < 600f) {
            MeshGradientMath.controlPoints(t).forEach {
                assertTrue(it.x in 0f..1f && it.y in 0f..1f, "point $it escapes at t=$t")
            }
            t += 0.37f
        }
    }

    @Test
    fun `weights are normalised and favour the nearest control`() {
        val controls = MeshGradientMath.controlPoints(0f)
        val weights = MeshGradientMath.weights(controls[2], controls)
        assertEquals(1f, weights.sum(), 1e-4f)
        assertEquals(2, weights.indices.maxBy { weights[it] })
        val center = MeshGradientMath.weights(Offset(0.5f, 0.5f), controls)
        center.forEach { assertTrue(it > 0.1f) }
    }

    @Test
    fun `shader source embeds every orbit and uniform`() {
        val src = MeshGradientMath.agslSource
        listOf("iResolution", "iTime", "c0", "c1", "c2", "c3", "p3", "w3").forEach { assertTrue(src.contains(it), it) }
        MeshGradientMath.orbits.forEach { assertTrue(src.contains(it.frequencyX.toString())) }
    }

    @Test
    fun `render mode honours api level low power and reduced motion`() {
        assertEquals(
            MeshRenderMode.Shader,
            MeshRendering.mode(33, animate = true, lowPower = false, reducedMotion = false, softwareEmulatedGpu = false),
        )
        assertEquals(
            MeshRenderMode.Canvas,
            MeshRendering.mode(34, animate = true, lowPower = false, reducedMotion = false, softwareEmulatedGpu = true),
        )
        assertEquals(
            MeshRenderMode.Canvas,
            MeshRendering.mode(32, animate = true, lowPower = false, reducedMotion = false, softwareEmulatedGpu = false),
        )
        assertEquals(
            MeshRenderMode.StaticSnapshot,
            MeshRendering.mode(34, animate = true, lowPower = true, reducedMotion = false, softwareEmulatedGpu = false),
        )
        assertEquals(
            MeshRenderMode.StaticSnapshot,
            MeshRendering.mode(34, animate = true, lowPower = false, reducedMotion = true, softwareEmulatedGpu = false),
        )
        assertEquals(
            MeshRenderMode.StaticSnapshot,
            MeshRendering.mode(26, animate = false, lowPower = false, reducedMotion = false, softwareEmulatedGpu = false),
        )
    }
}
