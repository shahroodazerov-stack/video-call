package com.aether.core.designsystem.sheet

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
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
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.exp
import kotlin.math.roundToInt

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
 * What a long press on a message opens. The chat dims, the message rises towards the reader, reactions come up
 * above it as bubbles and the actions below it on one slab. Dragging along the bubbles swells the one under the
 * finger and lets go of it as the reaction. [anchorBounds] are the message's window coordinates
 * (`LayoutCoordinates.boundsInWindow()`); host the overlay in a full-window layer.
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
    val haptics = AetherTheme.haptics
    val transition = remember { MutableTransitionState(false) }
    transition.targetState = visible
    BackHandler(enabled = visible, onBack = onDismiss)
    AnimatedVisibility(transition, modifier, enter = fadeIn(motion.fade()), exit = fadeOut(motion.fade())) {
        var origin by remember { mutableStateOf(Offset.Zero) }
        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { origin = it.positionInWindow() }
                .background(AetherTheme.colors.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        ) {
            val senderOnRight = isOutgoing != (LocalLayoutDirection.current == LayoutDirection.Rtl)
            val local = anchorBounds.translate(-origin)
            val lift = remember { Animatable(1f) }
            val open = remember { Animatable(if (motion.reducedMotion) 1f else 0f) }
            LaunchedEffect(Unit) {
                haptics.perform(HapticEvent.Lift)
                launch { open.animateTo(1f, motion.orbBloom()) }
                lift.animateTo(LIFT_SCALE, motion.spatialDepth())
            }
            Layout(
                contents = listOf(
                    { ReactionBubbles(reactions, selectedReaction, onReaction) },
                    {
                        Box(
                            Modifier.graphicsLayer {
                                scaleX = lift.value
                                scaleY = lift.value
                                transformOrigin = TransformOrigin(if (senderOnRight) 1f else 0f, 0.5f)
                            },
                        ) { bubble() }
                    },
                    {
                        ActionMenu(
                            actions,
                            onAction,
                            Modifier.graphicsLayer {
                                val v = open.value
                                scaleX = MENU_START + (1f - MENU_START) * v
                                scaleY = scaleX
                                alpha = v.coerceIn(0f, 1f)
                                transformOrigin = TransformOrigin(if (senderOnRight) 1f else 0f, 0f)
                            },
                        )
                    },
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
private const val MENU_START = 0.72f
private val OVERLAY_MARGIN = 16.dp
private val OVERLAY_GAP = 16.dp
private const val REACTION_STAGGER_MILLIS = 26L
private val REACTION_SIZE = 48.dp
private val REACTION_RISE = 26.dp

/** How far the bubbles around a finger swell: a bell curve one and a half bubbles wide. */
object ReactionSwell {
    private const val PEAK = 0.55f
    private const val WIDTH = 1.15f

    /** Extra scale of bubble [index] when the finger is at [finger], both counted in bubbles from the leading edge. */
    fun at(index: Int, finger: Float): Float {
        val distance = (index + 0.5f - finger) / WIDTH
        return PEAK * exp(-distance * distance)
    }

    /** The bubble a finger at [finger] would pick, or -1 when it is outside the row. */
    fun pick(finger: Float, count: Int): Int = if (finger < 0f || finger >= count) -1 else finger.toInt()
}

@Composable
private fun ReactionBubbles(reactions: ImmutableList<String>, selected: String?, onReaction: (String) -> Unit) {
    val haptics = AetherTheme.haptics
    val currentOnReaction by rememberUpdatedState(onReaction)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var finger by remember { mutableFloatStateOf(Float.NaN) }
    val scrub = Modifier.pointerInput(reactions, rtl) {
        val slot = size.width.toFloat() / reactions.size.coerceAtLeast(1)
        fun slotAt(x: Float) = (if (rtl) size.width - x else x) / slot
        var hovered = -1
        detectHorizontalDragGestures(
            onDragStart = { finger = slotAt(it.x) },
            onDragCancel = { finger = Float.NaN },
            onDragEnd = {
                val pick = ReactionSwell.pick(finger, reactions.size)
                finger = Float.NaN
                if (pick >= 0) currentOnReaction(reactions[pick])
            },
        ) { change, _ ->
            finger = slotAt(change.position.x)
            val pick = ReactionSwell.pick(finger, reactions.size)
            if (pick != hovered) {
                hovered = pick
                haptics.perform(HapticEvent.BubbleBump)
            }
        }
    }
    Row(scrub.padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        reactions.forEachIndexed { index, emoji -> ReactionBubble(index, emoji, emoji == selected, { finger }) { onReaction(emoji) } }
    }
}

@Composable
private fun ReactionBubble(index: Int, emoji: String, isSelected: Boolean, finger: () -> Float, onClick: () -> Unit) {
    val motion = AetherTheme.motion
    val bloom = remember { Animatable(if (motion.reducedMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        delay(index * REACTION_STAGGER_MILLIS)
        bloom.animateTo(1f, motion.orbBloom())
    }
    val target by remember(index) { derivedStateOf { finger().let { if (it.isNaN()) 0f else ReactionSwell.at(index, it) } } }
    val swell by animateFloatAsState(target, motion.tactilePress(), label = "reactionSwell")
    AetherPebble(
        onClick = onClick,
        contentDescription = stringResource(R.string.aether_reaction_description, emoji),
        size = REACTION_SIZE,
        style = PebbleStyle.Film,
        active = isSelected,
        haptic = HapticEvent.ReactionPop,
        seed = index * 0.8f,
        modifier = Modifier
            .graphicsLayer {
                val v = bloom.value
                val scale = v * (1f + swell)
                scaleX = scale
                scaleY = scale
                alpha = v.coerceIn(0f, 1f)
                translationY = (1f - v) * REACTION_RISE.toPx() - swell * REACTION_RISE.toPx()
            }
            .semantics { this.selected = isSelected },
    ) {
        Text(emoji, fontSize = 23.sp)
    }
}

@Composable
private fun ActionMenu(actions: ImmutableList<MessageAction>, onAction: (MessageAction) -> Unit, modifier: Modifier) {
    val colors = AetherTheme.colors
    AetherTray(modifier, matter = AetherTheme.matter.raised) {
        Column(Modifier.width(236.dp).padding(8.dp)) {
            actions.forEach { action ->
                val tint = if (action.destructive) colors.error else colors.ink
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .squish(give = Give.Firm)
                        .clip(MatterShape.Capsule)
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
