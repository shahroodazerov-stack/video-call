package com.aether.feature.chat.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aether.feature.chat.R
import java.time.Instant

/** Local catalog v1. IDs never go on the wire. All peers receive the original approved text. */
internal enum class CheckIn(val id: Int, val english: Int, val persian: Int) {
    SELF(1, R.string.check_self_en, R.string.check_self_fa),
    FAMILY(2, R.string.check_family_en, R.string.check_family_fa),
    REPLY(3, R.string.check_reply_en, R.string.check_reply_fa),
    SILENT(4, R.string.check_silent_en, R.string.check_silent_fa),
    HELP(5, R.string.check_help_en, R.string.check_help_fa),
    LATER(6, R.string.check_later_en, R.string.check_later_fa),
}

@Composable
internal fun CheckInChoices(destination: String, draft: (String) -> Unit) {
    val timeFormat = stringResource(R.string.check_time)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text(stringResource(R.string.check_destination, destination))
        Text(stringResource(R.string.check_review))
        CheckIn.entries.forEach { item ->
            listOf(item.english, item.persian).forEach { resource ->
                val words = stringResource(resource)
                TextButton(
                    onClick = { draft(timeFormat.format(words, Instant.now().toString())) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(words) }
            }
        }
    }
}
