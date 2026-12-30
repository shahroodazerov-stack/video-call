package com.aether.feature.calls.permission

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.aether.core.common.log.SafeLogger
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.calls.R

/**
 * From Android 14 the user (or the store) decides whether an app may cover the lock screen. Without it an incoming call
 * on a locked phone is only a notification, so the app asks for it where calls are concerned.
 */
object FullScreenCalls {
    fun allowed(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
        context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() != false

    fun openSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val app = Uri.fromParts("package", context.packageName, null)
        try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app))
        } catch (e: ActivityNotFoundException) {
            SafeLogger.w("FullScreenCalls", e) { "no full-screen setting; opening the app's settings" }
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
        }
    }
}

/** Whether calls may cover the lock screen, read again whenever the user comes back from the settings. */
@Composable
private fun rememberFullScreenCallsAllowed(): Boolean {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(FullScreenCalls.allowed(context)) }
    LifecycleResumeEffect(context) {
        allowed = FullScreenCalls.allowed(context)
        onPauseOrDispose {}
    }
    return allowed
}

/** Explains the missing permission above the call list for as long as it is missing. */
@Composable
fun FullScreenCallsCard(modifier: Modifier = Modifier) {
    if (rememberFullScreenCallsAllowed()) return
    val context = LocalContext.current
    val colors = AetherTheme.colors
    AetherTray(modifier = modifier.fillMaxWidth().testTag(FULL_SCREEN_CARD_TAG)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.full_screen_title), style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
            Text(stringResource(R.string.full_screen_body), style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            AetherTextButton(
                onClick = { FullScreenCalls.openSettings(context) },
                role = TextButtonRole.Primary,
                modifier = Modifier.padding(top = 6.dp),
            ) { Text(stringResource(R.string.full_screen_allow)) }
        }
    }
}

/** Asks once, when [ask] turns true; [onAsked] records that it did. */
@Composable
fun FullScreenCallsPrompt(ask: Boolean, onAsked: () -> Unit) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(ask) {
        if (!ask || FullScreenCalls.allowed(context)) return@LaunchedEffect
        open = true
        onAsked()
    }
    if (!open) return
    AetherDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.full_screen_title)) },
        text = { Text(stringResource(R.string.full_screen_body)) },
        confirmButton = {
            AetherTextButton(role = TextButtonRole.Primary, onClick = {
                open = false
                FullScreenCalls.openSettings(context)
            }) { Text(stringResource(R.string.full_screen_allow)) }
        },
        dismissButton = { AetherTextButton(onClick = { open = false }) { Text(stringResource(R.string.full_screen_later)) } },
    )
}

internal const val FULL_SCREEN_CARD_TAG = "full-screen-calls"
