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
    AetherPage(
        title = stringResource(if (state.voiceNote) R.string.picker_title_voice_note else R.string.picker_title_share),
        modifier = modifier,
        onBack = onBack,
        listModifier = Modifier.testTag(ChatPickerTags.LIST),
        below = {
            AetherTextField(
                value = state.query,
                onValueChange = onQuery,
                singleLine = true,
                placeholder = stringResource(R.string.picker_search),
                leading = { Icon(AetherIcon.Search.image, contentDescription = null, tint = AetherTheme.colors.inkSecondary) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp).testTag(ChatPickerTags.SEARCH),
            )
        },
        bottomBar = { if (sharing) SendBar(state, onSend) },
    ) {
        state.share?.takeIf { sharing }?.let { share -> item(key = "preview") { SharePreviewBubble(share) } }
        if (state.chats.isEmpty()) {
            item(key = "empty") { EmptyState(AetherIcon.Chats.image, stringResource(R.string.picker_empty)) }
        }
        items(state.chats, key = { it.chatId }) { chat ->
            PickerRow(
                chat = chat,
                selectable = sharing,
                selected = chat.chatId == state.selected,
                onPick = { onPick(chat.chatId) },
                modifier = Modifier.animateItem(),
            )
        }
    }
}

@Composable
private fun SendBar(state: ChatPickerState, onSend: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp)) {
        if (state.failed) {
            Text(
                stringResource(R.string.picker_send_failed),
                color = AetherTheme.colors.error,
                style = AetherTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 8.dp).testTag(ChatPickerTags.ERROR),
            )
        }
        AetherButton(
            text = stringResource(R.string.picker_send),
            onClick = onSend,
            enabled = state.canSend,
            loading = state.sending,
            modifier = Modifier.fillMaxWidth().testTag(ChatPickerTags.SEND),
        )
    }
}

/** What is about to be sent, as it will look: a message of yours. */
@Composable
private fun SharePreviewBubble(preview: SharePreview) {
    val colors = AetherTheme.colors
    Box(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp), contentAlignment = Alignment.CenterEnd) {
        AetherTray(
            modifier = Modifier.widthIn(max = 300.dp).testTag(ChatPickerTags.PREVIEW),
            shape = MatterShape.Field,
            matter = AetherTheme.matter.mine,
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (preview.itemCount > 0) {
                    Text(
                        pluralStringResource(R.plurals.picker_items, preview.itemCount, preview.itemCount),
                        style = AetherTheme.typography.bodyEmphasis,
                        color = colors.onOutgoingBubble,
                    )
                }
                preview.text?.let {
                    Text(
                        it,
                        style = AetherTheme.typography.body,
                        color = colors.onOutgoingBubble,
                        maxLines = PREVIEW_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun PickerRow(chat: PickerChat, selectable: Boolean, selected: Boolean, onPick: () -> Unit, modifier: Modifier = Modifier) {
    AetherRow(
        title = chat.title,
        subtitle = if (chat.isGroup) stringResource(R.string.picker_group) else null,
        onClick = onPick,
        checked = selected.takeIf { selectable },
        role = if (selectable) Role.RadioButton else Role.Button,
        leading = { AetherAvatar(AvatarUiModel(chat.chatId, chat.title.removePrefix("@")), size = 50.dp, contentDescription = null) },
        trailing = if (selectable) ({ SelectionBead(selected) }) else null,
        modifier = modifier.testTag(ChatPickerTags.row(chat.chatId)),
    )
}

private const val PREVIEW_LINES = 4
