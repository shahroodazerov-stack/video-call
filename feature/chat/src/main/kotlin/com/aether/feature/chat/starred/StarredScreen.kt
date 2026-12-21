package com.aether.feature.chat.starred

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.paging.map
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageReminderRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.feature.chat.R
import com.aether.feature.chat.model.MessageUiMapper
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.ui.ChatFormatters
import com.aether.feature.chat.ui.ChatTopBar
import com.aether.feature.chat.ui.EmptyNote
import com.aether.feature.chat.ui.rememberChatFormatters
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

/** One pending "remind me" (Phase 097). */
@Immutable
data class ReminderUi(val id: String, val messageId: String, val chatId: String, val snippet: String, val remindAtMillis: Long)

/** Phase 097 — starred messages across all chats plus upcoming reminders; tapping deep-links to the bubble. */
@HiltViewModel
class StarredViewModel @Inject constructor(
    private val chats: ChatRepository,
    private val messages: MessageRepository,
    private val reminders: MessageReminderRepository,
    private val clock: Clock,
    dispatchers: AetherDispatchers,
) : ViewModel() {
    /** Mapped (Markdown included) in the page cache, on the default dispatcher rather than the main thread. */
    val starred: Flow<PagingData<MessageUiModel>> = flow {
        val mapper = MessageUiMapper(chats.selfUserId()) { Instant.ofEpochMilli(clock.nowMillis()) }
        emitAll(messages.starred().map { page -> page.map(mapper::map) })
    }.cachedIn(viewModelScope + dispatchers.default)

    val pendingReminders: StateFlow<ImmutableList<ReminderUi>> = reminders.observePending().map { list ->
        list.sortedBy { it.remindAt }.mapNotNull { reminder ->
            val row = messages.observeMessage(reminder.messageId).first() ?: return@mapNotNull null
            ReminderUi(
                id = reminder.id.toString(),
                messageId = reminder.messageId.toString(),
                chatId = row.message.chatId.toString(),
                snippet = row.message.body.orEmpty(),
                remindAtMillis = reminder.remindAt.toEpochMilli(),
            )
        }.toImmutableList()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), persistentListOf())

    fun unstar(messageId: String) {
        viewModelScope.launch { messages.setStarred(listOf(Ulid.parse(messageId)), false) }
    }

    fun cancelReminder(id: String) {
        viewModelScope.launch { reminders.cancel(Ulid.parse(id)) }
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

@Composable
fun StarredRoute(onNavigate: (AetherDestination) -> Unit, onBack: () -> Unit, viewModel: StarredViewModel = hiltViewModel()) {
    val items = viewModel.starred.collectAsLazyPagingItems()
    val reminders by viewModel.pendingReminders.collectAsStateWithLifecycle()
    StarredScreen(
        items = items,
        reminders = reminders,
        onOpen = { chatId, messageId -> onNavigate(AetherDestination.Chat(chatId, messageId)) },
        onUnstar = viewModel::unstar,
        onCancelReminder = viewModel::cancelReminder,
        onBack = onBack,
    )
}

@Composable
fun StarredScreen(
    items: LazyPagingItems<MessageUiModel>,
    reminders: ImmutableList<ReminderUi>,
    onOpen: (chatId: String, messageId: String) -> Unit,
    onUnstar: (String) -> Unit,
    onCancelReminder: (String) -> Unit,
    onBack: () -> Unit,
) {
    val formatters = rememberChatFormatters()
    AetherScaffold(
        modifier = Modifier.testTag("starred"),
        topBar = { ChatTopBar(stringResource(R.string.chat_starred_title), onBack) },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (reminders.isNotEmpty()) {
                item(key = "reminders-header") { SectionLabel(stringResource(R.string.chat_reminders_pending)) }
                items(reminders, key = { "reminder-${it.id}" }) { reminder ->
                    EntryRow(
                        title = formatters.dateTime(reminder.remindAtMillis),
                        body = reminder.snippet,
                        onClick = { onOpen(reminder.chatId, reminder.messageId) },
                        tag = "reminder-${reminder.id}",
                    ) {
                        IconButton(onClick = { onCancelReminder(reminder.id) }) {
                            Icon(
                                Icons.Rounded.NotificationsOff,
                                contentDescription = stringResource(R.string.chat_reminder_cancel),
                                tint = AetherTheme.colors.inkSecondary,
                            )
                        }
                    }
                }
            }
            item(key = "starred-header") { SectionLabel(stringResource(R.string.chat_starred_title)) }
            if (items.itemCount == 0) item(key = "empty") { EmptyNote(stringResource(R.string.chat_starred_empty)) }
            items(count = items.itemCount, key = items.itemKey { it.id }) { index ->
                val message = items[index] ?: return@items
                StarredRow(message, formatters, onOpen, onUnstar)
            }
        }
    }
}

@Composable
private fun StarredRow(message: MessageUiModel, formatters: ChatFormatters, onOpen: (String, String) -> Unit, onUnstar: (String) -> Unit) {
    val author = if (message.isOutgoing) stringResource(R.string.chat_you) else message.senderName.orEmpty()
    val title = author + " · " + formatters.dateTime(message.timestampMillis)
    EntryRow(title, message.copyableText.orEmpty(), { onOpen(message.chatId, message.id) }, "starred-${message.id}") {
        IconButton(onClick = { onUnstar(message.id) }) {
            Icon(Icons.Rounded.Star, contentDescription = stringResource(R.string.chat_starred_unstar), tint = AetherTheme.colors.accent)
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = AetherTheme.typography.labelSmall,
        color = AetherTheme.colors.accent,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
    )
}

@Composable
private fun EntryRow(title: String, body: String, onClick: () -> Unit, tag: String, trailing: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(
            role = Role.Button,
            onClick = onClick,
        ).padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = AetherTheme.typography.caption, color = AetherTheme.colors.inkSecondary, maxLines = 1)
            Text(body, style = AetherTheme.typography.body, color = AetherTheme.colors.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}
