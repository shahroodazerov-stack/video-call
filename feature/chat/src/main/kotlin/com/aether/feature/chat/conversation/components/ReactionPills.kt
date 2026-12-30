package com.aether.feature.chat.conversation.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.model.ReactionPillUi
import kotlinx.collections.immutable.ImmutableList

private val ReactionGlassSpec = GlassSpec(
    blurRadius = 18.dp,
    highlightAlpha = 0.30f,
    hairlineWidth = 0.85.dp,
    fallbackMinAlpha = 0.88f,
)

private val ReactionOrbTactileSpec = TactilePressSpec(
    pressedScale = 0.90f,
    maxTiltDegrees = 5.5f,
    rippleMaxRadiusDp = 52f,
    hapticEvent = HapticEvent.ReactionPop,
    sound = TactileSound.CrystalPop,
)

/**
 * Floating 3D smoked-glass & optical-crystal miniature reaction orbs attached to a bubble. Single-count
 * reactions form compact sculpted spheres while multi-count reactions expand into glass capsules, blooming in
 * with `orbBloom()` springs and firing [HapticEvent.ReactionPop] on tactile press.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReactionPills(
    reactions: ImmutableList<ReactionPillUi>,
    isOutgoing: Boolean,
    onToggle: (String) -> Unit,
    onShowReactors: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (reactions.isEmpty()) return
    FlowRow(
        modifier = modifier.padding(top = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, if (isOutgoing) Alignment.End else Alignment.Start),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        reactions.forEach { pill -> ReactionPill(pill, onClick = { onToggle(pill.emoji) }, onLongClick = onShowReactors) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReactionPill(pill: ReactionPillUi, onClick: () -> Unit, onLongClick: () -> Unit) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }

    val scale = remember { Animatable(if (motion.reducedMotion) 1f else POP_FROM) }
    val bloom = remember { Animatable(if (pill.includesSelf) 1f else 0f) }
    LaunchedEffect(Unit) { scale.animateTo(1f, motion.orbBloom()) }
    LaunchedEffect(pill.count) {
        if (scale.value >= 1f && !motion.reducedMotion) {
            scale.snapTo(BUMP)
            scale.animateTo(1f, motion.orbBloom())
        }
    }
    LaunchedEffect(pill.includesSelf) {
        if (pill.includesSelf && bloom.value < 1f) {
            haptics.onReactionPop()
            if (!eco && !motion.reducedMotion) {
                bloom.snapTo(0f)
                bloom.animateTo(1f, motion.orbBloom())
            } else {
                bloom.snapTo(1f)
            }
        } else if (!pill.includesSelf) {
            bloom.snapTo(0f)
        }
    }

    val description = stringResource(R.string.chat_reaction_pill, pill.emoji, pill.count)
    val interactionSource = remember { MutableInteractionSource() }
    val baseModifier = Modifier
        .graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
            alpha = if (pill.pending) PENDING_ALPHA else 1f
        }
        .drawBehind {
            val b = bloom.value
            if (!eco && !motion.reducedMotion && b in 0.01f..0.99f) {
                drawCircle(
                    color = colors.causticGlow.copy(alpha = (1f - b) * BLOOM_RING_ALPHA),
                    radius = size.maxDimension * (0.5f + b * 0.62f),
                    center = Offset(size.width / 2f, size.height / 2f),
                    style = Stroke(width = 2.dp.toPx() * (1f - b) + 0.5f),
                )
            }
        }
        .aetherTactilePress(
            enabled = true,
            spec = ReactionOrbTactileSpec,
            causticColor = if (pill.includesSelf) colors.causticGlow else colors.specularHighlight,
        )

    if (pill.includesSelf) {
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
                    highContrastBorder = highContrastBorder,
                    elevationGlowAlpha = CRYSTAL_ORB_GLOW_ALPHA,
                )
                .clip(CircleShape)
                .domeSpecularGlint(enabled = !eco, alpha = SELF_DOME_GLINT_ALPHA)
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .semantics { contentDescription = description }
                .testTag("reaction-${pill.emoji}"),
            contentAlignment = Alignment.Center,
        ) {
            ReactionPillContent(pill = pill, countColor = colors.onOutgoingBubble)
        }
    } else {
        AetherGlassSurface(
            modifier = baseModifier
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .semantics { contentDescription = description }
                .testTag("reaction-${pill.emoji}"),
            shape = CircleShape,
            hazeState = null,
            spec = ReactionGlassSpec,
            shadowElevation = 4.dp,
        ) {
            Box(
                modifier = Modifier.domeSpecularGlint(enabled = !eco, alpha = GLASS_DOME_GLINT_ALPHA),
                contentAlignment = Alignment.Center,
            ) {
                ReactionPillContent(pill = pill, countColor = colors.ink)
            }
        }
    }
}

@Composable
private fun ReactionPillContent(pill: ReactionPillUi, countColor: Color) {
    val isSingleOrb = pill.count <= 1
    Row(
        modifier = Modifier
            .defaultMinSize(minWidth = ORB_MIN_SIZE, minHeight = ORB_MIN_SIZE)
            .padding(
                horizontal = if (isSingleOrb) SINGLE_HORIZONTAL_PAD else MULTI_HORIZONTAL_PAD,
                vertical = VERTICAL_PAD,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        Text(pill.emoji, fontSize = 15.sp)
        if (pill.count > 1) {
            Text(
                text = pill.count.toString(),
                style = AetherTheme.typography.labelSmall,
                color = countColor,
            )
        }
    }
}

/** Subtle upper-dome glass catchlight crescent echoing 3D blown-crystal reaction spheres. */
private fun Modifier.domeSpecularGlint(enabled: Boolean, alpha: Float): Modifier {
    if (!enabled) return this
    return drawWithCache {
        val brush = Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = alpha),
            0.55f to Color.White.copy(alpha = alpha * 0.18f),
            1.0f to Color.Transparent,
            startY = size.height * 0.04f,
            endY = size.height * 0.52f,
        )
        val topLeft = Offset(size.width * 0.16f, size.height * 0.06f)
        val ovalSize = Size(size.width * 0.68f, size.height * 0.42f)
        onDrawWithContent {
            drawOval(brush = brush, topLeft = topLeft, size = ovalSize)
            drawContent()
        }
    }
}

private val ORB_MIN_SIZE = 30.dp
private val SINGLE_HORIZONTAL_PAD = 6.dp
private val MULTI_HORIZONTAL_PAD = 9.dp
private val VERTICAL_PAD = 3.dp
private const val POP_FROM = 0.4f
private const val BUMP = 1.18f
private const val PENDING_ALPHA = 0.6f
private const val BLOOM_RING_ALPHA = 0.85f
private const val CRYSTAL_ORB_GLOW_ALPHA = 0.24f
private const val SELF_DOME_GLINT_ALPHA = 0.26f
private const val GLASS_DOME_GLINT_ALPHA = 0.28f
