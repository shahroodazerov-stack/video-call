package com.aether.feature.stories.common

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightMath
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherFonts
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.max
import kotlinx.collections.immutable.ImmutableList

internal val StoryCinemaObsidian = Color(0xFF07090D)
internal val StoryIvory = Color(0xFFF7F4EC)
internal val StoryGlassTint = Color(0xFF141820).copy(alpha = 0.44f)
internal val StoryGlassElevatedTint = Color(0xFF141820).copy(alpha = 0.62f)
internal val StoryHubCardShape: Shape = RoundedCornerShape(22.dp)

internal val StoryPillGlassSpec = GlassSpec(
    blurRadius = 24.dp,
    noiseAlpha = 0.035f,
    highlightAlpha = 0.30f,
    highlightFalloff = 18.dp,
    fallbackMinAlpha = 0.54f,
    hairlineWidth = 0.8.dp,
)

internal val StoryToolbarGlassSpec = GlassSpec(
    blurRadius = 28.dp,
    noiseAlpha = 0.04f,
    highlightAlpha = 0.28f,
    highlightFalloff = 22.dp,
    fallbackMinAlpha = 0.62f,
    hairlineWidth = 0.85.dp,
)

internal val StorySheetGlassSpec = GlassSpec(
    blurRadius = 32.dp,
    noiseAlpha = 0.045f,
    highlightAlpha = 0.28f,
    highlightFalloff = 24.dp,
    fallbackMinAlpha = 0.94f,
    hairlineWidth = 0.85.dp,
)

private val StoryCardTactileSpec = TactilePressSpec(
    pressedScale = 0.972f,
    maxTiltDegrees = 3.8f,
    rippleMaxRadiusDp = 132f,
    hapticEvent = HapticEvent.StoryOrbSpin,
    sound = TactileSound.CeramicClick,
)

private const val LINE_HEIGHT = 1.25f
private const val MUTED_CONTENT_ALPHA = 0.68f

/** Dark smoked-glass palette for full-bleed cinema overlays regardless of the active app theme. */
@Composable
internal fun storyCinemaColors(): AetherColorScheme {
    val current = AetherTheme.colors
    return if (current.isDark) current else AetherColorSchemes.obsidianVelvet
}

/** Font family and weight of a [StoryFont] with subtle editorial drop shadow for full-bleed clarity. */
fun StoryFont.textStyle(size: Int = 30): TextStyle = when (this) {
    StoryFont.Modern -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.SemiBold)
    StoryFont.Serif -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Normal)
    StoryFont.Mono -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Medium)
    StoryFont.Bold -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Bold)
}.copy(
    fontSize = size.sp,
    lineHeight = (size * LINE_HEIGHT).sp,
    textAlign = TextAlign.Center,
    color = StoryIvory,
    shadow = Shadow(
        color = Color.Black.copy(alpha = 0.26f),
        offset = Offset(0f, 2f),
        blurRadius = 8f,
    ),
)

/** Atmospheric gradient backdrop with subtle directional studio light sheen and edge vignette (WYSIWYG). */
internal fun Modifier.storyAtmosphereCanvas(
    gradient: ImmutableList<Color>,
    light: SpatialLightState,
    eco: Boolean,
): Modifier = drawWithCache {
    val safeColors = if (gradient.size >= 2) gradient else listOf(StoryCinemaObsidian, StoryCinemaObsidian)
    val baseBrush = Brush.linearGradient(
        colors = safeColors,
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    val (focusX, focusY) = SpatialLightMath.rimHighlightOffset(light, size.width, size.height)
    val maxDim = max(size.width, size.height).coerceAtLeast(1f)
    val studioSheen = if (eco) {
        null
    } else {
        Brush.radialGradient(
            0.0f to Color.White.copy(alpha = 0.14f),
            0.48f to Color.White.copy(alpha = 0.03f),
            1.0f to Color.Transparent,
            center = Offset(focusX, focusY),
            radius = maxDim * 0.78f,
        )
    }
    val edgeVignette = Brush.radialGradient(
        0.0f to Color.Transparent,
        0.65f to Color.Transparent,
        1.0f to Color.Black.copy(alpha = 0.26f),
        center = Offset(size.width * 0.5f, size.height * 0.5f),
        radius = maxDim * 0.78f,
    )
    onDrawBehind {
        drawRect(brush = baseBrush)
        if (studioSheen != null) drawRect(brush = studioSheen)
        drawRect(brush = edgeVignette)
    }
}

/** A gradient text card, shared by the viewer and the studio preview (WYSIWYG). */
@Composable
fun StoryTextCard(text: String, style: StoryCardStyle, modifier: Modifier = Modifier) {
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    Box(
        modifier
            .fillMaxSize()
            .storyAtmosphereCanvas(style.gradient, light, eco),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, Modifier.padding(horizontal = 32.dp), style = style.font.textStyle())
    }
}

/** Brushed champagne-gold top grabber pill for smoked-crystal story sheets. */
@Composable
internal fun StorySheetGrabber(modifier: Modifier = Modifier) {
    val gold = AetherTheme.colors.specularHighlight
    val sheen = remember(gold) {
        Brush.horizontalGradient(
            0.0f to gold.copy(alpha = 0.44f),
            0.38f to gold.copy(alpha = 0.88f),
            0.52f to lerp(gold, Color.White, 0.36f),
            0.72f to gold.copy(alpha = 0.84f),
            1.0f to gold.copy(alpha = 0.44f),
        )
    }
    Box(modifier.fillMaxWidth().padding(top = 2.dp, bottom = 10.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 40.dp, height = 4.dp).clip(CircleShape).background(sheen, CircleShape))
    }
}

/**
 * Sculpted 3D ceramic story card for the Stories Hub: framed with [AetherCeramicCard], a hairline brushed
 * champagne-gold & turquoise bevel on unseen stories, weighted [aetherTactilePress] (`HapticEvent.StoryOrbSpin`),
 * and a 3D optical-glass / Kintsugi [AetherAvatar].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun StoryHubCard(
    avatar: AvatarUiModel,
    title: String,
    subtitle: String,
    hasUnseen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    muted: Boolean = false,
    showCreateBadge: Boolean = false,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val interactionSource = remember { MutableInteractionSource() }
    val contentAlpha = if (muted) MUTED_CONTENT_ALPHA else 1f

    AetherCeramicCard(
        modifier = modifier
            .fillMaxWidth()
            .aetherTactilePress(
                enabled = true,
                spec = StoryCardTactileSpec,
                causticColor = if (hasUnseen) colors.causticGlow else colors.specularHighlight,
            )
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClickLabel = title,
                onLongClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onClick = onClick,
            ),
        shape = StoryHubCardShape,
        elevated = hasUnseen,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .then(
                    if (hasUnseen) {
                        Modifier.unseenGoldBevel(
                            shape = StoryHubCardShape,
                            gold = colors.specularHighlight,
                            turquoise = colors.causticGlow,
                            light = light,
                            eco = eco,
                        )
                    } else {
                        Modifier
                    },
                ),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 78.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .alpha(contentAlpha),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start,
            ) {
                Box(contentAlignment = Alignment.BottomEnd) {
                    AetherAvatar(avatar, size = 56.dp, contentDescription = null)
                    if (showCreateBadge) {
                        CreateStoryGemBadge()
                    }
                }
                Spacer(Modifier.size(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = AetherTheme.typography.bodyEmphasis,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = AetherTheme.typography.caption,
                        color = if (hasUnseen) colors.inkSecondary else colors.inkTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (hasUnseen) {
                    Spacer(Modifier.size(10.dp))
                    UnseenStoryJewelDot()
                }
            }
        }
    }
}

/** Hairline brushed champagne-gold & Nishapur turquoise rim illuminating cards with unseen stories. */
private fun Modifier.unseenGoldBevel(
    shape: Shape,
    gold: Color,
    turquoise: Color,
    light: SpatialLightState,
    eco: Boolean,
): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val (startX, startY) = SpatialLightMath.rimHighlightOffset(light, size.width, size.height)
    val start = Offset(startX, startY)
    val end = Offset(size.width - startX, size.height - startY)
    val rimBrush = Brush.linearGradient(
        0.0f to lerp(gold, Color.White, 0.24f).copy(alpha = if (eco) 0.56f else 0.78f),
        0.48f to gold.copy(alpha = if (eco) 0.28f else 0.42f),
        1.0f to turquoise.copy(alpha = if (eco) 0.26f else 0.46f),
        start = start,
        end = end,
    )
    // Clipped inside the ceramic card: 2dp stroke yields a clean 1dp hairline chamfer.
    val stroke = Stroke(width = 2.dp.toPx())
    onDrawWithContent {
        drawContent()
        drawOutline(outline = outline, brush = rimBrush, style = stroke)
    }
}

@Composable
private fun CreateStoryGemBadge() {
    val colors = AetherTheme.colors
    val badgeBrush = remember(colors) {
        Brush.radialGradient(
            0.0f to lerp(colors.outgoingBubbleEnd, Color.White, 0.24f),
            0.65f to colors.outgoingBubbleEnd,
            1.0f to colors.outgoingBubbleStart,
        )
    }
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(colors.surface)
            .padding(2.dp)
            .clip(CircleShape)
            .background(badgeBrush),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Add,
            contentDescription = null,
            tint = colors.onOutgoingBubble,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun UnseenStoryJewelDot() {
    val colors = AetherTheme.colors
    val jewelBrush = remember(colors) {
        Brush.radialGradient(
            0.0f to lerp(colors.specularHighlight, Color.White, 0.42f),
            0.55f to colors.causticGlow,
            1.0f to colors.outgoingBubbleStart,
        )
    }
    Box(Modifier.size(9.dp).clip(CircleShape).background(jewelBrush))
}
