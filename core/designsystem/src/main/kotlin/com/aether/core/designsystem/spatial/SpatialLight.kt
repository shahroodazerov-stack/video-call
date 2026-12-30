package com.aether.core.designsystem.spatial

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Shared virtual studio light vector driving specular bevels, refractive caustics, and 3D gemstone shading
 * across the «آتلیه فیروزه و بلور» spatial surface system.
 *
 * Coordinates follow Compose screen space: negative [tiltX] / [tiltY] place the key light in the upper-left
 * studio quadrant so highlights catch the top-start chamfer and cast soft turquoise caustics toward the bottom-end.
 */
@Immutable
data class SpatialLightState(
    val tiltX: Float = -0.35f,
    val tiltY: Float = -0.55f,
    val ambientPhase: Float = 0f,
    val shadersEnabled: Boolean = true,
    val dynamicTiltActive: Boolean = false,
) {
    companion object {
        /**
         * Deterministic upper-left studio lighting vector used in EcoMode, ReducedMotion, Robolectric,
         * Roborazzi snapshots, and devices without a gravity or accelerometer sensor.
         */
        val StudioDefault: SpatialLightState = SpatialLightState()
    }
}

/**
 * Pure, side-effect-free spatial lighting mathematics shared by live sensor smoothing, AGSL shaders,
 * and Canvas fallbacks.
 */
object SpatialLightMath {
    /** Standard Earth gravity magnitude (m/s^2) used to normalize Android gravity/accelerometer axes. */
    const val STANDARD_GRAVITY = 9.80665f

    /** Default exponential low-pass smoothing coefficient balancing silky response with jitter rejection. */
    const val DEFAULT_SMOOTH_ALPHA = 0.14f

    private const val FULL_CIRCLE_DEGREES = 360f
    private const val RIM_OFFSET_SPAN = 0.42f
    private const val TILT_CHANGE_EPSILON = 0.0015f

    /** Clamps a raw tilt component into `[-1f, 1f]`, replacing non-finite inputs with `0f`. */
    fun clampTilt(raw: Float): Float {
        if (!raw.isFinite()) return 0f
        return normalizeZero(raw.coerceIn(-1f, 1f))
    }

    /**
     * Exponentially smooths [current] toward [target] using coefficient [alpha] in `[0f, 1f]`.
     * Non-finite inputs are handled defensively so sensor glitches can never propagate NaN into shaders.
     */
    fun smoothTilt(current: Float, target: Float, alpha: Float = DEFAULT_SMOOTH_ALPHA): Float {
        val safeCurrent = clampTilt(current)
        if (!target.isFinite()) return safeCurrent
        val safeTarget = clampTilt(target)
        val safeAlpha = if (alpha.isFinite()) alpha.coerceIn(0f, 1f) else DEFAULT_SMOOTH_ALPHA
        return clampTilt(safeCurrent + (safeTarget - safeCurrent) * safeAlpha)
    }

    /**
     * Maps Android [Sensor.TYPE_GRAVITY] / [Sensor.TYPE_ACCELEROMETER] readings (`m/s^2`) into normalized
     * studio specular tilt `(tiltX, tiltY)` in `[-1f, 1f]`. A natural handheld portrait tilt places the key
     * light in the upper-left quadrant, matching [SpatialLightState.StudioDefault].
     */
    fun gravityToTilt(gx: Float, gy: Float): Pair<Float, Float> {
        val tiltX = if (gx.isFinite()) clampTilt(-gx / STANDARD_GRAVITY) else 0f
        val tiltY = if (gy.isFinite()) clampTilt(-gy / STANDARD_GRAVITY) else 0f
        return tiltX to tiltY
    }

    /**
     * Returns the studio key-light direction in degrees normalized to `[0f, 360f)`, where `0°` points right (`+X`),
     * `90°` points down (`+Y`), `180°` points left (`-X`), and `270°` points up (`-Y`).
     */
    fun specularAngleDegrees(light: SpatialLightState): Float {
        val tx = clampTilt(light.tiltX)
        val ty = clampTilt(light.tiltY)
        val rawDegrees = Math.toDegrees(atan2(ty.toDouble(), tx.toDouble())).toFloat()
        val normalized = (rawDegrees + FULL_CIRCLE_DEGREES) % FULL_CIRCLE_DEGREES
        return if (normalized == 0f || normalized >= FULL_CIRCLE_DEGREES) 0f else normalized
    }

    /**
     * Computes the focal coordinate `(x, y)` in pixels on a surface of size `[width] x [height]` where the
     * directional rim specular highlight peaks.
     */
    fun rimHighlightOffset(light: SpatialLightState, width: Float, height: Float): Pair<Float, Float> {
        val safeWidth = if (width.isFinite()) width.coerceAtLeast(0f) else 0f
        val safeHeight = if (height.isFinite()) height.coerceAtLeast(0f) else 0f
        val x = normalizeZero(safeWidth * (0.5f + clampTilt(light.tiltX) * RIM_OFFSET_SPAN))
        val y = normalizeZero(safeHeight * (0.5f + clampTilt(light.tiltY) * RIM_OFFSET_SPAN))
        return x to y
    }

    /**
     * Computes the under-surface caustic shadow/glow shift `(dx, dy)` in pixels, cast physically opposite to
     * the incoming key light and bounded within `[-maxShiftPx, +maxShiftPx]` on each axis.
     */
    fun causticOffset(light: SpatialLightState, maxShiftPx: Float): Pair<Float, Float> {
        val shift = if (maxShiftPx.isFinite()) maxShiftPx.coerceAtLeast(0f) else 0f
        val dx = normalizeZero(-clampTilt(light.tiltX) * shift)
        val dy = normalizeZero(-clampTilt(light.tiltY) * shift)
        return dx to dy
    }

    /**
     * Returns true when running on a software-emulated Android Virtual Device GPU (e.g., Ranchu/Goldfish
     * SwiftShader GLES translator), where compiling and executing per-node AGSL [android.graphics.RuntimeShader]
     * programs on CPU can starve dual-emulator suites and trigger upstream Android 14 gfxstream color-buffer
     * crashes. Real hardware GPUs always return false and run full 120 Hz AGSL shaders.
     */
    internal fun isSoftwareEmulatedGpu(
        hardware: String? = Build.HARDWARE,
        fingerprint: String? = Build.FINGERPRINT,
        model: String? = Build.MODEL,
        product: String? = Build.PRODUCT,
    ): Boolean {
        val hw = hardware.orEmpty().lowercase()
        val fp = fingerprint.orEmpty().lowercase()
        val mdl = model.orEmpty().lowercase()
        val prod = product.orEmpty().lowercase()
        return hw.contains("ranchu") ||
            hw.contains("goldfish") ||
            hw.contains("vbox86") ||
            fp.contains("generic") ||
            fp.contains("emulator") ||
            fp.contains("sdk_gphone") ||
            mdl.contains("emulator") ||
            mdl.contains("sdk_gphone") ||
            mdl.contains("android sdk built for") ||
            prod.contains("sdk_gphone") ||
            prod.contains("emulator") ||
            prod.contains("google_sdk") ||
            prod.contains("vbox86")
    }

    internal fun resolveShadersEnabled(
        eco: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
        softwareEmulatedGpu: Boolean = isSoftwareEmulatedGpu(),
    ): Boolean = !eco && !softwareEmulatedGpu && sdkInt >= Build.VERSION_CODES.TIRAMISU

    internal fun isDynamicTiltAllowed(enabled: Boolean, eco: Boolean, reducedMotion: Boolean): Boolean =
        enabled && !eco && !reducedMotion

    internal fun shouldEmitTiltUpdate(currentX: Float, currentY: Float, nextX: Float, nextY: Float): Boolean =
        abs(nextX - currentX) >= TILT_CHANGE_EPSILON || abs(nextY - currentY) >= TILT_CHANGE_EPSILON

    private fun normalizeZero(value: Float): Float = if (value == 0f) 0f else value
}

/** CompositionLocal providing the active [SpatialLightState] to surfaces and sculpted 3D orbs. */
val LocalSpatialLight = staticCompositionLocalOf { SpatialLightState.StudioDefault }

/**
 * Provides [LocalSpatialLight] to [content].
 *
 * Honors [AetherTheme.ecoMode] and [AetherTheme.motion.reducedMotion]: whenever `!enabled || eco || reducedMotion`,
 * zero hardware sensors are registered and a deterministic [SpatialLightState.StudioDefault] vector is supplied.
 * Otherwise, registers `Sensor.TYPE_GRAVITY` (falling back to `Sensor.TYPE_ACCELEROMETER`) at `SENSOR_DELAY_UI`
 * inside a [DisposableEffect] and unregisters cleanly on disposal to prevent sensor or Activity leaks.
 */
@Composable
fun ProvideSpatialLight(
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val eco = AetherTheme.ecoMode
    val reducedMotion = AetherTheme.motion.reducedMotion
    val shadersEnabled = SpatialLightMath.resolveShadersEnabled(eco)
    val active = SpatialLightMath.isDynamicTiltAllowed(enabled = enabled, eco = eco, reducedMotion = reducedMotion)

    if (!active) {
        val staticLight = remember(shadersEnabled) {
            SpatialLightState.StudioDefault.copy(
                shadersEnabled = shadersEnabled,
                dynamicTiltActive = false,
            )
        }
        CompositionLocalProvider(LocalSpatialLight provides staticLight, content = content)
        return
    }

    val context = LocalContext.current
    var liveTiltX by remember { mutableFloatStateOf(SpatialLightState.StudioDefault.tiltX) }
    var liveTiltY by remember { mutableFloatStateOf(SpatialLightState.StudioDefault.tiltY) }
    var dynamicTiltActive by remember { mutableStateOf(false) }

    DisposableEffect(context, active) {
        val registration = registerSpatialTiltSensor(context) { gx, gy ->
            val (targetX, targetY) = SpatialLightMath.gravityToTilt(gx, gy)
            val nextX = SpatialLightMath.smoothTilt(liveTiltX, targetX)
            val nextY = SpatialLightMath.smoothTilt(liveTiltY, targetY)
            if (SpatialLightMath.shouldEmitTiltUpdate(liveTiltX, liveTiltY, nextX, nextY)) {
                liveTiltX = nextX
                liveTiltY = nextY
            }
        }
        dynamicTiltActive = registration != null
        onDispose {
            registration?.unregister()
            dynamicTiltActive = false
        }
    }

    val liveLight = remember(liveTiltX, liveTiltY, shadersEnabled, dynamicTiltActive) {
        SpatialLightState(
            tiltX = liveTiltX,
            tiltY = liveTiltY,
            ambientPhase = 0f,
            shadersEnabled = shadersEnabled,
            dynamicTiltActive = dynamicTiltActive,
        )
    }
    CompositionLocalProvider(LocalSpatialLight provides liveLight, content = content)
}

private class TiltSensorRegistration(
    private val sensorManager: SensorManager,
    private val listener: SensorEventListener,
) {
    fun unregister() {
        runCatching { sensorManager.unregisterListener(listener) }
    }
}

private fun registerSpatialTiltSensor(
    context: Context,
    onGravitySample: (Float, Float) -> Unit,
): TiltSensorRegistration? {
    val sensorManager = runCatching { context.getSystemService(SensorManager::class.java) }.getOrNull() ?: return null
    val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        ?: return null
    val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val values = event?.values ?: return
            if (values.size < MIN_AXIS_COUNT) return
            onGravitySample(values[0], values[1])
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    val registered = runCatching {
        sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
    }.getOrDefault(false)
    return if (registered) TiltSensorRegistration(sensorManager, listener) else null
}

private const val MIN_AXIS_COUNT = 2
