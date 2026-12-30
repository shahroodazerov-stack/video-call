package com.aether.core.designsystem.motion

import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AetherMotionTest {

    @Test
    fun `core spring tokens use MediumLow stiffness and 0_78 damping`() {
        val coreTokens = listOf(
            AetherSpringToken.BubblePop,
            AetherSpringToken.SheetDetent,
            AetherSpringToken.HeroTransition,
            AetherSpringToken.SwipeSnap,
        )
        coreTokens.forEach { token ->
            val spec = AetherMotion.springFor<Float>(token)
            assertEquals(Spring.StiffnessMediumLow, spec.stiffness)
            assertEquals(0.78f, spec.dampingRatio)
        }
    }

    @Test
    fun `3d tactile depth and orb bloom tokens have calibrated spring parameters`() {
        val tactilePress = AetherMotion.springFor<Float>(AetherSpringToken.TactilePress)
        assertEquals(0.68f, tactilePress.dampingRatio)
        assertEquals(Spring.StiffnessMedium, tactilePress.stiffness)

        val spatialDepth = AetherMotion.springFor<Float>(AetherSpringToken.SpatialDepth)
        assertEquals(0.82f, spatialDepth.dampingRatio)
        assertEquals(Spring.StiffnessMediumLow, spatialDepth.stiffness)

        val orbBloom = AetherMotion.springFor<Float>(AetherSpringToken.OrbBloom)
        assertEquals(0.62f, orbBloom.dampingRatio)
        assertEquals(Spring.StiffnessMedium, orbBloom.stiffness)
    }

    @Test
    fun `normal motion yields springs for every semantic accessor`() {
        val scheme = AetherMotionScheme(1f)
        assertFalse(scheme.reducedMotion)
        assertTrue(scheme.bubblePop<Float>() is SpringSpec)
        assertTrue(scheme.sheetDetent<Float>() is SpringSpec)
        assertTrue(scheme.heroTransition<Float>() is SpringSpec)
        assertTrue(scheme.swipeSnap<Float>() is SpringSpec)
        assertTrue(scheme.tactilePress<Float>() is SpringSpec)
        assertTrue(scheme.spatialDepth<Float>() is SpringSpec)
        assertTrue(scheme.orbBloom<Float>() is SpringSpec)
        assertTrue(scheme.ambientAnimationsEnabled)
    }

    @Test
    fun `zero animator scale collapses every spec to snap`() {
        val scheme = AetherMotionScheme(0f)
        assertTrue(scheme.reducedMotion)
        AetherSpringToken.entries.forEach { assertTrue(scheme.spec<Float>(it) is SnapSpec) }
        assertTrue(scheme.tactilePress<Float>() is SnapSpec)
        assertTrue(scheme.spatialDepth<Float>() is SnapSpec)
        assertTrue(scheme.orbBloom<Float>() is SnapSpec)
        assertTrue(scheme.fade<Float>() is SnapSpec)
        assertFalse(scheme.ambientAnimationsEnabled)
    }

    @Test
    fun `slow but non zero scale is not reduced`() {
        assertFalse(ReducedMotion.isReduced(0.5f))
        assertFalse(ReducedMotion.isReduced(10f))
    }
}
