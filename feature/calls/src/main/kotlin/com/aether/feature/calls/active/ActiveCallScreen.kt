package com.aether.feature.calls.active

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.DataSaverOn
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherMeshGradient
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.session.CallEndReason
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallColors
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallControlPill
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.SignalHealthBadge
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch

/** Deep jewel-tone mesh behind voice calls (always dark: the call UI sits on media). */
val CallMeshColors: ImmutableList<Color> = persistentListOf(Color(0xFF120B2E), Color(0xFF3B1E6B), Color(0xFF0B3B46), Color(0xFF5A1F4F))

/** User intents of the 1:1 call screen. */
@Immutable
data class ActiveCallActions(
    val onToggleMute: () -> Unit = {},
    val onSelectRoute: (AudioRoute) -> Unit = {},
    val onFlipCamera: () -> Unit = {},
    val onToggleVideo: () -> Unit = {},
    val onToggleSaver: () -> Unit = {},
    val onHangUp: () -> Unit = {},
    val onAnswer: (withVideo: Boolean) -> Unit = {},
    val onDecline: () -> Unit = {},
    val onAcceptVideo: () -> Unit = {},
    val onDeclineVideo: () -> Unit = {},
    val onNoiseMode: (NoiseSuppressionMode) -> Unit = {},
    val onToggleCaptions: () -> Unit = {},
    val onInstallCaptionModel: () -> Unit = {},
    val onShareScreen: () -> Unit = {},
    val onStopSharing: () -> Unit = {},
    val onWatchTogether: () -> Unit = {},
    val onAddPerson: () -> Unit = {},
)

/** Renderers for the live tracks; `null` slots fall back to the mesh backdrop / hide the self view. */
@Immutable
data class CallVideoSlots(
    val remote: (@Composable (Modifier) -> Unit)? = null,
    val local: (@Composable (Modifier) -> Unit)? = null,
)

/**
 * Luxury 1:1 call screen (Phase 149): live mesh gradient for voice or a full-bleed rounded video canvas, centred
 * identity, signal-health badge, floating glass control pill and a draggable self-view card. Layers on top: the
 * escalation consent prompt (150), the noise-mode chip (151), the stop-sharing pill (155), captions (157) and the
 * Watch-Together panel (159). In system PiP ([inPip]) only the media and the name remain. Pure function of its inputs.
 */
@Composable
fun ActiveCallScreen(
    model: CallScreenUiModel,
    actions: ActiveCallActions,
    modifier: Modifier = Modifier,
    captions: CaptionsUiModel = CaptionsUiModel(),
    inPip: Boolean = false,
    video: CallVideoSlots = CallVideoSlots(),
    watchPanel: (@Composable (Modifier) -> Unit)? = null,
    ultraLow: UltraLowCallUiModel? = null,
    ultraLowActions: UltraLowCallActions = UltraLowCallActions.NoOp,
) {
    var sheet by rememberSaveable { mutableStateOf(CallSheet.NONE) }
    val sheetState = rememberAetherSheetState()
    val motion = AetherTheme.motion
    val scope = rememberCoroutineScope()
    LaunchedEffect(sheet) {
        if (sheet != CallSheet.NONE) sheetState.animateTo(SheetDetent.Half, motion.sheetDetent())
    }
    val dismissSheet: () -> Unit = {
        scope.launch {
            sheetState.animateTo(SheetDetent.Hidden, motion.sheetDetent())
            sheet = CallSheet.NONE
        }
    }
    val showVideo = model.remoteVideoVisible && video.remote != null
    Box(modifier.fillMaxSize().background(Color.Black)) {
        CallBackdrop(showVideo = showVideo, video = video)
        if (inPip) {
            if (!showVideo) CenteredIdentity(model, Modifier.align(Alignment.Center), compact = true)
            return@Box
        }
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            CallTopBar(model, onTelemetry = { sheet = CallSheet.TELEMETRY })
            StatusPills(model, Modifier.align(Alignment.CenterHorizontally))
            if (showVideo) {
                CompactIdentity(model, Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                Spacer(Modifier.weight(1f))
            } else {
                Spacer(Modifier.weight(0.6f))
                CenteredIdentity(model)
                Spacer(Modifier.weight(1f))
            }
            if (ultraLow != null && ultraLow.active) {
                UltraLowCallOverlay(
                    model = ultraLow,
                    actions = ultraLowActions,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            if (watchPanel != null) {
                watchPanel(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            CaptionsOverlay(captions, actions.onInstallCaptionModel, Modifier.align(Alignment.CenterHorizontally))
            Spacer(Modifier.height(12.dp))
            if (model.incoming) {
                IncomingCallControls(model, actions.onAnswer, actions.onDecline)
            } else {
                if (model.controlsEnabled) {
                    CallToolsRow(model, captions, actions, onNoiseSheet = { sheet = CallSheet.NOISE })
                    Spacer(Modifier.height(12.dp))
                }
                CallControls(model, actions, onRoutes = { sheet = CallSheet.ROUTES })
            }
            Spacer(Modifier.height(20.dp))
        }
        val local = video.local
        if (model.localVideoOn && local != null) {
            val moveLabels = mapOf(
                PipCorner.TOP_LEFT to stringResource(R.string.call_self_view_move_top_left),
                PipCorner.TOP_RIGHT to stringResource(R.string.call_self_view_move_top_right),
                PipCorner.BOTTOM_LEFT to stringResource(R.string.call_self_view_move_bottom_left),
                PipCorner.BOTTOM_RIGHT to stringResource(R.string.call_self_view_move_bottom_right),
            )
            DraggableSelfView(
                modifier = Modifier.statusBarsPadding().navigationBarsPadding(),
                moveLabel = { moveLabels.getValue(it) },
            ) { local(Modifier.fillMaxSize()) }
        }
        if (model.screenSharing) {
            StopSharingPill(actions.onStopSharing, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 56.dp))
        }
        val requester = model.videoRequestFrom
        AnimatedVisibility(
            visible = requester != null,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier.align(Alignment.Center),
        ) {
            VideoUpgradeConsent(
                fromName = requester ?: model.peerName,
                onAccept = actions.onAcceptVideo,
                onAudioOnly = actions.onDeclineVideo,
            )
        }
        CallSheets(
            sheet = sheet,
            state = sheetState,
            model = model,
            onDismiss = dismissSheet,
            onSelectRoute = { route ->
                actions.onSelectRoute(route)
                dismissSheet()
            },
            onSelectNoise = { mode ->
                actions.onNoiseMode(mode)
                dismissSheet()
            },
        )
    }
}

@Composable
private fun StatusPills(model: CallScreenUiModel, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedVisibility(visible = model.weakSignal, enter = fadeIn() + slideInVertically(), exit = fadeOut() + slideOutVertically()) {
            StatusPill(stringResource(R.string.call_weak_signal), CallTestTags.WEAK_SIGNAL)
        }
        if (model.addFailed) StatusPill(stringResource(R.string.call_add_failed), CallTestTags.ADD_FAILED, tone = CallColors.OnMedia)
        when {
            model.outgoingVideoRequestPending ->
                StatusPill(
                    stringResource(R.string.call_video_pending, model.peerName),
                    CallTestTags.VIDEO_PENDING,
                    tone = CallColors.OnMedia,
                )
            model.videoRequestDeclined ->
                StatusPill(
                    stringResource(R.string.call_video_declined, model.peerName),
                    CallTestTags.VIDEO_PENDING,
                    tone = CallColors.OnMedia,
                )
        }
    }
}

@Composable
private fun CallBackdrop(showVideo: Boolean, video: CallVideoSlots) {
    Box(Modifier.fillMaxSize()) {
        AetherMeshGradient(Modifier.fillMaxSize(), colors = CallMeshColors)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0x33000000), Color(0x00000000), Color(0x80000000)))))
        val remote = video.remote
        if (showVideo && remote != null) {
            remote(Modifier.fillMaxSize().padding(6.dp).clip(RoundedCornerShape(28.dp)))
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to Color(0x66000000),
                        0.25f to Color.Transparent,
                        0.7f to Color.Transparent,
                        1f to Color(0x99000000),
                    ),
                ),
            )
        }
    }
}

@Composable
private fun CallTopBar(model: CallScreenUiModel, onTelemetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Lock, contentDescription = null, tint = CallColors.OnMediaSecondary, modifier = Modifier.size(14.dp))
        Spacer(Modifier.size(6.dp))
        Text(stringResource(R.string.call_e2ee), style = AetherTheme.typography.labelSmall, color = CallColors.OnMediaSecondary)
        Spacer(Modifier.weight(1f))
        val telemetry = model.telemetry
        if (telemetry != null) {
            SignalHealthBadge(
                bars = telemetry.bars,
                kbps = telemetry.totalKbps,
                description = stringResource(R.string.call_signal_badge),
                onClick = onTelemetry,
                modifier = Modifier.testTag(CallTestTags.SIGNAL_BADGE),
            )
        }
    }
}

@Composable
fun callStatusText(model: CallScreenUiModel): String = when (model.stage) {
    CallStage.INCOMING -> stringResource(if (model.videoCall) R.string.call_status_incoming_video else R.string.call_status_incoming_voice)
    CallStage.CALLING -> stringResource(R.string.call_status_calling)
    CallStage.RINGING -> stringResource(R.string.call_status_ringing)
    CallStage.CONNECTING -> stringResource(R.string.call_status_connecting)
    CallStage.LIVE -> model.elapsed ?: stringResource(R.string.call_status_connecting)
    CallStage.RECONNECTING -> stringResource(R.string.call_status_reconnecting)
    CallStage.ON_HOLD -> stringResource(R.string.call_status_on_hold)
    CallStage.ENDED -> stringResource(endReasonText(model.endReason))
}

private fun endReasonText(reason: CallEndReason?): Int = when (reason) {
    CallEndReason.DECLINED -> R.string.call_end_declined
    CallEndReason.BUSY -> R.string.call_end_busy
    CallEndReason.NO_ANSWER -> R.string.call_end_no_answer
    CallEndReason.FAILED -> R.string.call_end_failed
    CallEndReason.ANSWERED_ELSEWHERE -> R.string.call_end_elsewhere
    else -> R.string.call_status_ended
}

@Composable
fun CenteredIdentity(model: CallScreenUiModel, modifier: Modifier = Modifier, compact: Boolean = false) {
    Column(modifier.fillMaxWidth().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        AetherAvatar(
            AvatarUiModel(id = model.peerId, displayName = model.peerName),
            size = if (compact) 56.dp else 132.dp,
            contentDescription = null,
        )
        Spacer(Modifier.height(if (compact) 8.dp else 20.dp))
        Text(
            text = model.peerName,
            style = AetherTheme.typography.headline,
            color = CallColors.OnMedia,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = callStatusText(model),
            style = AetherTheme.typography.callTimer,
            color = CallColors.OnMediaSecondary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (model.remoteMuted) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.call_remote_muted, model.peerName),
                style = AetherTheme.typography.labelSmall,
                color = CallColors.OnMediaSecondary,
            )
        }
    }
}

@Composable
private fun CompactIdentity(model: CallScreenUiModel, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            model.peerName,
            style = AetherTheme.typography.title,
            color = CallColors.OnMedia,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(callStatusText(model), style = AetherTheme.typography.callTimer, color = CallColors.OnMediaSecondary)
    }
}

@Composable
private fun CallControls(model: CallScreenUiModel, actions: ActiveCallActions, onRoutes: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        CallControlPill {
            CallControlButton(
                glyph = CallGlyph.Aether(if (model.micMuted) AetherIcon.MicOff else AetherIcon.Mic),
                label = stringResource(R.string.call_action_mute),
                checked = model.micMuted,
                enabled = model.controlsEnabled,
                onClick = actions.onToggleMute,
                modifier = Modifier.testTag(CallTestTags.MUTE),
            )
            RouteButton(model, actions, onRoutes)
            if (model.localVideoOn) {
                CallControlButton(
                    glyph = CallGlyph.Aether(AetherIcon.FlipCamera),
                    label = stringResource(R.string.call_action_flip_camera),
                    enabled = model.controlsEnabled,
                    onClick = actions.onFlipCamera,
                )
            }
            CallControlButton(
                glyph = CallGlyph.Aether(if (model.localVideoOn) AetherIcon.VideoOn else AetherIcon.VideoOff),
                label = stringResource(R.string.call_action_video),
                checked = model.localVideoOn,
                enabled = model.controlsEnabled && !model.audioOnlySaver,
                onClick = actions.onToggleVideo,
                modifier = Modifier.testTag(CallTestTags.VIDEO),
            )
            CallControlButton(
                glyph = CallGlyph.Vector(Icons.Rounded.DataSaverOn),
                label = stringResource(R.string.call_action_saver),
                checked = model.audioOnlySaver,
                enabled = model.controlsEnabled,
                onClick = actions.onToggleSaver,
                modifier = Modifier.testTag(CallTestTags.SAVER),
            )
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.CallDecline),
                label = stringResource(R.string.call_action_end),
                background = CallColors.HangUp,
                onClick = actions.onHangUp,
                modifier = Modifier.testTag(CallTestTags.HANG_UP),
            )
        }
    }
}

@Composable
private fun RouteButton(model: CallScreenUiModel, actions: ActiveCallActions, onRoutes: () -> Unit) {
    val routes = model.audioRoutes
    val external = AudioRoute.BLUETOOTH in routes || AudioRoute.WIRED_HEADSET in routes
    val glyph = routeGlyph(model.audioRoute ?: AudioRoute.EARPIECE)
    if (external) {
        CallControlButton(
            glyph = glyph,
            label = stringResource(R.string.call_action_audio_route),
            enabled = model.controlsEnabled,
            onClick = onRoutes,
        )
    } else {
        val speaker = model.audioRoute == AudioRoute.SPEAKER
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.Speaker),
            label = stringResource(R.string.call_action_speaker),
            checked = speaker,
            enabled = model.controlsEnabled,
            onClick = { actions.onSelectRoute(if (speaker) AudioRoute.EARPIECE else AudioRoute.SPEAKER) },
        )
    }
}

fun routeGlyph(route: AudioRoute): CallGlyph = when (route) {
    AudioRoute.EARPIECE -> CallGlyph.Vector(Icons.Rounded.PhoneInTalk)
    AudioRoute.SPEAKER -> CallGlyph.Aether(AetherIcon.Speaker)
    AudioRoute.WIRED_HEADSET -> CallGlyph.Vector(Icons.Rounded.Headphones)
    AudioRoute.BLUETOOTH -> CallGlyph.Vector(Icons.Rounded.Bluetooth)
}
