package com.aether.app.ui

import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.withResumed
import com.aether.app.R
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.FragileBubble
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.security.APP_LOCK_AUTHENTICATORS
import com.aether.feature.settings.security.canUseAppLock
import kotlinx.coroutines.launch

/**
 * Covers the whole app while it is locked, and asks to unlock as soon as it is on screen. Everything is sealed inside
 * one bubble: it can be pressed to ask again, and it bursts when the owner is recognised.
 */
@Composable
fun AppLockScreen(activity: FragmentActivity, onUnlocked: () -> Unit) {
    val title = stringResource(R.string.app_lock_title)
    val film = rememberFragileBubble()
    val scope = rememberCoroutineScope()
    val open: () -> Unit = {
        scope.launch {
            film.burst()
            onUnlocked()
        }
    }
    LaunchedEffect(activity) { activity.lifecycle.withResumed { unlock(activity, title, open) } }
    AppLockContent(film, onUnlock = { unlock(activity, title, open) })
}

@Composable
internal fun AppLockContent(film: FragileBubble, onUnlock: () -> Unit) {
    val colors = AetherTheme.colors
    val press = rememberPress()
    Column(
        modifier = Modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding().padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val room = minOf(maxWidth * SEAL_WIDTH, maxHeight * SEAL_HEIGHT, SEAL_MAX)
            BubbleSatellites(around = room)
            Box(
                Modifier
                    .size(room)
                    .squish(press, give = Give.Soft)
                    .soapBubble(flowing = true, seed = SEAL_SEED, press = press, motion = film)
                    .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onUnlock),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = AetherIcon.Lock.image,
                    contentDescription = stringResource(R.string.app_lock_unlock),
                    tint = colors.ink,
                    modifier = Modifier.size(room * SEAL_GLYPH),
                )
            }
        }
        SculptedText(stringResource(R.string.app_lock_title), size = 38.sp)
        Spacer(Modifier.height(28.dp))
        AetherButton(
            text = stringResource(R.string.app_lock_unlock),
            onClick = onUnlock,
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
        )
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

private const val SEAL_WIDTH = 0.78f
private const val SEAL_HEIGHT = 0.62f
private val SEAL_MAX = 340.dp
private const val SEAL_GLYPH = 0.22f
private const val SEAL_SEED = 7.4f
