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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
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
 * Long-press message overlay: the chat blurs and dims, the pressed bubble lifts in place, an emoji reaction bar
 * blooms above it with staggered springs and a vertical action menu appears below. [anchorBounds] are the bubble's
 * window coordinates (`LayoutCoordinates.boundsInWindow()`); host the overlay in a full-window layer.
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
    val transition = remember { MutableTransitionState(false) }
    transition.targetState = visible
    BackHandler(enabled = visible, onBack = onDismiss)
    AnimatedVisibility(transition, modifier, enter = fadeIn(motion.fade()), exit = fadeOut(motion.fade())) {
        var origin by remember { mutableStateOf(Offset.Zero) }
        val hazeState = if (AetherTheme.ecoMode) null else LocalAetherHazeState.current
        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { origin = it.positionInWindow() }
                .then(
                    if (hazeState != null) {
                        Modifier.hazeEffect(hazeState, HazeStyle(colors.canvas, HazeTint(colors.scrim), 20.dp, 0f))
                    } else {
                        Modifier.background(colors.scrim)
                    },
                )
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        ) {
            val senderOnRight = isOutgoing != (LocalLayoutDirection.current == LayoutDirection.Rtl)
            val local = anchorBounds.translate(-origin)
            val lift = remember { Animatable(1f) }
            LaunchedEffect(Unit) {
                lift.snapTo(1f)
                lift.animateTo(LIFT_SCALE, motion.bubblePop())
            }
            Layout(
                contents = listOf(
                    { ReactionBar(reactions, selectedReaction, onReaction) },
                    {
                        Box(
                            Modifier.graphicsLayer {
                                scaleX = lift.value
                                scaleY = lift.value
                                shadowElevation = LIFT_ELEVATION.toPx()
                                transformOrigin = TransformOrigin(if (senderOnRight) 1f else 0f, 0.5f)
                            },
                        ) { bubble() }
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

private const val LIFT_SCALE = 1.04f
private val LIFT_ELEVATION = 18.dp
private val OVERLAY_MARGIN = 16.dp
private val OVERLAY_GAP = 10.dp
private const val REACTION_STAGGER_MILLIS = 28L
private const val SELECTED_REACTION_ALPHA = 0.22f

@Composable
private fun ReactionBar(reactions: ImmutableList<String>, selected: String?, onReaction: (String) -> Unit) {
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val selectedTint = AetherTheme.colors.accent.copy(alpha = SELECTED_REACTION_ALPHA)
    AetherGlassSurface(shape = CircleShape, shadowElevation = 10.dp, border = AetherTheme.colors.hairline) {
        Row(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            reactions.forEachIndexed { index, emoji ->
                val bloom = remember { Animatable(if (motion.reducedMotion) 1f else 0f) }
                LaunchedEffect(Unit) {
                    delay(index * REACTION_STAGGER_MILLIS)
                    bloom.animateTo(1f, motion.bubblePop())
                }
                val description = stringResource(R.string.aether_reaction_description, emoji)
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .graphicsLayer {
                            scaleX = bloom.value
                            scaleY = bloom.value
                            alpha = bloom.value.coerceIn(0f, 1f)
                        }
                        .background(if (emoji == selected) selectedTint else Color.Transparent, CircleShape)
                        .clickable {
                            haptics.onReactionPop()
                            onReaction(emoji)
                        }
                        .semantics {
                            contentDescription = description
                            role = Role.Button
                            this.selected = emoji == selected
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(emoji, fontSize = 26.sp)
                }
            }
        }
    }
}

@Composable
private fun ActionMenu(actions: ImmutableList<MessageAction>, onAction: (MessageAction) -> Unit) {
    val colors = AetherTheme.colors
    AetherGlassSurface(shape = RoundedCornerShape(20.dp), shadowElevation = 10.dp, border = colors.hairline) {
        Column(Modifier.width(232.dp).padding(vertical = 6.dp)) {
            actions.forEachIndexed { index, action ->
                if (index > 0) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(colors.hairline))
                val tint = if (action.destructive) colors.error else colors.ink
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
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
