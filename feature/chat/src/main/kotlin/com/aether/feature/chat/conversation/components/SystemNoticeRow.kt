package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aether.feature.chat.R
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.ui.ChatFormatters

/**
 * A centered timeline notice for a `SYSTEM` row, written in the reader's language from the row's event (the text is
 * never sent over the wire). Rows of an event this build does not know render nothing.
 */
@Composable
fun SystemNoticeRow(message: MessageUiModel, formatters: ChatFormatters) {
    val timer = message.timerNotice ?: return
    val actor = message.senderName ?: stringResource(R.string.chat_notice_someone)
    val seconds = timer.seconds
    val text = when {
        seconds == null && message.isOutgoing -> stringResource(R.string.chat_notice_timer_off_self)
        seconds == null -> stringResource(R.string.chat_notice_timer_off, actor)
        message.isOutgoing -> stringResource(R.string.chat_notice_timer_set_self, formatters.timer(seconds))
        else -> stringResource(R.string.chat_notice_timer_set, actor, formatters.timer(seconds))
    }
    Box(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("system-notice"),
        contentAlignment = Alignment.Center,
    ) { DayChip(text) }
}
