package com.aether.core.designsystem.navigation

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightMath
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** Top-level destinations of the home hub. */
enum class AetherNavDestination(val icon: AetherIcon, @StringRes val labelRes: Int) {
    Chats(AetherIcon.Chats, R.string.aether_nav_chats),
    Stories(AetherIcon.Stories, R.string.aether_nav_stories),
    Calls(AetherIcon.Calls, R.string.aether_nav_calls),
    Communities(AetherIcon.Communities, R.string.aether_nav_communities),
}

@Immutable
data class AetherNavItem(val destination: AetherNavDestination, val unreadCount: Int = 0)

/** Default item set in canonical order. */
val DefaultAetherNavItems: ImmutableList<AetherNavItem> = persistentListOf(
    AetherNavItem(AetherNavDestination.Chats),
    AetherNavItem(AetherNavDestination.Stories),
    AetherNavItem(AetherNavDestination.Calls),
    AetherNavItem(AetherNavDestination.Communities),
)

private val ItemWidth = 76.dp
private val PillHeight = 64.dp
private val PillPadding = 6.dp

private val NavTabTactileSpec = TactilePressSpec(
    pressedScale = 0.945f,
    maxTiltDegrees = 4.2f,
    rippleMaxRadiusDp = 64f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/**
 * Levitating smoked optical-crystal navigation capsule with subtle under-pill caustic floor glow,
 * a spring-sliding sculpted 3D turquoise-crystal active indicator, glossy 3D turquoise gem unread badges,
 * and slide-away visibility (drive [visible] from [NavPillAutoHideState]).
 */
@Composable
fun AetherBottomNavPill(
    items: ImmutableList<AetherNavItem>,
    selected: AetherNavDestination,
    onSelect: (AetherNavDestination) -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
) {
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrast = LocalAetherHighContrast.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(motion.swipeSnap()) { it * 2 } + fadeIn(motion.fade()),
        exit = slideOutVertically(motion.swipeSnap()) { it * 2 } + fadeOut(motion.fade()),
    ) {
        Box(
            modifier = Modifier
                .padding(bottom = 12.dp)
                .drawBehind {
                    if (!eco) {
                        val (dx, dy) = SpatialLightMath.causticOffset(light, maxShiftPx = 4.dp.toPx())
                        val glowAlpha = if (colors.isDark) FLOOR_CAUSTIC_DARK else FLOOR_CAUSTIC_LIGHT
                        val glowCenter = Offset(size.width / 2f + dx, size.height * 0.94f + dy)
                        val glowRadius = (size.width * 0.56f).coerceAtLeast(1f)
                        drawOval(
                            brush = Brush.radialGradient(
                                0.0f to colors.causticGlow.copy(alpha = glowAlpha),
                                0.58f to colors.causticGlow.copy(alpha = glowAlpha * 0.30f),
                                1.0f to Color.Transparent,
                                center = glowCenter,
                                radius = glowRadius,
                            ),
                            topLeft = Offset(size.width * 0.06f + dx, size.height * 0.58f + dy),
                            size = Size(size.width * 0.88f, size.height * 0.62f),
                        )
                    }
                },
        ) {
            AetherGlassSurface(
                modifier = Modifier.height(PillHeight),
                shape = CircleShape,
                spec = GlassSpec(blurRadius = 28.dp, highlightAlpha = 0.26f, hairlineWidth = 0.85.dp),
                shadowElevation = 14.dp,
                border = colors.hairline,
            ) {
                val selectedIndex = items.indexOfFirst { it.destination == selected }.coerceAtLeast(0)
                val indicatorOffset by animateDpAsState(
                    targetValue = ItemWidth * selectedIndex,
                    animationSpec = motion.swipeSnap(),
                    label = "navIndicator",
                )
                val indicatorRim = if (highContrast) {
                    colors.ink
                } else {
                    colors.specularHighlight.copy(alpha = INDICATOR_RIM_ALPHA)
                }
                Box(Modifier.padding(PillPadding)) {
                    Box(
                        Modifier
                            .offset { IntOffset(indicatorOffset.roundToPx(), 0) }
                            .width(ItemWidth)
                            .fillMaxHeight()
                            .opticalCrystalSurface(
                                shape = CircleShape,
                                startColor = colors.outgoingBubbleStart,
                                endColor = colors.outgoingBubbleEnd,
                                specularColor = colors.specularHighlight,
                                causticColor = colors.causticGlow,
                                light = light,
                                eco = eco,
                                highContrastBorder = indicatorRim,
                                elevationGlowAlpha = INDICATOR_CAUSTIC_ALPHA,
                            ),
                    )
                    Row(Modifier.selectableGroup()) {
                        items.forEach { item ->
                            NavPillItem(item, item.destination == selected) { onSelect(item.destination) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavPillItem(item: AetherNavItem, selected: Boolean, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    val haptics = AetherTheme.haptics
    val label = stringResource(item.destination.labelRes)
    val badgeDescription = if (item.unreadCount > 0) {
        pluralStringResource(R.plurals.aether_unread_badge_description, item.unreadCount, item.unreadCount)
    } else {
        null
    }
    val itemTint = if (selected) colors.onOutgoingBubble else colors.inkSecondary
    Column(
        modifier = Modifier
            .width(ItemWidth)
            .fillMaxHeight()
            .aetherTactilePress(
                enabled = true,
                spec = NavTabTactileSpec,
                causticColor = if (selected) colors.causticGlow else colors.specularHighlight,
            )
            .clip(CircleShape)
            .selectable(
                selected = selected,
                onClick = {
                    if (!selected) haptics.onCeramicTap()
                    onClick()
                },
                role = Role.Tab,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            )
            .semantics { contentDescription = listOfNotNull(label, badgeDescription).joinToString(", ") },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box {
            Icon(
                imageVector = AetherIcons.vector(item.destination.icon, AetherIconSize.Compact),
                contentDescription = null,
                tint = itemTint,
            )
            AetherBadge(
                count = item.unreadCount,
                modifier = Modifier.align(Alignment.TopEnd).offset(x = 10.dp, y = (-6).dp),
            )
        }
        // The pill has a fixed footprint; at very large font scales the labels would truncate to a few letters,
        // so they collapse to icons only while the full label stays available through the item's semantics.
        if (LocalDensity.current.fontScale <= MAX_LABEL_FONT_SCALE) {
            Text(
                text = label,
                style = AetherTheme.typography.labelSmall,
                color = itemTint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

/** Above this font scale the nav pill shows icons only (labels remain in accessibility semantics). */
const val MAX_LABEL_FONT_SCALE = 1.5f

/** Badge counters stop growing past this font scale. */
const val MAX_BADGE_FONT_SCALE = 1.3f

/** Glossy 3D turquoise gem unread counter that springs in/out and pops on every change. */
@Composable
fun AetherBadge(count: Int, modifier: Modifier = Modifier) {
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val pop = remember { Animatable(1f) }
    LaunchedEffect(count) {
        if (count > 0 && !motion.reducedMotion) {
            pop.snapTo(BADGE_POP_SCALE)
            pop.animateTo(1f, motion.bubblePop())
        }
    }
    AnimatedVisibility(
        visible = count > 0,
        modifier = modifier,
        enter = scaleIn(motion.bubblePop()) + fadeIn(motion.fade()),
        exit = scaleOut(motion.bubblePop()) + fadeOut(motion.fade()),
    ) {
        val overflow = stringResource(R.string.aether_badge_overflow)
        Box(
            modifier = Modifier
                .scale(pop.value)
                .sizeIn(minWidth = 18.dp, minHeight = 18.dp)
                .gemBadgeSurface(
                    accent = colors.accent,
                    caustic = colors.causticGlow,
                    specular = colors.specularHighlight,
                    deepTint = colors.canvas,
                    eco = eco,
                )
                .padding(horizontal = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = count,
                transitionSpec = {
                    val direction = if (targetState > initialState) 1 else -1
                    (slideInVertically(motion.bubblePop()) { it * direction } + fadeIn(motion.fade())) togetherWith
                        (slideOutVertically(motion.bubblePop()) { -it * direction } + fadeOut(motion.fade()))
                },
                label = "badgeCount",
            ) { value ->
                // Badges are decorative counters (the count is also announced by the owner's semantics); cap their
                // scaling so they never swallow the icon they annotate at extreme accessibility font sizes.
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(MAX_BADGE_FONT_SCALE)),
                ) {
                    Text(
                        text = if (value > MAX_BADGE) overflow else value.toString(),
                        style = AetherTheme.typography.timestamp,
                        color = colors.onAccent,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun Modifier.gemBadgeSurface(
    accent: Color,
    caustic: Color,
    specular: Color,
    deepTint: Color,
    eco: Boolean,
): Modifier = drawWithCache {
    val radius = (size.height / 2f).coerceAtLeast(1f)
    val corner = CornerRadius(radius, radius)
    val center = Offset(size.width / 2f, size.height / 2f)
    val domeFocus = Offset(size.width * 0.36f, size.height * 0.24f)
    val bodyBrush = Brush.radialGradient(
        0.0f to lerp(accent, Color.White, 0.34f),
        0.52f to accent,
        1.0f to lerp(accent, deepTint, 0.38f),
        center = domeFocus,
        radius = size.maxDimension * 0.95f,
    )
    val topGlint = if (eco) {
        null
    } else {
        Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = 0.42f),
            1.0f to Color.Transparent,
            startY = 0f,
            endY = size.height * 0.48f,
        )
    }
    val glowRadius = (size.maxDimension * 0.85f).coerceAtLeast(1f)
    val glowCenter = Offset(center.x, center.y + 1.5.dp.toPx())
    val causticBrush = if (eco) {
        null
    } else {
        Brush.radialGradient(
            0.0f to caustic.copy(alpha = 0.36f),
            1.0f to Color.Transparent,
            center = glowCenter,
            radius = glowRadius,
        )
    }
    val rimStroke = Stroke(width = 0.75.dp.toPx())
    val rimColor = specular.copy(alpha = 0.56f)

    onDrawBehind {
        if (causticBrush != null) {
            drawCircle(brush = causticBrush, radius = glowRadius, center = glowCenter)
        }
        drawRoundRect(brush = bodyBrush, cornerRadius = corner)
        if (topGlint != null) {
            drawRoundRect(
                brush = topGlint,
                topLeft = Offset(1.5.dp.toPx(), 1.dp.toPx()),
                size = Size((size.width - 3.dp.toPx()).coerceAtLeast(1f), size.height * 0.45f),
                cornerRadius = corner,
            )
        }
        drawRoundRect(color = rimColor, cornerRadius = corner, style = rimStroke)
    }
}

private const val FLOOR_CAUSTIC_DARK = 0.22f
private const val FLOOR_CAUSTIC_LIGHT = 0.12f
private const val INDICATOR_RIM_ALPHA = 0.54f
private const val INDICATOR_CAUSTIC_ALPHA = 0.22f
private const val BADGE_POP_SCALE = 1.35f
private const val MAX_BADGE = 99
