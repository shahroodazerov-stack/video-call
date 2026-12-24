package com.aether.core.media.voice

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.audio.AetherAudioScrubber
import com.aether.core.designsystem.audio.AetherVoiceRecorderWaveform
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import java.util.Locale

/** `m:ss` for recorder and player labels. */
fun formatVoiceDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
}

/**
 * Composer voice-note bar: hold the mic to record, slide up to lock (haptic double-click), slide toward the start
 * edge to cancel, release to send. Locked recordings can pause/resume and stop into a pre-send review with playback.
 */
@Composable
fun VoiceRecorderBar(
    controller: VoiceNoteRecorderController,
    onSend: (RecordedVoiceNote) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scope = rememberCoroutineScope()
    val haptics = AetherTheme.haptics
    val send by rememberUpdatedState(onSend)
    LaunchedEffect(controller, rtl) {
        controller.attach(scope, with(density) { LockDistance.toPx() }, with(density) { CancelDistance.toPx() }, rtl) { send(it) }
    }
    DisposableEffect(controller) { onDispose { controller.release() } }
    val state by controller.state.collectAsStateWithLifecycle()
    val phase = state.phase
    LaunchedEffect(phase) { if (phase == VoiceRecordingPhase.Locked) haptics.onVoiceLock() }

    AetherGlassSurface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp)) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (phase) {
                VoiceRecordingPhase.Review -> ReviewRow(controller, state, Modifier.weight(1f))
                VoiceRecordingPhase.Idle -> Text(
                    text = stringResource(if (state.error) R.string.media_voice_mic_error else R.string.media_voice_hold_to_record),
                    style = AetherTheme.typography.bodySmall,
                    color = if (state.error) AetherTheme.colors.error else AetherTheme.colors.inkSecondary,
                    modifier = Modifier.weight(1f),
                )
                else -> RecordingRow(controller, state, Modifier.weight(1f))
            }
            MicButton(controller, phase)
        }
    }
}

@Composable
private fun RecordingRow(controller: VoiceNoteRecorderController, state: VoiceRecorderUiState, modifier: Modifier) {
    val phase = state.phase
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).background(AetherTheme.colors.error, CircleShape))
            Text(formatVoiceDuration(state.elapsedMs), style = AetherTheme.typography.telemetry, color = AetherTheme.colors.ink)
            if (phase is VoiceRecordingPhase.Holding) {
                Text(
                    text = stringResource(R.string.media_voice_slide_to_cancel),
                    style = AetherTheme.typography.caption,
                    color = AetherTheme.colors.inkSecondary,
                    modifier = Modifier.graphicsLayer { alpha = 1f - phase.cancelProgress },
                )
            }
        }
        AetherVoiceRecorderWaveform(amplitudes = state.amplitudes, modifier = Modifier.height(32.dp))
        if (phase == VoiceRecordingPhase.Locked || phase == VoiceRecordingPhase.Paused) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                val paused = phase == VoiceRecordingPhase.Paused
                IconAction(
                    icon = if (paused) AetherIcon.Mic else AetherIcon.Pause,
                    label = stringResource(if (paused) R.string.media_voice_resume else R.string.media_voice_pause),
                ) { controller.dispatch(if (paused) VoiceRecordingEvent.Resume else VoiceRecordingEvent.Pause) }
                IconAction(AetherIcon.Play, stringResource(R.string.media_voice_stop)) { controller.dispatch(VoiceRecordingEvent.Stop) }
                IconAction(AetherIcon.Delete, stringResource(R.string.media_voice_discard)) {
                    controller.dispatch(VoiceRecordingEvent.Cancel)
                }
            }
        }
    }
}

@Composable
private fun ReviewRow(controller: VoiceNoteRecorderController, state: VoiceRecorderUiState, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        IconAction(AetherIcon.Delete, stringResource(R.string.media_voice_discard)) { controller.dispatch(VoiceRecordingEvent.Cancel) }
        AetherAudioScrubber(
            samples = state.reviewWaveform,
            progress = state.previewProgress,
            isPlaying = state.isPreviewPlaying,
            speed = PlaybackSpeed.entries.first(),
            durationLabel = formatVoiceDuration(state.reviewDurationMs) + " · " +
                stringResource(R.string.media_voice_bitrate, state.bitrate / 1000),
            onPlayPause = controller::togglePreview,
            onSeek = controller::seekPreview,
            onSpeedChange = {},
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MicButton(controller: VoiceNoteRecorderController, phase: VoiceRecordingPhase) {
    val holding = phase is VoiceRecordingPhase.Holding
    val showSend = phase == VoiceRecordingPhase.Locked || phase == VoiceRecordingPhase.Paused ||
        phase == VoiceRecordingPhase.Review
    val label = stringResource(if (showSend) R.string.media_voice_send else R.string.media_voice_hold_to_record)
    val lockHint = stringResource(R.string.media_voice_slide_up_to_lock)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (holding) {
            Icon(
                AetherIcons.vector(AetherIcon.LockShield, AetherIconSize.Compact),
                contentDescription = lockHint,
                tint = AetherTheme.colors.inkSecondary,
                modifier = Modifier.graphicsLayer { translationY = -(phase as VoiceRecordingPhase.Holding).lockProgress * 24f },
            )
        }
        Box(
            Modifier
                .size(if (holding) 64.dp else 48.dp)
                .background(AetherTheme.colors.accent, CircleShape)
                .semantics { contentDescription = label }
                .then(
                    if (showSend) {
                        Modifier.clickable(role = Role.Button) { controller.dispatch(VoiceRecordingEvent.Send) }
                    } else {
                        Modifier.recordOnActivate(controller::dispatch).holdToRecord(controller, controller::dispatch) {
                            controller.state.value.phase is VoiceRecordingPhase.Holding
                        }
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                AetherIcons.vector(if (showSend) AetherIcon.Forward else AetherIcon.Mic),
                contentDescription = null,
                tint = AetherTheme.colors.onAccent,
            )
        }
    }
}

/**
 * Hold-to-record pointer grammar shared by voice notes and video circles: press → [VoiceRecordingEvent.Press],
 * cumulative drags → [VoiceRecordingEvent.Drag], lift → [VoiceRecordingEvent.Release]. Stops tracking once
 * [stillHolding] turns false (locked or cancelled by the slide).
 */
internal fun Modifier.holdToRecord(key: Any, dispatch: (VoiceRecordingEvent) -> Unit, stillHolding: () -> Boolean): Modifier =
    pointerInput(key) {
        awaitEachGesture {
            val down = awaitFirstDown()
            dispatch(VoiceRecordingEvent.Press)
            var dx = 0f
            var dy = 0f
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    dispatch(VoiceRecordingEvent.Release)
                    break
                }
                val delta = change.positionChange()
                dx += delta.x
                dy += delta.y
                change.consume()
                dispatch(VoiceRecordingEvent.Drag(dx, dy))
                if (!stillHolding()) break
            }
        }
    }

/**
 * Holding and sliding is impossible with a screen reader or a switch, so activating the button there starts a
 * recording that is already locked: the pause, discard and send buttons appear at once.
 */
@Composable
internal fun Modifier.recordOnActivate(dispatch: (VoiceRecordingEvent) -> Unit): Modifier {
    val label = stringResource(R.string.media_record_start)
    return semantics {
        role = Role.Button
        onClick(label) {
            dispatch(VoiceRecordingEvent.Press)
            dispatch(VoiceRecordingEvent.Drag(0f, Float.NEGATIVE_INFINITY))
            true
        }
    }
}

@Composable
internal fun IconAction(icon: AetherIcon, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(40.dp).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(AetherIcons.vector(icon, AetherIconSize.Compact), contentDescription = null, tint = AetherTheme.colors.ink)
    }
}

private val LockDistance = 96.dp
private val CancelDistance = 120.dp
