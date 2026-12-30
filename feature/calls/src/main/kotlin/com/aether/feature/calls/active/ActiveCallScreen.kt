package com.aether.feature.calls.active

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.DataSaverOn
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.spatial.AcousticSculptureOrb
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherMeshGradient
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.session.CallEndReason
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallColors
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallControlPill
import com.aether.feature.calls.ui.CallDarkMediaScope
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.CallIdentityPill
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Deep volcanic basalt, midnight turquoise and subtle bronze backdrop for dark-media call canvases. */
val CallMeshColors: ImmutableList<Color> = persistentListOf(
    Color(0xFF090C10),
    Color(0xFF0C2328),
    Color(0xFF141820),
    Color(0xFF1C1710),
)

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
 * 1:1 voice & video call screen («آتلیه فیروزه و بلور»):
 * - 100% edge-to-edge full-screen remote video with tap-to-toggle & 4-second auto-hide chrome.
 * - Serene spatial voice call backed by volcanic basalt mesh and the concentric 3D [AcousticSculptureOrb].
 * - Ultra-slim floating smoked-glass top identity pill (lock + peer + timer; tap opens telemetry sheet).
 * - Gold-beveled floating self-view PiP and smoked-glass spherical hardware dock ([CallControlPill]).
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
    CallDarkMediaScope {
        ActiveCallContent(
            model = model,
            actions = actions,
            modifier = modifier,
            captions = captions,
            inPip = inPip,
            video = video,
            watchPanel = watchPanel,
            ultraLow = ultraLow,
            ultraLowActions = ultraLowActions,
        )
    }
}

@Composable
private fun ActiveCallContent(
    model: CallScreenUiModel,
    actions: ActiveCallActions,
    modifier: Modifier,
    captions: CaptionsUiModel,
    inPip: Boolean,
    video: CallVideoSlots,
    watchPanel: (@Composable (Modifier) -> Unit)?,
    ultraLow: UltraLowCallUiModel?,
    ultraLowActions: UltraLowCallActions,
) {
    var sheet by rememberSaveable { mutableStateOf(CallSheet.NONE) }
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    val sheetState = rememberAetherSheetState()
    val motion = AetherTheme.motion
    val scope = rememberCoroutineScope()
    val showVideo = model.remoteVideoVisible && video.remote != null
    val canAutoHide = showVideo && !inPip && !model.incoming && sheet == CallSheet.NONE && model.videoRequestFrom == null

    LaunchedEffect(sheet) {
        if (sheet != CallSheet.NONE) sheetState.animateTo(SheetDetent.Half, motion.sheetDetent())
    }
    LaunchedEffect(canAutoHide) {
        if (!canAutoHide) chromeVisible = true
    }
    LaunchedEffect(chromeVisible, interactionTick, canAutoHide) {
        if (chromeVisible && canAutoHide) {
            delay(CHROME_AUTO_HIDE_MS)
            chromeVisible = false
        }
    }
    val dismissSheet: () -> Unit = {
        scope.launch {
            sheetState.animateTo(SheetDetent.Hidden, motion.sheetDetent())
            sheet = CallSheet.NONE
            interactionTick++
        }
    }

    Box(modifier.fillMaxSize().background(BasaltVoid)) {
        CallBackdrop(
            showVideo = showVideo,
            video = video,
            chromeVisible = chromeVisible,
            onToggleChrome = if (showVideo && !inPip && !model.incoming) {
                {
                    chromeVisible = !chromeVisible
                    interactionTick++
                }
            } else {
                null
            },
        )
        if (inPip) {
            if (!showVideo) CenteredIdentity(model, Modifier.align(Alignment.Center), compact = true)
            return@Box
        }
        if (ultraLow != null && ultraLow.active) {
            UltraLowCallOverlay(
                model = ultraLow,
                actions = ultraLowActions,
                topInset = 64.dp,
                bottomInset = if (chromeVisible) 168.dp else 28.dp,
                modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
            )
        }
        ActiveCallChrome(
            model = model,
            captions = captions,
            actions = actions,
            showVideo = showVideo,
            chromeVisible = chromeVisible,
            watchPanel = watchPanel,
            onTelemetry = {
                interactionTick++
                sheet = CallSheet.TELEMETRY
            },
            onRoutes = {
                interactionTick++
                sheet = CallSheet.ROUTES
            },
            onNoiseSheet = {
                interactionTick++
                sheet = CallSheet.NOISE
            },
            onInteract = { interactionTick++ },
        )
        SelfViewLayer(model = model, video = video)
        if (model.screenSharing) {
            StopSharingPill(actions.onStopSharing, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp))
        }
        model.screenShareProblem?.let {
            ScreenShareNotice(it, model.peerName, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp))
        }
        VideoUpgradeConsentLayer(
            requester = model.videoRequestFrom,
            fallbackName = model.peerName,
            screen = model.remoteScreenSharing,
            onAccept = actions.onAcceptVideo,
            onAudioOnly = actions.onDeclineVideo,
            modifier = Modifier.align(Alignment.Center),
        )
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
private fun VideoUpgradeConsentLayer(
    requester: String?,
    fallbackName: String,
    screen: Boolean,
    onAccept: () -> Unit,
    onAudioOnly: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = requester != null,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        VideoUpgradeConsent(
            fromName = requester ?: fallbackName,
            onAccept = onAccept,
            onAudioOnly = onAudioOnly,
            screen = screen,
        )
    }
}

@Composable
private fun ActiveCallChrome(
    model: CallScreenUiModel,
    captions: CaptionsUiModel,
    actions: ActiveCallActions,
    showVideo: Boolean,
    chromeVisible: Boolean,
    watchPanel: (@Composable (Modifier) -> Unit)?,
    onTelemetry: () -> Unit,
    onRoutes: () -> Unit,
    onNoiseSheet: () -> Unit,
    onInteract: () -> Unit,
) {
    val motion = AetherTheme.motion
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        if (motion.reducedMotion) {
            if (chromeVisible) {
                Column(Modifier.align(Alignment.CenterHorizontally), horizontalAlignment = Alignment.CenterHorizontally) {
                    CallTopBar(model, onTelemetry = onTelemetry)
                    StatusPills(model, Modifier.align(Alignment.CenterHorizontally))
                }
            }
        } else {
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(motion.fade()) + slideInVertically(motion.swipeSnap()) { -it / 2 },
                exit = fadeOut(motion.fade()) + slideOutVertically(motion.swipeSnap()) { -it / 2 },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CallTopBar(model, onTelemetry = onTelemetry)
                    StatusPills(model, Modifier.align(Alignment.CenterHorizontally))
                }
            }
        }
        if (showVideo) {
            Spacer(Modifier.weight(1f))
        } else {
            Spacer(Modifier.weight(0.55f))
            SpatialVoiceCenterpiece(model, Modifier.align(Alignment.CenterHorizontally))
            Spacer(Modifier.weight(0.95f))
        }
        if (watchPanel != null) {
            watchPanel(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
        CaptionsOverlay(captions, actions.onInstallCaptionModel, Modifier.align(Alignment.CenterHorizontally))
        Spacer(Modifier.height(10.dp))
        if (motion.reducedMotion) {
            if (chromeVisible) {
                ActiveCallBottomChrome(model, captions, actions, onNoiseSheet, onRoutes, onInteract)
            }
        } else {
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(motion.fade()) + slideInVertically(motion.swipeSnap()) { it / 2 },
                exit = fadeOut(motion.fade()) + slideOutVertically(motion.swipeSnap()) { it / 2 },
            ) {
                ActiveCallBottomChrome(model, captions, actions, onNoiseSheet, onRoutes, onInteract)
            }
        }
    }
}

@Composable
private fun ActiveCallBottomChrome(
    model: CallScreenUiModel,
    captions: CaptionsUiModel,
    actions: ActiveCallActions,
    onNoiseSheet: () -> Unit,
    onRoutes: () -> Unit,
    onInteract: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        if (model.incoming) {
            IncomingCallControls(model, actions.onAnswer, actions.onDecline)
        } else {
            if (model.controlsEnabled) {
                CallToolsRow(model, captions, actions, onNoiseSheet = onNoiseSheet, onInteract = onInteract)
                Spacer(Modifier.height(12.dp))
            }
            CallControls(model, actions, onRoutes = onRoutes, onInteract = onInteract)
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun SelfViewLayer(model: CallScreenUiModel, video: CallVideoSlots) {
    val local = video.local
    if (!model.localVideoOn || local == null) return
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
private fun CallBackdrop(
    showVideo: Boolean,
    video: CallVideoSlots,
    chromeVisible: Boolean,
    onToggleChrome: (() -> Unit)?,
) {
    val tapModifier = if (onToggleChrome != null) {
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onToggleChrome,
        )
    } else {
        Modifier
    }
    Box(Modifier.fillMaxSize()) {
        AetherMeshGradient(Modifier.fillMaxSize(), colors = CallMeshColors)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0x2E000000), Color.Transparent, Color(0x73000000)))))
        val remote = video.remote
        if (showVideo && remote != null) {
            remote(Modifier.fillMaxSize().then(tapModifier))
            if (chromeVisible) {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(
                            0.0f to Color(0x52000000),
                            0.20f to Color.Transparent,
                            0.74f to Color.Transparent,
                            1.0f to Color(0x8A000000),
                        ),
                    ),
                )
            }
        }
    }
}

@Composable
private fun CallTopBar(model: CallScreenUiModel, onTelemetry: () -> Unit) {
    val telemetry = model.telemetry
    Box(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        CallIdentityPill(
            title = model.peerName,
            subtitle = callStatusText(model),
            onClick = if (telemetry != null) onTelemetry else null,
            actionDescription = if (telemetry != null) stringResource(R.string.call_signal_badge) else null,
            actionState = telemetry?.let { "${it.bars}/${TelemetryUiModel.MAX_BARS}" },
            modifier = if (telemetry != null) Modifier.testTag(CallTestTags.SIGNAL_BADGE) else Modifier,
        )
    }
}

@Composable
private fun SpatialVoiceCenterpiece(model: CallScreenUiModel, modifier: Modifier = Modifier) {
    val audioLevel = when {
        model.stage == CallStage.ENDED || model.stage == CallStage.ON_HOLD -> 0.10f
        model.micMuted && model.remoteMuted -> 0.14f
        model.stage == CallStage.INCOMING || model.stage == CallStage.RINGING -> 0.50f
        model.stage == CallStage.LIVE -> 0.42f
        else -> 0.26f
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        AcousticSculptureOrb(
            audioLevel = audioLevel,
            modifier = Modifier.size(236.dp),
            turquoiseColor = CallColors.Emerald,
            goldColor = CallColors.ChampagneGold,
            deepGlassColor = AcousticDeepGlass,
        ) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .border(1.dp, CallColors.ChampagneGold.copy(alpha = 0.55f), CircleShape)
                    .padding(2.dp),
                contentAlignment = Alignment.Center,
            ) {
                AetherAvatar(
                    model = AvatarUiModel(id = model.peerId, displayName = model.peerName),
                    size = 68.dp,
                    contentDescription = null,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        TurquoiseFloorReflection(Modifier.size(width = 164.dp, height = 24.dp))
        Spacer(Modifier.height(14.dp))
        val caption = when {
            model.remoteMuted -> stringResource(R.string.call_remote_muted, model.peerName)
            model.stage == CallStage.LIVE -> stringResource(R.string.call_spatial_voice_label)
            else -> null
        }
        if (caption != null) {
            Text(
                text = caption,
                style = AetherTheme.typography.titleSmall,
                color = CallColors.OnMediaSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun TurquoiseFloorReflection(modifier: Modifier = Modifier) {
    if (AetherTheme.ecoMode) return
    Canvas(modifier) {
        val radius = (size.width * 0.5f).coerceAtLeast(1f)
        drawOval(
            brush = Brush.radialGradient(
                0.0f to CallColors.Emerald.copy(alpha = 0.24f),
                0.55f to CallColors.TurquoiseDeep.copy(alpha = 0.10f),
                1.0f to Color.Transparent,
                center = Offset(size.width * 0.5f, size.height * 0.5f),
                radius = radius,
            ),
        )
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

/** Compact caller identity for system Picture-in-Picture voice calls. */
@Composable
fun CenteredIdentity(model: CallScreenUiModel, modifier: Modifier = Modifier, compact: Boolean = false) {
    Column(modifier.fillMaxWidth().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        AetherAvatar(
            AvatarUiModel(id = model.peerId, displayName = model.peerName),
            size = if (compact) 56.dp else 120.dp,
            contentDescription = null,
        )
        Spacer(Modifier.height(if (compact) 8.dp else 18.dp))
        Text(
            text = model.peerName,
            style = if (compact) AetherTheme.typography.titleSmall else AetherTheme.typography.headline,
            color = CallColors.OnMedia,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = callStatusText(model),
            style = if (compact) AetherTheme.typography.labelSmall else AetherTheme.typography.callTimer,
            color = CallColors.ChampagneGold,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun CallControls(model: CallScreenUiModel, actions: ActiveCallActions, onRoutes: () -> Unit, onInteract: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        CallControlPill {
            CallControlButton(
                glyph = CallGlyph.Aether(if (model.micMuted) AetherIcon.MicOff else AetherIcon.Mic),
                label = stringResource(R.string.call_action_mute),
                checked = model.micMuted,
                enabled = model.controlsEnabled,
                onClick = {
                    onInteract()
                    actions.onToggleMute()
                },
                modifier = Modifier.testTag(CallTestTags.MUTE),
            )
            RouteButton(model, actions, onRoutes, onInteract)
            if (model.localVideoOn) {
                CallControlButton(
                    glyph = CallGlyph.Aether(AetherIcon.FlipCamera),
                    label = stringResource(R.string.call_action_flip_camera),
                    enabled = model.controlsEnabled,
                    onClick = {
                        onInteract()
                        actions.onFlipCamera()
                    },
                )
            }
            CallControlButton(
                glyph = CallGlyph.Aether(if (model.localVideoOn) AetherIcon.VideoOn else AetherIcon.VideoOff),
                label = stringResource(R.string.call_action_video),
                checked = model.localVideoOn,
                enabled = model.controlsEnabled && !model.audioOnlySaver,
                onClick = {
                    onInteract()
                    actions.onToggleVideo()
                },
                modifier = Modifier.testTag(CallTestTags.VIDEO),
            )
            CallControlButton(
                glyph = CallGlyph.Vector(Icons.Rounded.DataSaverOn),
                label = stringResource(R.string.call_action_saver),
                checked = model.audioOnlySaver,
                enabled = model.controlsEnabled,
                onClick = {
                    onInteract()
                    actions.onToggleSaver()
                },
                modifier = Modifier.testTag(CallTestTags.SAVER),
            )
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.CallDecline),
                label = stringResource(R.string.call_action_end),
                background = CallColors.HangUp,
                style = OrbStyle.RubyDanger,
                haptic = HapticEvent.CallRubyEnd,
                onClick = actions.onHangUp,
                modifier = Modifier.testTag(CallTestTags.HANG_UP),
            )
        }
    }
}

@Composable
private fun RouteButton(model: CallScreenUiModel, actions: ActiveCallActions, onRoutes: () -> Unit, onInteract: () -> Unit) {
    val routes = model.audioRoutes
    val external = AudioRoute.BLUETOOTH in routes || AudioRoute.WIRED_HEADSET in routes
    val glyph = routeGlyph(model.audioRoute ?: AudioRoute.EARPIECE)
    if (external) {
        CallControlButton(
            glyph = glyph,
            label = stringResource(R.string.call_action_audio_route),
            enabled = model.controlsEnabled,
            onClick = {
                onInteract()
                onRoutes()
            },
        )
    } else {
        val speaker = model.audioRoute == AudioRoute.SPEAKER
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.Speaker),
            label = stringResource(R.string.call_action_speaker),
            checked = speaker,
            enabled = model.controlsEnabled,
            onClick = {
                onInteract()
                actions.onSelectRoute(if (speaker) AudioRoute.EARPIECE else AudioRoute.SPEAKER)
            },
        )
    }
}

fun routeGlyph(route: AudioRoute): CallGlyph = when (route) {
    AudioRoute.EARPIECE -> CallGlyph.Vector(Icons.Rounded.PhoneInTalk)
    AudioRoute.SPEAKER -> CallGlyph.Aether(AetherIcon.Speaker)
    AudioRoute.WIRED_HEADSET -> CallGlyph.Vector(Icons.Rounded.Headphones)
    AudioRoute.BLUETOOTH -> CallGlyph.Vector(Icons.Rounded.Bluetooth)
}

private val BasaltVoid = Color(0xFF090C10)
private val AcousticDeepGlass = Color(0xFF0B2A30)
private const val CHROME_AUTO_HIDE_MS = 4_000L
