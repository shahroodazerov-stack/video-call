package com.aether.core.designsystem.matter

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.lifecycleScope
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * The one light every surface reflects. [tiltX] and [tiltY] say how far the phone has turned from the way it is
 * usually held, in `[-1, 1]`; both rest at zero. They are read while drawing, so turning the phone redraws the
 * reflections and recomposes nothing.
 */
@Stable
class StudioLight(
    /** Whether surfaces are shaded per pixel on the GPU; otherwise they come from [MatterRaster]. */
    val shaders: Boolean = false,
    /** Whether films may flow and hero bubbles may breathe on their own. */
    val alive: Boolean = false,
) {
    var tiltX: Float by mutableFloatStateOf(0f)
        private set
    var tiltY: Float by mutableFloatStateOf(0f)
        private set

    /** Seconds of film flow. It only advances while something [flows], so a still screen costs nothing. */
    var time: Float by mutableFloatStateOf(0f)
        private set
    private var flows by mutableIntStateOf(0)

    /** Keeps the clock running while the caller is on screen. */
    @Composable
    fun Flow() {
        if (!alive) return
        DisposableEffect(this) {
            flows++
            onDispose { flows-- }
        }
    }

    /** Advances [time] at half the display rate; films drift slowly, so the missing frames cannot be seen. */
    @Composable
    internal fun Clock() {
        if (!alive || flows == 0) return
        LifecycleResumeEffect(this) {
            val scope = lifecycleScope
            val job = scope.launch(AndroidUiDispatcher.Main) {
                var last = 0L
                while (true) {
                    withInfiniteAnimationFrameNanos { now ->
                        if (now - last >= FRAME_NANOS) {
                            if (last != 0L) time = (time + ((now - last) / NANOS).coerceAtMost(MAX_STEP)) % WRAP
                            last = now
                        }
                    }
                }
            }
            onPauseOrDispose { job.cancel() }
        }
    }

    /** Moves the light. Non-finite readings are dropped and tiny ones are ignored, so a phone on a table stays idle. */
    fun moveTo(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        val nextX = x.coerceIn(-1f, 1f)
        val nextY = y.coerceIn(-1f, 1f)
        if (abs(nextX - tiltX) >= STILL || abs(nextY - tiltY) >= STILL) {
            tiltX = nextX
            tiltY = nextY
        }
    }

    private companion object {
        const val STILL = 0.004f
        const val NANOS = 1_000_000_000f
        const val FRAME_NANOS = 24_000_000L
        const val MAX_STEP = 0.1f

        /** Long enough that nobody waits for the jump, short enough to keep shader precision. */
        const val WRAP = 3_600f
    }
}

/**
 * Turns gravity readings into light movement. The rest pose follows the hand slowly, so however the phone is held
 * the reflections settle back to the same place and only movement shifts them.
 */
class TiltTracker {
    private var restX = Float.NaN
    private var restY = Float.NaN
    private var x = 0f
    private var y = 0f

    /** Feeds one gravity sample in m/s² and hands the smoothed tilt to [emit]. */
    fun sample(gravityX: Float, gravityY: Float, emit: (Float, Float) -> Unit) {
        if (!gravityX.isFinite() || !gravityY.isFinite()) return
        val gx = (gravityX / EARTH).coerceIn(-1f, 1f)
        val gy = (gravityY / EARTH).coerceIn(-1f, 1f)
        if (restX.isNaN()) {
            restX = gx
            restY = gy
        }
        restX += (gx - restX) * REST_FOLLOW
        restY += (gy - restY) * REST_FOLLOW
        x += ((restX - gx) * GAIN - x) * SMOOTHING
        y += ((gy - restY) * GAIN - y) * SMOOTHING
        emit(x.coerceIn(-1f, 1f), y.coerceIn(-1f, 1f))
    }

    private companion object {
        const val EARTH = 9.80665f
        const val REST_FOLLOW = 0.012f
        const val SMOOTHING = 0.18f
        const val GAIN = 1.7f
    }
}

/** Decides what the current device and settings can render. */
object MatterCapabilities {
    /**
     * Emulators translate the GPU on the CPU: per-pixel programs starve them and have crashed the Android 14 image,
     * so they take the software path. Real phones never match.
     */
    internal fun isEmulatedGpu(
        hardware: String? = Build.HARDWARE,
        fingerprint: String? = Build.FINGERPRINT,
        product: String? = Build.PRODUCT,
    ): Boolean {
        val marks = listOf(hardware, fingerprint, product).map { it.orEmpty().lowercase() }
        return EMULATOR_MARKS.any { mark -> marks.any { mark in it } }
    }

    internal fun shadersAllowed(eco: Boolean, sdk: Int = Build.VERSION.SDK_INT, emulated: Boolean = isEmulatedGpu()): Boolean =
        !eco && !emulated && sdk >= Build.VERSION_CODES.TIRAMISU

    /** Blurring a page is a GPU pass too, so Eco mode and emulators go without. */
    internal fun blurAllowed(eco: Boolean, sdk: Int = Build.VERSION.SDK_INT, emulated: Boolean = isEmulatedGpu()): Boolean =
        !eco && !emulated && sdk >= Build.VERSION_CODES.S

    private val EMULATOR_MARKS = listOf("ranchu", "goldfish", "vbox86", "sdk_gphone", "emulator", "google_sdk")
}

/** The light for the current theme; [ProvideStudioLight] supplies a live one at the root of the app. */
val LocalStudioLight = staticCompositionLocalOf<StudioLight?> { null }

/** The provided light, or a still one that suits the device when no root provided it (previews, tests, widgets). */
@Composable
fun rememberStudioLight(): StudioLight {
    LocalStudioLight.current?.let { return it }
    val eco = AetherTheme.ecoMode
    return remember(eco) { StudioLight(shaders = MatterCapabilities.shadersAllowed(eco)) }
}

/**
 * Lights [content]. With motion allowed the light follows the gravity sensor while the screen is resumed; with
 * reduced motion or Eco mode no sensor is registered and every surface keeps its resting reflection.
 */
@Composable
fun ProvideStudioLight(enabled: Boolean = true, content: @Composable () -> Unit) {
    val eco = AetherTheme.ecoMode
    val moving = enabled && !eco && !AetherTheme.motion.reducedMotion
    val light = remember(eco, moving) {
        StudioLight(shaders = MatterCapabilities.shadersAllowed(eco), alive = moving)
    }
    if (moving) {
        val context = LocalContext.current
        LifecycleResumeEffect(context, light) {
            val stop = followGravity(context, light)
            onPauseOrDispose { stop() }
        }
    }
    light.Clock()
    CompositionLocalProvider(LocalStudioLight provides light, content = content)
}

private fun followGravity(context: Context, light: StudioLight): () -> Unit {
    val sensors = context.getSystemService(SensorManager::class.java) ?: return {}
    val sensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return {}
    val tracker = TiltTracker()
    val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.size >= 2) tracker.sample(event.values[0], event.values[1], light::moveTo)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
    return { sensors.unregisterListener(listener) }
}
