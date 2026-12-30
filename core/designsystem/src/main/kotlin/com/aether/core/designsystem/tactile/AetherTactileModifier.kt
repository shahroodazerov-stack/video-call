package com.aether.core.designsystem.tactile

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val CAMERA_DISTANCE_MULTIPLIER = 12f
private const val CAUSTIC_RIPPLE_ALPHA_DARK = 0.26f
private const val CAUSTIC_RIPPLE_ALPHA_LIGHT = 0.20f
private const val CAUSTIC_RIPPLE_MID_FACTOR = 0.42f
private const val CAUSTIC_RIPPLE_MID_STOP = 0.55f
private const val MIN_VISIBLE_ALPHA = 0.005f
private const val RIPPLE_EXPAND_MS = 280
private const val RIPPLE_FADE_MS = 320

/**
 * Tuning parameters for [Modifier.aetherTactilePress].
 *
 * @property pressedScale Target scale while pressed (`< 1f` for a weighted ceramic depression).
 * @property maxTiltDegrees Maximum 3D tilt amplitude in degrees along both X and Y axes.
 * @property rippleMaxRadiusDp Maximum radius of the fingertip optical caustic highlight bloom.
 * @property hapticEvent Semantic haptic fired upon clean tap release (never on scroll cancel).
 * @property sound Opt-in ceramic/crystal acoustic cue fired upon clean tap release.
 */
@Immutable
data class TactilePressSpec(
    val pressedScale: Float = 0.955f,
    val maxTiltDegrees: Float = 5.5f,
    val rippleMaxRadiusDp: Float = 110f,
    val hapticEvent: HapticEvent = HapticEvent.CeramicTap,
    val sound: TactileSound = TactileSound.CeramicClick,
)

/**
 * Pure 3D tilt math converting local touch coordinates into clamped `(rotationX, rotationY)` degrees
 * so the touched edge depresses gently away from the viewer.
 */
object TactileTiltMath {
    /**
     * Returns `(rotationX, rotationY)` in degrees clamped to `[-maxTiltDegrees, maxTiltDegrees]`.
     * Returns `(0f, 0f)` for non-positive dimensions, non-positive max tilt, or non-finite inputs.
     */
    fun tiltForTouch(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        maxTiltDegrees: Float,
    ): Pair<Float, Float> {
        if (!isValidDimensions(width, height, maxTiltDegrees) || !isValidPoint(x, y)) {
            return 0f to 0f
        }
        val nx = ((x / width) * 2f - 1f).coerceIn(-1f, 1f)
        val ny = ((y / height) * 2f - 1f).coerceIn(-1f, 1f)
        val rawX = (-ny * maxTiltDegrees).coerceIn(-maxTiltDegrees, maxTiltDegrees)
        val rawY = (nx * maxTiltDegrees).coerceIn(-maxTiltDegrees, maxTiltDegrees)
        val rotationX = if (rawX == 0f) 0f else rawX
        val rotationY = if (rawY == 0f) 0f else rawY
        return rotationX to rotationY
    }

    private fun isValidDimensions(width: Float, height: Float, maxTiltDegrees: Float): Boolean =
        isPositiveFinite(width) && isPositiveFinite(height) && isPositiveFinite(maxTiltDegrees)

    private fun isPositiveFinite(value: Float): Boolean = value.isFinite() && value > 0f

    private fun isValidPoint(x: Float, y: Float): Boolean = x.isFinite() && y.isFinite()
}

@Stable
private class TactileAnimationState(private val scope: CoroutineScope) {
    val scale = Animatable(1f)
    val tiltX = Animatable(0f)
    val tiltY = Animatable(0f)
    val rippleProgress = Animatable(0f)
    val rippleAlpha = Animatable(0f)
    var rippleOrigin by mutableStateOf(Offset.Unspecified)

    private var scaleJob: Job? = null
    private var tiltJob: Job? = null
    private var rippleJob: Job? = null

    fun onFingerDown(
        position: Offset,
        bounds: IntSize,
        spec: TactilePressSpec,
        spring: FiniteAnimationSpec<Float>,
        peakAlpha: Float,
    ) {
        rippleOrigin = position
        animateScale(spec.pressedScale, spring)
        animateTiltToTouch(position, bounds, spec.maxTiltDegrees, spring)
        launchRipple(peakAlpha)
    }

    fun onFingerMove(
        position: Offset,
        bounds: IntSize,
        maxTiltDegrees: Float,
        spring: FiniteAnimationSpec<Float>,
    ) {
        animateTiltToTouch(position, bounds, maxTiltDegrees, spring)
    }

    fun onRelease(spring: FiniteAnimationSpec<Float>) {
        animateScale(1f, spring)
        tiltJob?.cancel()
        tiltJob = scope.launch {
            launch { tiltX.animateTo(0f, spring) }
            launch { tiltY.animateTo(0f, spring) }
        }
    }

    private fun animateScale(target: Float, spring: FiniteAnimationSpec<Float>) {
        scaleJob?.cancel()
        scaleJob = scope.launch { scale.animateTo(target, spring) }
    }

    private fun animateTiltToTouch(
        position: Offset,
        bounds: IntSize,
        maxTiltDegrees: Float,
        spring: FiniteAnimationSpec<Float>,
    ) {
        val (targetX, targetY) = TactileTiltMath.tiltForTouch(
            x = position.x,
            y = position.y,
            width = bounds.width.toFloat(),
            height = bounds.height.toFloat(),
            maxTiltDegrees = maxTiltDegrees,
        )
        tiltJob?.cancel()
        tiltJob = scope.launch {
            launch { tiltX.animateTo(targetX, spring) }
            launch { tiltY.animateTo(targetY, spring) }
        }
    }

    private fun launchRipple(peakAlpha: Float) {
        rippleJob?.cancel()
        rippleJob = scope.launch {
            rippleProgress.snapTo(0f)
            rippleAlpha.snapTo(peakAlpha)
            launch { rippleProgress.animateTo(1f, tween(RIPPLE_EXPAND_MS)) }
            rippleAlpha.animateTo(0f, tween(RIPPLE_FADE_MS))
        }
    }
}

/**
 * Adds tactile 3D ceramic/crystal press feedback without intercepting or stealing downstream gestures
 * (`clickable`, `combinedClickable`, `selectable`, or parent `LazyColumn` scrolls).
 *
 * Observes pointers on [PointerEventPass.Initial] without consuming events. On finger down, animates a weighted
 * spring scale and fingertip-directed 3D tilt plus an expanding optical caustic highlight from the touch origin;
 * on clean tap release (never on scroll/drag cancellation), triggers [TactilePressSpec.hapticEvent],
 * [TactilePressSpec.sound], and optional [onPressFeedback]. Under `reducedMotion` or `ecoMode`, 3D tilt and
 * caustic ripple layers are omitted for zero extra GPU cost while haptic/sound feedback still fires cleanly.
 */
fun Modifier.aetherTactilePress(
    enabled: Boolean = true,
    spec: TactilePressSpec = TactilePressSpec(),
    causticColor: Color? = null,
    onPressFeedback: (() -> Unit)? = null,
): Modifier {
    if (!enabled) return this
    return composed {
        val colors = AetherTheme.colors
        val motion = AetherTheme.motion
        val eco = AetherTheme.ecoMode
        val haptics = AetherTheme.haptics
        val soundEffects = AetherTheme.soundEffects

        val effectsEnabled = !motion.reducedMotion && !eco
        val rippleColor = causticColor ?: colors.causticGlow
        val ripplePeakAlpha = if (colors.isDark) CAUSTIC_RIPPLE_ALPHA_DARK else CAUSTIC_RIPPLE_ALPHA_LIGHT

        val scope = rememberCoroutineScope()
        val animState = remember(scope) { TactileAnimationState(scope) }

        val currentSpec by rememberUpdatedState(spec)
        val currentEffectsEnabled by rememberUpdatedState(effectsEnabled)
        val currentMotion by rememberUpdatedState(motion)
        val currentHaptics by rememberUpdatedState(haptics)
        val currentSoundEffects by rememberUpdatedState(soundEffects)
        val currentPeakAlpha by rememberUpdatedState(ripplePeakAlpha)
        val currentOnFeedback by rememberUpdatedState(onPressFeedback)

        val pointerModifier = Modifier.pointerInput(animState) {
            val touchSlop = viewConfiguration.touchSlop
            awaitPointerEventScope {
                observeTactileGestures(
                    touchSlop = touchSlop,
                    animState = animState,
                    specProvider = { currentSpec },
                    effectsEnabledProvider = { currentEffectsEnabled },
                    springProvider = { currentMotion.tactilePress() },
                    peakAlphaProvider = { currentPeakAlpha },
                    onTapComplete = { completedSpec ->
                        currentHaptics.perform(completedSpec.hapticEvent)
                        currentSoundEffects.play(completedSpec.sound)
                        currentOnFeedback?.invoke()
                    },
                )
            }
        }

        if (!effectsEnabled) {
            this.then(pointerModifier)
        } else {
            this
                .tactileTransformLayer(animState)
                .tactileCausticOverlay(rippleColor, spec.rippleMaxRadiusDp, animState)
                .then(pointerModifier)
        }
    }
}

private suspend fun AwaitPointerEventScope.observeTactileGestures(
    touchSlop: Float,
    animState: TactileAnimationState,
    specProvider: () -> TactilePressSpec,
    effectsEnabledProvider: () -> Boolean,
    springProvider: () -> FiniteAnimationSpec<Float>,
    peakAlphaProvider: () -> Float,
    onTapComplete: (TactilePressSpec) -> Unit,
) {
    while (true) {
        val downEvent = awaitPointerEvent(PointerEventPass.Initial)
        val downChange = downEvent.changes.firstOrNull { it.changedToDownIgnoreConsumed() } ?: continue
        val activeSpec = specProvider()
        val allow3d = effectsEnabledProvider()
        val pressSpring = springProvider()
        val bounds = size

        if (allow3d) {
            animState.onFingerDown(downChange.position, bounds, activeSpec, pressSpring, peakAlphaProvider())
        }

        val completedTap = awaitTactileTapRelease(
            pointerId = downChange.id,
            downPosition = downChange.position,
            bounds = bounds,
            touchSlop = touchSlop,
            onMoveWithinSlop = { pos ->
                if (allow3d) animState.onFingerMove(pos, bounds, activeSpec.maxTiltDegrees, pressSpring)
            },
        )

        if (allow3d) {
            animState.onRelease(springProvider())
        }
        if (completedTap) {
            onTapComplete(activeSpec)
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitTactileTapRelease(
    pointerId: PointerId,
    downPosition: Offset,
    bounds: IntSize,
    touchSlop: Float,
    onMoveWithinSlop: (Offset) -> Unit,
): Boolean {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == pointerId } ?: return false
        if (change.changedToUpIgnoreConsumed()) {
            val withinSlop = (change.position - downPosition).getDistance() <= touchSlop
            return withinSlop && isInsideBounds(change.position, bounds)
        }
        if (!change.pressed) return false
        if ((change.position - downPosition).getDistance() > touchSlop) return false
        onMoveWithinSlop(change.position)
    }
}

private fun isInsideBounds(position: Offset, bounds: IntSize): Boolean =
    position.x >= 0f && position.y >= 0f && position.x <= bounds.width && position.y <= bounds.height

private fun Modifier.tactileTransformLayer(animState: TactileAnimationState): Modifier = graphicsLayer {
    val currentScale = animState.scale.value
    scaleX = currentScale
    scaleY = currentScale
    rotationX = animState.tiltX.value
    rotationY = animState.tiltY.value
    cameraDistance = CAMERA_DISTANCE_MULTIPLIER * density
}

private fun Modifier.tactileCausticOverlay(
    rippleColor: Color,
    maxRadiusDp: Float,
    animState: TactileAnimationState,
): Modifier = drawWithContent {
    drawContent()
    val alpha = animState.rippleAlpha.value
    val origin = animState.rippleOrigin
    if (alpha > MIN_VISIBLE_ALPHA && origin.isSpecified) {
        val maxRadiusPx = maxRadiusDp.dp.toPx().coerceAtLeast(1f)
        val radius = (maxRadiusPx * animState.rippleProgress.value).coerceAtLeast(1f)
        clipRect {
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0f to rippleColor.copy(alpha = alpha),
                        CAUSTIC_RIPPLE_MID_STOP to rippleColor.copy(alpha = alpha * CAUSTIC_RIPPLE_MID_FACTOR),
                        1f to Color.Transparent,
                    ),
                    center = origin,
                    radius = radius,
                ),
                radius = radius,
                center = origin,
            )
        }
    }
}
