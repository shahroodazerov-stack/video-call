package com.aether.app.ui

import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.withResumed
import com.aether.app.R
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.spatial.KintsugiOrb
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.security.APP_LOCK_AUTHENTICATORS
import com.aether.feature.settings.security.canUseAppLock

/** Covers the whole app while it is locked; asks to unlock as soon as it is on screen. */
@Composable
fun AppLockScreen(activity: FragmentActivity, onUnlocked: () -> Unit) {
    val title = stringResource(R.string.app_lock_title)
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = LocalSpatialLight.current
    LaunchedEffect(activity) { activity.lifecycle.withResumed { unlock(activity, title, onUnlocked) } }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .lockStudioAtmosphere(
                causticColor = colors.causticGlow,
                specularColor = colors.specularHighlight,
                isDark = colors.isDark,
                light = light,
                enabled = !eco,
            )
            .padding(horizontal = 24.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 400.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            KintsugiOrb(
                modifier = Modifier.size(136.dp),
                primaryColor = colors.outgoingBubbleEnd,
                deepColor = colors.outgoingBubbleStart,
                goldColor = colors.specularHighlight,
                showOrbitalRing = true,
                interactiveTilt = true,
            ) {
                Icon(
                    imageVector = AetherIcons.LockShield,
                    contentDescription = null,
                    tint = colors.onOutgoingBubble,
                    modifier = Modifier.size(34.dp),
                )
            }
            AetherCeramicCard(
                modifier = Modifier.fillMaxWidth(),
                elevated = true,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = title,
                        style = AetherTheme.typography.headline,
                        color = colors.ink,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { heading() },
                    )
                    AetherCrystalButton(
                        text = stringResource(R.string.app_lock_unlock),
                        onClick = { unlock(activity, title, onUnlocked) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

private fun Modifier.lockStudioAtmosphere(
    causticColor: Color,
    specularColor: Color,
    isDark: Boolean,
    light: SpatialLightState,
    enabled: Boolean,
): Modifier {
    if (!enabled) return this
    return drawWithCache {
        val causticAlpha = if (isDark) CAUSTIC_WASH_DARK_ALPHA else CAUSTIC_WASH_LIGHT_ALPHA
        val goldAlpha = if (isDark) GOLD_WASH_DARK_ALPHA else GOLD_WASH_LIGHT_ALPHA
        val keyCenter = Offset(
            x = size.width * (0.5f + light.tiltX.coerceIn(-1f, 1f) * LIGHT_DRIFT_X),
            y = size.height * (0.30f + light.tiltY.coerceIn(-1f, 1f) * LIGHT_DRIFT_Y),
        )
        val causticRadius = (size.minDimension * 0.85f).coerceAtLeast(1f)
        val causticBrush = Brush.radialGradient(
            0.0f to causticColor.copy(alpha = causticAlpha),
            0.55f to causticColor.copy(alpha = causticAlpha * 0.30f),
            1.0f to Color.Transparent,
            center = keyCenter,
            radius = causticRadius,
        )
        val goldCenter = Offset(size.width * 0.5f, size.height * 0.68f)
        val goldRadius = (size.minDimension * 0.72f).coerceAtLeast(1f)
        val goldBrush = Brush.radialGradient(
            0.0f to specularColor.copy(alpha = goldAlpha),
            1.0f to Color.Transparent,
            center = goldCenter,
            radius = goldRadius,
        )
        onDrawBehind {
            drawRect(brush = causticBrush)
            drawRect(brush = goldBrush)
        }
    }
}

private fun unlock(activity: FragmentActivity, title: String, onUnlocked: () -> Unit) {
    // With the phone's screen lock removed there is nothing to ask for, and refusing would shut the owner out.
    if (!canUseAppLock(activity)) return onUnlocked()
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onUnlocked()
    }
    BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback).authenticate(
        BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(APP_LOCK_AUTHENTICATORS)
            .build(),
    )
}

private const val CAUSTIC_WASH_DARK_ALPHA = 0.14f
private const val CAUSTIC_WASH_LIGHT_ALPHA = 0.08f
private const val GOLD_WASH_DARK_ALPHA = 0.06f
private const val GOLD_WASH_LIGHT_ALPHA = 0.05f
private const val LIGHT_DRIFT_X = 0.12f
private const val LIGHT_DRIFT_Y = 0.08f
