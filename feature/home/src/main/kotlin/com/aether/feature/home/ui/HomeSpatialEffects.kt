package com.aether.feature.home.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.abs

/** Shared carved-ceramic chat slab corner geometry across Home, Search, Archived, and Requests. */
internal val ChatSlabShape: Shape = RoundedCornerShape(20.dp)

/** Title ink tinted with brushed champagne-gold on dark themes and deep basalt ink on light themes. */
internal fun homeTitleColor(colors: AetherColorScheme): Color = if (colors.isDark) colors.specularHighlight else colors.ink

/** Icon ink inside dark smoked-glass spherical orbs: brushed champagne-gold on dark, basalt ink on light. */
internal fun orbIconTint(colors: AetherColorScheme): Color = if (colors.isDark) colors.specularHighlight else colors.ink

/**
 * Subtle, zero-recomposition 3D scroll depth parallax for chat and search slabs.
 *
 * Reads [LazyListState.layoutInfo] strictly inside the draw/layer phase (`graphicsLayer`), gently receding
 * slabs near the top and bottom viewport edges with micro-scale and whisper-quiet 3D pitch. Automatically
 * disabled under reduced motion or eco mode for zero extra GPU cost.
 */
internal fun Modifier.scrollDepthParallax(
    itemKey: Any,
    listState: LazyListState,
    enabled: Boolean,
): Modifier {
    if (!enabled) return this
    return graphicsLayer {
        val layoutInfo = listState.layoutInfo
        val viewportHeight = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat()
        if (viewportHeight <= 0f) return@graphicsLayer
        val itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey } ?: return@graphicsLayer
        val itemCenter = itemInfo.offset + itemInfo.size * 0.5f - layoutInfo.viewportStartOffset
        val normalized = ((itemCenter / viewportHeight) * 2f - 1f).coerceIn(-1f, 1f)
        val edgeProximity = ((abs(normalized) - PARALLAX_DEAD_ZONE) / (1f - PARALLAX_DEAD_ZONE)).coerceIn(0f, 1f)
        if (edgeProximity <= 0f) return@graphicsLayer
        val eased = edgeProximity * edgeProximity
        val scale = 1f - eased * PARALLAX_MAX_SCALE_DROP
        scaleX = scale
        scaleY = scale
        alpha = 1f - eased * PARALLAX_MAX_ALPHA_DROP
        rotationX = -normalized * eased * PARALLAX_MAX_TILT_DEG
        cameraDistance = PARALLAX_CAMERA_DISTANCE * density
    }
}

/**
 * Sculpted smart-folder / search-filter pill:
 * - Active: hand-cut Nishapur turquoise [opticalCrystalSurface] with hairline champagne-gold rim and caustic glow.
 * - Inactive: whisper-quiet smoked-glass [AetherGlassSurface] capsule.
 * - Interactive: weighted 3D [aetherTactilePress] with [HapticEvent.CeramicTap].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SmartFilterPill(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    role: Role = Role.Tab,
    selectable: Boolean = role == Role.Tab,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrast = LocalAetherHighContrast.current
    val interactionSource = remember { MutableInteractionSource() }
    val contentColor = if (selected) colors.onOutgoingBubble else colors.ink
    val iconColor = if (selected) colors.onOutgoingBubble else orbIconTint(colors)

    val baseModifier = modifier
        .heightIn(min = SMART_PILL_HEIGHT)
        .aetherTactilePress(
            enabled = true,
            spec = SmartPillTactileSpec,
            causticColor = if (selected) colors.causticGlow else colors.specularHighlight,
        )
    val interactionModifier = Modifier
        .clip(CircleShape)
        .combinedClickable(
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = longClickLabel,
        )
        .semantics {
            this.role = role
            if (selectable) this.selected = selected
        }
        .testTag(tag)

    if (selected) {
        val activeRim = if (highContrast) colors.ink else colors.specularHighlight.copy(alpha = ACTIVE_PILL_RIM_ALPHA)
        Box(
            modifier = baseModifier
                .opticalCrystalSurface(
                    shape = CircleShape,
                    startColor = colors.outgoingBubbleStart,
                    endColor = colors.outgoingBubbleEnd,
                    specularColor = colors.specularHighlight,
                    causticColor = colors.causticGlow,
                    light = light,
                    eco = eco,
                    highContrastBorder = activeRim,
                    elevationGlowAlpha = ACTIVE_PILL_CAUSTIC_ALPHA,
                )
                .then(interactionModifier)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            SmartFilterPillContent(label, icon, contentColor, iconColor)
        }
    } else {
        AetherGlassSurface(
            modifier = baseModifier.then(interactionModifier),
            shape = CircleShape,
            tint = colors.surfaceGlass,
            hazeState = null,
            spec = InactivePillGlassSpec,
            border = if (colors.isDark) null else colors.hairline,
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                SmartFilterPillContent(label, icon, contentColor, iconColor)
            }
        }
    }
}

@Composable
private fun SmartFilterPillContent(
    label: String,
    icon: ImageVector?,
    contentColor: Color,
    iconColor: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(16.dp))
        }
        Text(
            text = label,
            style = AetherTheme.typography.label,
            color = contentColor,
            maxLines = 1,
        )
    }
}

private val SMART_PILL_HEIGHT = 38.dp
private const val ACTIVE_PILL_RIM_ALPHA = 0.50f
private const val ACTIVE_PILL_CAUSTIC_ALPHA = 0.24f

private val InactivePillGlassSpec = GlassSpec(
    blurRadius = 18.dp,
    noiseAlpha = 0.035f,
    highlightAlpha = 0.22f,
    hairlineWidth = 0.75.dp,
)

private val SmartPillTactileSpec = TactilePressSpec(
    pressedScale = 0.945f,
    maxTiltDegrees = 4.2f,
    rippleMaxRadiusDp = 68f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private const val PARALLAX_DEAD_ZONE = 0.62f
private const val PARALLAX_MAX_SCALE_DROP = 0.028f
private const val PARALLAX_MAX_ALPHA_DROP = 0.14f
private const val PARALLAX_MAX_TILT_DEG = 2.5f
private const val PARALLAX_CAMERA_DISTANCE = 14f
