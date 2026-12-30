package com.aether.feature.calls.watch

import android.net.Uri
import android.view.SurfaceView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.aether.core.designsystem.controls.AetherCrystalSlider
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.watch.WatchPlayer
import com.aether.core.webrtc.watch.WatchTogetherSession
import com.aether.feature.calls.R
import com.aether.feature.calls.active.PillButton
import com.aether.feature.calls.active.WatchUiModel
import com.aether.feature.calls.ui.CallColors
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallGlyph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

object WatchTestTags {
    const val PANEL = "watch-panel"
    const val INVITE = "watch-invite"
    const val PLAY = "watch-play"
}

/**
 * Watch-Together during a call (Phase 159): a local Media3 player kept in sync with the peer through
 * [WatchTogetherSession] over the call's E2EE data channel. Both members open the same file; playback actions are
 * shared, drift is corrected by the session's sync policy.
 */
@Composable
fun WatchTogetherPanel(
    model: WatchUiModel,
    peerName: String,
    onPick: () -> Unit,
    onClose: () -> Unit,
    sessionFactory: (CoroutineScope, Long, WatchPlayer) -> WatchTogetherSession,
    modifier: Modifier = Modifier,
) {
    val uri = model.uri
    val mediaId = model.mediaId
    AetherGlassSurface(
        modifier = modifier.fillMaxWidth().testTag(WatchTestTags.PANEL),
        shape = RoundedCornerShape(26.dp),
        tint = CallColors.SmokedGlassTint,
        border = CallColors.ChampagneGoldHairline,
        shadowElevation = 16.dp,
    ) {
        if (uri != null && mediaId != null) {
            WatchPlayerContent(Uri.parse(uri), mediaId, onClose, sessionFactory)
        } else {
            WatchInvite(model, peerName, onPick, onClose)
        }
    }
}

@Composable
private fun WatchInvite(model: WatchUiModel, peerName: String, onPick: () -> Unit, onClose: () -> Unit) {
    Column(Modifier.padding(16.dp).testTag(WatchTestTags.INVITE), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        WatchHeader(onClose)
        val message = when {
            model.unreadable -> stringResource(R.string.watch_unreadable)
            model.peerStarted -> stringResource(R.string.watch_peer_started, peerName)
            else -> null
        }
        if (message != null) Text(message, style = AetherTheme.typography.bodySmall, color = CallColors.OnMediaSecondary)
        PillButton(stringResource(R.string.watch_pick), CallColors.Answer, Color.White, onPick, crystal = true)
    }
}

@Composable
private fun WatchHeader(onClose: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.watch_title),
            style = AetherTheme.typography.titleSmall,
            color = CallColors.OnMedia,
            modifier = Modifier.weight(1f),
        )
        AetherOrbButton(
            onClick = onClose,
            contentDescription = stringResource(R.string.watch_close),
            size = 38.dp,
            style = OrbStyle.SmokedGlass,
        ) {
            Icon(Icons.Rounded.Close, contentDescription = null, tint = CallColors.ChampagneGold, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun WatchPlayerContent(
    uri: Uri,
    mediaId: Long,
    onClose: () -> Unit,
    sessionFactory: (CoroutineScope, Long, WatchPlayer) -> WatchTogetherSession,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
        }
    }
    val session = remember(player, mediaId) { sessionFactory(scope, mediaId, Media3WatchPlayer(player)) }
    DisposableEffect(session) {
        onDispose {
            session.close()
            player.release()
        }
    }
    val shared by session.shared.collectAsState()
    var position by remember { mutableFloatStateOf(0f) }
    var playing by remember { mutableStateOf(false) }
    LaunchedEffect(player) {
        while (true) {
            val duration = player.duration.takeIf { it > 0 } ?: 1L
            position = (player.currentPosition.toFloat() / duration).coerceIn(0f, 1f)
            playing = player.playWhenReady
            delay(POSITION_POLL_MS)
        }
    }
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WatchHeader(onClose)
        AndroidView(
            factory = { SurfaceView(it).also(player::setVideoSurfaceView) },
            onRelease = { player.clearVideoSurfaceView(it) },
            modifier = Modifier.fillMaxWidth().aspectRatio(VIDEO_ASPECT).clip(RoundedCornerShape(16.dp)),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CallControlButton(
                glyph = CallGlyph.Aether(if (playing) AetherIcon.Pause else AetherIcon.Play),
                label = stringResource(if (playing) R.string.watch_pause else R.string.watch_play),
                showLabel = false,
                size = 44.dp,
                style = OrbStyle.TurquoiseCrystal,
                onClick = { if (playing) session.pause() else session.play() },
                modifier = Modifier.testTag(WatchTestTags.PLAY),
            )
            val seekLabel = stringResource(R.string.watch_seek)
            AetherCrystalSlider(
                value = position,
                onValueChange = { position = it },
                onValueChangeFinished = { session.seek((position * player.duration.coerceAtLeast(0L)).toLong()) },
                modifier = Modifier.weight(1f).semantics { contentDescription = seekLabel },
            )
        }
        if (shared != null) {
            Text(stringResource(R.string.watch_synced), style = AetherTheme.typography.labelSmall, color = CallColors.Emerald)
        }
    }
}

private const val POSITION_POLL_MS = 500L
private const val VIDEO_ASPECT = 16f / 9f
