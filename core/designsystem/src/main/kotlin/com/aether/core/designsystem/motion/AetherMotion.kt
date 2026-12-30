package com.aether.core.designsystem.motion

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

/** Semantic motion tokens; every animated interaction in Aether maps to exactly one. */
enum class AetherSpringToken {
    /** New bubble insertion and reaction-bar bloom. */
    BubblePop,

    /** Bottom-sheet settling onto a detent. */
    SheetDetent,

    /** Shared-element media lightbox hero transitions. */
    HeroTransition,

    /** Swipe-to-reply snap-back and pill indicator slides. */
    SwipeSnap,

    /** Snappy weighted press-in and rebound for tactile ceramic and crystal controls. */
    TactilePress,

    /** Silky 3D screen depth transition and elevated card lift. */
    SpatialDepth,

    /** Elastic crystal orb pop for floating reaction spheres and hardware orbs. */
    OrbBloom,
}

/**
 * Standardised damped springs (master prompt §3): core tokens use `stiffness = Spring.StiffnessMediumLow` and
 * `dampingRatio = 0.78`, complemented by calibrated 3D tactile, depth, and orb-bloom springs.
 * No linear or ease-in-out curves are used for interactive motion.
 */
object AetherMotion {
    const val DampingRatio = 0.78f
    const val Stiffness = Spring.StiffnessMediumLow

    const val TactilePressDampingRatio = 0.68f
    const val TactilePressStiffness = Spring.StiffnessMedium

    const val SpatialDepthDampingRatio = 0.82f
    const val SpatialDepthStiffness = Spring.StiffnessMediumLow

    const val OrbBloomDampingRatio = 0.62f
    const val OrbBloomStiffness = Spring.StiffnessMedium

    /** Duration used for the few non-physical fades (crossfades of text labels). */
    const val FadeDurationMillis = 180

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    fun <T> BubblePopSpring(visibilityThreshold: T? = null): SpringSpec<T> =
        spring(dampingRatio = DampingRatio, stiffness = Stiffness, visibilityThreshold = visibilityThreshold)

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    fun <T> SheetDetentSpring(visibilityThreshold: T? = null): SpringSpec<T> =
        spring(dampingRatio = DampingRatio, stiffness = Stiffness, visibilityThreshold = visibilityThreshold)

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    fun <T> HeroTransitionSpring(visibilityThreshold: T? = null): SpringSpec<T> =
        spring(dampingRatio = DampingRatio, stiffness = Stiffness, visibilityThreshold = visibilityThreshold)

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    fun <T> SwipeSnapSpring(visibilityThreshold: T? = null): SpringSpec<T> =
        spring(dampingRatio = DampingRatio, stiffness = Stiffness, visibilityThreshold = visibilityThreshold)

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    fun <T> TactilePressSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = TactilePressDampingRatio,
        stiffness = TactilePressStiffness,
        visibilityThreshold = visibilityThreshold,
    )

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    fun <T> SpatialDepthSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = SpatialDepthDampingRatio,
        stiffness = SpatialDepthStiffness,
        visibilityThreshold = visibilityThreshold,
    )

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    fun <T> OrbBloomSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = OrbBloomDampingRatio,
        stiffness = OrbBloomStiffness,
        visibilityThreshold = visibilityThreshold,
    )

    fun <T> springFor(token: AetherSpringToken, visibilityThreshold: T? = null): SpringSpec<T> = when (token) {
        AetherSpringToken.BubblePop -> BubblePopSpring(visibilityThreshold)
        AetherSpringToken.SheetDetent -> SheetDetentSpring(visibilityThreshold)
        AetherSpringToken.HeroTransition -> HeroTransitionSpring(visibilityThreshold)
        AetherSpringToken.SwipeSnap -> SwipeSnapSpring(visibilityThreshold)
        AetherSpringToken.TactilePress -> TactilePressSpring(visibilityThreshold)
        AetherSpringToken.SpatialDepth -> SpatialDepthSpring(visibilityThreshold)
        AetherSpringToken.OrbBloom -> OrbBloomSpring(visibilityThreshold)
    }
}

/**
 * Motion policy for the current user. When the system animator duration scale is 0 ("Remove animations"), every
 * spring collapses to an instant [snap] and continuous ambient animations (pulses, shimmer, mesh drift) stop.
 */
@Immutable
data class AetherMotionScheme(val animatorDurationScale: Float = 1f) {
    val reducedMotion: Boolean get() = ReducedMotion.isReduced(animatorDurationScale)

    /** Whether looping ambient animations should run. */
    val ambientAnimationsEnabled: Boolean get() = !reducedMotion

    fun <T> spec(token: AetherSpringToken, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else AetherMotion.springFor(token, visibilityThreshold)

    fun <T> bubblePop(visibilityThreshold: T? = null) = spec(AetherSpringToken.BubblePop, visibilityThreshold)
    fun <T> sheetDetent(visibilityThreshold: T? = null) = spec(AetherSpringToken.SheetDetent, visibilityThreshold)
    fun <T> heroTransition(visibilityThreshold: T? = null) = spec(AetherSpringToken.HeroTransition, visibilityThreshold)
    fun <T> swipeSnap(visibilityThreshold: T? = null) = spec(AetherSpringToken.SwipeSnap, visibilityThreshold)
    fun <T> tactilePress(visibilityThreshold: T? = null) = spec(AetherSpringToken.TactilePress, visibilityThreshold)
    fun <T> spatialDepth(visibilityThreshold: T? = null) = spec(AetherSpringToken.SpatialDepth, visibilityThreshold)
    fun <T> orbBloom(visibilityThreshold: T? = null) = spec(AetherSpringToken.OrbBloom, visibilityThreshold)

    /** Short fade for label crossfades; instantaneous under reduced motion. */
    fun <T> fade(): FiniteAnimationSpec<T> = if (reducedMotion) snap() else tween(AetherMotion.FadeDurationMillis)
}

/** Reads the accessibility "Remove animations" signal (`Settings.Global.ANIMATOR_DURATION_SCALE`). */
object ReducedMotion {
    const val DEFAULT_SCALE = 1f

    fun isReduced(animatorDurationScale: Float): Boolean = animatorDurationScale <= 0f

    fun readAnimatorDurationScale(resolver: ContentResolver): Float =
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, DEFAULT_SCALE)
}

val LocalAetherMotion = staticCompositionLocalOf { AetherMotionScheme() }

/** Current motion scheme, live-updated when the user toggles "Remove animations". */
@Composable
fun rememberAetherMotionScheme(): AetherMotionScheme {
    val resolver = LocalContext.current.contentResolver
    var scale by remember(resolver) { mutableFloatStateOf(ReducedMotion.readAnimatorDurationScale(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scale = ReducedMotion.readAnimatorDurationScale(resolver)
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return remember(scale) { AetherMotionScheme(scale) }
}
