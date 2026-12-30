package com.aether.core.designsystem.glass

import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.spatial.SpatialLightMath
import kotlin.math.max

/** How a glass surface is rendered on the current device. */
enum class GlassMode {
    /** Hardware `RenderEffect` backdrop blur (API 31+). */
    Blur,

    /** Opaque-leaning translucent scrim for API 26–30 or when no backdrop source is registered. */
    TranslucentFallback,
}

/** Visual parameters of one smoked optical-crystal glass surface. */
@Immutable
data class GlassSpec(
    val blurRadius: Dp = 24.dp,
    /** Grain overlay opacity; breaks up banding in the blurred backdrop. */
    val noiseAlpha: Float = 0.045f,
    /** Peak opacity of the directional specular highlight along the lit edge (0.24f on dark themes). */
    val highlightAlpha: Float = 0.24f,
    /** Distance over which the specular rim highlight fades out. */
    val highlightFalloff: Dp = 20.dp,
    /** Minimum tint opacity when blur is unavailable so text stays legible over busy content. */
    val fallbackMinAlpha: Float = 0.94f,
    /** Crisp metallic hairline framing around the optical glass edge. */
    val hairlineWidth: Dp = 0.75.dp,
)

/** Pure decision logic for glass rendering, unit-tested independently of the device. */
object GlassRendering {
    private val AlabasterSpecular = Color(0xFFFFFCF7)
    private const val LIGHT_SPECULAR_MULTIPLIER = 2.15f
    private const val LIGHT_SPECULAR_MAX_ALPHA = 0.56f

    fun isBlurSupported(
        sdkInt: Int = Build.VERSION.SDK_INT,
        softwareEmulatedGpu: Boolean = SpatialLightMath.isSoftwareEmulatedGpu(),
    ): Boolean = sdkInt >= Build.VERSION_CODES.S && !softwareEmulatedGpu

    fun mode(
        sdkInt: Int,
        hasBackdropSource: Boolean,
        blurAllowed: Boolean = true,
        softwareEmulatedGpu: Boolean = SpatialLightMath.isSoftwareEmulatedGpu(),
    ): GlassMode =
        if (blurAllowed && hasBackdropSource && isBlurSupported(sdkInt, softwareEmulatedGpu)) {
            GlassMode.Blur
        } else {
            GlassMode.TranslucentFallback
        }

    /** Tint used when blur is not available: same hue, raised opacity. */
    fun fallbackTint(tint: Color, spec: GlassSpec): Color = tint.copy(alpha = max(tint.alpha, spec.fallbackMinAlpha))

    /**
     * Resolves the peak directional specular rim tint: brushed champagne-gold on dark themes at [highlightAlpha]
     * and soft warm alabaster specular on light themes.
     */
    fun specularRimColor(specularHighlight: Color, isDark: Boolean, highlightAlpha: Float): Color {
        val alpha = highlightAlpha.coerceIn(0f, 1f)
        return if (isDark) {
            specularHighlight.copy(alpha = alpha)
        } else {
            AlabasterSpecular.copy(alpha = (alpha * LIGHT_SPECULAR_MULTIPLIER).coerceAtMost(LIGHT_SPECULAR_MAX_ALPHA))
        }
    }
}
