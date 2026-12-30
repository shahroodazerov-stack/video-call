package com.aether.feature.auth.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import kotlin.math.max

/** Harmonized Nishapur gemstone palette derived from the active theme for [com.aether.core.designsystem.spatial.KintsugiOrb]. */
@Immutable
internal data class KintsugiGemColors(
    val primary: Color,
    val deep: Color,
    val gold: Color,
)

internal fun resolveKintsugiGemColors(
    colors: AetherColorScheme,
    secondaryAccent: Color = colors.causticGlow,
    blendRatio: Float = 0.36f,
): KintsugiGemColors {
    val primary = lerp(colors.accent, secondaryAccent, blendRatio.coerceIn(0f, 1f))
    val deep = Color(
        red = primary.red * DEEP_RED_FACTOR,
        green = primary.green * DEEP_GREEN_FACTOR,
        blue = primary.blue * DEEP_BLUE_FACTOR,
        alpha = 1f,
    )
    return KintsugiGemColors(primary = primary, deep = deep, gold = colors.specularHighlight)
}

/**
 * Quiet atmospheric volcanic-basalt / alabaster studio backdrop with a whisper-soft radial skylight and edge vignette.
 * Static and zero-tick in every mode; collapses to a pure canvas fill in eco mode.
 */
@Composable
internal fun AuthAtelierBackground(
    modifier: Modifier = Modifier,
    spotlightYFraction: Float = 0.22f,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    Canvas(modifier.fillMaxSize()) {
        drawRect(colors.canvas)
        if (eco || size.width <= 0f || size.height <= 0f) return@Canvas
        val skylightCenter = Offset(size.width * 0.5f, size.height * spotlightYFraction)
        val skylightRadius = max(size.width, size.height) * SKYLIGHT_RADIUS_FACTOR
        val skylightTint = if (colors.isDark) {
            lerp(colors.surfaceElevated, colors.causticGlow, 0.16f).copy(alpha = DARK_SKYLIGHT_ALPHA)
        } else {
            lerp(colors.surface, colors.causticGlow, 0.10f).copy(alpha = LIGHT_SKYLIGHT_ALPHA)
        }
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to skylightTint,
                0.55f to skylightTint.copy(alpha = skylightTint.alpha * 0.32f),
                1.0f to Color.Transparent,
                center = skylightCenter,
                radius = skylightRadius.coerceAtLeast(1f),
            ),
            radius = skylightRadius,
            center = skylightCenter,
        )
        if (colors.isDark) {
            val vignetteCenter = Offset(size.width * 0.5f, size.height * 0.36f)
            val vignetteRadius = max(size.width, size.height) * 0.92f
            drawRect(
                brush = Brush.radialGradient(
                    0.0f to Color.Transparent,
                    0.62f to Color.Transparent,
                    1.0f to colors.canvas.copy(alpha = DARK_VIGNETTE_ALPHA),
                    center = vignetteCenter,
                    radius = vignetteRadius.coerceAtLeast(1f),
                ),
            )
        }
    }
}

/** Tactile 3D smoked-glass circular back orb button matching the atelier header rhythm. */
@Composable
internal fun AuthBackOrb(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    AetherOrbButton(
        onClick = onClick,
        contentDescription = contentDescription,
        modifier = modifier,
        size = 48.dp,
        style = OrbStyle.SmokedGlass,
        enabled = enabled,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = null,
            tint = LocalContentColor.current,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Clean circular 3D smoked-glass orb toggling masked passcode visibility. */
@Composable
internal fun AuthPasscodeVisibilityOrb(
    visible: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val description = stringResource(if (visible) R.string.auth_passcode_hide else R.string.auth_passcode_show)
    AetherOrbButton(
        onClick = onToggle,
        contentDescription = description,
        modifier = modifier,
        size = 40.dp,
        style = OrbStyle.SmokedGlass,
        active = visible,
        enabled = enabled,
    ) {
        Icon(
            imageVector = if (visible) EyeClosedIcon else EyeOpenIcon,
            contentDescription = null,
            tint = LocalContentColor.current,
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * Triggers [com.aether.core.designsystem.haptics.AetherHaptics.onErrorShake] and returns a crisp horizontal shake
 * offset (in dp) whenever [errorKey] transitions to a new non-null error. Respects reduced motion and eco mode.
 */
@Composable
internal fun rememberAuthErrorShakeDp(errorKey: Any?): Float {
    val haptics = AetherTheme.haptics
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val currentHaptics by rememberUpdatedState(haptics)
    val currentMotion by rememberUpdatedState(motion)
    val currentEco by rememberUpdatedState(eco)
    val offset = remember { Animatable(0f) }
    var lastError by remember { mutableStateOf(errorKey) }

    LaunchedEffect(errorKey) {
        if (errorKey != null && errorKey != lastError) {
            currentHaptics.onErrorShake()
            if (!currentMotion.reducedMotion && !currentEco) {
                offset.snapTo(0f)
                for (target in ErrorShakeSequenceDp) {
                    offset.animateTo(target, tween(durationMillis = ERROR_SHAKE_STEP_MS))
                }
                offset.animateTo(0f, currentMotion.tactilePress())
            }
        }
        lastError = errorKey
    }
    return offset.value
}

/**
 * Recessed smoked-glass / carved-ceramic input well with subtle brushed champagne-gold bevel that catches a
 * turquoise-gold specular focus glow when focused.
 */
@Composable
internal fun AuthCarvedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    fieldTag: String = "",
    textDirection: TextDirection = TextDirection.Content,
    fieldModifier: Modifier = Modifier,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    isError: Boolean = false,
    centerText: Boolean = false,
    enabled: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }

    var focused by remember { mutableStateOf(false) }
    val focusProgress by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = motion.fade(),
        label = "authFieldFocus",
    )
    val labelTargetColor = when {
        isError -> colors.error
        focused -> if (colors.isDark) colors.specularHighlight else colors.accent
        else -> colors.inkSecondary
    }
    val labelColor by animateColorAsState(
        targetValue = labelTargetColor,
        animationSpec = motion.fade(),
        label = "authFieldLabel",
    )

    val maskedStyle = centerText && visualTransformation != VisualTransformation.None
    val textStyle: TextStyle = (if (maskedStyle) AetherTheme.typography.title else AetherTheme.typography.body).copy(
        color = colors.ink,
        textDirection = textDirection,
        textAlign = if (centerText) TextAlign.Center else TextAlign.Unspecified,
        letterSpacing = if (maskedStyle) MASKED_LETTER_SPACING_EM.em else 0.em,
    )

    val wellBase = if (colors.isDark) {
        lerp(colors.surface, colors.canvas, 0.28f)
    } else {
        lerp(colors.surface, colors.canvas, 0.35f)
    }
    val wellElevated = if (colors.isDark) colors.surface else colors.surfaceElevated

    Column(modifier) {
        Text(
            text = label,
            style = AetherTheme.typography.labelSmall,
            color = labelColor,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            textStyle = textStyle,
            cursorBrush = SolidColor(if (isError) colors.error else colors.accent),
            modifier = fieldModifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
                .testTag(fieldTag)
                .semantics { contentDescription = label },
            decorationBox = { innerTextField ->
                AuthCarvedFieldWell(
                    focusProgress = focusProgress,
                    isError = isError,
                    centerText = centerText,
                    wellBase = wellBase,
                    wellElevated = wellElevated,
                    light = light,
                    eco = eco,
                    highContrastBorder = highContrastBorder,
                    trailingContent = trailingContent,
                    innerTextField = innerTextField,
                )
            },
        )
    }
}

@Composable
private fun AuthCarvedFieldWell(
    focusProgress: Float,
    isError: Boolean,
    centerText: Boolean,
    wellBase: Color,
    wellElevated: Color,
    light: SpatialLightState,
    eco: Boolean,
    highContrastBorder: Color?,
    trailingContent: (@Composable () -> Unit)?,
    innerTextField: @Composable () -> Unit,
) {
    val colors = AetherTheme.colors
    val fieldShape = CarvedFieldShape
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .fieldFocusBloom(
                focusProgress = focusProgress,
                isError = isError,
                causticColor = colors.causticGlow,
                specularColor = colors.specularHighlight,
                errorColor = colors.error,
                eco = eco,
            )
            .carvedCeramicSurface(
                shape = fieldShape,
                surfaceColor = wellBase,
                elevatedTint = wellElevated,
                bevelLightColor = colors.ceramicBevelLight,
                bevelShadowColor = colors.ceramicBevelShadow,
                light = light,
                eco = eco,
                highContrastBorder = highContrastBorder,
            )
            .fieldSpecularBorder(
                focusProgress = focusProgress,
                isError = isError,
                colors = colors,
            )
            .clip(fieldShape)
            .padding(
                start = 18.dp,
                end = if (trailingContent != null) 10.dp else 18.dp,
                top = 10.dp,
                bottom = 10.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (centerText && trailingContent != null) {
                Spacer(Modifier.size(40.dp))
            }
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = if (centerText) Alignment.Center else Alignment.CenterStart,
            ) {
                innerTextField()
            }
            trailingContent?.invoke()
        }
    }
}

private fun Modifier.fieldFocusBloom(
    focusProgress: Float,
    isError: Boolean,
    causticColor: Color,
    specularColor: Color,
    errorColor: Color,
    eco: Boolean,
): Modifier {
    if (eco || (!isError && focusProgress <= MIN_GLOW_PROGRESS)) return this
    return drawBehind {
        val glowColor = if (isError) errorColor else lerp(specularColor, causticColor, 0.58f)
        val alpha = if (isError) ERROR_BLOOM_ALPHA else focusProgress * FOCUS_BLOOM_ALPHA
        val spread = 8.dp.toPx()
        val radius = (max(size.width, size.height) * 0.62f).coerceAtLeast(1f)
        drawRoundRect(
            brush = Brush.radialGradient(
                0.0f to glowColor.copy(alpha = alpha),
                0.68f to glowColor.copy(alpha = alpha * 0.32f),
                1.0f to Color.Transparent,
                center = Offset(size.width * 0.5f, size.height * 0.5f),
                radius = radius,
            ),
            topLeft = Offset(-spread * 0.4f, -spread * 0.4f),
            size = Size(size.width + spread * 0.8f, size.height + spread * 0.8f),
            cornerRadius = CornerRadius(20.dp.toPx(), 20.dp.toPx()),
        )
    }
}

private fun Modifier.fieldSpecularBorder(
    focusProgress: Float,
    isError: Boolean,
    colors: AetherColorScheme,
): Modifier = drawWithContent {
    drawContent()
    val strokeWidth = (1.0f + focusProgress * 0.35f).dp.toPx()
    val inset = strokeWidth / 2f
    val corner = CornerRadius(16.dp.toPx() - inset, 16.dp.toPx() - inset)
    val brush = when {
        isError -> SolidColor(colors.error.copy(alpha = 0.85f))
        focusProgress > MIN_GLOW_PROGRESS -> {
            val gold = colors.specularHighlight.copy(alpha = 0.55f + focusProgress * 0.35f)
            val turq = colors.causticGlow.copy(alpha = 0.32f + focusProgress * 0.48f)
            Brush.linearGradient(
                0.0f to gold,
                0.52f to turq,
                1.0f to gold.copy(alpha = gold.alpha * 0.78f),
                start = Offset.Zero,
                end = Offset(size.width, size.height),
            )
        }
        else -> {
            val restingAlpha = if (colors.isDark) 0.42f else 0.55f
            val restingTop = if (colors.isDark) colors.specularHighlight.copy(alpha = restingAlpha) else colors.hairline
            val restingBottom = if (colors.isDark) {
                colors.specularHighlight.copy(alpha = restingAlpha * 0.52f)
            } else {
                colors.hairline.copy(alpha = 0.72f)
            }
            Brush.linearGradient(
                0.0f to restingTop,
                1.0f to restingBottom,
                start = Offset.Zero,
                end = Offset(size.width, size.height),
            )
        }
    }
    drawRoundRect(
        brush = brush,
        topLeft = Offset(inset, inset),
        size = Size((size.width - strokeWidth).coerceAtLeast(1f), (size.height - strokeWidth).coerceAtLeast(1f)),
        cornerRadius = corner,
        style = Stroke(width = strokeWidth),
    )
}

/**
 * Quiet, refined secondary text link with generous 48dp touch target and delicate tactile press feedback —
 * matches the calm negative-space secondary links in the approved onboarding and passcode designs.
 */
@Composable
internal fun AuthQuietLink(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = AetherTheme.colors.inkSecondary,
    style: TextStyle = AetherTheme.typography.label,
) {
    val resolvedColor = if (enabled) color else AetherTheme.colors.inkTertiary
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(QuietLinkShape)
            .aetherTactilePress(
                enabled = enabled,
                spec = QuietLinkTactileSpec,
                causticColor = AetherTheme.colors.specularHighlight,
            )
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = resolvedColor, style = style)
    }
}

/** Compact carved-ceramic action pill for secondary profile/media actions (choose photo, take photo, remove). */
@Composable
internal fun AuthActionPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val textColor = when {
        !enabled -> colors.inkTertiary
        destructive -> colors.error
        else -> colors.ink
    }
    val rimColor = when {
        highContrastBorder != null -> highContrastBorder
        destructive -> colors.error.copy(alpha = 0.34f)
        else -> colors.specularHighlight.copy(alpha = 0.30f)
    }
    Box(
        modifier = modifier
            .heightIn(min = 42.dp)
            .aetherTactilePress(
                enabled = enabled,
                spec = QuietLinkTactileSpec,
                causticColor = if (destructive) colors.error else colors.specularHighlight,
            )
            .carvedCeramicSurface(
                shape = CircleShape,
                surfaceColor = colors.surface,
                elevatedTint = colors.surfaceElevated,
                bevelLightColor = colors.ceramicBevelLight,
                bevelShadowColor = colors.ceramicBevelShadow,
                light = light,
                eco = eco,
                highContrastBorder = rimColor,
            )
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, style = AetherTheme.typography.label, color = textColor)
    }
}

/**
 * 3D circular convex optical-glass bezel framing avatar previews (either the sculpted [KintsugiOrb] before a photo
 * is chosen or the user's cropped avatar photo underneath a convex specular dome).
 */
@Composable
internal fun AuthConvexAvatarBezel(
    size: Dp,
    modifier: Modifier = Modifier,
    showGlassDome: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    Box(
        modifier = modifier
            .size(size)
            .convexBezelDecoration(colors = colors, light = light, eco = eco, showGlassDome = showGlassDome),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp)
                .clip(CircleShape),
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}

private fun Modifier.convexBezelDecoration(
    colors: AetherColorScheme,
    light: SpatialLightState,
    eco: Boolean,
    showGlassDome: Boolean,
): Modifier = drawWithCache {
    val outerRadius = (this.size.minDimension / 2f).coerceAtLeast(1f)
    val center = Offset(this.size.width / 2f, this.size.height / 2f)
    val rimStroke = Stroke(width = 1.35.dp.toPx())
    val innerRimStroke = Stroke(width = 1.dp.toPx())
    val rimBrush = Brush.linearGradient(
        0.0f to colors.specularHighlight.copy(alpha = if (eco) 0.45f else 0.72f),
        0.48f to colors.causticGlow.copy(alpha = if (eco) 0.16f else 0.36f),
        1.0f to colors.specularHighlight.copy(alpha = if (eco) 0.22f else 0.34f),
        start = Offset.Zero,
        end = Offset(this.size.width, this.size.height),
    )
    val haloRadius = outerRadius * 1.24f
    val haloBrush = if (eco) {
        null
    } else {
        Brush.radialGradient(
            0.0f to colors.causticGlow.copy(alpha = 0.20f),
            0.62f to colors.specularHighlight.copy(alpha = 0.08f),
            1.0f to Color.Transparent,
            center = Offset(center.x, center.y + outerRadius * 0.12f),
            radius = haloRadius,
        )
    }
    val innerRadius = (outerRadius - 4.dp.toPx()).coerceAtLeast(1f)
    val arcShiftX = light.tiltX.coerceIn(-1f, 1f) * innerRadius * 0.18f
    val arcShiftY = light.tiltY.coerceIn(-1f, 1f) * innerRadius * 0.12f
    val domeBrush = if (!eco && showGlassDome) {
        Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = 0.30f),
            0.55f to Color.White.copy(alpha = 0.06f),
            1.0f to Color.Transparent,
            startY = center.y - innerRadius * 0.90f + arcShiftY,
            endY = center.y + innerRadius * 0.05f + arcShiftY,
        )
    } else {
        null
    }
    val domeTopLeft = Offset(center.x - innerRadius * 0.66f + arcShiftX, center.y - innerRadius * 0.88f + arcShiftY)
    val domeSize = Size(innerRadius * 1.32f, innerRadius * 0.72f)

    onDrawWithContent {
        if (haloBrush != null) {
            drawCircle(brush = haloBrush, radius = haloRadius, center = Offset(center.x, center.y + outerRadius * 0.12f))
        }
        drawCircle(color = colors.surfaceElevated, radius = outerRadius, center = center)
        drawContent()
        if (domeBrush != null) {
            drawOval(brush = domeBrush, topLeft = domeTopLeft, size = domeSize)
        }
        drawCircle(
            color = colors.ceramicBevelShadow.copy(alpha = 0.45f),
            radius = innerRadius,
            center = center,
            style = innerRimStroke,
        )
        drawCircle(
            brush = rimBrush,
            radius = (outerRadius - rimStroke.width / 2f).coerceAtLeast(1f),
            center = center,
            style = rimStroke,
        )
    }
}

private fun buildStrokeIcon(name: String, paths: List<String>): ImageVector {
    val builder = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = ICON_VIEWPORT,
        viewportHeight = ICON_VIEWPORT,
    )
    paths.forEach { data ->
        builder.addPath(
            pathData = addPathNodes(data),
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = ICON_STROKE_WIDTH,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }
    return builder.build()
}

private val EyeOpenIcon: ImageVector = buildStrokeIcon(
    name = "Auth.EyeOpen",
    paths = listOf(
        "M2.5 12s3.5-6.25 9.5-6.25S21.5 12 21.5 12s-3.5 6.25-9.5 6.25S2.5 12 2.5 12z",
        "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z",
    ),
)

private val EyeClosedIcon: ImageVector = buildStrokeIcon(
    name = "Auth.EyeClosed",
    paths = listOf(
        "M2.5 12s3.5-6.25 9.5-6.25S21.5 12 21.5 12s-3.5 6.25-9.5 6.25S2.5 12 2.5 12z",
        "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z",
        "M4 4l16 16",
    ),
)

private val CarvedFieldShape = RoundedCornerShape(16.dp)
private val QuietLinkShape = RoundedCornerShape(16.dp)
private val QuietLinkTactileSpec = TactilePressSpec(
    pressedScale = 0.965f,
    maxTiltDegrees = 3.2f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)
private val ErrorShakeSequenceDp = listOf(9f, -8f, 5f, -3f)
private const val ERROR_SHAKE_STEP_MS = 48
private const val MASKED_LETTER_SPACING_EM = 0.22f
private const val MIN_GLOW_PROGRESS = 0.01f
private const val FOCUS_BLOOM_ALPHA = 0.16f
private const val ERROR_BLOOM_ALPHA = 0.18f
private const val SKYLIGHT_RADIUS_FACTOR = 0.72f
private const val DARK_SKYLIGHT_ALPHA = 0.36f
private const val LIGHT_SKYLIGHT_ALPHA = 0.18f
private const val DARK_VIGNETTE_ALPHA = 0.68f
private const val DEEP_RED_FACTOR = 0.32f
private const val DEEP_GREEN_FACTOR = 0.38f
private const val DEEP_BLUE_FACTOR = 0.42f
private const val ICON_VIEWPORT = 24f
private const val ICON_STROKE_WIDTH = 1.75f
