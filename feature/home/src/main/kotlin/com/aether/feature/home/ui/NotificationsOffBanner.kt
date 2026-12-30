package com.aether.feature.home.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R

/** Above the chats while the system blocks this app's notifications, because calls and messages then stay silent. */
@Composable
fun NotificationsOffBanner() {
    val context = LocalContext.current
    val manager = remember(context) { NotificationManagerCompat.from(context) }
    var enabled by remember { mutableStateOf(manager.areNotificationsEnabled()) }
    var dismissed by rememberSaveable { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { enabled = manager.areNotificationsEnabled() }
    if (enabled || dismissed) return
    val colors = AetherTheme.colors
    AetherCeramicCard(
        shape = ChatSlabShape,
        elevated = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(HomeTestTags.NOTIFICATIONS_OFF),
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 4.dp)) {
            Text(stringResource(R.string.home_notifications_off), style = AetherTheme.typography.bodySmall, color = colors.ink)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { dismissed = true }) {
                    Text(stringResource(R.string.home_notifications_dismiss), color = colors.inkSecondary)
                }
                TextButton(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    },
                    modifier = Modifier.testTag(HomeTestTags.NOTIFICATIONS_ON),
                ) { Text(stringResource(R.string.home_notifications_turn_on), color = colors.accent) }
            }
        }
    }
}
