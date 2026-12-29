package com.aether.feature.chat.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.aether.feature.chat.R
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Local catalog v1. IDs never go on the wire. All peers receive the original approved text. */
internal enum class CheckIn(val id: Int, val english: Int, val persian: Int) {
    SELF(1, R.string.check_self_en, R.string.check_self_fa),
    FAMILY(2, R.string.check_family_en, R.string.check_family_fa),
    REPLY(3, R.string.check_reply_en, R.string.check_reply_fa),
    SILENT(4, R.string.check_silent_en, R.string.check_silent_fa),
    HELP(5, R.string.check_help_en, R.string.check_help_fa),
    LATER(6, R.string.check_later_en, R.string.check_later_fa);

    fun review(words: String, selected: Instant, format: String): String {
        require(words.isNotBlank())
        val at = selected.truncatedTo(ChronoUnit.SECONDS)
        val original = format.format(words, at.toString())
        return if (this == LATER) "$original\n+1h → ${at.plus(1, ChronoUnit.HOURS)}" else original
    }

    companion object {
        const val VERSION = 1

        fun resolve(version: Int, id: Int): CheckIn? = entries.singleOrNull { version == VERSION && it.id == id }
    }
}

@Composable
internal fun CheckInChoices(destination: String, draft: (String) -> Unit) {
    val timeFormat = stringResource(R.string.check_time)
    var review by remember(destination) { mutableStateOf<String?>(null) }
    val direction = TextStyle(textDirection = TextDirection.Content)
    review?.let { approved ->
        AlertDialog(
            onDismissRequest = { review = null },
            title = { Text(stringResource(R.string.check_destination, destination)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(approved, style = direction)
                    Text(stringResource(R.string.check_delay), Modifier.padding(top = 16.dp))
                }
            },
            confirmButton = {
                TextButton(
                    enabled = destination.isNotBlank(),
                    onClick = {
                        review = null
                        draft(approved)
                    },
                ) { Text(stringResource(R.string.check_draft)) }
            },
            dismissButton = {
                TextButton(onClick = { review = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    val catalog = stringResource(R.string.check_in)
    Column(
        Modifier
            .semantics { contentDescription = catalog }
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Text(stringResource(R.string.check_destination, destination))
        Text(stringResource(R.string.check_review))
        CheckIn.entries.forEach { item ->
            Row(Modifier.fillMaxWidth()) {
                listOf(item.english, item.persian).forEach { resource ->
                    val words = stringResource(resource)
                    TextButton(
                        enabled = destination.isNotBlank(),
                        onClick = { review = item.review(words, Instant.now(), timeFormat) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text(words, style = direction) }
                }
            }
        }
    }
}
