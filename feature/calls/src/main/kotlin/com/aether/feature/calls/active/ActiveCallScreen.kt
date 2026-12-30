package com.aether.feature.calls.active

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import com.aether.core.designsystem.avatar.PersonBubble
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.DarkStudio
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.BubbleMotion
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.SculptedCounter
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.session.CallEndReason
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallControlRow
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.CallIdentityPill
import com.aether.feature.calls.ui.HangUpButton
import com.aether.feature.calls.ui.LocalOverVideo
import com.aether.feature.calls.ui.SignalBars
import com.aether.feature.calls.ui.opens
import com.aether.feature.calls.ui.rememberRingMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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

/** Renderers for the live tracks. Without a remote one the person is a bubble; without a local one there is no self view. */
@Immutable
data class CallVideoSlots(
    val remote: (@Composable (Modifier) -> Unit)? = null,
    val local: (@Composable (Modifier) -> Unit)? = null,
)

/**
 * A call with one person. On a voice call that person floats inside a big soap bubble that shakes with their voice,
 * dents under your finger and bursts when the call is over. On a video call they fill the screen, and everything else
 * is clear glass that leaves after four seconds.
 *
 * @param voice how loud the other side is right now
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
    voice: BubbleMotion = BubbleMotion.Still,
) {
    DarkStudio {
        CompositionLocalProvider(LocalOverVideo provides (model.remoteVideoVisible && video.remote != null)) {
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
                voice = voice,
            )
        }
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
    voice: BubbleMotion,
) {
    var toolsOpen by rememberSaveable { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf(CallSheet.NONE) }
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    val sheetState = rememberAetherSheetState()
    val motion = AetherTheme.motion
    val scope = rememberCoroutineScope()
    val showVideo = LocalOverVideo.current
    val canAutoHide = showVideo && !inPip && !model.incoming && !toolsOpen && sheet == CallSheet.NONE && model.videoRequestFrom == null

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

    Box(modifier.fillMaxSize().background(AetherTheme.colors.canvas)) {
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
                bottomInset = if (chromeVisible) 220.dp else 28.dp,
                modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
            )
        }
        ActiveCallChrome(
            model = model,
            captions = captions,
            actions = actions,
            voice = voice,
            showVideo = showVideo,
            chromeVisible = chromeVisible,
            toolsOpen = toolsOpen && model.controlsEnabled,
            onTools = {
                interactionTick++
                toolsOpen = !toolsOpen
            },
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
    voice: BubbleMotion,
    showVideo: Boolean,
    chromeVisible: Boolean,
    toolsOpen: Boolean,
    onTools: () -> Unit,
    watchPanel: (@Composable (Modifier) -> Unit)?,
    onTelemetry: () -> Unit,
    onRoutes: () -> Unit,
    onNoiseSheet: () -> Unit,
    onInteract: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ChromePart(chromeVisible, fromTop = true) {
            if (showVideo) VideoHeading(model, onTelemetry) else VoiceHeading(model, onTelemetry)
            StatusPills(model)
        }
        if (model.screenSharing) StopSharingPill(actions.onStopSharing, Modifier.padding(top = 12.dp))
        model.screenShareProblem?.let { ScreenShareNotice(it, model.peerName, Modifier.padding(top = 12.dp)) }
        if (showVideo) {
            Spacer(Modifier.weight(1f))
        } else {
            VoiceStage(model, voice, Modifier.weight(1f).fillMaxWidth())
        }
        if (watchPanel != null) {
            watchPanel(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
        CaptionsOverlay(captions, actions.onInstallCaptionModel)
        Spacer(Modifier.height(14.dp))
        ChromePart(chromeVisible, fromTop = false) {
            if (model.incoming) {
                IncomingCallControls(model, actions.onAnswer, actions.onDecline)
                Spacer(Modifier.height(36.dp))
            } else {
                AnimatedVisibility(
                    visible = toolsOpen,
                    enter = fadeIn(AetherTheme.motion.fade()) + expandVertically(AetherTheme.motion.sheetDetent()),
                    exit = fadeOut(AetherTheme.motion.fade()) + shrinkVertically(AetherTheme.motion.sheetDetent()),
                ) {
                    Box(Modifier.padding(bottom = 18.dp)) { OneToOneTools(model, captions, actions, onNoiseSheet, onInteract) }
                }
                CallControls(model, actions, toolsOpen, onTools, onRoutes = onRoutes, onInteract = onInteract)
                Spacer(Modifier.height(22.dp))
                HangUpButton(
                    label = stringResource(R.string.call_action_end),
                    onClick = actions.onHangUp,
                    modifier = Modifier.testTag(CallTestTags.HANG_UP),
                )
                Spacer(Modifier.height(26.dp))
            }
        }
    }
}

/** A part of the chrome that slides off its own edge when the video is left alone. */
@Composable
private fun ColumnScope.ChromePart(visible: Boolean, fromTop: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val motion = AetherTheme.motion
    if (motion.reducedMotion) {
        if (visible) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, content = content)
        return
    }
    val side = if (fromTop) -1 else 1
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(motion.fade()) + slideInVertically(motion.swipeSnap()) { side * it / 2 },
        exit = fadeOut(motion.fade()) + slideOutVertically(motion.swipeSnap()) { side * it / 2 },
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, content = content)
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
        if (model.addFailed) StatusPill(stringResource(R.string.call_add_failed), CallTestTags.ADD_FAILED)
        when {
            model.outgoingVideoRequestPending ->
                StatusPill(stringResource(R.string.call_video_pending, model.peerName), CallTestTags.VIDEO_PENDING)
            model.videoRequestDeclined ->
                StatusPill(stringResource(R.string.call_video_declined, model.peerName), CallTestTags.VIDEO_PENDING)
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
    val remote = video.remote
    if (!showVideo || remote == null) return
    Box(Modifier.fillMaxSize()) {
        remote(Modifier.fillMaxSize().then(tapModifier))
        // White labels have to stay readable on a white wall.
        if (chromeVisible) Box(Modifier.fillMaxSize().background(VideoShade))
    }
}

/** On video: a glass capsule. With statistics at hand it opens them. */
@Composable
private fun VideoHeading(model: CallScreenUiModel, onTelemetry: () -> Unit) {
    val telemetry = model.telemetry
    CallIdentityPill(
        title = model.peerName,
        subtitle = callStatusText(model),
        onClick = if (telemetry != null) onTelemetry else null,
        actionDescription = if (telemetry != null) stringResource(R.string.call_signal_badge) else null,
        actionState = telemetry?.let { "${it.bars}/${TelemetryUiModel.MAX_BARS}" },
        modifier = Modifier
            .padding(top = 12.dp)
            .then(if (telemetry != null) Modifier.testTag(CallTestTags.SIGNAL_BADGE) else Modifier),
    )
}

/** On a voice call: the name, and the time in inflated digits. */
@Composable
private fun VoiceHeading(model: CallScreenUiModel, onTelemetry: () -> Unit) {
    val colors = AetherTheme.colors
    val telemetry = model.telemetry
    val press = rememberPress()
    val opens = if (telemetry != null) {
        Modifier
            .squish(press, give = Give.Firm)
            .opens(onTelemetry, stringResource(R.string.call_signal_badge), "${telemetry.bars}/${TelemetryUiModel.MAX_BARS}")
            .testTag(CallTestTags.SIGNAL_BADGE)
    } else {
        Modifier
    }
    Column(
        Modifier.padding(top = 30.dp, start = 32.dp, end = 32.dp).then(opens),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Icon(AetherIcon.Lock.image, contentDescription = null, tint = colors.inkTertiary, modifier = Modifier.size(16.dp))
            Text(
                model.peerName,
                style = AetherTheme.typography.title,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).semantics { heading() },
            )
            if (telemetry != null) SignalBars(telemetry.bars)
        }
        val elapsed = model.elapsed.takeIf { model.stage == CallStage.LIVE }
        if (elapsed != null) {
            SculptedCounter(elapsed)
        } else {
            Text(
                callStatusText(model),
                style = AetherTheme.typography.body,
                color = colors.inkSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** The person you are talking to, afloat in a bubble as wide as the screen allows. */
@Composable
private fun VoiceStage(model: CallScreenUiModel, voice: BubbleMotion, modifier: Modifier = Modifier) {
    val film = rememberFragileBubble()
    val ringing = model.stage == CallStage.INCOMING || model.stage == CallStage.RINGING || model.stage == CallStage.CALLING
    val shaking = if (ringing) rememberRingMotion() else voice
    LaunchedEffect(model.stage) {
        if (model.stage == CallStage.ENDED) film.burst() else if (film.pop > 0f) film.mend()
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val room = minOf(maxWidth * HERO_WIDTH, maxHeight * HERO_HEIGHT).coerceIn(HERO_MIN, HERO_MAX)
            if (model.stage != CallStage.ENDED) BubbleSatellites(around = room)
            PersonBubble(AvatarUiModel(id = model.peerId, displayName = model.peerName), size = room, motion = shaking, bubble = film)
        }
        if (model.remoteMuted) {
            Text(
                text = stringResource(R.string.call_remote_muted, model.peerName),
                style = AetherTheme.typography.bodySmall,
                color = AetherTheme.colors.inkSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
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
            color = AetherTheme.colors.ink,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = callStatusText(model),
            style = if (compact) AetherTheme.typography.labelSmall else AetherTheme.typography.callTimer,
            color = AetherTheme.colors.inkSecondary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun CallControls(
    model: CallScreenUiModel,
    actions: ActiveCallActions,
    toolsOpen: Boolean,
    onTools: () -> Unit,
    onRoutes: () -> Unit,
    onInteract: () -> Unit,
) {
    CallControlRow {
        RouteButton(model, actions, onRoutes, onInteract)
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
        MoreButton(toolsOpen, onTools, model.controlsEnabled, Modifier.testTag(CallTestTags.MORE))
    }
}

/** Opens and closes the bubbles with everything else a call can do. */
@Composable
internal fun MoreButton(open: Boolean, onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    CallControlButton(
        glyph = CallGlyph.Aether(if (open) AetherIcon.Close else AetherIcon.More),
        label = stringResource(if (open) R.string.call_action_less else R.string.call_action_more),
        checked = null,
        enabled = enabled,
        onClick = onClick,
        modifier = modifier,
    )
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
    AudioRoute.EARPIECE -> CallGlyph.Vector(AetherIcon.Calls.image)
    AudioRoute.SPEAKER -> CallGlyph.Aether(AetherIcon.Speaker)
    AudioRoute.WIRED_HEADSET -> CallGlyph.Vector(AetherIcon.Headphones.image)
    AudioRoute.BLUETOOTH -> CallGlyph.Vector(AetherIcon.Bluetooth.image)
}

/** Darkens the edges of a video just enough for white labels on it. */
internal val VideoShade = Brush.verticalGradient(
    0.0f to Color(0x66000000),
    0.18f to Color.Transparent,
    0.62f to Color.Transparent,
    1.0f to Color(0x99000000),
)
private val HERO_MIN = 120.dp
private val HERO_MAX = 360.dp
private const val HERO_WIDTH = 0.76f
private const val HERO_HEIGHT = 0.84f
private const val CHROME_AUTO_HIDE_MS = 4_000L
