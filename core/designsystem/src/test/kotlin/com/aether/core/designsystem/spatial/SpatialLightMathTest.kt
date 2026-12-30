package com.aether.core.designsystem.spatial

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpatialLightMathTest {

    @Test
    fun `studio default is deterministic upper-left lighting`() {
        val studio = SpatialLightState.StudioDefault
        assertEquals(-0.35f, studio.tiltX)
        assertEquals(-0.55f, studio.tiltY)
        assertEquals(0f, studio.ambientPhase)
        assertTrue(studio.shadersEnabled)
        assertFalse(studio.dynamicTiltActive)
        assertEquals(SpatialLightState(), studio)
    }

    @Test
    fun `clampTilt bounds inputs and sanitizes non-finite and negative zero values`() {
        assertEquals(0f, SpatialLightMath.clampTilt(0f))
        assertEquals(0.42f, SpatialLightMath.clampTilt(0.42f))
        assertEquals(-0.75f, SpatialLightMath.clampTilt(-0.75f))
        assertEquals(1f, SpatialLightMath.clampTilt(4.5f))
        assertEquals(-1f, SpatialLightMath.clampTilt(-99f))
        assertEquals(0f, SpatialLightMath.clampTilt(Float.NaN))
        assertEquals(0f, SpatialLightMath.clampTilt(Float.POSITIVE_INFINITY))
        assertEquals(0f, SpatialLightMath.clampTilt(Float.NEGATIVE_INFINITY))
        assertEquals(
            java.lang.Float.floatToRawIntBits(0f),
            java.lang.Float.floatToRawIntBits(SpatialLightMath.clampTilt(-0.0f)),
        )
    }

    @Test
    fun `smoothTilt converges monotonically toward clamped target and guards invalid inputs`() {
        assertEquals(0.14f, SpatialLightMath.smoothTilt(0f, 1f), 1e-6f)
        assertEquals(0.25f, SpatialLightMath.smoothTilt(0.25f, 0.9f, alpha = 0f), 1e-6f)
        assertEquals(0.9f, SpatialLightMath.smoothTilt(0.25f, 0.9f, alpha = 1f), 1e-6f)
        assertEquals(0.25f, SpatialLightMath.smoothTilt(0.25f, 0.9f, alpha = -0.5f), 1e-6f)
        assertEquals(1f, SpatialLightMath.smoothTilt(0.25f, 2.5f, alpha = 2f), 1e-6f)
        assertEquals(0.3f, SpatialLightMath.smoothTilt(0.3f, Float.NaN, alpha = 0.5f), 1e-6f)
        assertEquals(0.5f, SpatialLightMath.smoothTilt(Float.NaN, 0.5f, alpha = 1f), 1e-6f)
        assertEquals(0.37f, SpatialLightMath.smoothTilt(0.3f, 0.8f, alpha = Float.NaN), 1e-5f)

        var value = -0.8f
        val target = 0.75f
        repeat(80) {
            val next = SpatialLightMath.smoothTilt(value, target)
            assertTrue(next >= value, "expected monotonic convergence: $next < $value")
            value = next
        }
        assertEquals(target, value, 1e-4f)
    }

    @Test
    fun `gravityToTilt maps handheld gravity to upper-left studio tilt and clamps extremes`() {
        val (zeroX, zeroY) = SpatialLightMath.gravityToTilt(0f, 0f)
        assertEquals(0f, zeroX)
        assertEquals(0f, zeroY)
        assertEquals(java.lang.Float.floatToRawIntBits(0f), java.lang.Float.floatToRawIntBits(zeroX))

        val (handX, handY) = SpatialLightMath.gravityToTilt(
            gx = SpatialLightMath.STANDARD_GRAVITY * 0.35f,
            gy = SpatialLightMath.STANDARD_GRAVITY * 0.55f,
        )
        assertEquals(SpatialLightState.StudioDefault.tiltX, handX, 1e-5f)
        assertEquals(SpatialLightState.StudioDefault.tiltY, handY, 1e-5f)

        val (minX, maxY) = SpatialLightMath.gravityToTilt(50f, -50f)
        assertEquals(-1f, minX)
        assertEquals(1f, maxY)

        val (nanX, infY) = SpatialLightMath.gravityToTilt(Float.NaN, Float.POSITIVE_INFINITY)
        assertEquals(0f, nanX)
        assertEquals(0f, infY)
    }

    @Test
    fun `specularAngleDegrees covers all quadrants within zero to 360`() {
        assertEquals(0f, SpatialLightMath.specularAngleDegrees(SpatialLightState(1f, 0f)), 1e-3f)
        assertEquals(90f, SpatialLightMath.specularAngleDegrees(SpatialLightState(0f, 1f)), 1e-3f)
        assertEquals(180f, SpatialLightMath.specularAngleDegrees(SpatialLightState(-1f, 0f)), 1e-3f)
        assertEquals(270f, SpatialLightMath.specularAngleDegrees(SpatialLightState(0f, -1f)), 1e-3f)
        assertEquals(0f, SpatialLightMath.specularAngleDegrees(SpatialLightState(0f, 0f)), 1e-3f)

        val studioAngle = SpatialLightMath.specularAngleDegrees(SpatialLightState.StudioDefault)
        assertTrue(studioAngle in 180f..270f, "expected upper-left quadrant angle, got $studioAngle")

        val tinyNegative = SpatialLightMath.specularAngleDegrees(SpatialLightState(1f, -1e-9f))
        assertTrue(tinyNegative >= 0f && tinyNegative < 360f, "angle must stay in [0, 360): $tinyNegative")
    }

    @Test
    fun `rimHighlightOffset anchors focal point inside surface bounds`() {
        val (centerX, centerY) = SpatialLightMath.rimHighlightOffset(SpatialLightState(0f, 0f), 200f, 100f)
        assertEquals(100f, centerX, 1e-4f)
        assertEquals(50f, centerY, 1e-4f)

        val (studioX, studioY) = SpatialLightMath.rimHighlightOffset(SpatialLightState.StudioDefault, 200f, 100f)
        assertTrue(studioX in 0f..100f)
        assertTrue(studioY in 0f..50f)

        val (oppX, oppY) = SpatialLightMath.rimHighlightOffset(SpatialLightState(0.35f, 0.55f), 200f, 100f)
        assertEquals(200f, studioX + oppX, 1e-3f)
        assertEquals(100f, studioY + oppY, 1e-3f)

        val (safeX, safeY) = SpatialLightMath.rimHighlightOffset(SpatialLightState.StudioDefault, -10f, Float.NaN)
        assertEquals(0f, safeX)
        assertEquals(0f, safeY)
    }

    @Test
    fun `causticOffset shifts opposite key light and respects maxShiftPx`() {
        val (dx, dy) = SpatialLightMath.causticOffset(SpatialLightState.StudioDefault, 10f)
        assertEquals(3.5f, dx, 1e-5f)
        assertEquals(5.5f, dy, 1e-5f)

        val (zeroDx, zeroDy) = SpatialLightMath.causticOffset(SpatialLightState(0f, 0f), 10f)
        assertEquals(0f, zeroDx)
        assertEquals(0f, zeroDy)

        val (clampedDx, clampedDy) = SpatialLightMath.causticOffset(SpatialLightState(5f, -5f), 12f)
        assertEquals(-12f, clampedDx, 1e-5f)
        assertEquals(12f, clampedDy, 1e-5f)

        val (badDx, badDy) = SpatialLightMath.causticOffset(SpatialLightState.StudioDefault, -5f)
        assertEquals(0f, badDx)
        assertEquals(0f, badDy)

        val (nanDx, nanDy) = SpatialLightMath.causticOffset(SpatialLightState.StudioDefault, Float.NaN)
        assertEquals(0f, nanDx)
        assertEquals(0f, nanDy)
    }

    @Test
    fun `eco reduced-motion and sdk policies behave consistently across spatial primitives`() {
        assertTrue(SpatialLightMath.resolveShadersEnabled(eco = false, sdkInt = 33, softwareEmulatedGpu = false))
        assertTrue(SpatialLightMath.resolveShadersEnabled(eco = false, sdkInt = 35, softwareEmulatedGpu = false))
        assertFalse(SpatialLightMath.resolveShadersEnabled(eco = false, sdkInt = 34, softwareEmulatedGpu = true))
        assertFalse(SpatialLightMath.resolveShadersEnabled(eco = false, sdkInt = 32, softwareEmulatedGpu = false))
        assertFalse(SpatialLightMath.resolveShadersEnabled(eco = true, sdkInt = 35, softwareEmulatedGpu = false))

        assertTrue(SpatialLightMath.isSoftwareEmulatedGpu(hardware = "ranchu", fingerprint = "", model = "", product = ""))
        assertTrue(SpatialLightMath.isSoftwareEmulatedGpu(hardware = "goldfish", fingerprint = "", model = "", product = ""))
        assertTrue(SpatialLightMath.isSoftwareEmulatedGpu(hardware = "vbox86", fingerprint = "", model = "", product = ""))
        assertTrue(
            SpatialLightMath.isSoftwareEmulatedGpu(
                hardware = "qcom",
                fingerprint = "google/sdk_gphone64_x86_64/emu64x",
                model = "",
                product = "",
            ),
        )
        assertTrue(SpatialLightMath.isSoftwareEmulatedGpu(hardware = "qcom", fingerprint = "generic/aosp", model = "", product = ""))
        assertTrue(
            SpatialLightMath.isSoftwareEmulatedGpu(
                hardware = "qcom",
                fingerprint = "",
                model = "Android SDK built for x86",
                product = "",
            ),
        )
        assertTrue(SpatialLightMath.isSoftwareEmulatedGpu(hardware = "qcom", fingerprint = "", model = "", product = "sdk_gphone64_x86_64"))
        assertFalse(
            SpatialLightMath.isSoftwareEmulatedGpu(
                hardware = "qcom",
                fingerprint = "google/husky/husky:14/AP2A",
                model = "Pixel 8 Pro",
                product = "husky",
            ),
        )

        assertTrue(SpatialLightMath.isDynamicTiltAllowed(enabled = true, eco = false, reducedMotion = false))
        assertFalse(SpatialLightMath.isDynamicTiltAllowed(enabled = false, eco = false, reducedMotion = false))
        assertFalse(SpatialLightMath.isDynamicTiltAllowed(enabled = true, eco = true, reducedMotion = false))
        assertFalse(SpatialLightMath.isDynamicTiltAllowed(enabled = true, eco = false, reducedMotion = true))

        assertFalse(SpatialLightMath.shouldEmitTiltUpdate(0.1f, 0.2f, 0.1005f, 0.2005f))
        assertTrue(SpatialLightMath.shouldEmitTiltUpdate(0.1f, 0.2f, 0.12f, 0.2f))
        assertTrue(SpatialLightMath.shouldEmitTiltUpdate(0.1f, 0.2f, 0.1f, 0.22f))

        assertTrue(shouldUseSpatialShader(SpatialLightState.StudioDefault, eco = false, sdkInt = 33, softwareEmulatedGpu = false))
        assertFalse(shouldUseSpatialShader(SpatialLightState.StudioDefault, eco = false, sdkInt = 34, softwareEmulatedGpu = true))
        assertFalse(shouldUseSpatialShader(SpatialLightState.StudioDefault, eco = true, sdkInt = 35, softwareEmulatedGpu = false))
        assertFalse(
            shouldUseSpatialShader(
                SpatialLightState.StudioDefault.copy(shadersEnabled = false),
                eco = false,
                sdkInt = 35,
                softwareEmulatedGpu = false,
            ),
        )
        assertFalse(shouldUseSpatialShader(SpatialLightState.StudioDefault, eco = false, sdkInt = 31, softwareEmulatedGpu = false))
        assertFalse(
            shouldUseAcousticShader(
                sdkInt = 34,
                shadersEnabled = true,
                eco = false,
                reducedMotion = false,
                softwareEmulatedGpu = true,
            ),
        )

        assertTrue(shouldAnimateKintsugiOrbit(showOrbitalRing = true, eco = false, reducedMotion = false))
        assertFalse(shouldAnimateKintsugiOrbit(showOrbitalRing = false, eco = false, reducedMotion = false))
        assertFalse(shouldAnimateKintsugiOrbit(showOrbitalRing = true, eco = true, reducedMotion = false))
        assertFalse(shouldAnimateKintsugiOrbit(showOrbitalRing = true, eco = false, reducedMotion = true))

        assertTrue(shouldUseAcousticShader(sdkInt = 33, shadersEnabled = true, eco = false, reducedMotion = false))
        assertFalse(shouldUseAcousticShader(sdkInt = 32, shadersEnabled = true, eco = false, reducedMotion = false))
        assertFalse(shouldUseAcousticShader(sdkInt = 35, shadersEnabled = false, eco = false, reducedMotion = false))
        assertFalse(shouldUseAcousticShader(sdkInt = 35, shadersEnabled = true, eco = true, reducedMotion = false))
        assertFalse(shouldUseAcousticShader(sdkInt = 35, shadersEnabled = true, eco = false, reducedMotion = true))
    }

    @Test
    fun `directionalGradientPoints avoids degenerate zero-length gradient and sanitizeAudioLevel clamps`() {
        val (neutralStart, neutralEnd) = directionalGradientPoints(SpatialLightState(0f, 0f), Size(120f, 80f))
        assertEquals(Offset.Zero, neutralStart)
        assertEquals(Offset(120f, 80f), neutralEnd)

        val (studioStart, studioEnd) = directionalGradientPoints(SpatialLightState.StudioDefault, Size(120f, 80f))
        assertNotEquals(studioStart, studioEnd)
        assertTrue(studioStart.x < studioEnd.x && studioStart.y < studioEnd.y)

        assertEquals(0f, sanitizeAudioLevel(-0.4f))
        assertEquals(0.62f, sanitizeAudioLevel(0.62f), 1e-6f)
        assertEquals(1f, sanitizeAudioLevel(2.4f))
        assertEquals(0f, sanitizeAudioLevel(Float.NaN))
        assertEquals(0f, sanitizeAudioLevel(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `shader sources declare all expected uniforms and agsl main entry point`() {
        listOf("uResolution", "uLight", "uColorStart", "uColorEnd", "uSpecular", "uCaustic", "half4 main(float2 fragCoord)").forEach {
            assertTrue(SpatialShaderSources.OPTICAL_CRYSTAL_AGSL.contains(it), "OPTICAL_CRYSTAL_AGSL missing $it")
        }
        listOf("uResolution", "uLight", "uSurface", "uElevated", "uBevelLight", "uBevelShadow", "half4 main(float2 fragCoord)").forEach {
            assertTrue(SpatialShaderSources.CARVED_CERAMIC_AGSL.contains(it), "CARVED_CERAMIC_AGSL missing $it")
        }
        listOf("uResolution", "uTime", "uLevel", "uLight", "uTurquoise", "uGold", "uDeepGlass", "half4 main(float2 fragCoord)").forEach {
            assertTrue(SpatialShaderSources.ACOUSTIC_SCULPTURE_AGSL.contains(it), "ACOUSTIC_SCULPTURE_AGSL missing $it")
        }
    }
}
