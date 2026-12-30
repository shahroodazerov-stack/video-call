package com.aether.core.designsystem.spatial

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RuntimeShader
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.motion.AetherMotionScheme
import com.aether.core.designsystem.motion.LocalAetherMotion
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherEcoMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpatialShadersAndOrbsTest {

    @get:Rule
    val rule = createComposeRule()

    private val appContext: Context = ApplicationProvider.getApplicationContext()

    /** Native Skia RuntimeShader compiles AGSL eagerly and rejects any syntax, type, or uniform mismatch. */
    @Test
    fun allThreeAgslShadersCompileAndAcceptAllUniforms() {
        val crystal = RuntimeShader(SpatialShaderSources.OPTICAL_CRYSTAL_AGSL)
        crystal.setFloatUniform("uResolution", 240f, 96f)
        crystal.setFloatUniform("uLight", -0.35f, -0.55f)
        crystal.setColorUniform("uColorStart", android.graphics.Color.CYAN)
        crystal.setColorUniform("uColorEnd", android.graphics.Color.BLUE)
        crystal.setColorUniform("uSpecular", android.graphics.Color.WHITE)
        crystal.setColorUniform("uCaustic", android.graphics.Color.GREEN)

        val ceramic = RuntimeShader(SpatialShaderSources.CARVED_CERAMIC_AGSL)
        ceramic.setFloatUniform("uResolution", 320f, 120f)
        ceramic.setFloatUniform("uLight", -0.35f, -0.55f)
        ceramic.setColorUniform("uSurface", android.graphics.Color.DKGRAY)
        ceramic.setColorUniform("uElevated", android.graphics.Color.GRAY)
        ceramic.setColorUniform("uBevelLight", android.graphics.Color.LTGRAY)
        ceramic.setColorUniform("uBevelShadow", android.graphics.Color.BLACK)

        val acoustic = RuntimeShader(SpatialShaderSources.ACOUSTIC_SCULPTURE_AGSL)
        acoustic.setFloatUniform("uResolution", 280f, 280f)
        acoustic.setFloatUniform("uTime", 2.4f)
        acoustic.setFloatUniform("uLevel", 0.65f)
        acoustic.setFloatUniform("uLight", -0.35f, -0.55f)
        acoustic.setColorUniform("uTurquoise", android.graphics.Color.CYAN)
        acoustic.setColorUniform("uGold", android.graphics.Color.YELLOW)
        acoustic.setColorUniform("uDeepGlass", android.graphics.Color.BLACK)

        assertNotNull(createSpatialShader(SpatialShaderSources.OPTICAL_CRYSTAL_AGSL))
        assertNull(createSpatialShader("not valid agsl {"))
    }

    @Test
    fun provideSpatialLightRegistersGravitySensorSmoothsEventsAndUnregistersOnDispose() {
        val sensorManager = appContext.getSystemService(SensorManager::class.java)
        val gravity = ShadowSensor.newInstance(Sensor.TYPE_GRAVITY)
        shadowOf(sensorManager).addSensor(gravity)
        var enabled by mutableStateOf(true)
        var seenLight: SpatialLightState = SpatialLightState.StudioDefault
        var composedManager: SensorManager? = null

        try {
            rule.setContent {
                AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                    composedManager = LocalContext.current.getSystemService(SensorManager::class.java)
                    ProvideSpatialLight(enabled = enabled) {
                        seenLight = LocalSpatialLight.current
                        Box(Modifier.size(20.dp).testTag("light-host"))
                    }
                }
            }
            val activeShadow = shadowOf(composedManager ?: sensorManager)
            rule.runOnIdle {
                assertTrue(seenLight.dynamicTiltActive)
                assertTrue(seenLight.shadersEnabled)
                assertEquals(1, activeShadow.listeners.size)
            }

            val listener = activeShadow.listeners.first()
            listener.onAccuracyChanged(gravity, SensorManager.SENSOR_STATUS_ACCURACY_HIGH)
            activeShadow.sendSensorEventToListeners(
                SensorEventBuilder.newBuilder()
                    .setSensor(gravity)
                    .setValues(floatArrayOf(-SpatialLightMath.STANDARD_GRAVITY, SpatialLightMath.STANDARD_GRAVITY * 0.5f, 0f))
                    .build(),
            )
            rule.runOnIdle {
                assertTrue(
                    "tiltX should smooth toward +1f, was ${seenLight.tiltX}",
                    seenLight.tiltX > SpatialLightState.StudioDefault.tiltX,
                )
                assertTrue(seenLight.tiltX in -1f..1f)
                assertTrue(seenLight.tiltY in -1f..1f)
            }

            enabled = false
            rule.runOnIdle {
                assertFalse(seenLight.dynamicTiltActive)
                assertEquals(SpatialLightState.StudioDefault.tiltX, seenLight.tiltX)
                assertEquals(SpatialLightState.StudioDefault.tiltY, seenLight.tiltY)
                assertTrue(activeShadow.listeners.isEmpty())
            }
        } finally {
            shadowOf(sensorManager).removeSensor(gravity)
        }
    }

    @Test
    fun provideSpatialLightFallsBackToAccelerometerAndHandlesMissingSensors() {
        val sensorManager = appContext.getSystemService(SensorManager::class.java)
        val accel = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        var enabled by mutableStateOf(true)
        var seenLight: SpatialLightState = SpatialLightState.StudioDefault

        try {
            // Initially no sensors registered at all: stays safely on StudioDefault.
            rule.setContent {
                AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                    ProvideSpatialLight(enabled = enabled) {
                        seenLight = LocalSpatialLight.current
                        Box(Modifier.size(20.dp))
                    }
                }
            }
            rule.runOnIdle {
                assertFalse(seenLight.dynamicTiltActive)
                assertEquals(SpatialLightState.StudioDefault.tiltX, seenLight.tiltX)
            }

            // Now add only an accelerometer and re-enable to exercise the TYPE_ACCELEROMETER fallback.
            shadowOf(sensorManager).addSensor(accel)
            enabled = false
            rule.waitForIdle()
            enabled = true
            rule.runOnIdle {
                assertTrue(seenLight.dynamicTiltActive)
            }
            enabled = false
            rule.runOnIdle {
                assertFalse(seenLight.dynamicTiltActive)
                assertTrue(shadowOf(sensorManager).listeners.isEmpty())
            }
        } finally {
            shadowOf(sensorManager).removeSensor(accel)
        }
    }

    @Test
    fun provideSpatialLightSkipsSensorsUnderEcoModeAndReducedMotion() {
        val sensorManager = appContext.getSystemService(SensorManager::class.java)
        val gravity = ShadowSensor.newInstance(Sensor.TYPE_GRAVITY)
        shadowOf(sensorManager).addSensor(gravity)
        var ecoLight: SpatialLightState? = null
        var reducedLight: SpatialLightState? = null

        try {
            rule.setContent {
                AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                    Column {
                        CompositionLocalProvider(LocalAetherEcoMode provides true) {
                            ProvideSpatialLight(enabled = true) {
                                ecoLight = LocalSpatialLight.current
                                Box(Modifier.size(16.dp).testTag("eco-light"))
                            }
                        }
                        CompositionLocalProvider(LocalAetherMotion provides AetherMotionScheme(animatorDurationScale = 0f)) {
                            ProvideSpatialLight(enabled = true) {
                                reducedLight = LocalSpatialLight.current
                                Box(Modifier.size(16.dp).testTag("reduced-light"))
                            }
                        }
                    }
                }
            }
            rule.onNodeWithTag("eco-light").assertIsDisplayed()
            rule.onNodeWithTag("reduced-light").assertIsDisplayed()
            rule.runOnIdle {
                assertTrue("zero sensors must be registered in eco/reducedMotion", shadowOf(sensorManager).listeners.isEmpty())
                assertEquals(
                    SpatialLightState.StudioDefault.copy(shadersEnabled = false, dynamicTiltActive = false),
                    ecoLight,
                )
                assertEquals(
                    SpatialLightState.StudioDefault.copy(shadersEnabled = true, dynamicTiltActive = false),
                    reducedLight,
                )
            }
        } finally {
            shadowOf(sensorManager).removeSensor(gravity)
        }
    }

    @Test
    fun opticalCrystalSurfaceRendersShaderFallbackEcoAndShapes() {
        var light by mutableStateOf(SpatialLightState.StudioDefault)
        var eco by mutableStateOf(false)
        var border by mutableStateOf<Color?>(null)
        var shape by mutableStateOf<Shape>(RoundedCornerShape(22.dp))
        var glowAlpha by mutableFloatStateOf(0.28f)

        val diamond = GenericShape { size, _ ->
            moveTo(size.width * 0.5f, 0f)
            lineTo(size.width, size.height * 0.5f)
            lineTo(size.width * 0.5f, size.height)
            lineTo(0f, size.height * 0.5f)
            close()
        }

        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column {
                    Box(
                        modifier = Modifier
                            .size(160.dp, 64.dp)
                            .opticalCrystalSurface(
                                shape = shape,
                                startColor = Color(0xFF0C6D72),
                                endColor = Color(0xFF149094),
                                specularColor = Color(0xFFF6E7C8),
                                causticColor = Color(0xFF1CB8B8),
                                light = light,
                                eco = eco,
                                highContrastBorder = border,
                                elevationGlowAlpha = glowAlpha,
                            )
                            .testTag("crystal"),
                    ) {
                        Text("بلور")
                    }
                    Box(
                        modifier = Modifier
                            .size(0.dp)
                            .opticalCrystalSurface(
                                shape = CircleShape,
                                startColor = Color(0xFF0C6D72),
                                endColor = Color(0xFF149094),
                                specularColor = Color.White,
                                causticColor = Color(0xFF1CB8B8),
                            ),
                    )
                }
            }
        }

        rule.onNodeWithTag("crystal").assertIsDisplayed()
        rule.onNodeWithText("بلور").assertIsDisplayed()

        // Exercise live tilt update + CircleShape.
        light = SpatialLightState(tiltX = 0.4f, tiltY = -0.25f, shadersEnabled = true)
        shape = CircleShape
        rule.waitForIdle()
        rule.onNodeWithTag("crystal").assertIsDisplayed()

        // Exercise Canvas fallback + RectangleShape.
        light = SpatialLightState(tiltX = 0f, tiltY = 0f, shadersEnabled = false)
        shape = RectangleShape
        rule.waitForIdle()
        rule.onNodeWithTag("crystal").assertIsDisplayed()

        // Exercise EcoMode + high-contrast outline + GenericShape.
        eco = true
        border = Color.White
        glowAlpha = 0f
        shape = diamond
        rule.waitForIdle()
        rule.onNodeWithTag("crystal").assertIsDisplayed()
    }

    @Test
    fun carvedCeramicSurfaceRendersShaderFallbackAndEcoMode() {
        var light by mutableStateOf(SpatialLightState.StudioDefault)
        var eco by mutableStateOf(false)
        var border by mutableStateOf<Color?>(null)

        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column {
                    Box(
                        modifier = Modifier
                            .size(180.dp, 72.dp)
                            .carvedCeramicSurface(
                                shape = RoundedCornerShape(20.dp),
                                surfaceColor = Color(0xFF0B0E12),
                                elevatedTint = Color(0xFF141820),
                                bevelLightColor = Color(0xFFD8BF92),
                                bevelShadowColor = Color(0xFF040608),
                                light = light,
                                eco = eco,
                                highContrastBorder = border,
                            )
                            .testTag("ceramic"),
                    ) {
                        Text("سرامیک")
                    }
                    Box(
                        modifier = Modifier
                            .size(0.dp)
                            .carvedCeramicSurface(
                                shape = RectangleShape,
                                surfaceColor = Color(0xFF0B0E12),
                                elevatedTint = Color(0xFF141820),
                                bevelLightColor = Color(0xFFD8BF92),
                                bevelShadowColor = Color.Black,
                            ),
                    )
                }
            }
        }

        rule.onNodeWithTag("ceramic").assertIsDisplayed()
        rule.onNodeWithText("سرامیک").assertIsDisplayed()

        // Exercise live tilt update on AGSL path.
        light = SpatialLightState(tiltX = 0.5f, tiltY = 0.3f, shadersEnabled = true)
        rule.waitForIdle()
        rule.onNodeWithTag("ceramic").assertIsDisplayed()

        // Exercise Canvas + NoiseTexture fallback.
        light = SpatialLightState.StudioDefault.copy(shadersEnabled = false)
        rule.waitForIdle()
        rule.onNodeWithTag("ceramic").assertIsDisplayed()

        // Exercise EcoMode + high-contrast border.
        eco = true
        border = Color(0xFFD8BF92)
        rule.waitForIdle()
        rule.onNodeWithTag("ceramic").assertIsDisplayed()
    }

    @Test
    fun kintsugiOrbRendersLiveOrbitAndMonogramContent() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column {
                    KintsugiOrb(
                        modifier = Modifier.size(120.dp).testTag("kintsugi-ringed"),
                        showOrbitalRing = true,
                        interactiveTilt = true,
                    ) {
                        Text("آ")
                    }
                    KintsugiOrb(
                        modifier = Modifier.size(56.dp).testTag("kintsugi-gem"),
                        showOrbitalRing = false,
                        interactiveTilt = false,
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(FRAME_ADVANCE_MS)
        rule.onNodeWithTag("kintsugi-ringed").assertIsDisplayed()
        rule.onNodeWithText("آ").assertIsDisplayed()
        rule.onNodeWithTag("kintsugi-gem").assertIsDisplayed()
    }

    @Test
    fun kintsugiOrbSettlesImmediatelyInEcoAndReducedMotion() {
        // Default autoAdvance = true proves zero ongoing infinite animation ticks under Eco and ReducedMotion.
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column {
                    CompositionLocalProvider(LocalAetherEcoMode provides true) {
                        KintsugiOrb(
                            modifier = Modifier.size(88.dp).testTag("kintsugi-eco"),
                            showOrbitalRing = true,
                        )
                    }
                    CompositionLocalProvider(LocalAetherMotion provides AetherMotionScheme(animatorDurationScale = 0f)) {
                        KintsugiOrb(
                            modifier = Modifier.size(88.dp).testTag("kintsugi-reduced"),
                            showOrbitalRing = true,
                        )
                    }
                }
            }
        }
        rule.onNodeWithTag("kintsugi-eco").assertIsDisplayed()
        rule.onNodeWithTag("kintsugi-reduced").assertIsDisplayed()
    }

    @Test
    fun insetOutlineShrinksRectAndRoundedAndLeavesGenericUnchanged() {
        val rect = Outline.Rectangle(Rect(0f, 0f, 100f, 40f))
        assertEquals(rect, insetOutline(rect, 0f))
        val insetRect = insetOutline(rect, 4f) as Outline.Rectangle
        assertEquals(Rect(4f, 4f, 96f, 36f), insetRect.rect)

        val clampedRect = insetOutline(rect, 80f) as Outline.Rectangle
        assertEquals(50f, clampedRect.rect.left, 0.001f)
        assertEquals(50f, clampedRect.rect.right, 0.001f)
        assertEquals(20f, clampedRect.rect.top, 0.001f)
        assertEquals(20f, clampedRect.rect.bottom, 0.001f)

        val rounded = Outline.Rounded(RoundRect(0f, 0f, 100f, 40f, 12f, 12f))
        val insetRounded = insetOutline(rounded, 4f) as Outline.Rounded
        assertEquals(4f, insetRounded.roundRect.left, 0.001f)
        assertEquals(96f, insetRounded.roundRect.right, 0.001f)
        assertEquals(8f, insetRounded.roundRect.topLeftCornerRadius.x, 0.001f)

        val generic = Outline.Generic(Path())
        assertEquals(generic, insetOutline(generic, 4f))
    }

    @Test
    fun kintsugiOrbFillCanvasWithoutVeinsRendersCleanly() {
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                KintsugiOrb(
                    modifier = Modifier.size(64.dp).testTag("kintsugi-avatar-fill"),
                    showOrbitalRing = false,
                    showVeins = false,
                    interactiveTilt = false,
                    fillCanvas = true,
                ) {
                    Text("س")
                }
            }
        }
        rule.onNodeWithTag("kintsugi-avatar-fill").assertIsDisplayed()
        rule.onNodeWithText("س").assertIsDisplayed()
    }

    @Test
    fun acousticSculptureOrbRendersShaderFallbackAndSanitizesAudioLevels() {
        var audioLevel by mutableFloatStateOf(0.65f)
        var light by mutableStateOf(SpatialLightState.StudioDefault)

        rule.mainClock.autoAdvance = false
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(LocalSpatialLight provides light) {
                    AcousticSculptureOrb(
                        audioLevel = audioLevel,
                        modifier = Modifier.size(180.dp).testTag("acoustic-live"),
                    ) {
                        Text("تماس")
                    }
                }
            }
        }

        rule.mainClock.advanceTimeBy(FRAME_ADVANCE_MS)
        rule.onNodeWithTag("acoustic-live").assertIsDisplayed()
        rule.onNodeWithText("تماس").assertIsDisplayed()

        // Switch to Canvas fallback and test edge/non-finite levels.
        light = SpatialLightState.StudioDefault.copy(shadersEnabled = false)
        audioLevel = 1.8f
        rule.mainClock.advanceTimeBy(FRAME_ADVANCE_MS)
        audioLevel = Float.NaN
        rule.mainClock.advanceTimeBy(FRAME_ADVANCE_MS)
        rule.onNodeWithTag("acoustic-live").assertIsDisplayed()
    }

    @Test
    fun acousticSculptureOrbSettlesImmediatelyInEcoAndReducedMotion() {
        var hostView: View? = null
        // Default autoAdvance = true proves zero ongoing frame loops under Eco and ReducedMotion.
        rule.setContent {
            hostView = LocalView.current
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column {
                    CompositionLocalProvider(LocalAetherEcoMode provides true) {
                        AcousticSculptureOrb(
                            audioLevel = 0.5f,
                            modifier = Modifier.size(140.dp).testTag("acoustic-eco"),
                        )
                    }
                    CompositionLocalProvider(LocalAetherMotion provides AetherMotionScheme(animatorDurationScale = 0f)) {
                        AcousticSculptureOrb(
                            audioLevel = 0.4f,
                            modifier = Modifier.size(140.dp).testTag("acoustic-reduced"),
                        )
                    }
                }
            }
        }
        rule.onNodeWithTag("acoustic-eco").assertIsDisplayed()
        rule.onNodeWithTag("acoustic-reduced").assertIsDisplayed()
        assertDrawnToBitmap(hostView)
    }

    @Test
    fun spatialSurfacesAndOrbsRenderCleanlyToNativeSkiaBitmaps() {
        var light by mutableStateOf(SpatialLightState.StudioDefault.copy(shadersEnabled = true))
        var eco by mutableStateOf(false)
        var hostView: View? = null
        rule.mainClock.autoAdvance = false
        rule.setContent {
            hostView = LocalView.current
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(LocalSpatialLight provides light, LocalAetherEcoMode provides eco) {
                    Column {
                        Box(
                            Modifier
                                .size(140.dp, 64.dp)
                                .opticalCrystalSurface(
                                    shape = RoundedCornerShape(18.dp),
                                    startColor = AetherTheme.colors.outgoingBubbleStart,
                                    endColor = AetherTheme.colors.outgoingBubbleEnd,
                                    specularColor = AetherTheme.colors.specularHighlight,
                                    causticColor = AetherTheme.colors.causticGlow,
                                    light = light,
                                    eco = eco,
                                    highContrastBorder = AetherTheme.colors.ink,
                                ),
                        )
                        Box(
                            Modifier
                                .size(140.dp, 64.dp)
                                .carvedCeramicSurface(
                                    shape = RoundedCornerShape(18.dp),
                                    surfaceColor = AetherTheme.colors.surface,
                                    elevatedTint = AetherTheme.colors.surfaceElevated,
                                    bevelLightColor = AetherTheme.colors.ceramicBevelLight,
                                    bevelShadowColor = AetherTheme.colors.ceramicBevelShadow,
                                    light = light,
                                    eco = eco,
                                    highContrastBorder = AetherTheme.colors.ink,
                                ),
                        )
                        KintsugiOrb(modifier = Modifier.size(96.dp), showOrbitalRing = true) { Text("پ") }
                        AcousticSculptureOrb(audioLevel = 0.72f, modifier = Modifier.size(96.dp)) { Text("آ") }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(FRAME_ADVANCE_MS)
        assertDrawnToBitmap(hostView)

        light = SpatialLightState.StudioDefault.copy(shadersEnabled = false, tiltX = 0.4f, tiltY = -0.2f)
        rule.mainClock.advanceTimeBy(FRAME_ADVANCE_MS)
        assertDrawnToBitmap(hostView)

        eco = true
        rule.mainClock.advanceTimeBy(FRAME_ADVANCE_MS)
        assertDrawnToBitmap(hostView)
    }

    private fun assertDrawnToBitmap(view: View?) {
        rule.runOnUiThread {
            val target = checkNotNull(view)
            val bitmap = Bitmap.createBitmap(
                target.width.coerceAtLeast(1),
                target.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            target.draw(Canvas(bitmap))
            assertTrue(bitmap.width > 0 && bitmap.height > 0)
            bitmap.recycle()
        }
    }

    private companion object {
        const val FRAME_ADVANCE_MS = 64L
    }
}
