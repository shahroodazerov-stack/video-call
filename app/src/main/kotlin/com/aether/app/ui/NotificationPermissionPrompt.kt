package com.aether.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.aether.core.database.prefs.NotificationPreferencesRepository
import com.aether.feature.calls.permission.FullScreenCallsPrompt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Asks once for permission to post notifications (Android 13+), as soon as the chat list is on screen: without it
 * neither messages nor incoming calls can announce themselves. Afterwards the choice is the user's to change in the
 * system settings.
 */
@Composable
fun NotificationPermissionPrompt(onHome: Boolean, preferences: NotificationPreferencesRepository) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(onHome) {
        if (!onHome) return@LaunchedEffect
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) return@LaunchedEffect
        if (preferences.preferences.first().permissionAsked) return@LaunchedEffect
        launcher.launch(permission)
        preferences.setPermissionAsked()
    }
    FullScreenCallsQuestion(onHome, preferences)
}

/** Asked on a later visit than the notification permission, which it is no use without. */
@Composable
private fun FullScreenCallsQuestion(onHome: Boolean, preferences: NotificationPreferencesRepository) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val due by produceState(false, onHome) {
        value = onHome && !preferences.preferences.first().fullScreenCallsAsked &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
    FullScreenCallsPrompt(ask = due) { scope.launch { preferences.setFullScreenCallsAsked() } }
}
