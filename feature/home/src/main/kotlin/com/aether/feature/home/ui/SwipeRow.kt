package com.aether.feature.home.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.SwipeBubble
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.NoOpAetherHaptics
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.model.SwipeDetents
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch

/**
 * A chat that can be pulled aside. A bubble grows in the gap it leaves: towards the end edge it offers "read" and,
 * further on, "pin"; towards the start edge "mute" and then "archive". Every detent ticks once, and letting go does
 * what the bubble says. The same actions are offered to accessibility services.
 */
@Composable
internal fun SwipeableChatRow(
    row: ChatRowUi,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onAction: (ChatSwipeAction) -> Unit,
    modifier: Modifier = Modifier,
    haptics: AetherHaptics = NoOpAetherHaptics,
) {
    val density = LocalDensity.current
    val motion = AetherTheme.motion
    val detent = with(density) { DETENT.toPx() }
    val maxDetent = detent * SwipeDetents.COUNT
    val max = detent * (SwipeDetents.COUNT + OVERSHOOT)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val offset = remember { Animatable(0f) }
    var level by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val labels = ChatSwipeAction.entries.associateWith { actionLabel(row, it) }
    // Remembered so a recomposition of the list does not hand every ChatRow a fresh (unequal) action list.
    val actions = remember(labels, onAction) {
        ChatSwipeAction.entries.map { action ->
            CustomAccessibilityAction(labels.getValue(action)) {
                onAction(action)
                true
            }
        }.toImmutableList()
    }
    val dragState = rememberDraggableState { delta ->
        scope.launch {
            // Offset is kept in "towards the end edge" terms so the detents mean the same thing in RTL.
            val directed = if (rtl) -delta else delta
            val pastMaxDetent = abs(offset.value) >= maxDetent && offset.value * directed > 0f
            val applied = if (pastMaxDetent) directed * OVERSHOOT_RESISTANCE else directed
            val next = (offset.value + applied).coerceIn(-max, max)
            offset.snapTo(next)
            val reached = SwipeDetents.level(next, detent)
            if (reached != level) {
                level = reached
                haptics.onSwipeReplyThreshold()
            }
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            .testTag(HomeTestTags.swipe(row.id)),
    ) {
        val action = SwipeDetents.actionAt(level)
        if (offset.value != 0f) {
            val towardsEnd = offset.value > 0f
            val shown = action ?: if (towardsEnd) ChatSwipeAction.ToggleRead else ChatSwipeAction.ToggleMute
            SwipeBubble(
                icon = actionIcon(shown).image,
                armed = action != null,
                growth = { (abs(offset.value) / detent).coerceIn(0f, 1f) },
                label = action?.let(labels::getValue),
                labelFirst = !towardsEnd,
                seed = shown.ordinal * 1.7f,
                modifier = Modifier.align(if (towardsEnd) Alignment.CenterStart else Alignment.CenterEnd).padding(horizontal = 18.dp),
            )
        }
        ChatRow(
            row = row,
            onClick = onClick,
            onLongClick = onLongClick,
            customActions = actions,
            modifier = Modifier
                .offset { IntOffset(((if (rtl) -offset.value else offset.value)).roundToInt(), 0) }
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStopped = {
                        SwipeDetents.actionAt(level)?.let(onAction)
                        level = 0
                        offset.animateTo(0f, motion.swipeSnap())
                    },
                ),
        )
    }
}

private fun actionIcon(action: ChatSwipeAction): AetherIcon = when (action) {
    ChatSwipeAction.ToggleRead -> AetherIcon.TickRead
    ChatSwipeAction.TogglePin -> AetherIcon.Pin
    ChatSwipeAction.ToggleMute -> AetherIcon.BellOff
    ChatSwipeAction.ToggleArchive -> AetherIcon.Archive
}

@Composable
private fun actionLabel(row: ChatRowUi, action: ChatSwipeAction): String = stringResource(
    when (action) {
        ChatSwipeAction.ToggleRead -> if (row.hasUnread) R.string.home_action_mark_read else R.string.home_action_mark_unread
        ChatSwipeAction.TogglePin -> if (row.pinned) R.string.home_action_unpin else R.string.home_action_pin
        ChatSwipeAction.ToggleMute -> if (row.muted) R.string.home_action_unmute else R.string.home_action_mute
        ChatSwipeAction.ToggleArchive -> if (row.archived) R.string.home_action_unarchive else R.string.home_action_archive
    },
)

private val DETENT = 88.dp
private const val OVERSHOOT = 0.4f
private const val OVERSHOOT_RESISTANCE = 0.45f
