package com.aether.feature.calls.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.pip.CallBannerModel
import com.aether.feature.calls.R

/**
 * Phase 152: the pulsing Nishapur-turquoise optical-crystal "tap to return" bar shown inside Aether while a call runs
 * behind other screens. The pulse stops (solid bar) while reconnecting or on hold, and under reduced motion / eco mode.
 */
@Composable
fun OngoingCallBar(model: CallBannerModel, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val reduced = AetherTheme.motion.reducedMotion
    val light = LocalSpatialLight.current
    val highContrast = LocalAetherHighContrast.current
    val pulse = if (model.pulsing && !reduced && !eco) {
        val transition = rememberInfiniteTransition(label = "call-bar")
        val value by transition.animateFloat(
            initialValue = PULSE_MIN,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(PULSE_MS), RepeatMode.Reverse),
            label = "call-bar-pulse",
        )
        value
    } else {
        1f
    }
    val status = model.statusRes?.let { stringResource(it) } ?: model.status
    val description = stringResource(R.string.call_banner_description, model.peerName, status)
    val shape = RoundedCornerShape(24.dp)
    val rimBorder = if (highContrast) colors.ink else CallColors.ChampagneGold.copy(alpha = 0.45f)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .aetherTactilePress(
                enabled = true,
                spec = OngoingBarTactileSpec,
                causticColor = CallColors.Emerald,
            )
            .opticalCrystalSurface(
                shape = shape,
                startColor = CallColors.TurquoiseDeep,
                endColor = CallColors.Answer,
                specularColor = CallColors.ChampagneGold,
                causticColor = CallColors.Emerald,
                light = light,
                eco = eco,
                highContrastBorder = rimBorder,
                elevationGlowAlpha = 0.24f,
            )
            .clip(shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = description
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(10.dp).alpha(pulse).clip(CircleShape).background(CallColors.ChampagneGold))
        CallGlyphIcon(CallGlyph.Aether(if (model.video) AetherIcon.VideoOn else AetherIcon.Calls), tint = Color.White, size = 18.dp)
        Column(Modifier.weight(1f)) {
            Text(model.peerName, style = AetherTheme.typography.label, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.call_banner_return),
                style = AetherTheme.typography.labelSmall,
                color = Color(0xE6FFFFFF),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (model.muted) CallGlyphIcon(CallGlyph.Aether(AetherIcon.MicOff), tint = CallColors.ChampagneGold, size = 18.dp)
        Text(status, style = AetherTheme.typography.telemetry, color = CallColors.ChampagneGold)
    }
}

private val OngoingBarTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 3.5f,
    rippleMaxRadiusDp = 128f,
    hapticEvent = HapticEvent.CrystalSendPop,
    sound = TactileSound.CrystalPop,
)

private const val PULSE_MIN = 0.35f
private const val PULSE_MS = 900
