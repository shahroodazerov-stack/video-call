package com.aether.core.designsystem.avatar

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.aether.core.designsystem.spatial.KintsugiOrb
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.ImmutableList

/** Story halo state around an avatar. */
enum class StoryRingState { None, Unseen, Seen, CloseFriends }

@Immutable
data class AvatarUiModel(
    /** Stable identity used for the monogram gradient (never the editable display name). */
    val id: String,
    val displayName: String,
    val imageUrl: String? = null,
    val isOnline: Boolean = false,
    val story: StoryRingState = StoryRingState.None,
)

private const val RING_ROTATION_MILLIS = 6000
private const val PULSE_MILLIS = 1600
private const val PRESENCE_FRACTION = 0.27f
private const val MONOGRAM_TEXT_FRACTION = 0.38f

private val NishapurGemPrimary = Color(0xFF0F7A7F)
private val NishapurGemDeep = Color(0xFF08353B)
private val GemBeadShadow = Color(0xFF042422)
private const val GEM_BLEND_PRIMARY = 0.30f
private const val GEM_BLEND_DEEP = 0.36f
private const val KINTSUGI_FILL_SCALE = 1.08f

/**
 * Hybrid optical-glass & Kintsugi gemstone avatar: photos render inside a 3D convex optical-glass lens,
 * monogram avatars render as sculpted 3D Kintsugi gemstone spheres with golden hairline veins, ringed by a
 * spun champagne-gold & turquoise story halo and a glossy emerald-turquoise presence gem bead.
 */
@Composable
fun AetherAvatar(
    model: AvatarUiModel,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    contentDescription: String? = model.displayName,
) {
    val colors = AetherTheme.colors
    val ringWidth = (size * 0.055f).coerceIn(2.dp, 3.2.dp)
    val ringGap = (size * 0.04f).coerceIn(1.5.dp, 3.dp)
    val inset = if (model.story == StoryRingState.None) 0.dp else ringWidth + ringGap
    Box(
        modifier = modifier
            .size(size)
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription },
    ) {
        if (model.story != StoryRingState.None) StoryRing(model.story, ringWidth)
        AvatarImage(model, Modifier.fillMaxSize().padding(inset).clip(CircleShape))
        if (model.isOnline) PresenceDot(size, colors.online, colors.canvas, colors.specularHighlight)
    }
}

/**
 * Renders either a photo inside a subtle 3D convex optical-glass lens (`imageUrl != null`) or a sculpted
 * 3D Kintsugi gemstone sphere with deterministic Nishapur-harmonized jewel tones and centered Persian initials.
 */
@Composable
fun AvatarImage(model: AvatarUiModel, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val gradient = remember(model.id) { Monogram.gradientFor(model.id) }
    val initials = remember(model.displayName) { Monogram.initials(model.displayName) }
    val primaryGem = remember(gradient) { lerp(gradient.start, NishapurGemPrimary, GEM_BLEND_PRIMARY) }
    val deepGem = remember(gradient) { lerp(gradient.end, NishapurGemDeep, GEM_BLEND_DEEP) }

    Box(
        modifier = modifier.background(Brush.linearGradient(listOf(primaryGem, deepGem))),
        contentAlignment = Alignment.Center,
    ) {
        KintsugiOrb(
            modifier = Modifier.fillMaxSize().scale(KINTSUGI_FILL_SCALE),
            primaryColor = primaryGem,
            deepColor = deepGem,
            goldColor = colors.specularHighlight,
            showOrbitalRing = false,
            showVeins = initials.isEmpty(),
            interactiveTilt = !eco,
        )
        MonogramText(initials)
        if (model.imageUrl != null) {
            AsyncImage(
                model = ImageRequest.Builder(LocalPlatformContext.current).data(model.imageUrl).crossfade(true).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .convexOpticalGlassLens(
                        rimColor = colors.specularHighlight,
                        light = light,
                        eco = eco,
                    ),
            )
        }
    }
}

/** Subtle 3D convex optical-glass lens overlay over avatar photos: top-arc specular reflection, edge vignette & hairline rim. */
private fun Modifier.convexOpticalGlassLens(
    rimColor: Color,
    light: SpatialLightState,
    eco: Boolean,
): Modifier = drawWithCache {
    val radius = (size.minDimension / 2f).coerceAtLeast(1f)
    val center = Offset(size.width / 2f, size.height / 2f)
    val vignetteBrush = Brush.radialGradient(
        0.0f to Color.Transparent,
        0.68f to Color.Transparent,
        1.0f to Color.Black.copy(alpha = 0.26f),
        center = center,
        radius = radius,
    )
    val arcShiftX = light.tiltX.coerceIn(-1f, 1f) * radius * 0.22f
    val arcShiftY = light.tiltY.coerceIn(-1f, 1f) * radius * 0.14f
    val domeBrush = if (eco) {
        null
    } else {
        Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = 0.30f),
            0.52f to Color.White.copy(alpha = 0.06f),
            1.0f to Color.Transparent,
            startY = center.y - radius * 0.92f + arcShiftY,
            endY = center.y + radius * 0.08f + arcShiftY,
        )
    }
    val rimBrush = Brush.linearGradient(
        0.0f to rimColor.copy(alpha = 0.42f),
        0.48f to Color.White.copy(alpha = 0.12f),
        1.0f to Color.Black.copy(alpha = 0.28f),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    val rimStroke = Stroke(width = 0.85.dp.toPx())
    val ovalTopLeft = Offset(center.x - radius * 0.68f + arcShiftX, center.y - radius * 0.90f + arcShiftY)
    val ovalSize = Size(radius * 1.36f, radius * 0.78f)

    onDrawWithContent {
        drawContent()
        drawCircle(brush = vignetteBrush, radius = radius, center = center)
        if (domeBrush != null) {
            drawOval(brush = domeBrush, topLeft = ovalTopLeft, size = ovalSize)
        }
        drawCircle(
            brush = rimBrush,
            radius = (radius - rimStroke.width / 2f).coerceAtLeast(1f),
            center = center,
            style = rimStroke,
        )
    }
}

/** Glyphs are sized from the actual tile (not the font scale) so collage quarters and headers stay balanced. */
@Composable
private fun BoxScope.MonogramText(initials: String) {
    BoxWithConstraints(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
        val fontSize = with(LocalDensity.current) { (minOf(maxWidth, maxHeight) * MONOGRAM_TEXT_FRACTION).toSp() }
        val baseStyle = AetherTheme.typography.title
        val etchedStyle = remember(baseStyle) {
            baseStyle.copy(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.36f),
                    offset = Offset(0f, 1.5f),
                    blurRadius = 3f,
                ),
            )
        }
        Text(
            text = initials,
            color = Color.White,
            fontSize = fontSize,
            fontWeight = FontWeight.SemiBold,
            style = etchedStyle,
            maxLines = 1,
        )
    }
}

@Composable
private fun BoxScope.StoryRing(state: StoryRingState, width: Dp) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val shouldAnimate = state == StoryRingState.Unseen && AetherTheme.motion.ambientAnimationsEnabled && !eco
    val rotation = ringRotation(animate = shouldAnimate)
    val brush = when (state) {
        StoryRingState.Unseen -> Brush.sweepGradient(
            listOf(
                colors.storyRingStart,
                colors.specularHighlight,
                colors.storyRingEnd,
                colors.causticGlow,
                colors.storyRingStart,
            ),
        )
        StoryRingState.CloseFriends -> Brush.sweepGradient(
            listOf(
                colors.closeFriends,
                lerp(colors.closeFriends, Color.White, CLOSE_FRIENDS_LUMINANCE),
                colors.closeFriends.copy(alpha = CLOSE_FRIENDS_SHEEN),
                colors.closeFriends,
            ),
        )
        else -> {
            val ceramicBronze = lerp(colors.storySeen, colors.specularHighlight, SEEN_BRONZE_TINT)
            Brush.linearGradient(listOf(ceramicBronze, colors.storySeen))
        }
    }
    val strokeWidth = if (state == StoryRingState.Seen) width * 0.65f else width
    Canvas(Modifier.matchParentSize()) {
        val stroke = strokeWidth.toPx()
        val radius = (size.minDimension - stroke) / 2f
        rotate(rotation.value) {
            drawCircle(
                brush = brush,
                radius = radius,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
    }
}

@Composable
private fun ringRotation(animate: Boolean): State<Float> {
    if (!animate) return remember { mutableFloatStateOf(0f) }
    return rememberInfiniteTransition(label = "storyRing").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(RING_ROTATION_MILLIS, easing = LinearEasing)),
        label = "storyRingRotation",
    )
}

@Composable
private fun BoxScope.PresenceDot(avatarSize: Dp, color: Color, bezel: Color, specular: Color) {
    val dot = avatarSize * PRESENCE_FRACTION
    val eco = AetherTheme.ecoMode
    val pulseEnabled = AetherTheme.motion.ambientAnimationsEnabled && !eco
    val pulse = if (pulseEnabled) {
        rememberInfiniteTransition(label = "presence").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(PULSE_MILLIS, easing = LinearEasing), RepeatMode.Restart),
            label = "presencePulse",
        )
    } else {
        remember { mutableFloatStateOf(1f) }
    }
    val gemLight = remember(color) { lerp(color, Color.White, 0.50f) }
    val gemDeep = remember(color) { lerp(color, GemBeadShadow, 0.52f) }
    Canvas(
        Modifier
            .align(Alignment.BottomEnd)
            .offset(x = dot * 0.05f, y = dot * 0.05f)
            .size(dot)
            .drawBehind {
                val p = pulse.value
                if (pulseEnabled) {
                    drawCircle(
                        color = color.copy(alpha = (1f - p) * PULSE_MAX_ALPHA),
                        radius = size.minDimension / 2f * (1f + p * PULSE_GROWTH),
                    )
                }
            },
    ) {
        val outerRadius = size.minDimension / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        // Dark recessed bezel around the gem bead.
        drawCircle(color = bezel, radius = outerRadius, center = center)
        val beadRadius = (outerRadius * 0.78f).coerceAtLeast(1f)
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to gemLight,
                0.52f to color,
                1.0f to gemDeep,
                center = Offset(center.x - beadRadius * 0.28f, center.y - beadRadius * 0.30f),
                radius = beadRadius * 1.45f,
            ),
            radius = beadRadius,
            center = center,
        )
        // Tiny optical specular glint dot on the cabochon gem.
        drawCircle(
            color = Color.White.copy(alpha = 0.74f),
            radius = (beadRadius * 0.24f).coerceAtLeast(0.6f),
            center = Offset(center.x - beadRadius * 0.30f, center.y - beadRadius * 0.32f),
        )
        drawCircle(
            color = specular.copy(alpha = 0.30f),
            radius = (outerRadius - 0.35.dp.toPx()).coerceAtLeast(1f),
            center = center,
            style = Stroke(width = 0.7.dp.toPx()),
        )
    }
}

private const val PULSE_MAX_ALPHA = 0.38f
private const val CLOSE_FRIENDS_SHEEN = 0.72f
private const val CLOSE_FRIENDS_LUMINANCE = 0.32f
private const val SEEN_BRONZE_TINT = 0.24f
private const val PULSE_GROWTH = 0.85f

/** Fractional tile rectangles for a group collage. */
@Immutable
data class CollageTile(val x: Float, val y: Float, val width: Float, val height: Float)

object GroupCollage {
    const val MAX_TILES = 4

    /** 1 → full, 2 → halves, 3 → half + two quarters, 4+ → quarters (start side first; mirrored in RTL). */
    fun tiles(count: Int): List<CollageTile> = when (count.coerceIn(0, MAX_TILES)) {
        0 -> emptyList()
        1 -> listOf(CollageTile(0f, 0f, 1f, 1f))
        2 -> listOf(CollageTile(0f, 0f, 0.5f, 1f), CollageTile(0.5f, 0f, 0.5f, 1f))
        3 -> listOf(CollageTile(0f, 0f, 0.5f, 1f), CollageTile(0.5f, 0f, 0.5f, 0.5f), CollageTile(0.5f, 0.5f, 0.5f, 0.5f))
        else -> listOf(
            CollageTile(0f, 0f, 0.5f, 0.5f),
            CollageTile(0.5f, 0f, 0.5f, 0.5f),
            CollageTile(0f, 0.5f, 0.5f, 0.5f),
            CollageTile(0.5f, 0.5f, 0.5f, 0.5f),
        )
    }
}

/** 2×2 collage of member avatars for groups without a photo, separated by canvas-colored hairlines. */
@Composable
fun AetherGroupAvatar(
    members: ImmutableList<AvatarUiModel>,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    contentDescription: String? = null,
) {
    val separator = 1.dp
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(AetherTheme.colors.canvas)
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription },
    ) {
        GroupCollage.tiles(members.size).forEachIndexed { index, tile ->
            AvatarImage(
                model = members[index],
                modifier = Modifier
                    .offset(
                        x = size * tile.x + if (tile.x > 0f) separator / 2 else 0.dp,
                        y = size * tile.y + if (tile.y > 0f) separator / 2 else 0.dp,
                    )
                    .size(
                        width = size * tile.width - if (tile.width < 1f) separator / 2 else 0.dp,
                        height = size * tile.height - if (tile.height < 1f) separator / 2 else 0.dp,
                    ),
            )
        }
    }
}
