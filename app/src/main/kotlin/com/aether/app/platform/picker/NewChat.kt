package com.aether.app.platform.picker

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.app.R
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.designsystem.controls.AetherIconButton
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class ContactRow(val userId: String, val name: String, val username: String?)

@Immutable
data class NewChatState(val query: String = "", val contacts: ImmutableList<ContactRow> = persistentListOf())

/**
 * Phase 179 — "New chat" (launcher shortcut and `aether://new-chat`): the user's contacts from Room; choosing one
 * opens the existing 1:1 chat or creates it locally (a database write; the peer sees it with the first message).
 */
@HiltViewModel
class NewChatViewModel @Inject constructor(
    users: UserDao,
    private val chats: ChatDao,
    private val ids: UlidGenerator,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) : ViewModel() {
    private val query = MutableStateFlow("")
    private val opened = Channel<String>(Channel.BUFFERED)
    val openChat: Flow<String> = opened.receiveAsFlow()

    val state: StateFlow<NewChatState> = combine(query, users.observeContacts()) { q, contacts ->
        NewChatState(q, filter(contacts, q).toImmutableList())
    }.flowOn(dispatchers.default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), NewChatState())

    fun onQuery(text: String) {
        query.value = text.take(MAX_QUERY)
    }

    fun onPick(userId: String) {
        viewModelScope.launch {
            val chat = withContext(dispatchers.io) {
                chats.getOrCreateDirectChat(userId) {
                    val now = Instant.ofEpochMilli(clock.nowMillis())
                    ChatEntity(id = ids.next(), type = ChatType.DIRECT, peerUserId = userId, createdAt = now, updatedAt = now)
                }
            }
            opened.send(chat.id.toString())
        }
    }

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val MAX_QUERY = 64

        fun filter(contacts: List<UserEntity>, query: String): List<ContactRow> {
            val q = query.trim().removePrefix("@")
            return contacts.asSequence()
                .filterNot { it.isSelf || it.isBlocked }
                .filter { q.isEmpty() || it.displayName.contains(q, true) || it.username?.contains(q, true) == true }
                .map { ContactRow(it.id, it.displayName.ifBlank { it.username?.let { u -> "@$u" } ?: "?" }, it.username) }
                .toList()
        }
    }
}

object NewChatTags {
    const val ADD_CONTACT = "new-chat-add-contact"
    const val SEARCH = "new-chat-search"

    fun row(userId: String) = "new-chat-row-$userId"
}

@Composable
fun NewChatRoute(onOpenChat: (String) -> Unit, onAddContact: () -> Unit, onBack: () -> Unit) {
    val viewModel: NewChatViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.openChat.collect(onOpenChat) }
    NewChatScreen(state, viewModel::onQuery, viewModel::onPick, onAddContact, onBack)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewChatScreen(
    state: NewChatState,
    onQuery: (String) -> Unit,
    onPick: (String) -> Unit,
    onAddContact: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.new_chat_title), modifier = Modifier.semantics { heading() }) },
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
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            OutlinedTextField(
                value = state.query,
                onValueChange = onQuery,
                singleLine = true,
                label = { Text(stringResource(R.string.new_chat_search)) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag(NewChatTags.SEARCH),
            )
            AetherTextButton(
                onClick = onAddContact,
                modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp).testTag(NewChatTags.ADD_CONTACT),
            ) {
                Icon(AetherIcon.Add.image, contentDescription = null)
                Text(stringResource(R.string.new_chat_add_contact), modifier = Modifier.padding(start = 8.dp))
            }
            if (state.contacts.isEmpty()) {
                Text(
                    stringResource(R.string.new_chat_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(24.dp),
                )
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(state.contacts, key = { it.userId }) { contact -> ContactItem(contact) { onPick(contact.userId) } }
            }
        }
    }
}

@Composable
private fun ContactItem(contact: ContactRow, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(NewChatTags.row(contact.userId)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Text(
                contact.name.removePrefix("@").take(1).uppercase(),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.titleMedium,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(contact.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            contact.username?.let {
                Text("@$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}
