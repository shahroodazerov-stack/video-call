package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ReadOnlyReason
import com.aether.feature.chat.R

/** Replaces the composer in a group or channel this account may only read. */
@Composable
fun ReadOnlyBar(reason: ReadOnlyReason, modifier: Modifier = Modifier) {
    AetherTray(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp).testTag("read-only-bar"),
    ) {
        Text(
            stringResource(
                when (reason) {
                    ReadOnlyReason.NOT_A_MEMBER -> R.string.chat_read_only_left
                    ReadOnlyReason.ADMINS_ONLY -> R.string.chat_read_only_admins
                },
            ),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        )
    }
}

/** Replaces the composer in a 1:1 chat whose peer is blocked: nothing can be sent until they are unblocked. */
@Composable
fun BlockedBar(onUnblock: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherTray(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp).testTag("blocked-bar"),
    ) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.chat_blocked_banner),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.weight(1f),
            )
            AetherTextButton(onClick = onUnblock, modifier = Modifier.testTag("blocked-unblock")) {
                Text(stringResource(R.string.chat_blocked_unblock))
            }
        }
    }
}
