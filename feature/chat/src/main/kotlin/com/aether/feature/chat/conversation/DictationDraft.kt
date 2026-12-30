package com.aether.feature.chat.conversation

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.feature.chat.R
import com.aether.feature.chat.media.ChatMediaViewModel
import kotlinx.coroutines.launch

@Composable
internal fun DictationDraft(media: ChatMediaViewModel, useText: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var transcript by remember { mutableStateOf<String?>(null) }
    PanelText(stringResource(if (failed) R.string.draft_unavailable else R.string.draft_offline))
    Row {
        listOf("en" to "English", "fa" to "فارسی").forEach { (tag, label) ->
            AetherTextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    transcript = null
                    scope.launch {
                        try {
                            transcript = media.dictateReview(tag)
                            failed = transcript == null
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(label) }
        }
    }
    transcript?.let { words ->
        Text(words, maxLines = 3)
        AetherTextButton(onClick = { useText(words) }) { Text(stringResource(R.string.draft_use)) }
    }
}
