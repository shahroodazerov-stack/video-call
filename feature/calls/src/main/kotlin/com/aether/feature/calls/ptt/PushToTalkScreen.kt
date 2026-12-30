package com.aether.feature.calls.ptt

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.spatial.KintsugiOrb
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherMeshGradient
import com.aether.feature.calls.R
import com.aether.feature.calls.active.CallMeshColors
import com.aether.feature.calls.ui.CallColors
import com.aether.feature.calls.ui.CallDarkMediaScope
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.CallGlyphIcon

object PttTestTags {
    const val BUTTON = "ptt-button"
    const val STATUS = "ptt-status"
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
 * Walkie-talkie screen («آتلیه فیروزه و بلور»): dramatic sculpted 3D [KintsugiOrb] central talk sphere with weighted
 * spring press and haptic voice lock. Accessibility services get a click action that toggles talking.
 */
@Composable
fun PushToTalkScreen(model: PttScreenModel, onPress: () -> Unit, onRelease: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    CallDarkMediaScope {
        Box(modifier.fillMaxSize().background(PttBasaltVoid)) {
            AetherMeshGradient(Modifier.fillMaxSize(), colors = CallMeshColors)
            Column(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                PttTopBar(onBack = onBack)
                Spacer(Modifier.weight(0.85f))
                Text(
                    text = statusText(model),
                    style = AetherTheme.typography.headline,
                    color = CallColors.OnMedia,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .padding(horizontal = 32.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag(PttTestTags.STATUS),
                )
                if (model.busy) {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.ptt_busy), style = AetherTheme.typography.bodySmall, color = CallColors.ChampagneGold)
                }
                Spacer(Modifier.height(40.dp))
                TalkButton(model, onPress, onRelease)
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PttTopBar(onBack: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
        AetherGlassSurface(
            shape = CircleShape,
            tint = CallColors.SmokedGlassTint,
            border = CallColors.ChampagneGoldHairline,
            shadowElevation = 10.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AetherOrbButton(
                    onClick = onBack,
                    contentDescription = stringResource(R.string.ptt_leave),
                    size = 40.dp,
                    style = OrbStyle.SmokedGlass,
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = null,
                        tint = CallColors.ChampagneGold,
                        modifier = Modifier.size(19.dp),
                    )
                }
                Text(
                    stringResource(R.string.ptt_title),
                    style = AetherTheme.typography.titleSmall,
                    color = CallColors.OnMedia,
                    modifier = Modifier.semantics { heading() },
                )
            }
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
private fun TalkButton(model: PttScreenModel, onPress: () -> Unit, onRelease: () -> Unit) {
    val enabled = model.phase == PttPhase.IDLE || model.phase == PttPhase.LOCAL_TALKING
    val talking = model.phase == PttPhase.LOCAL_TALKING
    val remoteTalking = model.phase == PttPhase.REMOTE_TALKING
    val press by rememberUpdatedState(onPress)
    val release by rememberUpdatedState(onRelease)
    val haptics = AetherTheme.haptics
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val scale by animateFloatAsState(
        targetValue = if (talking) PRESSED_SCALE else 1f,
        animationSpec = motion.tactilePress(),
        label = "ptt-scale",
    )
    val primaryGem by animateColorAsState(
        targetValue = when {
            talking -> CallColors.Emerald
            enabled -> PttIdlePrimary
            remoteTalking -> PttRemotePrimary
            else -> PttDisabledPrimary
        },
        label = "ptt-primary",
    )
    val deepGem by animateColorAsState(
        targetValue = when {
            talking -> CallColors.TurquoiseDeep
            enabled -> PttIdleDeep
            else -> PttDisabledDeep
        },
        label = "ptt-deep",
    )
    val description = stringResource(R.string.ptt_button_description)
    val stateLabel = statusText(model)
    val holdLabel = stringResource(R.string.ptt_hold)

    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(
            modifier = Modifier
                .size(216.dp)
                .scale(scale)
                .aetherTactilePress(
                    enabled = enabled,
                    spec = PttTactileSpec,
                    causticColor = CallColors.Emerald,
                )
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures(
                        onPress = {
                            haptics.onVoiceLock()
                            press()
                            tryAwaitRelease()
                            haptics.onMechanicalDetent()
                            release()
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
                            haptics.onMechanicalDetent()
                            release()
                        } else {
                            haptics.onVoiceLock()
                            press()
                        }
                        true
                    }
                }
                .testTag(PttTestTags.BUTTON),
            contentAlignment = Alignment.Center,
        ) {
            KintsugiOrb(
                modifier = Modifier.fillMaxSize(),
                primaryColor = primaryGem,
                deepColor = deepGem,
                goldColor = if (enabled || remoteTalking) CallColors.ChampagneGold else PttMutedBronze,
                showOrbitalRing = enabled || remoteTalking,
                interactiveTilt = !eco,
            ) {
                CallGlyphIcon(
                    glyph = CallGlyph.Aether(AetherIcon.Mic),
                    tint = when {
                        talking -> Color.White
                        enabled -> CallColors.ChampagneGold
                        else -> CallColors.OnMediaSecondary.copy(alpha = 0.55f)
                    },
                    size = 54.dp,
                )
            }
        }
        if (!eco) {
            PttFloorGlow(
                tint = if (talking) CallColors.Emerald else CallColors.ChampagneGold,
                alpha = if (talking) 0.30f else 0.14f,
                modifier = Modifier.size(width = 160.dp, height = 20.dp),
            )
        }
        Text(holdLabel, style = AetherTheme.typography.label, color = CallColors.OnMediaSecondary)
    }
}

@Composable
private fun PttFloorGlow(tint: Color, alpha: Float, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val radius = (size.width * 0.5f).coerceAtLeast(1f)
        drawOval(
            brush = Brush.radialGradient(
                0.0f to tint.copy(alpha = alpha),
                0.6f to tint.copy(alpha = alpha * 0.3f),
                1.0f to Color.Transparent,
                center = Offset(size.width * 0.5f, size.height * 0.5f),
                radius = radius,
            ),
        )
    }
}

private val PttTactileSpec = TactilePressSpec(
    pressedScale = 0.955f,
    maxTiltDegrees = 6.5f,
    rippleMaxRadiusDp = 160f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CrystalPop,
)

private val PttBasaltVoid = Color(0xFF090C10)
private val PttIdlePrimary = Color(0xFF14666B)
private val PttIdleDeep = Color(0xFF0A2429)
private val PttRemotePrimary = Color(0xFF283240)
private val PttDisabledPrimary = Color(0xFF1E242E)
private val PttDisabledDeep = Color(0xFF0E1218)
private val PttMutedBronze = Color(0xFF7B6B4F)
private const val PRESSED_SCALE = 1.07f
