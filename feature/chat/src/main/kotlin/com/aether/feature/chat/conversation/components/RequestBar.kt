package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.ButtonRole
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R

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
    AetherTray(
        modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("request-bar"),
        matter = AetherTheme.matter.raised,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.chat_request_title, name), style = AetherTheme.typography.titleSmall, color = colors.ink)
            Text(stringResource(R.string.chat_request_body), style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AetherQuietButton(
                    stringResource(R.string.chat_request_delete),
                    onDelete,
                    Modifier.weight(1f).testTag("request-delete"),
                )
                AetherButton(
                    stringResource(R.string.chat_request_accept),
                    onAccept,
                    Modifier.weight(1f).testTag("request-accept"),
                    role = ButtonRole.Accept,
                )
            }
            // Wraps where the labels are long or the text is large.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                AetherTextButton(onReport, Modifier.testTag("request-report"), role = TextButtonRole.Bare) {
                    Text(stringResource(R.string.chat_action_report))
                }
                AetherTextButton(onBlock, Modifier.testTag("request-block"), role = TextButtonRole.Bare) {
                    Text(stringResource(R.string.chat_request_block), color = colors.error)
                }
            }
        }
    }
}
