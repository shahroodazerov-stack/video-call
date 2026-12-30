package com.aether.feature.calls.active

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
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

/** Answer / decline 3D hardware orbs for an incoming call (video calls also offer "answer with video"). */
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
            style = OrbStyle.RubyDanger,
            haptic = HapticEvent.CallRubyEnd,
            size = 68.dp,
            onClick = onDecline,
            modifier = Modifier.testTag(CallTestTags.DECLINE),
        )
        if (model.videoCall) {
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.VideoOn),
                label = stringResource(R.string.call_action_answer_video),
                background = CallColors.Answer,
                style = OrbStyle.TurquoiseCrystal,
                haptic = HapticEvent.CrystalSendPop,
                size = 68.dp,
                onClick = { onAnswer(true) },
                modifier = Modifier.testTag(CallTestTags.ANSWER_VIDEO),
            )
        }
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.CallAccept),
            label = stringResource(R.string.call_action_answer),
            background = CallColors.Answer,
            style = OrbStyle.TurquoiseCrystal,
            haptic = HapticEvent.CrystalSendPop,
            size = 68.dp,
            onClick = { onAnswer(false) },
            modifier = Modifier.testTag(CallTestTags.ANSWER),
        )
    }
}

/** Secondary tools above the control dock: noise mode (1-tap), captions, screen share, Watch-Together and add. */
@Composable
internal fun CallToolsRow(
    model: CallScreenUiModel,
    captions: CaptionsUiModel,
    actions: ActiveCallActions,
    onNoiseSheet: () -> Unit,
    onInteract: () -> Unit = {},
) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CallTools(model, captions, actions, onNoiseSheet, onInteract)
        }
    }
}

@Composable
private fun CallTools(
    model: CallScreenUiModel,
    captions: CaptionsUiModel,
    actions: ActiveCallActions,
    onNoiseSheet: () -> Unit,
    onInteract: () -> Unit,
) {
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.GraphicEq),
        label = stringResource(noiseLabel(model.noiseMode)),
        description = stringResource(R.string.call_noise_chip_description, stringResource(noiseLabel(model.noiseMode))),
        active = model.noiseMode != NoiseSuppressionMode.STANDARD,
        onClick = {
            onInteract()
            actions.onNoiseMode(model.noiseMode.next())
        },
        onLongClick = {
            onInteract()
            onNoiseSheet()
        },
        longClickLabel = stringResource(R.string.call_noise_title),
        tag = CallTestTags.NOISE,
    )
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.ClosedCaption),
        label = stringResource(R.string.call_action_captions),
        description = stringResource(R.string.call_action_captions),
        active = captions.enabled,
        onClick = {
            onInteract()
            actions.onToggleCaptions()
        },
        tag = CallTestTags.CAPTIONS,
    )
    ToolChip(
        glyph = CallGlyph.Aether(AetherIcon.ScreenShare),
        label = stringResource(R.string.call_action_share_screen),
        description = stringResource(R.string.call_action_share_screen),
        active = model.screenSharing,
        enabled = model.stage == CallStage.LIVE || model.stage == CallStage.RECONNECTING,
        onClick = {
            onInteract()
            actions.onShareScreen()
        },
        tag = CallTestTags.SHARE_SCREEN,
    )
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.Movie),
        label = stringResource(R.string.call_action_watch),
        description = stringResource(R.string.call_action_watch_description),
        active = false,
        enabled = model.stage == CallStage.LIVE,
        onClick = {
            onInteract()
            actions.onWatchTogether()
        },
        tag = CallTestTags.WATCH,
    )
    ToolChip(
        glyph = CallGlyph.Vector(Icons.Rounded.PersonAdd),
        label = stringResource(R.string.call_action_add),
        description = stringResource(R.string.call_add_title),
        active = false,
        enabled = model.stage == CallStage.LIVE,
        onClick = {
            onInteract()
            actions.onAddPerson()
        },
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
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrast = LocalAetherHighContrast.current
    val tint = if (active) Color.White else CallColors.OnMedia
    val iconTint = if (active) Color.White else CallColors.ChampagneGold
    val stateOn = stringResource(R.string.call_state_on)
    val stateOff = stringResource(R.string.call_state_off)
    val chipShape = CircleShape
    val surfaceModifier = if (active) {
        Modifier.opticalCrystalSurface(
            shape = chipShape,
            startColor = CallColors.TurquoiseDeep,
            endColor = CallColors.ActiveTint,
            specularColor = CallColors.ChampagneGold,
            causticColor = CallColors.Emerald,
            light = light,
            eco = eco,
            highContrastBorder = if (highContrast) Color.White else CallColors.ChampagneGold.copy(alpha = 0.45f),
            elevationGlowAlpha = 0.20f,
        )
    } else {
        Modifier.carvedCeramicSurface(
            shape = chipShape,
            surfaceColor = CallColors.SmokedChipTint,
            elevatedTint = Color(0xB319202B),
            bevelLightColor = CallColors.ChampagneGold.copy(alpha = 0.34f),
            bevelShadowColor = Color(0x88040609),
            light = light,
            eco = eco,
            highContrastBorder = if (highContrast) Color.White else CallColors.ChampagneGold.copy(alpha = 0.26f),
        )
    }
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else DISABLED_CHIP_ALPHA)
            .aetherTactilePress(
                enabled = enabled,
                spec = ToolChipTactileSpec,
                causticColor = if (active) CallColors.Emerald else CallColors.ChampagneGold,
            )
            .then(surfaceModifier)
            .clip(chipShape)
            .combinedClickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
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
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CallGlyphIcon(glyph, tint = iconTint, size = 16.dp)
        Text(label, style = AetherTheme.typography.labelSmall, color = tint, maxLines = 1)
    }
}

/** Phase 150 consent prompt: "Alex wants to turn on video — Accept / Audio only". */
@Composable
internal fun VideoUpgradeConsent(
    fromName: String,
    onAccept: () -> Unit,
    onAudioOnly: () -> Unit,
    modifier: Modifier = Modifier,
    /** The peer asks to show its screen, not to turn on the cameras. */
    screen: Boolean = false,
) {
    AetherGlassSurface(
        modifier = modifier.padding(horizontal = 20.dp).widthIn(max = 420.dp).testTag(CallTestTags.CONSENT),
        shape = RoundedCornerShape(28.dp),
        tint = CallColors.SmokedGlassTint,
        border = CallColors.ChampagneGoldHairline,
        shadowElevation = 20.dp,
    ) {
        Column(Modifier.padding(20.dp).semantics { liveRegion = LiveRegionMode.Assertive }) {
            Text(
                stringResource(if (screen) R.string.call_share_request else R.string.call_video_request, fromName),
                style = AetherTheme.typography.title,
                color = CallColors.OnMedia,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(if (screen) R.string.call_share_request_body else R.string.call_video_request_body),
                style = AetherTheme.typography.bodySmall,
                color = CallColors.OnMediaSecondary,
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PillButton(
                    text = stringResource(R.string.call_video_audio_only),
                    container = CallColors.SmokedChipTint,
                    content = CallColors.OnMedia,
                    onClick = onAudioOnly,
                    modifier = Modifier.weight(1f).testTag(CallTestTags.CONSENT_AUDIO_ONLY),
                )
                PillButton(
                    text = stringResource(R.string.call_video_accept),
                    container = CallColors.Answer,
                    content = Color.White,
                    onClick = onAccept,
                    crystal = true,
                    modifier = Modifier.weight(1f).testTag(CallTestTags.CONSENT_ACCEPT),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PillButton(
    text: String,
    container: Color,
    content: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    crystal: Boolean = false,
    haptic: HapticEvent = if (crystal) HapticEvent.CrystalSendPop else HapticEvent.CeramicTap,
) {
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrast = LocalAetherHighContrast.current
    val surfaceMod = if (crystal) {
        Modifier.opticalCrystalSurface(
            shape = CircleShape,
            startColor = lerp(container, Color.Black, 0.24f),
            endColor = container,
            specularColor = CallColors.ChampagneGold,
            causticColor = container,
            light = light,
            eco = eco,
            highContrastBorder = if (highContrast) Color.White else CallColors.ChampagneGold.copy(alpha = 0.45f),
            elevationGlowAlpha = 0.24f,
        )
    } else {
        Modifier.carvedCeramicSurface(
            shape = CircleShape,
            surfaceColor = container,
            elevatedTint = lerp(container, Color.White, 0.08f),
            bevelLightColor = CallColors.ChampagneGold.copy(alpha = 0.34f),
            bevelShadowColor = Color(0x80040609),
            light = light,
            eco = eco,
            highContrastBorder = if (highContrast) Color.White else CallColors.ChampagneGold.copy(alpha = 0.28f),
        )
    }
    Box(
        modifier
            .heightIn(min = 48.dp)
            .aetherTactilePress(
                enabled = true,
                spec = TactilePressSpec(
                    pressedScale = 0.96f,
                    maxTiltDegrees = 4.0f,
                    rippleMaxRadiusDp = 112f,
                    hapticEvent = haptic,
                    sound = if (crystal) TactileSound.CrystalPop else TactileSound.CeramicClick,
                ),
                causticColor = if (crystal) container else CallColors.ChampagneGold,
            )
            .then(surfaceMod)
            .clip(CircleShape)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .semantics { role = Role.Button }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = AetherTheme.typography.label,
            color = content,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Calm smoked-glass status pill (escalation pending / declined, weak signal). */
@Composable
internal fun StatusPill(text: String, tag: String, modifier: Modifier = Modifier, tone: Color = CallColors.ChampagneGold) {
    AetherGlassSurface(
        modifier = modifier
            .padding(top = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(tag),
        shape = CircleShape,
        tint = CallColors.SmokedGlassTint,
        border = CallColors.ChampagneGold.copy(alpha = 0.36f),
        shadowElevation = 8.dp,
    ) {
        Text(
            text = text,
            style = AetherTheme.typography.labelSmall,
            color = tone,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

/** Phase 155: floating sculpted ruby "Stop sharing" pill while presenting. */
@Composable
internal fun StopSharingPill(onStop: () -> Unit, modifier: Modifier = Modifier) {
    PillButton(
        text = stringResource(R.string.call_stop_sharing),
        container = CallColors.HangUp,
        content = Color.White,
        onClick = onStop,
        crystal = true,
        haptic = HapticEvent.CallRubyEnd,
        modifier = modifier.testTag(CallTestTags.STOP_SHARING),
    )
}

/** Phase 157: floating smoked-glass on-device captions ribbon above the controls (text never leaves the device). */
@Composable
internal fun CaptionsOverlay(captions: CaptionsUiModel, onInstallModel: () -> Unit, modifier: Modifier = Modifier) {
    if (!captions.enabled) return
    AetherGlassSurface(
        modifier = modifier
            .padding(horizontal = 20.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(CallTestTags.CAPTIONS_OVERLAY),
        shape = RoundedCornerShape(20.dp),
        tint = Color(0xB80C1016),
        border = CallColors.ChampagneGold.copy(alpha = 0.32f),
        shadowElevation = 10.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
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
                        container = CallColors.Answer,
                        content = Color.White,
                        crystal = true,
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
}

@Composable
private fun CaptionText(text: String, secondary: Boolean) {
    Text(
        text = text,
        style = AetherTheme.typography.body,
        color = if (secondary) CallColors.OnMediaSecondary else CallColors.OnMedia,
    )
}

private val ToolChipTactileSpec = TactilePressSpec(
    pressedScale = 0.955f,
    maxTiltDegrees = 3.8f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private const val DISABLED_CHIP_ALPHA = 0.42f
