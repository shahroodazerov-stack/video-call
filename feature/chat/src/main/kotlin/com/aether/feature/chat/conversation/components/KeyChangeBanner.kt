package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R

/**
 * Shown while sends to a verified contact are held because their safety number changed: the user compares it
 * ([onView]) or accepts it ([onAccept]), which releases the queued messages.
 */
@Composable
fun KeyChangeBanner(name: String, onAccept: () -> Unit, onView: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherTray(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("key-change-banner"),
        matter = AetherTheme.matter.raised,
    ) {
        Column(Modifier.padding(start = 18.dp, end = 10.dp, top = 14.dp, bottom = 8.dp)) {
            Text(stringResource(R.string.chat_key_change_title, name), style = AetherTheme.typography.bodyEmphasis, color = colors.alert)
            Text(stringResource(R.string.chat_key_change_body), style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AetherTextButton(onClick = onView, modifier = Modifier.testTag("key-change-view")) {
                    Text(stringResource(R.string.chat_key_change_view))
                }
                AetherTextButton(onClick = onAccept, modifier = Modifier.testTag("key-change-accept"), role = TextButtonRole.Primary) {
                    Text(stringResource(R.string.chat_key_change_accept))
                }
            }
        }
    }
}
