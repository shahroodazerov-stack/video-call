package com.aether.core.media.circle

import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.aether.core.designsystem.controls.AetherRing
import com.aether.core.media.R
import com.aether.core.media.playback.AetherMediaDataSource
import com.aether.core.media.voice.formatVoiceDuration
import kotlinx.coroutines.delay

/**
 * Inline round video note: autoplays muted on loop, tap plays from the start with sound, tap again pauses, and
 * dragging along the outer ring scrubs. [uri] may be an encrypted `aether-media://` stream or a local file.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoCirclePlayer(
    uri: Uri,
    durationMs: Long,
    dataSourceFactory: AetherMediaDataSource.Factory,
    modifier: Modifier = Modifier,
    size: Dp = 220.dp,
    autoplay: Boolean = true,
) {
    val context = LocalContext.current
    var mode by remember(uri) { mutableStateOf(if (autoplay) CirclePlaybackMode.MUTED_LOOP else CirclePlaybackMode.PAUSED) }
    var progress by remember(uri) { mutableFloatStateOf(0f) }
    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaSource(ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(uri)))
            prepare()
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && mode == CirclePlaybackMode.SOUND) {
                    mode = mode.onEnded()
                    player.seekTo(0)
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(player, mode) {
        player.volume = if (mode.muted) 0f else 1f
        player.repeatMode = if (mode.looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.playWhenReady = mode.playing
        while (true) {
            val d = player.duration.takeIf { it > 0 } ?: durationMs
            progress = if (d > 0) (player.currentPosition.toFloat() / d).coerceIn(0f, 1f) else 0f
            delay(PROGRESS_MS)
        }
    }
    val tap = {
        val (next, restart) = mode.onTap()
        if (restart) player.seekTo(0)
        mode = next
    }
    val label = stringResource(R.string.media_circle_player, formatVoiceDuration(durationMs))
    val unmuteHint = stringResource(R.string.media_circle_unmute)
    Box(
        modifier
            .size(size)
            .semantics {
                contentDescription = label
                onClick(label = if (mode.muted) unmuteHint else null) {
                    tap()
                    true
                }
            }
            .pointerInput(player) {
                detectTapGestures { tap() }
            }
            .pointerInput(player) {
                val edge = this.size.width.toFloat()
                var scrubbing = false
                detectDragGestures(
                    onDragStart = { scrubbing = CircleRing.isOnRing(it.x, it.y, edge) },
                    onDragEnd = { scrubbing = false },
                    onDragCancel = { scrubbing = false },
                    onDrag = { change, _ ->
                        if (!scrubbing) return@detectDragGestures
                        // The ring is a clock face: clockwise from 12 o'clock in every layout direction.
                        val f = CircleRing.fractionAt(change.position.x, change.position.y, edge)
                        val d = player.duration.takeIf { it > 0 } ?: durationMs
                        player.seekTo((f * d).toLong())
                        progress = f
                        change.consume()
                    },
                )
            },
    ) {
        AndroidView(
            factory = { ctx -> TextureView(ctx).also(player::setVideoTextureView) },
            modifier = Modifier.fillMaxSize().padding(RingWidth + 4.dp).clip(CircleShape),
        )
        AetherRing(progress, Modifier.fillMaxSize(), width = RingWidth)
    }
}

private val RingWidth = 5.dp
private const val PROGRESS_MS = 50L
