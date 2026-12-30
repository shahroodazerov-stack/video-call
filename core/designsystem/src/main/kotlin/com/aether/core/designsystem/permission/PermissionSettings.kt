package com.aether.core.designsystem.permission

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.aether.core.designsystem.R
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.theme.AetherTheme

const val OPEN_SETTINGS_TAG = "open-app-settings"

fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Whether [permission] is granted, read again each time the user comes back (from the system settings, for one). */
@Composable
fun rememberPermissionGranted(permission: String): MutableState<Boolean> {
    val context = LocalContext.current
    val granted = remember(permission) { mutableStateOf(context.hasPermission(permission)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted.value = context.hasPermission(permission) }
    return granted
}

/** After a second refusal Android no longer shows the permission dialog; the app's system settings are the way back. */
@Composable
fun OpenAppSettingsButton(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    AetherTextButton(
        role = TextButtonRole.Quiet,
        onClick = {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        },
        modifier = modifier.heightIn(min = 48.dp).testTag(OPEN_SETTINGS_TAG),
    ) { Text(stringResource(R.string.aether_open_settings)) }
}
