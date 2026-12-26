package com.aether.app.ui

import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.withResumed
import com.aether.app.R
import com.aether.feature.settings.security.APP_LOCK_AUTHENTICATORS
import com.aether.feature.settings.security.canUseAppLock

/** Covers the whole app while it is locked; asks to unlock as soon as it is on screen. */
@Composable
fun AppLockScreen(activity: FragmentActivity, onUnlocked: () -> Unit) {
    val title = stringResource(R.string.app_lock_title)
    LaunchedEffect(activity) { activity.lifecycle.withResumed { unlock(activity, title, onUnlocked) } }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Button(onClick = { unlock(activity, title, onUnlocked) }) { Text(stringResource(R.string.app_lock_unlock)) }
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
