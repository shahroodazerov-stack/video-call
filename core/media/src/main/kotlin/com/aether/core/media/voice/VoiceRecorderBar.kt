package com.aether.core.media.voice

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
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
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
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

    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier
                .weight(1f)
                .heightIn(min = 60.dp)
                .matter(AetherTheme.matter.well, WellShape)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            when (phase) {
                VoiceRecordingPhase.Review -> ReviewRow(controller, state, Modifier.fillMaxWidth())
                VoiceRecordingPhase.Idle -> Text(
                    text = stringResource(if (state.error) R.string.media_voice_mic_error else R.string.media_voice_hold_to_record),
                    style = AetherTheme.typography.body,
                    color = if (state.error) AetherTheme.colors.error else AetherTheme.colors.inkSecondary,
                )
                else -> RecordingRow(controller, state, Modifier.fillMaxWidth())
            }
        }
        MicButton(controller, state)
    }
}

@Composable
private fun RecordingRow(controller: VoiceNoteRecorderController, state: VoiceRecorderUiState, modifier: Modifier) {
    val phase = state.phase
    val handsFree = phase == VoiceRecordingPhase.Locked || phase == VoiceRecordingPhase.Paused
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (handsFree) {
            IconAction(AetherIcon.Delete, stringResource(R.string.media_voice_discard)) { controller.dispatch(VoiceRecordingEvent.Cancel) }
        }
        Text(formatVoiceDuration(state.elapsedMs), style = AetherTheme.typography.telemetry, color = AetherTheme.colors.ink)
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            AetherVoiceRecorderWaveform(
                amplitudes = state.amplitudes,
                modifier = Modifier.height(32.dp).graphicsLayer {
                    alpha = 1f - ((phase as? VoiceRecordingPhase.Holding)?.cancelProgress ?: 0f)
                },
            )
        }
        if (phase is VoiceRecordingPhase.Holding) {
            Text(
                text = stringResource(R.string.media_voice_slide_to_cancel),
                style = AetherTheme.typography.caption,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.graphicsLayer { alpha = 1f - phase.cancelProgress },
            )
        }
        if (handsFree) {
            val paused = phase == VoiceRecordingPhase.Paused
            IconAction(
                icon = if (paused) AetherIcon.Mic else AetherIcon.Pause,
                label = stringResource(if (paused) R.string.media_voice_resume else R.string.media_voice_pause),
            ) { controller.dispatch(if (paused) VoiceRecordingEvent.Resume else VoiceRecordingEvent.Pause) }
            IconAction(AetherIcon.Stop, stringResource(R.string.media_voice_stop)) { controller.dispatch(VoiceRecordingEvent.Stop) }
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

/** The bubble you blow a voice note into: it swells with the voice, and becomes solid once it is ready to send. */
@Composable
private fun MicButton(controller: VoiceNoteRecorderController, state: VoiceRecorderUiState) {
    val phase = state.phase
    val holding = phase as? VoiceRecordingPhase.Holding
    val showSend = phase == VoiceRecordingPhase.Locked || phase == VoiceRecordingPhase.Paused || phase == VoiceRecordingPhase.Review
    if (showSend) {
        AetherPebble(
            onClick = { controller.dispatch(VoiceRecordingEvent.Send) },
            contentDescription = stringResource(R.string.media_voice_send),
            size = 60.dp,
            style = PebbleStyle.Mine,
        ) { Icon(AetherIcon.Send.image, contentDescription = null, modifier = Modifier.size(26.dp)) }
        return
    }
    val label = stringResource(R.string.media_voice_hold_to_record)
    val lockHint = stringResource(R.string.media_voice_slide_up_to_lock)
    val loudness = if (holding == null) 0f else state.amplitudes.lastOrNull() ?: 0f
    val breath by animateFloatAsState(
        targetValue = if (holding == null) 1f else HELD_SCALE + loudness.coerceIn(0f, 1f) * VOICE_SCALE,
        animationSpec = AetherTheme.motion.orbBloom(),
        label = "breath",
    )
    Box(contentAlignment = Alignment.Center) {
        if (holding != null) {
            Box(
                Modifier
                    .graphicsLayer {
                        val near = holding.lockProgress
                        translationY = -(LOCK_RISE - LOCK_GIVE * near).dp.toPx()
                        scaleX = 1f + near * LOCK_GROW
                        scaleY = scaleX
                    }
                    .size(44.dp)
                    .matter(AetherTheme.matter.control, MatterShape.Capsule),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    AetherIcon.Lock.image,
                    contentDescription = lockHint,
                    tint = AetherTheme.colors.onControl,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        Box(
            Modifier
                .size(60.dp)
                .graphicsLayer {
                    scaleX = breath
                    scaleY = breath
                }
                .soapBubble(flowing = true, hero = false, seed = MIC_SEED)
                .semantics { contentDescription = label }
                .recordOnActivate(controller::dispatch)
                .holdToRecord(controller, controller::dispatch) { controller.state.value.phase is VoiceRecordingPhase.Holding },
            contentAlignment = Alignment.Center,
        ) {
            Icon(AetherIcon.Mic.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(25.dp))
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
        Modifier
            .size(44.dp)
            .squish(give = Give.Soft)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(21.dp))
    }
}

private val LockDistance = 96.dp
private val CancelDistance = 120.dp
private val WellShape = MatterShape(30.dp, edge = 15.dp)
private const val HELD_SCALE = 1.28f
private const val VOICE_SCALE = 0.42f
private const val LOCK_RISE = 96f
private const val LOCK_GIVE = 26f
private const val LOCK_GROW = 0.25f
private const val MIC_SEED = 4.2f
