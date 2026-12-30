package com.aether.app.platform.picker

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.app.R
import com.aether.core.designsystem.controls.AetherIconButton
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image

/** Stable test tags of the picker (Compose UI tests and the accessibility suite). */
object ChatPickerTags {
    const val SEARCH = "picker-search"
    const val LIST = "picker-list"
    const val SEND = "picker-send"
    const val PREVIEW = "picker-preview"
    const val ERROR = "picker-error"

    fun row(chatId: String) = "picker-row-$chatId"
}

@Composable
fun ChatPickerRoute(onOpenChat: (chatId: String, startVoiceNote: Boolean) -> Unit, onBack: () -> Unit) {
    val viewModel: ChatPickerViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is ChatPickerEffect.OpenChat -> onOpenChat(effect.chatId, effect.startVoiceNote)
            }
        }
    }
    val cancel = {
        viewModel.onCancel()
        onBack()
    }
    BackHandler(onBack = cancel)
    ChatPickerScreen(
        state = state,
        onQuery = viewModel::onQuery,
        onPick = viewModel::onPick,
        onSend = viewModel::onSend,
        onBack = cancel,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatPickerScreen(
    state: ChatPickerState,
    onQuery: (String) -> Unit,
    onPick: (String) -> Unit,
    onSend: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sharing = state.share != null && !state.voiceNote
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(if (state.voiceNote) R.string.picker_title_voice_note else R.string.picker_title_share),
                        modifier = Modifier.semantics { heading() },
                    )
                },
                navigationIcon = {
                    AetherIconButton(onClick = onBack) {
                        Icon(
                            AetherIcon.Back.image,
                            contentDescription = stringResource(R.string.picker_back),
                        )
                    }
                },
            )
        },
        bottomBar = {
            if (sharing) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    if (state.failed) {
                        Text(
                            stringResource(R.string.picker_send_failed),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(bottom = 8.dp).testTag(ChatPickerTags.ERROR),
                        )
                    }
                    Button(
                        onClick = onSend,
                        enabled = state.canSend,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChatPickerTags.SEND),
                    ) {
                        if (state.sending) {
                            BubbleLoader()
                        } else {
                            Text(stringResource(R.string.picker_send))
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            state.share?.takeIf { sharing }?.let { SharePreviewCard(it) }
            OutlinedTextField(
                value = state.query,
                onValueChange = onQuery,
                singleLine = true,
                label = { Text(stringResource(R.string.picker_search)) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag(ChatPickerTags.SEARCH),
            )
            if (state.chats.isEmpty()) {
                Text(
                    stringResource(R.string.picker_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(24.dp),
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag(ChatPickerTags.LIST),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(state.chats, key = { it.chatId }) { chat ->
                    PickerRow(chat, selectable = sharing, selected = chat.chatId == state.selected, onPick = { onPick(chat.chatId) })
                }
            }
        }
    }
}

@Composable
private fun SharePreviewCard(preview: SharePreview) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag(ChatPickerTags.PREVIEW)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (preview.itemCount > 0) {
                Text(
                    pluralStringResource(R.plurals.picker_items, preview.itemCount, preview.itemCount),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            preview.text?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = PREVIEW_LINES, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PickerRow(chat: PickerChat, selectable: Boolean, selected: Boolean, onPick: () -> Unit) {
    val rowModifier = Modifier
        .fillMaxWidth()
        .heightIn(min = 56.dp)
        .selectable(selected = selected, role = if (selectable) Role.RadioButton else Role.Button, onClick = onPick)
        .padding(horizontal = 16.dp, vertical = 8.dp)
        .testTag(ChatPickerTags.row(chat.chatId))
    Row(rowModifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                chat.title.removePrefix("@").take(1).uppercase(),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.titleMedium,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(chat.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (chat.isGroup) {
                Text(
                    stringResource(R.string.picker_group),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selectable) RadioButton(selected = selected, onClick = null)
    }
}

private const val PREVIEW_LINES = 4
