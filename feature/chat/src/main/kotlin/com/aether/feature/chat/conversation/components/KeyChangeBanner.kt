package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R

private val KeyChangeGlassSpec = GlassSpec(
    blurRadius = 24.dp,
    highlightAlpha = 0.24f,
    hairlineWidth = 0.85.dp,
)

/**
 * Shown while sends to a verified contact are held because their safety number changed: the user compares it
 * ([onView]) or accepts it ([onAccept]), which releases the queued messages.
 */
@Composable
fun KeyChangeBanner(name: String, onAccept: () -> Unit, onView: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).testTag("key-change-banner"),
        shape = RoundedCornerShape(20.dp),
        spec = KeyChangeGlassSpec,
        shadowElevation = 6.dp,
    ) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 2.dp)) {
            Text(stringResource(R.string.chat_key_change_title, name), style = AetherTheme.typography.bodyEmphasis, color = colors.alert)
            Text(stringResource(R.string.chat_key_change_body), style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onView, modifier = Modifier.testTag("key-change-view")) {
                    Text(stringResource(R.string.chat_key_change_view), color = colors.ink)
                }
                TextButton(onClick = onAccept, modifier = Modifier.testTag("key-change-accept")) {
                    Text(stringResource(R.string.chat_key_change_accept), color = colors.accent)
                }
            }
        }
    }
}
