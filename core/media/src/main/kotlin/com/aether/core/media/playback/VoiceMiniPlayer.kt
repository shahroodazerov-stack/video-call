package com.aether.core.media.playback

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.audio.PlaybackSpeedPill
import com.aether.core.designsystem.controls.AetherMeter
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.voice.IconAction
import com.aether.core.media.voice.formatVoiceDuration

/** A pillow pinned under the top bar while any voice note plays; survives navigation between chats. */
@Composable
fun VoiceMiniPlayer(controller: VoicePlaybackController, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    VoiceMiniPlayer(
        state = state,
        onPlayPause = controller::togglePlayPause,
        onNext = controller::skipNext,
        onSpeedChange = controller::setSpeed,
        onClose = controller::stop,
        modifier = modifier,
    )
}

/** Stateless mini-player. */
@Composable
fun VoiceMiniPlayer(
    state: VoicePlaybackState,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onSpeedChange: (PlaybackSpeed) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = state.isActive,
        enter = slideInVertically { -it } + fadeIn(),
        exit = slideOutVertically { -it } + fadeOut(),
        modifier = modifier,
    ) {
        val track = state.current ?: return@AnimatedVisibility
        val colors = AetherTheme.colors
        val sign = if (state.isPlaying) AetherIcon.Pause else AetherIcon.Play
        val verb = if (state.isPlaying) R.string.media_player_pause else R.string.media_player_play
        AetherTray(Modifier.fillMaxWidth().padding(horizontal = 14.dp), shape = PlayerShape, matter = AetherTheme.matter.raised) {
            Column(Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AetherPebble(
                        onClick = onPlayPause,
                        contentDescription = stringResource(verb),
                        size = 44.dp,
                        style = PebbleStyle.Mine,
                    ) { Icon(sign.image, contentDescription = null, modifier = Modifier.size(19.dp)) }
                    TrackTitle(state, track.senderLabel, Modifier.weight(1f).padding(start = 5.dp))
                    if (state.route == AudioRoute.EARPIECE) {
                        Icon(
                            AetherIcon.Speaker.image,
                            contentDescription = stringResource(R.string.media_player_earpiece),
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    PlaybackSpeedPill(speed = state.speed, color = colors.ink, onClick = { onSpeedChange(state.speed.next()) })
                    if (state.queue.hasNext) IconAction(AetherIcon.Next, stringResource(R.string.media_player_next), onNext)
                    IconAction(AetherIcon.Close, stringResource(R.string.media_player_close), onClose)
                }
                AetherMeter(state.progress, Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp).height(7.dp))
            }
        }
    }
}

@Composable
private fun TrackTitle(state: VoicePlaybackState, sender: String, modifier: Modifier) {
    val several = state.queue.tracks.size > 1
    val time = "${formatVoiceDuration(state.positionMs)} / ${formatVoiceDuration(state.durationMs)}"
    val place = if (several) " · " + stringResource(R.string.media_player_queue, state.queue.index + 1, state.queue.tracks.size) else ""
    Column(modifier) {
        Text(
            sender,
            style = AetherTheme.typography.titleSmall,
            color = AetherTheme.colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(time + place, style = AetherTheme.typography.caption, color = AetherTheme.colors.inkSecondary, maxLines = 1)
    }
}

private val PlayerShape = MatterShape(28.dp, edge = 14.dp)
