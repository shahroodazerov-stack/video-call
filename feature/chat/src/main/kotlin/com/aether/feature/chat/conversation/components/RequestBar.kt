package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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

private val RequestGlassSpec = GlassSpec(
    blurRadius = 26.dp,
    highlightAlpha = 0.26f,
    hairlineWidth = 0.85.dp,
)

/**
 * Replaces the composer in a message request: the user decides before anything goes back to a stranger. Block also
 * deletes the chat; Delete removes it without blocking (a new message opens a new request).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RequestBar(
    name: String,
    onAccept: () -> Unit,
    onReport: () -> Unit,
    onBlock: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).testTag("request-bar"),
        shape = RoundedCornerShape(24.dp),
        spec = RequestGlassSpec,
        shadowElevation = 10.dp,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 2.dp)) {
            Text(stringResource(R.string.chat_request_title, name), style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
            Text(stringResource(R.string.chat_request_body), style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            // Wraps where the four labels are long or the text is large.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onReport, modifier = Modifier.testTag("request-report")) {
                    Text(stringResource(R.string.chat_action_report), color = colors.error)
                }
                TextButton(onClick = onBlock, modifier = Modifier.testTag("request-block")) {
                    Text(stringResource(R.string.chat_request_block), color = colors.error)
                }
                TextButton(onClick = onDelete, modifier = Modifier.testTag("request-delete")) {
                    Text(stringResource(R.string.chat_request_delete), color = colors.ink)
                }
                TextButton(onClick = onAccept, modifier = Modifier.testTag("request-accept")) {
                    Text(stringResource(R.string.chat_request_accept), color = colors.accent)
                }
            }
        }
    }
}
