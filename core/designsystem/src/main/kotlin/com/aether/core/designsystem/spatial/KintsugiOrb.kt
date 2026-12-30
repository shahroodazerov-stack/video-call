package com.aether.core.designsystem.spatial

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Sculpted 3D Nishapur turquoise and brushed champagne-gold Kintsugi gemstone sphere.
 *
 * Designed for hero onboarding surfaces, typographic story spheres, and theme palette gems:
 * - Multi-stop 3D spherical radial shading whose key-light focal point responds to [LocalSpatialLight]
 *   when [interactiveTilt] is enabled.
 * - Organic curved champagne-gold Kintsugi fracture veins with subtle metallic depth and specular glint.
 * - Crisp convex optical-glass dome reflection and directional Fresnel rim.
 * - Optional tilted brushed-gold elliptical orbital ring passing cleanly behind and in front of the sphere,
 *   frozen deterministically with zero animation ticks under `ecoMode` or `reducedMotion`.
 */
@Composable
fun KintsugiOrb(
    modifier: Modifier = Modifier,
    primaryColor: Color = Color(0xFF149094),
    deepColor: Color = Color(0xFF0A3D42),
    goldColor: Color = Color(0xFFD8BF92),
    showOrbitalRing: Boolean = true,
    showVeins: Boolean = true,
    interactiveTilt: Boolean = true,
    fillCanvas: Boolean = false,
    centerContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val eco = AetherTheme.ecoMode
    val reducedMotion = AetherTheme.motion.reducedMotion
    val light = if (interactiveTilt) LocalSpatialLight.current else SpatialLightState.StudioDefault
    val animateOrbit = shouldAnimateKintsugiOrbit(showOrbitalRing, eco, reducedMotion)

    val orbitAngle = if (animateOrbit) {
        val transition = rememberInfiniteTransition(label = "kintsugiOrbit")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = FULL_ROTATION_DEGREES,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = ORBIT_DURATION_MILLIS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "kintsugiOrbitAngle",
        )
        angle
    } else {
        STATIC_ORBIT_ANGLE_DEGREES
    }

    val paths = remember { KintsugiPathScratch() }

    Box(
        modifier = modifier.defaultMinSize(
            minWidth = DEFAULT_ORB_SIZE_DP.dp,
            minHeight = DEFAULT_ORB_SIZE_DP.dp,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val minDim = min(size.width, size.height)
            if (minDim <= 0f) return@Canvas
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val radius = minDim * when {
                showOrbitalRing -> RINGED_RADIUS_RATIO
                fillCanvas -> AVATAR_FILL_RADIUS_RATIO
                else -> FULL_RADIUS_RATIO
            }

            if (showOrbitalRing) {
                drawKintsugiOrbitalHalf(
                    center = center,
                    radius = radius,
                    goldColor = goldColor,
                    orbitAngleDegrees = orbitAngle,
                    isFrontHalf = false,
                    eco = eco,
                )
            }

            if (!eco && !fillCanvas) {
                drawKintsugiCaustic(center, radius, primaryColor, light)
            }

            drawKintsugiSphereBody(center, radius, primaryColor, deepColor, goldColor, light, eco)

            if (showVeins) {
                paths.sphereClip.reset()
                paths.sphereClip.addOval(Rect(center = center, radius = radius))
                clipPath(paths.sphereClip) {
                    drawKintsugiVeins(paths, center, radius, deepColor, goldColor, light, eco)
                    drawKintsugiOpticalDome(center, radius, primaryColor, goldColor, light, eco)
                }
            } else {
                drawKintsugiOpticalDome(center, radius, primaryColor, goldColor, light, eco)
            }

            if (showOrbitalRing) {
                drawKintsugiOrbitalHalf(
                    center = center,
                    radius = radius,
                    goldColor = goldColor,
                    orbitAngleDegrees = orbitAngle,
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

internal fun shouldAnimateKintsugiOrbit(
    showOrbitalRing: Boolean,
    eco: Boolean,
    reducedMotion: Boolean,
): Boolean = showOrbitalRing && !eco && !reducedMotion

private class KintsugiPathScratch {
    val sphereClip = Path()
    val primaryVein = Path()
    val branchVein = Path()
    val microVein = Path()
}

private fun DrawScope.drawKintsugiCaustic(
    center: Offset,
    radius: Float,
    primaryColor: Color,
    light: SpatialLightState,
) {
    val (dx, dy) = SpatialLightMath.causticOffset(light, maxShiftPx = radius * 0.24f)
    val causticCenter = Offset(center.x + dx, center.y + dy + radius * 0.14f)
    val causticRadius = (radius * 1.18f).coerceAtLeast(1f)
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to primaryColor.copy(alpha = 0.28f),
            0.52f to primaryColor.copy(alpha = 0.10f),
            1.0f to Color.Transparent,
            center = causticCenter,
            radius = causticRadius,
        ),
        radius = causticRadius,
        center = causticCenter,
    )
}

private fun DrawScope.drawKintsugiSphereBody(
    center: Offset,
    radius: Float,
    primaryColor: Color,
    deepColor: Color,
    goldColor: Color,
    light: SpatialLightState,
    eco: Boolean,
) {
    val tx = SpatialLightMath.clampTilt(light.tiltX)
    val ty = SpatialLightMath.clampTilt(light.tiltY)
    val lightSpot = Offset(center.x + tx * radius * 0.42f, center.y + ty * radius * 0.42f)
    val shadeRadius = (radius * 1.52f).coerceAtLeast(1f)
    val litHighlight = lerp(primaryColor, WarmIvory, 0.46f)
    val midTone = lerp(primaryColor, deepColor, 0.56f)
    val obsidianRim = lerp(deepColor, ObsidianShadow, 0.65f)

    drawCircle(
        brush = Brush.radialGradient(
            0.00f to litHighlight,
            0.26f to primaryColor,
            0.62f to midTone,
            0.88f to deepColor,
            1.00f to obsidianRim,
            center = lightSpot,
            radius = shadeRadius,
        ),
        radius = radius,
        center = center,
    )

    if (!eco) {
        val bounceSpot = Offset(center.x - tx * radius * 0.55f, center.y - ty * radius * 0.55f)
        val bounceRadius = (radius * 0.85f).coerceAtLeast(1f)
        val bounceColor = lerp(primaryColor, goldColor, 0.28f)
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to bounceColor.copy(alpha = 0.26f),
                0.55f to bounceColor.copy(alpha = 0.08f),
                1.0f to Color.Transparent,
                center = bounceSpot,
                radius = bounceRadius,
            ),
            radius = radius,
            center = center,
        )
    }
}

private fun DrawScope.drawKintsugiVeins(
    paths: KintsugiPathScratch,
    center: Offset,
    radius: Float,
    deepColor: Color,
    goldColor: Color,
    light: SpatialLightState,
    eco: Boolean,
) {
    val tx = SpatialLightMath.clampTilt(light.tiltX)
    val ty = SpatialLightMath.clampTilt(light.tiltY)
    val px = tx * radius * 0.04f
    val py = ty * radius * 0.04f
    val originX = center.x + px
    val originY = center.y + py

    paths.primaryVein.reset()
    paths.primaryVein.moveTo(originX - radius * 0.76f, originY - radius * 0.38f)
    paths.primaryVein.cubicTo(
        originX - radius * 0.36f,
        originY - radius * 0.18f,
        originX - radius * 0.18f,
        originY + radius * 0.10f,
        originX + radius * 0.04f,
        originY + radius * 0.06f,
    )
    paths.primaryVein.cubicTo(
        originX + radius * 0.26f,
        originY + radius * 0.02f,
        originX + radius * 0.44f,
        originY + radius * 0.34f,
        originX + radius * 0.80f,
        originY + radius * 0.44f,
    )

    paths.branchVein.reset()
    paths.branchVein.moveTo(originX + radius * 0.04f, originY + radius * 0.06f)
    paths.branchVein.cubicTo(
        originX + radius * 0.20f,
        originY - radius * 0.14f,
        originX + radius * 0.42f,
        originY - radius * 0.26f,
        originX + radius * 0.70f,
        originY - radius * 0.54f,
    )

    paths.microVein.reset()
    paths.microVein.moveTo(originX - radius * 0.16f, originY + radius * 0.02f)
    paths.microVein.cubicTo(
        originX - radius * 0.30f,
        originY + radius * 0.26f,
        originX - radius * 0.42f,
        originY + radius * 0.52f,
        originX - radius * 0.56f,
        originY + radius * 0.80f,
    )

    val primaryWidth = (radius * 0.032f).coerceIn(1.1.dp.toPx(), 3.2.dp.toPx())
    val goldGlint = lerp(goldColor, WarmIvory, 0.58f)
    val burnishedGold = lerp(goldColor, BurnishedBronze, 0.42f)
    val goldBrush = Brush.linearGradient(
        0.0f to goldColor.copy(alpha = 0.72f),
        0.44f to goldGlint,
        1.0f to burnishedGold.copy(alpha = 0.88f),
        start = Offset(center.x - radius, center.y - radius),
        end = Offset(center.x + radius, center.y + radius),
    )

    drawVeinPasses(paths.primaryVein, primaryWidth, deepColor, goldBrush, eco)
    drawVeinPasses(paths.branchVein, primaryWidth * 0.68f, deepColor, goldBrush, eco)
    drawVeinPasses(paths.microVein, primaryWidth * 0.46f, deepColor, goldBrush, eco)

    // Subtle lacquer gold pool at the primary fracture junction.
    val joinPoint = Offset(originX + radius * 0.04f, originY + radius * 0.06f)
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to goldGlint.copy(alpha = 0.90f),
            0.55f to goldColor.copy(alpha = 0.55f),
            1.0f to Color.Transparent,
            center = joinPoint,
            radius = (primaryWidth * 1.9f).coerceAtLeast(1f),
        ),
        radius = primaryWidth * 1.9f,
        center = joinPoint,
    )
}

private fun DrawScope.drawVeinPasses(
    path: Path,
    width: Float,
    shadowColor: Color,
    goldBrush: Brush,
    eco: Boolean,
) {
    drawPath(
        path = path,
        color = shadowColor.copy(alpha = 0.52f),
        style = Stroke(width = width * 1.55f, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    drawPath(
        path = path,
        brush = goldBrush,
        style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    if (!eco) {
        drawPath(
            path = path,
            color = WarmIvory.copy(alpha = 0.52f),
            style = Stroke(width = (width * 0.34f).coerceAtLeast(0.6f), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

private fun DrawScope.drawKintsugiOpticalDome(
    center: Offset,
    radius: Float,
    primaryColor: Color,
    goldColor: Color,
    light: SpatialLightState,
    eco: Boolean,
) {
    val tx = SpatialLightMath.clampTilt(light.tiltX)
    val ty = SpatialLightMath.clampTilt(light.tiltY)
    val domeCenter = Offset(center.x + tx * radius * 0.44f, center.y + ty * radius * 0.48f)
    val angle = SpatialLightMath.specularAngleDegrees(light) + DOME_ROTATION_OFFSET_DEGREES

    if (!eco) {
        rotate(degrees = angle, pivot = domeCenter) {
            val ovalW = radius * 0.86f
            val ovalH = radius * 0.44f
            drawOval(
                brush = Brush.radialGradient(
                    0.0f to WarmIvory.copy(alpha = 0.44f),
                    0.48f to WarmIvory.copy(alpha = 0.12f),
                    1.0f to Color.Transparent,
                    center = domeCenter,
                    radius = (ovalW * 0.55f).coerceAtLeast(1f),
                ),
                topLeft = Offset(domeCenter.x - ovalW * 0.5f, domeCenter.y - ovalH * 0.5f),
                size = Size(ovalW, ovalH),
            )
        }
    }

    val (rimStart, rimEnd) = directionalGradientPoints(light, size)
    val rimWidth = (radius * 0.042f).coerceIn(1.2.dp.toPx(), 2.4.dp.toPx())
    drawCircle(
        brush = Brush.linearGradient(
            0.0f to lerp(goldColor, WarmIvory, 0.52f).copy(alpha = if (eco) 0.42f else 0.72f),
            0.46f to Color.Transparent,
            0.82f to primaryColor.copy(alpha = if (eco) 0.14f else 0.34f),
            1.0f to goldColor.copy(alpha = if (eco) 0.18f else 0.36f),
            start = rimStart,
            end = rimEnd,
        ),
        radius = (radius - rimWidth * 0.5f).coerceAtLeast(1f),
        center = center,
        style = Stroke(width = rimWidth),
    )
}

private fun DrawScope.drawKintsugiOrbitalHalf(
    center: Offset,
    radius: Float,
    goldColor: Color,
    orbitAngleDegrees: Float,
    isFrontHalf: Boolean,
    eco: Boolean,
) {
    val rx = radius * ORBIT_RX_RATIO
    val ry = radius * ORBIT_RY_RATIO
    val topLeft = Offset(center.x - rx, center.y - ry)
    val arcSize = Size(rx * 2f, ry * 2f)
    val strokeWidth = (radius * 0.028f).coerceIn(1.0.dp.toPx(), 2.1.dp.toPx())
    val champagneHighlight = lerp(goldColor, WarmIvory, 0.55f)

    val ringBrush = if (isFrontHalf) {
        Brush.linearGradient(
            0.0f to goldColor.copy(alpha = 0.55f),
            0.45f to champagneHighlight.copy(alpha = 0.90f),
            1.0f to goldColor.copy(alpha = 0.45f),
            start = Offset(center.x - rx, center.y),
            end = Offset(center.x + rx, center.y),
        )
    } else {
        Brush.linearGradient(
            0.0f to goldColor.copy(alpha = 0.32f),
            0.5f to goldColor.copy(alpha = 0.16f),
            1.0f to goldColor.copy(alpha = 0.32f),
            start = Offset(center.x - rx, center.y),
            end = Offset(center.x + rx, center.y),
        )
    }

    rotate(degrees = ORBIT_TILT_DEGREES, pivot = center) {
        drawArc(
            brush = ringBrush,
            startAngle = if (isFrontHalf) 0f else 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
        )

        val rad = orbitAngleDegrees * (PI / HALF_CIRCLE_DEGREES)
        val sinA = sin(rad).toFloat()
        val beadOnFront = sinA >= 0f
        if (beadOnFront == isFrontHalf) {
            val beadCenter = Offset(
                x = center.x + rx * cos(rad).toFloat(),
                y = center.y + ry * sinA,
            )
            val beadRadius = (radius * 0.044f).coerceIn(1.8.dp.toPx(), 4.0.dp.toPx())
            val alphaScale = if (isFrontHalf) 1f else 0.35f
            if (!eco) {
                val glowRadius = (beadRadius * 2.6f).coerceAtLeast(1f)
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to champagneHighlight.copy(alpha = 0.55f * alphaScale),
                        1.0f to Color.Transparent,
                        center = beadCenter,
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                    center = beadCenter,
                )
            }
            drawCircle(
                color = champagneHighlight.copy(alpha = 0.94f * alphaScale),
                radius = beadRadius,
                center = beadCenter,
            )
        }
    }
}

private val WarmIvory = Color(0xFFFFF8EB)
private val ObsidianShadow = Color(0xFF041418)
private val BurnishedBronze = Color(0xFF8C6D3F)

private const val DEFAULT_ORB_SIZE_DP = 48f
private const val RINGED_RADIUS_RATIO = 0.37f
private const val FULL_RADIUS_RATIO = 0.46f
private const val AVATAR_FILL_RADIUS_RATIO = 0.4968f
private const val ORBIT_RX_RATIO = 1.28f
private const val ORBIT_RY_RATIO = 0.40f
private const val ORBIT_TILT_DEGREES = -22f
private const val DOME_ROTATION_OFFSET_DEGREES = 90f
private const val STATIC_ORBIT_ANGLE_DEGREES = 32f
private const val FULL_ROTATION_DEGREES = 360f
private const val HALF_CIRCLE_DEGREES = 180.0
private const val ORBIT_DURATION_MILLIS = 22_000
