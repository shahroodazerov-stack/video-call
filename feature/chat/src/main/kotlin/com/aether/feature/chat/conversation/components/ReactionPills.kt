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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.model.ReactionPillUi
import kotlinx.collections.immutable.ImmutableList

/**
 * Reactions cling to the lower edge of a message as small bubbles. Your own is a solid bead, everyone else's is film;
 * more than one of a kind adds a number beside it.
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
        modifier = modifier.layout { measurable, constraints ->
            val row = measurable.measure(constraints)
            val overlap = OVERLAP.roundToPx()
            layout(row.width, row.height - overlap) { row.place(0, -overlap) }
        },
        horizontalArrangement = Arrangement.spacedBy(4.dp, if (isOutgoing) Alignment.End else Alignment.Start),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        reactions.forEach { pill -> ReactionBubble(pill, onClick = { onToggle(pill.emoji) }, onLongClick = onShowReactors) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReactionBubble(pill: ReactionPillUi, onClick: () -> Unit, onLongClick: () -> Unit) {
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val press = rememberPress()
    val scale = remember { Animatable(if (motion.reducedMotion) 1f else BLOWN_FROM) }
    LaunchedEffect(Unit) { scale.animateTo(1f, motion.orbBloom()) }
    LaunchedEffect(pill.count, pill.includesSelf) {
        if (scale.value < 1f) return@LaunchedEffect
        if (pill.includesSelf) haptics.onReactionPop()
        press.knock(Offset.Zero)
    }
    val description = stringResource(R.string.chat_reaction_pill, pill.emoji, pill.count)
    val body = if (pill.includesSelf) {
        Modifier.matter(AetherTheme.matter.mine, MatterShape.Capsule, press)
    } else {
        Modifier.soapBubble(hero = false, seed = pill.emoji.hashCode() % SEEDS * 1f, press = press)
    }
    Row(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                alpha = if (pill.pending) PENDING_ALPHA else 1f
            }
            .squish(press, give = Give.Soft, haptic = HapticEvent.ReactionPop, sound = TactileSound.Pop)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .semantics { contentDescription = description }
            .testTag("reaction-${pill.emoji}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(Modifier.size(BUBBLE_SIZE).then(body), contentAlignment = Alignment.Center) {
            Text(pill.emoji, fontSize = with(LocalDensity.current) { (BUBBLE_SIZE * EMOJI_SHARE).toSp() })
        }
        if (pill.count > 1) {
            Text(
                text = pill.count.toString(),
                style = AetherTheme.typography.labelSmall,
                color = AetherTheme.colors.ink,
                modifier = Modifier.padding(top = 10.dp, end = 5.dp),
            )
        }
    }
}

private val BUBBLE_SIZE = 32.dp
private val OVERLAP = 11.dp
private const val EMOJI_SHARE = 0.5f
private const val SEEDS = 7
private const val BLOWN_FROM = 0.2f
private const val PENDING_ALPHA = 0.6f
