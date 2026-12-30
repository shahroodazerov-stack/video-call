package com.aether.core.designsystem.haptics

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.aether.core.common.log.SafeLogger
import kotlinx.collections.immutable.toImmutableSet

/** Semantic haptic triggers. Obtain via [LocalAetherHaptics] so previews and tests get a no-op. */
@Stable
interface AetherHaptics {
    fun perform(event: HapticEvent)

    /** Stops any looping pattern (e.g. the incoming-call heartbeat). */
    fun cancel()

    fun onSwipeReplyThreshold() = perform(HapticEvent.SwipeReplyThreshold)
    fun onVoiceLock() = perform(HapticEvent.VoiceLock)
    fun onMessageSent() = perform(HapticEvent.MessageSent)
    fun onReactionPop() = perform(HapticEvent.ReactionPop)
    fun onCallIncoming() = perform(HapticEvent.CallIncoming)
    fun onErrorShake() = perform(HapticEvent.ErrorShake)
    fun onCeramicTap() = perform(HapticEvent.CeramicTap)
    fun onCrystalSendPop() = perform(HapticEvent.CrystalSendPop)
    fun onMechanicalDetent() = perform(HapticEvent.MechanicalDetent)
    fun onOrbLift() = perform(HapticEvent.OrbLift)
    fun onStoryOrbSpin() = perform(HapticEvent.StoryOrbSpin)
    fun onCallRubyEnd() = perform(HapticEvent.CallRubyEnd)
}

/** Silent implementation for previews, screenshot tests and users who disabled haptics. */
object NoOpAetherHaptics : AetherHaptics {
    override fun perform(event: HapticEvent) = Unit
    override fun cancel() = Unit
}

/**
 * Production haptics wrapping [VibratorManager] (API 31+) or the legacy [Vibrator] service, playing the richest
 * [HapticPattern] from [HapticChoreography] and falling back to `View.performHapticFeedback`.
 */
class AndroidAetherHaptics(
    context: Context,
    private val view: View?,
    private val enabled: () -> Boolean = { true },
) : AetherHaptics {

    private val vibrator: Vibrator? = resolveVibrator(context.applicationContext)

    val capabilities: HapticCapabilities = HapticCapabilities(
        sdkInt = Build.VERSION.SDK_INT,
        hasVibrator = vibrator?.hasVibrator() == true,
        hasAmplitudeControl = vibrator?.hasAmplitudeControl() == true,
        supportedPrimitives = probePrimitives(vibrator),
    )

    override fun perform(event: HapticEvent) {
        if (!enabled()) return
        val pattern = HapticChoreography.plan(event, capabilities)
        try {
            play(pattern, ringing = event == HapticEvent.CallIncoming)
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "Vibration denied for $event" }
        }
    }

    @SuppressLint("MissingPermission")
    override fun cancel() {
        vibrator?.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun play(pattern: HapticPattern, ringing: Boolean) {
        val target = vibrator
        when (pattern) {
            is HapticPattern.Composition -> if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                vibrate(target, composition(pattern), ringing)
            }
            is HapticPattern.Predefined -> if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrate(target, VibrationEffect.createPredefined(pattern.effectId), ringing)
            }
            is HapticPattern.Waveform -> if (target != null) {
                val timings = pattern.timings.toLongArray()
                val effect = pattern.amplitudes?.let {
                    VibrationEffect.createWaveform(timings, it.toIntArray(), pattern.repeatIndex)
                } ?: VibrationEffect.createWaveform(timings, pattern.repeatIndex)
                vibrate(target, effect, ringing)
            }
            is HapticPattern.ViewConstant -> view?.performHapticFeedback(pattern.constant)
            HapticPattern.None -> Unit
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun composition(pattern: HapticPattern.Composition): VibrationEffect {
        val composition = VibrationEffect.startComposition()
        pattern.primitives.forEach { composition.addPrimitive(it.id, it.scale, it.delayMillis) }
        return composition.compose()
    }

    @SuppressLint("MissingPermission")
    private fun vibrate(target: Vibrator, effect: VibrationEffect, ringing: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val usage = if (ringing) VibrationAttributes.USAGE_RINGTONE else VibrationAttributes.USAGE_TOUCH
            target.vibrate(effect, VibrationAttributes.createForUsage(usage))
        } else {
            val usage = if (ringing) AudioAttributes.USAGE_NOTIFICATION_RINGTONE else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
            @Suppress("DEPRECATION")
            target.vibrate(effect, AudioAttributes.Builder().setUsage(usage).build())
        }
    }

    private companion object {
        const val TAG = "AetherHaptics"

        fun resolveVibrator(context: Context): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

        fun probePrimitives(vibrator: Vibrator?) = if (vibrator != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticChoreography.requestedPrimitives
                .filter { id -> vibrator.arePrimitivesSupported(id).first() }
                .toImmutableSet()
        } else {
            emptySet<Int>().toImmutableSet()
        }
    }
}

val LocalAetherHaptics = staticCompositionLocalOf<AetherHaptics> { NoOpAetherHaptics }

/** Device haptics bound to the current view; [enabled] reflects the in-app haptics preference. */
@Composable
fun rememberAetherHaptics(enabled: Boolean = true): AetherHaptics {
    val context = LocalContext.current
    val view = LocalView.current
    return remember(context, view, enabled) {
        if (enabled) AndroidAetherHaptics(context, view) else NoOpAetherHaptics
    }
}
