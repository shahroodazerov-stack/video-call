package com.aether.core.designsystem.sheet

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.delay

/** One row of the long-press action menu. */
@Immutable
data class MessageAction(val id: String, val label: String, val icon: AetherIcon, val destructive: Boolean = false)

/** Resolved positions of the overlay pieces, in container pixels. */
@Immutable
data class ActionOverlayPlacement(val reactionBar: IntOffset, val bubble: IntOffset, val menu: IntOffset)

/**
 * Pure placement for the long-press overlay: reaction bar above the bubble, menu below, all kept on screen by
 * sliding the bubble vertically (never resizing it). Horizontally the bar and menu hug the sender's side.
 */
object ActionOverlayLayout {
    fun compute(
        anchor: Rect,
        container: Size,
        barSize: Size,
        menuSize: Size,
        margin: Float,
        gap: Float,
        senderOnRight: Boolean,
    ): ActionOverlayPlacement {
        val minBubbleTop = margin + barSize.height + gap
        val maxBubbleTop = container.height - margin - menuSize.height - gap - anchor.height
        val bubbleTop = when {
            maxBubbleTop < minBubbleTop -> minBubbleTop
            else -> anchor.top.coerceIn(minBubbleTop, maxBubbleTop)
        }
        fun alignX(width: Float): Float {
            val raw = if (senderOnRight) anchor.right - width else anchor.left
            return raw.coerceIn(margin, (container.width - margin - width).coerceAtLeast(margin))
        }
        return ActionOverlayPlacement(
            reactionBar = IntOffset(alignX(barSize.width).roundToInt(), (bubbleTop - gap - barSize.height).roundToInt()),
            bubble = IntOffset(anchor.left.roundToInt(), bubbleTop.roundToInt()),
            menu = IntOffset(alignX(menuSize.width).roundToInt(), (bubbleTop + anchor.height + gap).roundToInt()),
        )
    }
}

/**
 * Long-press 3D message lift overlay: the chat recedes behind soft optical bokeh, the pressed bubble lifts with
 * 3D elevation shadow and subtle caustic depth, floating 3D smoked-glass spherical reaction orbs bloom above it
 * with staggered `orbBloom` springs, and a smoked-crystal action menu appears below. [anchorBounds] are the
 * bubble's window coordinates (`LayoutCoordinates.boundsInWindow()`); host the overlay in a full-window layer.
 */
@Composable
fun AetherMessageActionOverlay(
    visible: Boolean,
    anchorBounds: Rect,
    isOutgoing: Boolean,
    reactions: ImmutableList<String>,
    actions: ImmutableList<MessageAction>,
    onReaction: (String) -> Unit,
    onAction: (MessageAction) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    selectedReaction: String? = null,
    bubble: @Composable () -> Unit,
) {
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val haptics = AetherTheme.haptics
    val eco = AetherTheme.ecoMode
    val transition = remember { MutableTransitionState(false) }
    transition.targetState = visible
    BackHandler(enabled = visible, onBack = onDismiss)
    AnimatedVisibility(transition, modifier, enter = fadeIn(motion.fade()), exit = fadeOut(motion.fade())) {
        var origin by remember { mutableStateOf(Offset.Zero) }
        val hazeState = if (eco) null else LocalAetherHazeState.current
        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { origin = it.positionInWindow() }
                .then(
                    if (hazeState != null) {
                        Modifier.hazeEffect(hazeState, HazeStyle(colors.canvas, HazeTint(colors.scrim), BOKEH_BLUR_RADIUS, 0f))
                    } else {
                        Modifier.background(colors.scrim)
                    },
                )
                .drawBehind {
                    if (!eco) {
                        val radius = max(size.width, size.height) * 0.72f
                        drawRect(
                            brush = Brush.radialGradient(
                                0.0f to colors.causticGlow.copy(alpha = BOKEH_CENTER_GLOW_ALPHA),
                                0.55f to Color.Transparent,
                                1.0f to Color.Black.copy(alpha = BOKEH_VIGNETTE_ALPHA),
                                center = Offset(size.width / 2f, size.height * 0.45f),
                                radius = radius.coerceAtLeast(1f),
                            ),
                        )
                    }
                }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        ) {
            val senderOnRight = isOutgoing != (LocalLayoutDirection.current == LayoutDirection.Rtl)
            val local = anchorBounds.translate(-origin)
            val lift = remember { Animatable(1f) }
            LaunchedEffect(Unit) {
                haptics.onOrbLift()
                lift.snapTo(1f)
                lift.animateTo(LIFT_SCALE, motion.spatialDepth())
            }
            Layout(
                contents = listOf(
                    { ReactionBar(reactions, selectedReaction, onReaction) },
                    {
                        LiftedBubbleContainer(
                            lift = lift.value,
                            isOutgoing = isOutgoing,
                            senderOnRight = senderOnRight,
                            eco = eco,
                            bubble = bubble,
                        )
                    },
                    { ActionMenu(actions, onAction) },
                ),
            ) { (barM, bubbleM, menuM), constraints ->
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                val bar = barM.first().measure(loose)
                val menu = menuM.first().measure(loose)
                val bubblePlaceable = bubbleM.first().measure(
                    Constraints.fixed(local.width.roundToInt().coerceAtLeast(0), local.height.roundToInt().coerceAtLeast(0)),
                )
                val placement = ActionOverlayLayout.compute(
                    anchor = local,
                    container = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()),
                    barSize = Size(bar.width.toFloat(), bar.height.toFloat()),
                    menuSize = Size(menu.width.toFloat(), menu.height.toFloat()),
                    margin = OVERLAY_MARGIN.toPx(),
                    gap = OVERLAY_GAP.toPx(),
                    senderOnRight = senderOnRight,
                )
                layout(constraints.maxWidth, constraints.maxHeight) {
                    bubblePlaceable.place(placement.bubble)
                    bar.place(placement.reactionBar)
                    menu.place(placement.menu)
                }
            }
        }
    }
}

@Composable
private fun LiftedBubbleContainer(
    lift: Float,
    isOutgoing: Boolean,
    senderOnRight: Boolean,
    eco: Boolean,
    bubble: @Composable () -> Unit,
) {
    val colors = AetherTheme.colors
    val shadowGlow = if (isOutgoing) colors.causticGlow else colors.specularHighlight
    val shadowGlowAlpha = if (isOutgoing) LIFT_CAUSTIC_OUTGOING else LIFT_CAUSTIC_INCOMING
    Box(
        Modifier
            .drawBehind {
                if (!eco) {
                    val spreadX = 14.dp.toPx()
                    val spreadY = 16.dp.toPx()
                    val shadowCenter = Offset(size.width / 2f, size.height * 0.62f + 10.dp.toPx())
                    val shadowRadius = (max(size.width, size.height) * 0.68f).coerceAtLeast(1f)
                    drawOval(
                        brush = Brush.radialGradient(
                            0.0f to Color.Black.copy(alpha = LIFT_AMBIENT_SHADOW),
                            0.55f to shadowGlow.copy(alpha = shadowGlowAlpha),
                            1.0f to Color.Transparent,
                            center = shadowCenter,
                            radius = shadowRadius,
                        ),
                        topLeft = Offset(-spreadX, 6.dp.toPx()),
                        size = Size(size.width + spreadX * 2f, size.height + spreadY),
                    )
                }
            }
            .graphicsLayer {
                scaleX = lift
                scaleY = lift
                shadowElevation = LIFT_ELEVATION.toPx()
                ambientShadowColor = Color.Black
                spotShadowColor = if (isOutgoing) colors.causticGlow else Color.Black
                transformOrigin = TransformOrigin(if (senderOnRight) 1f else 0f, 0.5f)
            },
    ) {
        bubble()
    }
}

private const val LIFT_SCALE = 1.045f
private val LIFT_ELEVATION = 24.dp
private val BOKEH_BLUR_RADIUS = 26.dp
private val OVERLAY_MARGIN = 16.dp
private val OVERLAY_GAP = 12.dp
private const val REACTION_STAGGER_MILLIS = 28L
private const val BOKEH_CENTER_GLOW_ALPHA = 0.06f
private const val BOKEH_VIGNETTE_ALPHA = 0.34f
private const val LIFT_AMBIENT_SHADOW = 0.42f
private const val LIFT_CAUSTIC_OUTGOING = 0.22f
private const val LIFT_CAUSTIC_INCOMING = 0.10f
private val REACTION_ORB_RISE = 10.dp

private val ActionRowTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 2.6f,
    rippleMaxRadiusDp = 110f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

@Composable
private fun ReactionBar(reactions: ImmutableList<String>, selected: String?, onReaction: (String) -> Unit) {
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    Row(
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        reactions.forEachIndexed { index, emoji ->
            val bloom = remember { Animatable(if (motion.reducedMotion) 1f else 0f) }
            LaunchedEffect(Unit) {
                delay(index * REACTION_STAGGER_MILLIS)
                bloom.animateTo(1f, motion.orbBloom())
            }
            val isSelected = emoji == selected
            val description = stringResource(R.string.aether_reaction_description, emoji)
            AetherOrbButton(
                onClick = {
                    haptics.onReactionPop()
                    onReaction(emoji)
                },
                contentDescription = description,
                size = 44.dp,
                style = if (isSelected) OrbStyle.TurquoiseCrystal else OrbStyle.SmokedGlass,
                active = isSelected,
                haptic = HapticEvent.ReactionPop,
                modifier = Modifier
                    .graphicsLayer {
                        val v = bloom.value
                        scaleX = v
                        scaleY = v
                        alpha = v.coerceIn(0f, 1f)
                        translationY = (1f - v.coerceIn(0f, 1f)) * REACTION_ORB_RISE.toPx()
                    }
                    .semantics { this.selected = isSelected },
            ) {
                Text(emoji, fontSize = 23.sp)
            }
        }
    }
}

@Composable
private fun ActionMenu(actions: ImmutableList<MessageAction>, onAction: (MessageAction) -> Unit) {
    val colors = AetherTheme.colors
    val dividerColor = lerp(colors.hairline, colors.specularHighlight, 0.14f)
    AetherGlassSurface(
        shape = RoundedCornerShape(22.dp),
        spec = GlassSpec(blurRadius = 28.dp, highlightAlpha = 0.26f, hairlineWidth = 0.85.dp),
        shadowElevation = 14.dp,
        border = colors.hairline,
    ) {
        Column(Modifier.width(232.dp).padding(vertical = 6.dp)) {
            actions.forEachIndexed { index, action ->
                if (index > 0) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(dividerColor))
                }
                val tint = if (action.destructive) {
                    if (colors.isDark) colors.rubyDanger else colors.error
                } else {
                    colors.ink
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aetherTactilePress(
                            enabled = true,
                            spec = ActionRowTactileSpec,
                            causticColor = if (action.destructive) tint else colors.specularHighlight,
                        )
                        .clickable { onAction(action) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(action.label, style = AetherTheme.typography.bodyEmphasis, color = tint)
                    Icon(AetherIcons.vector(action.icon, AetherIconSize.Compact), contentDescription = null, tint = tint)
                }
            }
        }
    }
}
