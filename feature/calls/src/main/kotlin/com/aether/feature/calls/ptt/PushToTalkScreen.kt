package com.aether.feature.calls.ptt

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherHeader
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.DarkStudio
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.BubbleMotion
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.rememberChatter

object PttTestTags {
    const val BUTTON = "ptt-button"
    const val STATUS = "ptt-status"
    const val LEAVE = "ptt-leave"
}

@Composable
fun PushToTalkRoute(chatId: String, onBack: () -> Unit, viewModel: PushToTalkViewModel = hiltViewModel()) {
    LaunchedEffect(chatId) { viewModel.join(chatId) }
    val model by viewModel.state.collectAsStateWithLifecycle()
    PushToTalkScreen(
        model = model,
        onPress = viewModel::press,
        onRelease = viewModel::release,
        onBack = {
            viewModel.leave()
            onBack()
        },
    )
}

/**
 * The walkie-talkie: one bubble to hold. While you talk it gives way under the thumb and trembles; while somebody else
 * has the line it shakes with them and cannot be pressed. For accessibility services a click starts and stops talking.
 */
@Composable
fun PushToTalkScreen(model: PttScreenModel, onPress: () -> Unit, onRelease: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    DarkStudio {
        val colors = AetherTheme.colors
        Column(
            modifier.fillMaxSize().background(colors.canvas).statusBarsPadding().navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AetherHeader(
                title = stringResource(R.string.ptt_title),
                onBack = onBack,
                backModifier = Modifier.testTag(PttTestTags.LEAVE),
            )
            Spacer(Modifier.weight(0.5f))
            Text(
                text = statusText(model),
                style = AetherTheme.typography.headline,
                color = colors.ink,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(horizontal = 32.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag(PttTestTags.STATUS),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (model.busy) stringResource(R.string.ptt_busy) else "",
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
            )
            Spacer(Modifier.height(28.dp))
            TalkBubble(model, onPress, onRelease)
            Spacer(Modifier.height(24.dp))
            Text(stringResource(R.string.ptt_hold), style = AetherTheme.typography.label, color = colors.inkSecondary)
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun statusText(model: PttScreenModel): String = when (model.phase) {
    PttPhase.JOINING -> stringResource(R.string.ptt_connecting)
    PttPhase.UNAVAILABLE -> stringResource(R.string.ptt_unavailable)
    PttPhase.IDLE -> stringResource(R.string.ptt_free)
    PttPhase.LOCAL_TALKING -> stringResource(R.string.ptt_talking)
    PttPhase.REMOTE_TALKING -> stringResource(R.string.ptt_listening, model.talkerName ?: stringResource(R.string.ptt_someone))
}

@Composable
private fun TalkBubble(model: PttScreenModel, onPress: () -> Unit, onRelease: () -> Unit) {
    val talking = model.phase == PttPhase.LOCAL_TALKING
    val enabled = talking || model.phase == PttPhase.IDLE
    val someoneTalks = talking || model.phase == PttPhase.REMOTE_TALKING
    val start by rememberUpdatedState(onPress)
    val stop by rememberUpdatedState(onRelease)
    val haptics = AetherTheme.haptics
    val description = stringResource(R.string.ptt_button_description)
    val stateLabel = statusText(model)
    val holdLabel = stringResource(R.string.ptt_hold)
    val press = rememberPress()
    val swell by animateFloatAsState(if (talking) TALKING_SCALE else 1f, AetherTheme.motion.bubblePop(), label = "talk-swell")
    Box(contentAlignment = Alignment.Center) {
        if (enabled) BubbleSatellites(around = TALK_BUBBLE)
        Box(
            modifier = Modifier
                .size(TALK_BUBBLE)
                .graphicsLayer {
                    scaleX = swell
                    scaleY = swell
                    alpha = if (enabled || someoneTalks) 1f else IDLE_ALPHA
                }
                .squish(press, enabled = enabled, give = Give(depth = 1f, stretch = 1.4f), haptic = null, sound = null)
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures(
                        onPress = {
                            haptics.onVoiceLock()
                            start()
                            tryAwaitRelease()
                            haptics.perform(HapticEvent.Detent)
                            stop()
                        },
                    )
                }
                .semantics {
                    role = Role.Button
                    contentDescription = description
                    stateDescription = stateLabel
                    onClick(holdLabel) {
                        if (!enabled) return@onClick false
                        if (talking) {
                            haptics.perform(HapticEvent.Detent)
                            stop()
                        } else {
                            haptics.onVoiceLock()
                            start()
                        }
                        true
                    }
                }
                .testTag(PttTestTags.BUTTON)
                .soapBubble(
                    flowing = enabled || someoneTalks,
                    seed = 5.2f,
                    press = press,
                    motion = if (someoneTalks) rememberChatter() else BubbleMotion.Still,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                AetherIcon.Mic.image,
                contentDescription = null,
                tint = if (enabled || someoneTalks) AetherTheme.colors.ink else AetherTheme.colors.inkTertiary,
                modifier = Modifier.size(64.dp),
            )
        }
    }
}

private val TALK_BUBBLE = 272.dp
private const val TALKING_SCALE = 1.08f
private const val IDLE_ALPHA = 0.45f
