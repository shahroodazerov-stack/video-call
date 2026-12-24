package com.aether.feature.calls.active

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.captions.CaptionStatus
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallColors
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.CallGlyphIcon

/** Stable test tags of the call screens. */
object CallTestTags {
    const val ANSWER = "call-answer"
    const val ANSWER_VIDEO = "call-answer-video"
    const val DECLINE = "call-decline"
    const val HANG_UP = "call-hang-up"
    const val MUTE = "call-mute"
    const val VIDEO = "call-video"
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

/** Answer / decline for an incoming call (video calls also offer "answer with video"). */
@Composable
internal fun IncomingCallControls(model: CallScreenUiModel, onAnswer: (Boolean) -> Unit, onDecline: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 32.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.Top,
    ) {
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.CallDecline),
            label = stringResource(R.string.call_action_decline),
            background = CallColors.HangUp,
            size = 72.dp,
            onClick = onDecline,
            modifier = Modifier.testTag(CallTestTags.DECLINE),
        )
        if (model.videoCall) {
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.VideoOn),
                label = stringResource(R.string.call_action_answer_video),
                background = CallColors.Answer,
                size = 72.dp,
                onClick = { onAnswer(true) },
                modifier = Modifier.testTag(CallTestTags.ANSWER_VIDEO),
            )
        }
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.CallAccept),
            label = stringResource(R.string.call_action_answer),
            background = CallColors.Answer,
            size = 72.dp,
            onClick = { onAnswer(false) },
            modifier = Modifier.testTag(CallTestTags.ANSWER),
        )
    }
}

/** Secondary tools above the control pill: noise mode (1-tap), captions, screen share and Watch-Together. */
@Composable
internal fun CallToolsRow(
    model: CallScreenUiModel,
    captions: CaptionsUiModel,
    actions: ActiveCallActions,
    onNoiseSheet: () -> Unit,
) {
    // Centred when the chips fit; scrolls sideways (instead of clipping the last chip) at large font scales.
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CallTools(model, captions, actions, onNoiseSheet)
        }
    }
}

@Composable
private fun CallTools(
    model: CallScreenUiModel,
    captions: CaptionsUiModel,
    actions: ActiveCallActions,
    onNoiseSheet: () -> Unit,
) {
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.GraphicEq),
        label = stringResource(noiseLabel(model.noiseMode)),
        description = stringResource(R.string.call_noise_chip_description, stringResource(noiseLabel(model.noiseMode))),
        active = model.noiseMode != NoiseSuppressionMode.STANDARD,
        onClick = { actions.onNoiseMode(model.noiseMode.next()) },
        onLongClick = onNoiseSheet,
        longClickLabel = stringResource(R.string.call_noise_title),
        tag = CallTestTags.NOISE,
    )
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.ClosedCaption),
        label = stringResource(R.string.call_action_captions),
        description = stringResource(R.string.call_action_captions),
        active = captions.enabled,
        onClick = actions.onToggleCaptions,
        tag = CallTestTags.CAPTIONS,
    )
    ToolChip(
        glyph = CallGlyph.Aether(AetherIcon.ScreenShare),
        label = stringResource(R.string.call_action_share_screen),
        description = stringResource(R.string.call_action_share_screen),
        active = model.screenSharing,
        enabled = model.stage == CallStage.LIVE || model.stage == CallStage.RECONNECTING,
        onClick = actions.onShareScreen,
        tag = CallTestTags.SHARE_SCREEN,
    )
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.Movie),
        label = stringResource(R.string.call_action_watch),
        description = stringResource(R.string.call_action_watch_description),
        active = false,
        enabled = model.stage == CallStage.LIVE,
        onClick = actions.onWatchTogether,
        tag = CallTestTags.WATCH,
    )
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.PersonAdd),
        label = stringResource(R.string.call_action_add),
        description = stringResource(R.string.call_add_title),
        active = false,
        enabled = model.stage == CallStage.LIVE,
        onClick = actions.onAddPerson,
        tag = CallTestTags.ADD,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ToolChip(
    glyph: CallGlyph,
    label: String,
    description: String,
    active: Boolean,
    onClick: () -> Unit,
    tag: String,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
) {
    val container = if (active) CallColors.ActiveTint else CallColors.GlassTint
    val tint = if (active) CallColors.OnActive else CallColors.OnMedia
    val stateOn = stringResource(R.string.call_state_on)
    val stateOff = stringResource(R.string.call_state_off)
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(container.copy(alpha = if (enabled) container.alpha else container.alpha * 0.4f))
            .combinedClickable(
                enabled = enabled,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = longClickLabel,
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = description
                stateDescription = if (active) stateOn else stateOff
            }
            .testTag(tag)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CallGlyphIcon(glyph, tint = tint.copy(alpha = if (enabled) 1f else 0.4f), size = 18.dp)
        Text(label, style = AetherTheme.typography.labelSmall, color = tint, maxLines = 1)
    }
}

/** Phase 150 consent prompt: "Alex wants to turn on video — Accept / Audio only". */
@Composable
internal fun VideoUpgradeConsent(fromName: String, onAccept: () -> Unit, onAudioOnly: () -> Unit, modifier: Modifier = Modifier) {
    AetherGlassSurface(
        modifier = modifier.padding(horizontal = 20.dp).widthIn(max = 420.dp).testTag(CallTestTags.CONSENT),
        shape = RoundedCornerShape(28.dp),
        tint = Color(0xB3141218),
        border = Color(0x33FFFFFF),
        shadowElevation = 16.dp,
    ) {
        Column(Modifier.padding(20.dp).semantics { liveRegion = LiveRegionMode.Assertive }) {
            Text(
                stringResource(R.string.call_video_request, fromName),
                style = AetherTheme.typography.title,
                color = CallColors.OnMedia,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.call_video_request_body),
                style = AetherTheme.typography.bodySmall,
                color = CallColors.OnMediaSecondary,
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PillButton(
                    text = stringResource(R.string.call_video_audio_only),
                    container = CallColors.GlassTint,
                    content = CallColors.OnMedia,
                    onClick = onAudioOnly,
                    modifier = Modifier.weight(1f).testTag(CallTestTags.CONSENT_AUDIO_ONLY),
                )
                PillButton(
                    text = stringResource(R.string.call_video_accept),
                    container = CallColors.Answer,
                    content = Color.White,
                    onClick = onAccept,
                    modifier = Modifier.weight(1f).testTag(CallTestTags.CONSENT_ACCEPT),
                )
            }
        }
    }
}

@Composable
internal fun PillButton(text: String, container: Color, content: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(container)
            .combinedClickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AetherTheme.typography.label, color = content, textAlign = TextAlign.Center, maxLines = 1)
    }
}

/** Calm status pill (escalation pending / declined, weak signal). */
@Composable
internal fun StatusPill(text: String, tag: String, modifier: Modifier = Modifier, tone: Color = Color(0xFFF5D08A)) {
    Box(
        modifier
            .padding(top = 4.dp)
            .clip(RoundedCornerShape(50))
            .background(Color(0x99141218))
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(tag),
    ) {
        Text(text, style = AetherTheme.typography.labelSmall, color = tone)
    }
}

/** Phase 155: floating red "Stop sharing" pill while presenting. */
@Composable
internal fun StopSharingPill(onStop: () -> Unit, modifier: Modifier = Modifier) {
    PillButton(
        text = stringResource(R.string.call_stop_sharing),
        container = CallColors.HangUp,
        content = Color.White,
        onClick = onStop,
        modifier = modifier.testTag(CallTestTags.STOP_SHARING),
    )
}

/** Phase 157: floating on-device captions above the controls (text never leaves the device). */
@Composable
internal fun CaptionsOverlay(captions: CaptionsUiModel, onInstallModel: () -> Unit, modifier: Modifier = Modifier) {
    if (!captions.enabled) return
    Column(
        modifier
            .padding(horizontal = 20.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xB3000000))
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(CallTestTags.CAPTIONS_OVERLAY),
        verticalArrangement = Arrangement.spacedBy(4.dp),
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
                PillButton(
                    text = stringResource(R.string.call_captions_download),
                    container = CallColors.GlassTint,
                    content = CallColors.OnMedia,
                    onClick = onInstallModel,
                )
            }
            CaptionStatus.DOWNLOADING -> {
                CaptionText(stringResource(R.string.call_captions_downloading), secondary = true)
                LinearProgressIndicator(
                    progress = { captions.downloadProgress ?: 0f },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = CallColors.Emerald,
                )
            }
            CaptionStatus.UNAVAILABLE -> CaptionText(stringResource(R.string.call_captions_unavailable), secondary = true)
            CaptionStatus.OFF -> Unit
        }
    }
}

@Composable
private fun CaptionText(text: String, secondary: Boolean) {
    Text(
        text = text,
        style = AetherTheme.typography.body,
        color = if (secondary) CallColors.OnMediaSecondary else CallColors.OnMedia,
    )
}
