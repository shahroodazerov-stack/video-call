package com.aether.core.designsystem.spatial

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Serene museum-grade 3D concentric translucent optical-glass and Nishapur turquoise acoustic sculpture orb.
 *
 * Uses [SpatialShaderSources.ACOUSTIC_SCULPTURE_AGSL] on API 33+ when shaders are enabled and neither
 * `ecoMode` nor `reducedMotion` is active, paired with a rich multi-ring layered Canvas sculpture fallback
 * for API 26–32, Robolectric, and low-power contexts. Three delicate tilted brushed-gold hairline orbital
 * rings rotate at harmonious speeds and breathe calmly with [audioLevel].
 */
@Composable
fun AcousticSculptureOrb(
    audioLevel: Float,
    modifier: Modifier = Modifier,
    turquoiseColor: Color = Color(0xFF1CB8B8),
    goldColor: Color = Color(0xFFD8BF92),
    deepGlassColor: Color = Color(0xFF0B2A30),
    centerContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val eco = AetherTheme.ecoMode
    val reducedMotion = AetherTheme.motion.reducedMotion
    val light = LocalSpatialLight.current
    val animate = !eco && !reducedMotion
    val targetLevel = sanitizeAudioLevel(audioLevel)

    val smoothedLevel by animateFloatAsState(
        targetValue = targetLevel,
        animationSpec = if (animate) {
            spring(dampingRatio = BREATHE_DAMPING_RATIO, stiffness = BREATHE_STIFFNESS)
        } else {
            snap()
        },
        label = "acousticSculptureLevel",
    )

    var timeSeconds by remember { mutableFloatStateOf(0f) }
    if (animate) {
        LaunchedEffect(Unit) {
            val startMillis = withFrameMillis { it }
            var lastTickMillis = startMillis
            while (true) {
                withFrameMillis { now ->
                    if (now - lastTickMillis >= FRAME_INTERVAL_MILLIS) {
                        lastTickMillis = now
                        timeSeconds = (now - startMillis) / MILLIS_PER_SECOND
                    }
                }
            }
        }
    }

    val useShader = shouldUseAcousticShader(
        sdkInt = Build.VERSION.SDK_INT,
        shadersEnabled = light.shadersEnabled,
        eco = eco,
        reducedMotion = reducedMotion,
    )
    val shaderRunner = remember(useShader) {
        if (useShader && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            createSpatialShader(SpatialShaderSources.ACOUSTIC_SCULPTURE_AGSL)?.let(::AgslAcousticShaderRunner)
        } else {
            null
        }
    }

    val effectiveTime = if (animate) timeSeconds else 0f

    Box(
        modifier = modifier.defaultMinSize(
            minWidth = DEFAULT_SCULPTURE_SIZE_DP.dp,
            minHeight = DEFAULT_SCULPTURE_SIZE_DP.dp,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val minDim = min(size.width, size.height)
            if (minDim <= 0f) return@Canvas
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val maxRadius = minDim * 0.5f

            ORBITAL_RINGS.forEach { ring ->
                drawOrbitalRingHalf(
                    ring = ring,
                    center = center,
                    maxRadius = maxRadius,
                    timeSeconds = effectiveTime,
                    audioLevel = smoothedLevel,
                    goldColor = goldColor,
                    isFrontHalf = false,
                    eco = eco,
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                shaderRunner != null &&
                drawContext.canvas.nativeCanvas.isHardwareAccelerated
            ) {
                shaderRunner.draw(
                    scope = this,
                    timeSeconds = effectiveTime,
                    audioLevel = smoothedLevel,
                    light = light,
                    turquoiseColor = turquoiseColor,
                    goldColor = goldColor,
                    deepGlassColor = deepGlassColor,
                )
            } else {
                drawAcousticFallbackCore(
                    center = center,
                    maxRadius = maxRadius,
                    timeSeconds = effectiveTime,
                    audioLevel = smoothedLevel,
                    light = light,
                    turquoiseColor = turquoiseColor,
                    goldColor = goldColor,
                    deepGlassColor = deepGlassColor,
                    eco = eco,
                )
            }

            ORBITAL_RINGS.forEach { ring ->
                drawOrbitalRingHalf(
                    ring = ring,
                    center = center,
                    maxRadius = maxRadius,
                    timeSeconds = effectiveTime,
                    audioLevel = smoothedLevel,
                    goldColor = goldColor,
                    isFrontHalf = true,
                    eco = eco,
                )
            }
        }
        if (centerContent != null) {
            centerContent()
        }
    }
}

internal fun sanitizeAudioLevel(audioLevel: Float): Float =
    if (audioLevel.isFinite()) audioLevel.coerceIn(0f, 1f) else 0f

internal fun shouldUseAcousticShader(
    sdkInt: Int,
    shadersEnabled: Boolean,
    eco: Boolean,
    reducedMotion: Boolean,
    softwareEmulatedGpu: Boolean = SpatialLightMath.isSoftwareEmulatedGpu(),
): Boolean = sdkInt >= Build.VERSION_CODES.TIRAMISU &&
    shadersEnabled &&
    !eco &&
    !reducedMotion &&
    !softwareEmulatedGpu

@Immutable
private data class OrbitalRingSpec(
    val tiltDegrees: Float,
    val angularSpeedDegPerSec: Float,
    val basePhaseDegrees: Float,
    val radiusRatio: Float,
    val aspectY: Float,
    val strokeDp: Float,
    val goldAlpha: Float,
)

private val ORBITAL_RINGS = listOf(
    OrbitalRingSpec(
        tiltDegrees = -20f,
        angularSpeedDegPerSec = 13f,
        basePhaseDegrees = 18f,
        radiusRatio = 0.94f,
        aspectY = 0.44f,
        strokeDp = 1.15f,
        goldAlpha = 0.74f,
    ),
    OrbitalRingSpec(
        tiltDegrees = 34f,
        angularSpeedDegPerSec = -17f,
        basePhaseDegrees = 135f,
        radiusRatio = 0.85f,
        aspectY = 0.50f,
        strokeDp = 0.95f,
        goldAlpha = 0.62f,
    ),
    OrbitalRingSpec(
        tiltDegrees = -56f,
        angularSpeedDegPerSec = 23f,
        basePhaseDegrees = 248f,
        radiusRatio = 0.74f,
        aspectY = 0.56f,
        strokeDp = 0.85f,
        goldAlpha = 0.52f,
    ),
)

private interface AcousticShaderRunner {
    fun draw(
        scope: DrawScope,
        timeSeconds: Float,
        audioLevel: Float,
        light: SpatialLightState,
        turquoiseColor: Color,
        goldColor: Color,
        deepGlassColor: Color,
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class AgslAcousticShaderRunner(
    private val shader: RuntimeShader,
) : AcousticShaderRunner {
    private val brush = ShaderBrush(shader)

    override fun draw(
        scope: DrawScope,
        timeSeconds: Float,
        audioLevel: Float,
        light: SpatialLightState,
        turquoiseColor: Color,
        goldColor: Color,
        deepGlassColor: Color,
    ) {
        shader.setFloatUniform("uResolution", scope.size.width, scope.size.height)
        shader.setFloatUniform("uTime", timeSeconds)
        shader.setFloatUniform("uLevel", audioLevel)
        shader.setFloatUniform(
            "uLight",
            SpatialLightMath.clampTilt(light.tiltX),
            SpatialLightMath.clampTilt(light.tiltY),
        )
        shader.setColorUniform("uTurquoise", turquoiseColor.toArgb())
        shader.setColorUniform("uGold", goldColor.toArgb())
        shader.setColorUniform("uDeepGlass", deepGlassColor.toArgb())
        scope.drawRect(brush = brush)
    }
}

private fun DrawScope.drawAcousticFallbackCore(
    center: Offset,
    maxRadius: Float,
    timeSeconds: Float,
    audioLevel: Float,
    light: SpatialLightState,
    turquoiseColor: Color,
    goldColor: Color,
    deepGlassColor: Color,
    eco: Boolean,
) {
    val sphereRadius = maxRadius * (0.70f + audioLevel * 0.055f)
    val tx = SpatialLightMath.clampTilt(light.tiltX)
    val ty = SpatialLightMath.clampTilt(light.tiltY)

    // Soft outer ambient aura fading cleanly before the canvas bounds.
    if (!eco) {
        val auraRadius = (maxRadius * 0.96f).coerceAtLeast(1f)
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to turquoiseColor.copy(alpha = 0.22f + audioLevel * 0.14f),
                0.62f to deepGlassColor.copy(alpha = 0.16f),
                1.0f to Color.Transparent,
                center = center,
                radius = auraRadius,
            ),
            radius = auraRadius,
            center = center,
        )
    }

    // Concentric translucent optical-glass shell body.
    val lightSpot = Offset(center.x + tx * sphereRadius * 0.36f, center.y + ty * sphereRadius * 0.36f)
    val glassRadius = (sphereRadius * 1.42f).coerceAtLeast(1f)
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to lerp(turquoiseColor, AcousticIvory, 0.30f).copy(alpha = 0.88f),
            0.38f to turquoiseColor.copy(alpha = 0.72f),
            0.76f to deepGlassColor.copy(alpha = 0.90f),
            1.0f to lerp(deepGlassColor, AcousticAbyss, 0.55f).copy(alpha = 0.94f),
            center = lightSpot,
            radius = glassRadius,
        ),
        radius = sphereRadius,
        center = center,
    )

    // Calm harmonic concentric glass wave shells inside the orb.
    val rippleStroke = 1.dp.toPx()
    for (i in 0 until HARMONIC_SHELL_COUNT) {
        val baseRatio = 0.34f + i * 0.18f
        val wave = if (eco) 0f else 0.025f * sin(timeSeconds * (1.4f + i * 0.45f) + i * 1.3f)
        val shellRadius = (maxRadius * (baseRatio + wave + audioLevel * 0.04f)).coerceAtLeast(1f)
        val ringTint = if (i == 1) goldColor else turquoiseColor
        drawCircle(
            color = ringTint.copy(alpha = (0.30f - i * 0.06f) + audioLevel * 0.10f),
            radius = shellRadius,
            center = center,
            style = Stroke(width = rippleStroke),
        )
    }

    // Central turquoise crystalline core bloom responding gently to voice energy.
    val coreRadius = (sphereRadius * (0.50f + audioLevel * 0.14f)).coerceAtLeast(1f)
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to lerp(turquoiseColor, AcousticIvory, 0.55f).copy(alpha = 0.62f + audioLevel * 0.24f),
            0.52f to turquoiseColor.copy(alpha = 0.28f + audioLevel * 0.16f),
            1.0f to Color.Transparent,
            center = center,
            radius = coreRadius,
        ),
        radius = coreRadius,
        center = center,
    )

    // Convex optical-glass top rim reflection.
    val (rimStart, rimEnd) = directionalGradientPoints(light, size)
    drawCircle(
        brush = Brush.linearGradient(
            0.0f to AcousticIvory.copy(alpha = if (eco) 0.36f else 0.62f),
            0.45f to Color.Transparent,
            0.85f to goldColor.copy(alpha = if (eco) 0.16f else 0.32f),
            1.0f to turquoiseColor.copy(alpha = if (eco) 0.18f else 0.38f),
            start = rimStart,
            end = rimEnd,
        ),
        radius = (sphereRadius - rippleStroke * 0.5f).coerceAtLeast(1f),
        center = center,
        style = Stroke(width = 1.25.dp.toPx()),
    )
}

private fun DrawScope.drawOrbitalRingHalf(
    ring: OrbitalRingSpec,
    center: Offset,
    maxRadius: Float,
    timeSeconds: Float,
    audioLevel: Float,
    goldColor: Color,
    isFrontHalf: Boolean,
    eco: Boolean,
) {
    val breatheScale = 1f + audioLevel * 0.045f
    val rx = (maxRadius * ring.radiusRatio * breatheScale).coerceAtMost(maxRadius * 0.98f)
    val ry = rx * ring.aspectY
    val topLeft = Offset(center.x - rx, center.y - ry)
    val arcSize = Size(rx * 2f, ry * 2f)
    val strokeWidth = ring.strokeDp.dp.toPx()
    val champagneHighlight = lerp(goldColor, AcousticIvory, 0.52f)
    val alphaBoost = 1f + audioLevel * 0.22f
    val frontAlpha = (ring.goldAlpha * alphaBoost).coerceIn(0f, 0.95f)
    val backAlpha = (ring.goldAlpha * 0.36f).coerceIn(0f, 0.5f)

    val brush = if (isFrontHalf) {
        Brush.linearGradient(
            0.0f to goldColor.copy(alpha = frontAlpha * 0.65f),
            0.5f to champagneHighlight.copy(alpha = frontAlpha),
            1.0f to goldColor.copy(alpha = frontAlpha * 0.55f),
            start = Offset(center.x - rx, center.y),
            end = Offset(center.x + rx, center.y),
        )
    } else {
        Brush.linearGradient(
            0.0f to goldColor.copy(alpha = backAlpha),
            0.5f to goldColor.copy(alpha = backAlpha * 0.55f),
            1.0f to goldColor.copy(alpha = backAlpha),
            start = Offset(center.x - rx, center.y),
            end = Offset(center.x + rx, center.y),
        )
    }

    val dynamicTilt = ring.tiltDegrees + if (eco || timeSeconds == 0f) {
        0f
    } else {
        sin(timeSeconds * 0.45f + ring.basePhaseDegrees) * 2.5f
    }

    rotate(degrees = dynamicTilt, pivot = center) {
        drawArc(
            brush = brush,
            startAngle = if (isFrontHalf) 0f else 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
        )

        val angleDeg = ring.basePhaseDegrees + timeSeconds * ring.angularSpeedDegPerSec
        val rad = angleDeg * (PI / DEGREES_PER_HALF_TURN)
        val sinA = sin(rad).toFloat()
        val glintOnFront = sinA >= 0f
        if (glintOnFront == isFrontHalf) {
            val glintPos = Offset(
                x = center.x + rx * cos(rad).toFloat(),
                y = center.y + ry * sinA,
            )
            val dotRadius = (1.6.dp.toPx() + audioLevel * 0.8.dp.toPx())
            val opacity = if (isFrontHalf) 0.90f else 0.30f
            drawCircle(
                color = champagneHighlight.copy(alpha = opacity),
                radius = dotRadius,
                center = glintPos,
            )
        }
    }
}

private val AcousticIvory = Color(0xFFFFFAF0)
private val AcousticAbyss = Color(0xFF031116)

private const val DEFAULT_SCULPTURE_SIZE_DP = 160f
private const val FRAME_INTERVAL_MILLIS = 33L
private const val MILLIS_PER_SECOND = 1000f
private const val BREATHE_DAMPING_RATIO = 0.82f
private const val BREATHE_STIFFNESS = 180f
private const val HARMONIC_SHELL_COUNT = 3
private const val DEGREES_PER_HALF_TURN = 180.0
