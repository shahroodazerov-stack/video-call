package com.aether.core.media.circle

import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.pipeline.PreparedVideo
import com.aether.core.media.voice.VoiceRecordingEvent
import com.aether.core.media.voice.VoiceRecordingPhase
import com.aether.core.media.voice.formatVoiceDuration
import com.aether.core.media.voice.holdToRecord
import com.aether.core.media.voice.recordOnActivate

/**
 * Round video note capture: a circular live preview with a record-progress ring (60 s cap), flip-camera button
 * usable mid-recording, and the hold/lock/cancel record button. Place it over the chat when the composer is in
 * video-circle mode; [onSend] receives the encoded 360×360 circle.
 */
@Composable
fun VideoCircleRecorderOverlay(controller: VideoCircleController, onSend: (PreparedVideo) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scope = rememberCoroutineScope()
    val send by rememberUpdatedState(onSend)
    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    LaunchedEffect(controller, rtl) {
        controller.attach(scope, with(density) { LockDistance.toPx() }, with(density) { CancelDistance.toPx() }, rtl) { send(it) }
        controller.bindCamera(lifecycleOwner, previewView.surfaceProvider)
    }
    DisposableEffect(controller) { onDispose { controller.release() } }
    val state by controller.state.collectAsStateWithLifecycle()
    val colors = AetherTheme.colors

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.size(CircleSize), contentAlignment = Alignment.Center) {
            AndroidView({ previewView }, Modifier.size(CircleSize - RingInset).clip(CircleShape))
            val ringColor = colors.error
            val trackColor = colors.inkSecondary.copy(alpha = TRACK_ALPHA)
            Canvas(Modifier.fillMaxSize()) {
                val stroke = Stroke(width = RingWidth.toPx(), cap = StrokeCap.Round)
                drawArc(trackColor, 0f, FULL_TURN, false, style = stroke)
                drawArc(ringColor, START_ANGLE, CircleRing.sweepDegrees(state.recordProgress), false, style = stroke)
            }
            if (state.error) {
                Text(stringResource(R.string.media_circle_camera_error), style = AetherTheme.typography.label, color = colors.ink)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            if (state.capture.canFlip) {
                RoundAction(AetherIcon.FlipCamera, stringResource(R.string.media_circle_flip), controller::flip)
            }
            Text(
                if (state.isEncoding) stringResource(R.string.media_circle_encoding) else formatVoiceDuration(state.capture.elapsedMs),
                style = AetherTheme.typography.telemetry,
                color = colors.ink,
            )
            RecordButton(controller, state.phase)
            if (state.phase == VoiceRecordingPhase.Locked || state.phase == VoiceRecordingPhase.Paused) {
                RoundAction(AetherIcon.Delete, stringResource(R.string.media_circle_cancel)) {
                    controller.dispatch(VoiceRecordingEvent.Cancel)
                }
            }
        }
    }
}

@Composable
private fun RecordButton(controller: VideoCircleController, phase: VoiceRecordingPhase) {
    val handsFree = phase == VoiceRecordingPhase.Locked || phase == VoiceRecordingPhase.Paused
    val label = stringResource(if (handsFree) R.string.media_circle_send else R.string.media_circle_hold)
    Box(
        Modifier
            .size(if (phase is VoiceRecordingPhase.Holding) 72.dp else 56.dp)
            .background(AetherTheme.colors.accent, CircleShape)
            .semantics { contentDescription = label }
            .then(
                if (handsFree) {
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
            AetherIcons.vector(if (handsFree) AetherIcon.Forward else AetherIcon.VideoOn),
            contentDescription = null,
            tint = AetherTheme.colors.onAccent,
        )
    }
}

@Composable
private fun RoundAction(icon: AetherIcon, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(44.dp)
            .background(AetherTheme.colors.surfaceGlass, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(8.dp)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(AetherIcons.vector(icon), contentDescription = null, tint = AetherTheme.colors.ink)
    }
}

private val CircleSize = 280.dp
private val RingInset = 16.dp
private val RingWidth = 4.dp
private val LockDistance = 96.dp
private val CancelDistance = 120.dp
private const val FULL_TURN = 360f
private const val START_ANGLE = -90f
private const val TRACK_ALPHA = 0.3f
