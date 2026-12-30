package com.aether.app.platform.picker

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.IconBead
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.theme.AetherTheme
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

@Composable
fun NewChatScreen(
    state: NewChatState,
    onQuery: (String) -> Unit,
    onPick: (String) -> Unit,
    onAddContact: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AetherPage(
        title = stringResource(R.string.new_chat_title),
        modifier = modifier,
        onBack = onBack,
        below = {
            AetherTextField(
                value = state.query,
                onValueChange = onQuery,
                singleLine = true,
                placeholder = stringResource(R.string.new_chat_search),
                leading = { Icon(AetherIcon.Search.image, contentDescription = null, tint = AetherTheme.colors.inkSecondary) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp).testTag(NewChatTags.SEARCH),
            )
        },
    ) {
        item(key = "add") {
            AetherRow(
                title = stringResource(R.string.new_chat_add_contact),
                onClick = onAddContact,
                leading = {
                    IconBead(
                        AetherIcon.PersonAdd.image,
                        size = 50.dp,
                        matter = AetherTheme.matter.mine,
                        tint = AetherTheme.colors.onOutgoingBubble,
                    )
                },
                modifier = Modifier.testTag(NewChatTags.ADD_CONTACT),
            )
        }
        if (state.contacts.isEmpty()) {
            item(key = "empty") { EmptyState(AetherIcon.Person.image, stringResource(R.string.new_chat_empty)) }
        }
        items(state.contacts, key = { it.userId }) { contact ->
            AetherRow(
                title = contact.name,
                subtitle = contact.username?.let { "\u2068@$it\u2069" },
                onClick = { onPick(contact.userId) },
                leading = {
                    AetherAvatar(AvatarUiModel(contact.userId, contact.name.removePrefix("@")), size = 50.dp, contentDescription = null)
                },
                modifier = Modifier.animateItem().testTag(NewChatTags.row(contact.userId)),
            )
        }
    }
}
