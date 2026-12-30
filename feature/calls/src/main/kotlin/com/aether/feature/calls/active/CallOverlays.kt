package com.aether.feature.calls.active

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherMeter
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.ButtonRole
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.captions.CaptionStatus
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.CallNote
import com.aether.feature.calls.ui.LocalOverVideo
import com.aether.feature.calls.ui.onOffState

/** Stable test tags of the call screens. */
object CallTestTags {
    const val ANSWER = "call-answer"
    const val ANSWER_VIDEO = "call-answer-video"
    const val DECLINE = "call-decline"
    const val HANG_UP = "call-hang-up"
    const val MUTE = "call-mute"
    const val VIDEO = "call-video"
    const val MORE = "call-more"
    const val SAVER = "call-saver"
    const val NOISE = "call-noise"
    const val CAPTIONS = "call-captions"
    const val SHARE_SCREEN = "call-share-screen"
    const val WATCH = "call-watch"
    const val ADD = "call-add"
    const val ADD_FAILED = "call-add-failed"
    const val CONSENT = "call-video-consent"
    const val CONSENT_ACCEPT = "call-video-consent-accept"
    const val CONSENT_AUDIO_ONLY = "call-video-consent-audio-only"
    const val VIDEO_PENDING = "call-video-pending"
    const val STOP_SHARING = "call-stop-sharing"
    const val CAPTIONS_OVERLAY = "call-captions-overlay"
    const val SHEET = "call-sheet"
    const val TELEMETRY = "call-telemetry"
    const val SIGNAL_BADGE = "call-signal-badge"
    const val WEAK_SIGNAL = "call-weak-signal"

    fun route(route: AudioRoute) = "call-route-${route.name}"
    fun noise(mode: NoiseSuppressionMode) = "call-noise-${mode.name}"
}

/** Red gel to refuse, green gel to pick up. A video call can also be answered with the camera already on. */
@Composable
internal fun IncomingCallControls(model: CallScreenUiModel, onAnswer: (Boolean) -> Unit, onDecline: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.Top,
    ) {
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.CallDecline),
            label = stringResource(R.string.call_action_decline),
            style = PebbleStyle.Danger,
            size = 84.dp,
            onClick = onDecline,
            modifier = Modifier.testTag(CallTestTags.DECLINE),
        )
        if (model.videoCall) {
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.VideoOn),
                label = stringResource(R.string.call_action_answer_video),
                size = 84.dp,
                style = PebbleStyle.Mine,
                onClick = { onAnswer(true) },
                modifier = Modifier.testTag(CallTestTags.ANSWER_VIDEO),
            )
        }
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.CallAccept),
            label = stringResource(R.string.call_action_answer),
            style = PebbleStyle.Accept,
            size = 84.dp,
            onClick = { onAnswer(false) },
            modifier = Modifier.testTag(CallTestTags.ANSWER),
        )
    }
}

/** Everything a call can do besides being one. The tools rise out of "more" and go back when it is pressed again. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CallTools(content: @Composable () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalArrangement = Arrangement.spacedBy(14.dp),
        maxItemsInEachRow = TOOLS_PER_ROW,
    ) { content() }
}

@Composable
internal fun OneToOneTools(
    model: CallScreenUiModel,
    captions: CaptionsUiModel,
    actions: ActiveCallActions,
    onNoiseSheet: () -> Unit,
    onInteract: () -> Unit,
) {
    fun then(action: () -> Unit): () -> Unit = {
        onInteract()
        action()
    }
    val live = model.stage == CallStage.LIVE
    CallTools {
        CallTool(
            icon = AetherIcon.Wave,
            label = stringResource(noiseLabel(model.noiseMode)),
            description = stringResource(R.string.call_noise_chip_description, stringResource(noiseLabel(model.noiseMode))),
            active = model.noiseMode != NoiseSuppressionMode.STANDARD,
            onClick = then { actions.onNoiseMode(model.noiseMode.next()) },
            onLongClick = then(onNoiseSheet),
            longClickLabel = stringResource(R.string.call_noise_title),
            tag = CallTestTags.NOISE,
        )
        CallTool(
            icon = AetherIcon.Caption,
            label = stringResource(R.string.call_action_captions),
            active = captions.enabled,
            onClick = then(actions.onToggleCaptions),
            tag = CallTestTags.CAPTIONS,
        )
        CallTool(
            icon = AetherIcon.ScreenShare,
            label = stringResource(R.string.call_action_share_screen),
            active = model.screenSharing,
            enabled = live || model.stage == CallStage.RECONNECTING,
            onClick = then(actions.onShareScreen),
            tag = CallTestTags.SHARE_SCREEN,
        )
        CallTool(
            icon = AetherIcon.Play,
            label = stringResource(R.string.call_action_watch),
            description = stringResource(R.string.call_action_watch_description),
            enabled = live,
            onClick = then(actions.onWatchTogether),
            tag = CallTestTags.WATCH,
        )
        CallTool(
            icon = AetherIcon.PersonAdd,
            label = stringResource(R.string.call_action_add),
            description = stringResource(R.string.call_add_title),
            enabled = live,
            onClick = then(actions.onAddPerson),
            tag = CallTestTags.ADD,
        )
        CallTool(
            icon = AetherIcon.Drop,
            label = stringResource(R.string.call_action_saver),
            active = model.audioOnlySaver,
            onClick = then(actions.onToggleSaver),
            tag = CallTestTags.SAVER,
        )
    }
}

/** One tool of a call: what it is, whether it is on, and optionally a longer press for its choices. */
@Composable
internal fun CallTool(
    icon: AetherIcon,
    label: String,
    onClick: () -> Unit,
    tag: String,
    description: String = label,
    active: Boolean = false,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
) {
    val state = onOffState(active)
    CallControlButton(
        glyph = CallGlyph.Aether(icon),
        label = label,
        description = description,
        style = when {
            active -> PebbleStyle.Mine
            LocalOverVideo.current -> PebbleStyle.Glass
            else -> PebbleStyle.Quiet
        },
        enabled = enabled,
        size = 54.dp,
        onClick = onClick,
        onLongClick = onLongClick,
        onLongClickLabel = longClickLabel,
        modifier = Modifier.widthIn(min = 92.dp).riseIn().testTag(tag).semantics { stateDescription = state },
    )
}

/** The other side wants to turn on video: two answers, both of them fine. */
@Composable
internal fun VideoUpgradeConsent(
    fromName: String,
    onAccept: () -> Unit,
    onAudioOnly: () -> Unit,
    modifier: Modifier = Modifier,
    /** The peer asks to show its screen, not to turn on the cameras. */
    screen: Boolean = false,
) {
    AetherTray(
        modifier = modifier.padding(horizontal = 20.dp).widthIn(max = 420.dp).testTag(CallTestTags.CONSENT),
        matter = AetherTheme.matter.raised,
    ) {
        Column(
            Modifier.padding(22.dp).semantics { liveRegion = LiveRegionMode.Assertive },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(if (screen) R.string.call_share_request else R.string.call_video_request, fromName),
                style = AetherTheme.typography.title,
                color = AetherTheme.colors.ink,
            )
            Text(
                stringResource(if (screen) R.string.call_share_request_body else R.string.call_video_request_body),
                style = AetherTheme.typography.bodySmall,
                color = AetherTheme.colors.inkSecondary,
            )
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AetherQuietButton(
                    text = stringResource(R.string.call_video_audio_only),
                    onClick = onAudioOnly,
                    modifier = Modifier.weight(1f).testTag(CallTestTags.CONSENT_AUDIO_ONLY),
                )
                AetherButton(
                    text = stringResource(R.string.call_video_accept),
                    onClick = onAccept,
                    modifier = Modifier.weight(1f).testTag(CallTestTags.CONSENT_ACCEPT),
                )
            }
        }
    }
}

/** A state of the call worth reading once: a weak signal, a pending question. */
@Composable
internal fun StatusPill(text: String, tag: String, modifier: Modifier = Modifier) {
    CallNote(text, modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag(tag))
}

/** While the screen is shared, the way to stop is always in reach. */
@Composable
internal fun StopSharingPill(onStop: () -> Unit, modifier: Modifier = Modifier) {
    AetherButton(
        text = stringResource(R.string.call_stop_sharing),
        onClick = onStop,
        role = ButtonRole.Danger,
        modifier = modifier.testTag(CallTestTags.STOP_SHARING),
    )
}

/** What the other side is saying, written out on this phone; the text never leaves it. */
@Composable
internal fun CaptionsOverlay(captions: CaptionsUiModel, onInstallModel: () -> Unit, modifier: Modifier = Modifier) {
    if (!captions.enabled) return
    AetherTray(
        modifier = modifier
            .padding(horizontal = 20.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(CallTestTags.CAPTIONS_OVERLAY),
        matter = if (LocalOverVideo.current) AetherTheme.matter.glass else AetherTheme.matter.theirs,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when (captions.status) {
                CaptionStatus.RUNNING -> if (captions.lines.isEmpty()) {
                    CaptionText(stringResource(R.string.call_captions_listening), secondary = true)
                } else {
                    captions.lines.forEach { CaptionText(it, secondary = false) }
                }
                CaptionStatus.STARTING -> CaptionText(stringResource(R.string.call_captions_starting), secondary = true)
                CaptionStatus.NEEDS_MODEL -> {
                    CaptionText(stringResource(R.string.call_captions_needs_model), secondary = true)
                    AetherButton(text = stringResource(R.string.call_captions_download), onClick = onInstallModel)
                }
                CaptionStatus.DOWNLOADING -> {
                    CaptionText(stringResource(R.string.call_captions_downloading), secondary = true)
                    AetherMeter(progress = captions.downloadProgress ?: 0f, modifier = Modifier.fillMaxWidth())
                }
                CaptionStatus.UNAVAILABLE -> CaptionText(stringResource(R.string.call_captions_unavailable), secondary = true)
                CaptionStatus.OFF -> Unit
            }
        }
    }
}

@Composable
private fun CaptionText(text: String, secondary: Boolean) {
    Text(
        text = text,
        style = AetherTheme.typography.body,
        color = if (secondary) AetherTheme.colors.inkSecondary else AetherTheme.colors.ink,
    )
}

private const val TOOLS_PER_ROW = 3
