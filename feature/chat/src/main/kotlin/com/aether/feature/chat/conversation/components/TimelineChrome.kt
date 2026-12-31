package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherBadge
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.PinnedUi
import com.aether.feature.chat.model.MessageKind
import kotlinx.collections.immutable.ImmutableList

/** Pure pinned-banner cycling (Phase 109): newest pin first, each tap jumps then advances, wrapping around. */
object PinnedCycler {
    fun current(index: Int, size: Int): Int = if (size == 0) 0 else index.mod(size)

    fun next(index: Int, size: Int): Int = if (size == 0) 0 else (current(index, size) + 1) % size
}

/**
 * What was pinned, on a capsule under the header. A tap jumps to the shown message and turns to the next one; the
 * beads at the side say how many there are.
 */
@Composable
fun PinnedBanner(
    pinned: ImmutableList<PinnedUi>,
    onJump: (String) -> Unit,
    onUnpin: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (pinned.isEmpty()) return
    var index by remember { mutableIntStateOf(0) }
    val shown = PinnedCycler.current(index, pinned.size)
    val pin = pinned[shown]
    val colors = AetherTheme.colors
    AetherTray(
        onClick = {
            onJump(pin.messageId)
            index = PinnedCycler.next(shown, pinned.size)
        },
        shape = MatterShape.Tray,
        matter = AetherTheme.matter.raised,
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp).testTag("pinned-banner"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PinBeads(pinned.size, shown)
            AnimatedContent(
                pin,
                transitionSpec = { slideInVertically { it } + fadeIn() togetherWith slideOutVertically { -it } + fadeOut() },
                label = "pin",
                modifier = Modifier.weight(1f),
            ) { p ->
                Column {
                    Text(
                        stringResource(R.string.chat_pinned_label, PinnedCycler.current(pinned.indexOf(p), pinned.size) + 1, pinned.size),
                        style = AetherTheme.typography.labelSmall,
                        color = colors.inkSecondary,
                        maxLines = 1,
                    )
                    Text(
                        p.snippet.ifEmpty { stringResource(kindLabel(p.kind)) },
                        style = AetherTheme.typography.bodySmall,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("pinned-snippet"),
                    )
                }
            }
            AetherPebble({ onUnpin(pin.messageId) }, contentDescription = stringResource(R.string.chat_pinned_unpin), size = 38.dp) {
                Icon(AetherIcon.Close.image, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** One bead per pin, the current one in your own matter. */
@Composable
private fun PinBeads(count: Int, shown: Int) {
    if (count == 1) {
        Icon(AetherIcon.Pin.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(18.dp))
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        repeat(count.coerceAtMost(MAX_BEADS)) { i ->
            val current = i == shown.coerceAtMost(MAX_BEADS - 1)
            val matter = if (current) AetherTheme.matter.mine else AetherTheme.matter.well
            Spacer(Modifier.size(if (current) 10.dp else 7.dp).matter(matter, MatterShape.Bead))
        }
    }
}

internal fun kindLabel(kind: MessageKind): Int = when (kind) {
    MessageKind.IMAGE -> R.string.chat_photo
    MessageKind.VIDEO -> R.string.chat_video
    MessageKind.GIF -> R.string.chat_gif
    MessageKind.VOICE_NOTE -> R.string.chat_voice_message
    MessageKind.VIDEO_CIRCLE -> R.string.chat_video_message
    MessageKind.DOCUMENT -> R.string.chat_document
    MessageKind.ALBUM -> R.string.chat_album
    MessageKind.STICKER -> R.string.chat_sticker
    MessageKind.LOCATION -> R.string.chat_location
    MessageKind.CONTACT -> R.string.chat_contact
    MessageKind.EVENT -> R.string.chat_event
    MessageKind.POLL -> R.string.chat_poll
    MessageKind.CHECKLIST -> R.string.chat_checklist
    else -> R.string.chat_unsupported
}

/** A short word that floats over the messages: the day while scrolling, "offline", "copied". */
@Composable
fun DayChip(label: String, modifier: Modifier = Modifier) {
    AetherTray(modifier = modifier.padding(vertical = 2.dp), shape = MatterShape.Capsule, matter = AetherTheme.matter.raised) {
        Text(
            text = label,
            style = AetherTheme.typography.labelSmall,
            color = AetherTheme.colors.ink,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
        )
    }
}

@Composable
fun DayDividerRow(label: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(top = 18.dp, bottom = 6.dp).testTag("day-divider"), contentAlignment = Alignment.Center) {
        Text(label, style = AetherTheme.typography.labelSmall, color = AetherTheme.colors.inkSecondary)
    }
}

@Composable
fun UnreadDividerRow(count: Int, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("unread-divider"), contentAlignment = Alignment.Center) {
        AetherTray(shape = MatterShape.Capsule, matter = AetherTheme.matter.mine) {
            Text(
                text = pluralStringResource(R.plurals.chat_unread_divider, count, count),
                style = AetherTheme.typography.labelSmall,
                color = AetherTheme.colors.onOutgoingBubble,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 7.dp),
            )
        }
    }
}

/** A bubble that has come up from the newest message; touching it goes back down there. */
@Composable
fun JumpToBottomFab(visible: Boolean, unread: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = AetherTheme.motion
    val label = if (unread > 0) {
        pluralStringResource(R.plurals.chat_jump_unread, unread, unread)
    } else {
        stringResource(R.string.chat_jump_to_bottom)
    }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(motion.orbBloom()) { it } + scaleIn(motion.orbBloom()) + fadeIn(motion.fade()),
        exit = scaleOut(motion.swipeSnap()) + fadeOut(motion.fade()),
    ) {
        Box {
            AetherPebble(
                onClick = onClick,
                contentDescription = label,
                size = 54.dp,
                style = PebbleStyle.Film,
                modifier = Modifier.padding(top = 8.dp, end = 4.dp).testTag("jump-fab"),
            ) {
                Icon(AetherIcon.Down.image, contentDescription = null, modifier = Modifier.size(24.dp))
            }
            if (unread > 0) AetherBadge(unread, Modifier.align(Alignment.TopEnd).testTag("jump-fab-badge"))
        }
    }
}

private const val MAX_BEADS = 4
