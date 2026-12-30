package com.aether.feature.chat.forward

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.database.model.ChatType
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherSwitch
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.feature.chat.R
import com.aether.feature.chat.data.MediaUploads
import com.aether.feature.chat.sheets.SheetButton
import com.aether.feature.chat.sheets.SheetField
import com.aether.feature.chat.ui.ChatTopBar
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class ForwardTargetUi(val chatId: String, val title: String, val avatarId: String)

@Immutable
data class ForwardUiState(
    val messageCount: Int = 0,
    val query: String = "",
    val targets: ImmutableList<ForwardTargetUi> = persistentListOf(),
    val selected: ImmutableSet<String> = persistentSetOf(),
    val hideSender: Boolean = false,
    val sending: Boolean = false,
) {
    val canSend: Boolean get() = selected.isNotEmpty() && messageCount > 0 && !sending
}

/**
 * Phase 096 — forward one or many messages to several chats, optionally "cleanly" (hide sender: no forwarded label).
 * Revoked and view-once messages are filtered by the repository; media is re-sent from the local copies.
 */
@HiltViewModel
class ForwardViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    chats: ChatRepository,
    private val messages: MessageRepository,
    private val uploads: MediaUploads,
) : ViewModel() {
    private val messageIds: List<Ulid> = messageIdsOf(savedStateHandle.get<Any>(ARG_MESSAGE_IDS))
    private val query = MutableStateFlow("")
    private val selected = MutableStateFlow<ImmutableSet<String>>(persistentSetOf())
    private val hideSender = MutableStateFlow(false)
    private val sending = MutableStateFlow(false)
    private val done = Channel<Unit>(Channel.CONFLATED)

    /** Emits once the forward has been written (the screen closes). */
    val finished: Flow<Unit> = done.receiveAsFlow()

    val state: StateFlow<ForwardUiState> = combine(chats.observeChats(), query, selected, hideSender, sending) { list, q, sel, hide, busy ->
        val needle = q.trim().lowercase(Locale.ROOT)
        val targets = list.asSequence()
            .filter { it.chat.type != ChatType.CHANNEL && !it.chat.isLocked }
            .map { ForwardTargetUi(
                it.chat.id.toString(),
                it.peer?.displayName ?: it.group?.name ?: it.chat.title.orEmpty(),
                it.peer?.id ?: it.chat.id.toString(),
            ) }
            .filter { needle.isEmpty() || it.title.lowercase(Locale.ROOT).contains(needle) }
            .toList()
        ForwardUiState(messageIds.size, q, targets.toImmutableList(), sel, hide, busy)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), ForwardUiState(messageCount = messageIds.size))

    fun onQuery(value: String) {
        query.value = value
    }

    fun toggle(chatId: String) {
        selected.update { if (chatId in it) it.toPersistentSet().remove(chatId) else it.toPersistentSet().add(chatId) }
    }

    fun setHideSender(value: Boolean) {
        hideSender.value = value
    }

    fun send() {
        if (selected.value.isEmpty() || messageIds.isEmpty() || sending.value) return
        sending.value = true
        viewModelScope.launch {
            val result = messages.forward(messageIds, selected.value.map(Ulid::parse), hideSender.value)
            uploads.enqueue(result.pendingUploads)
            sending.value = false
            done.send(Unit)
        }
    }

    companion object {
        const val ARG_MESSAGE_IDS = "messageIds"
        private const val STOP_MILLIS = 5_000L

        /** Navigation stores list arguments as arrays; tests may pass lists. */
        internal fun messageIdsOf(raw: Any?): List<Ulid> = when (raw) {
            is Array<*> -> raw.toList()
            is Collection<*> -> raw.toList()
            is String -> raw.split(',')
            else -> emptyList()
        }.mapNotNull { (it as? String)?.let(Ulid::parseOrNull) }
    }
}

@Composable
fun ForwardRoute(onDone: () -> Unit, onBack: () -> Unit, viewModel: ForwardViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.finished.collect { onDone() } }
    ForwardScreen(state, viewModel::onQuery, viewModel::toggle, viewModel::setHideSender, viewModel::send, onBack)
}

@Composable
fun ForwardScreen(
    state: ForwardUiState,
    onQuery: (String) -> Unit,
    onToggle: (String) -> Unit,
    onHideSender: (Boolean) -> Unit,
    onSend: () -> Unit,
    onBack: () -> Unit,
) {
    AetherScaffold(
        modifier = Modifier.testTag("forward"),
        topBar = { ChatTopBar(stringResource(R.string.chat_forward_title), onBack) },
        bottomBar = {
            Column {
                AetherRow(
                    title = stringResource(R.string.chat_forward_hide_sender),
                    trailing = {
                        AetherSwitch(
                            checked = state.hideSender,
                            onCheckedChange = onHideSender,
                            modifier = Modifier.testTag("forward-hide-sender"),
                        )
                    },
                )
                SheetButton(
                    stringResource(R.string.chat_forward_send),
                    enabled = state.canSend,
                    onClick = onSend,
                    modifier = Modifier.testTag("forward-send"),
                )
            }
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "search") { SheetField(
                state.query,
                stringResource(R.string.chat_forward_search),
                "forward-search",
                onValueChange = onQuery,
            ) }
            items(state.targets, key = { it.chatId }) { target ->
                val selected = target.chatId in state.selected
                AetherRow(
                    title = target.title,
                    checked = selected,
                    onClick = { onToggle(target.chatId) },
                    leading = { AetherAvatar(AvatarUiModel(target.avatarId, target.title), size = 50.dp, contentDescription = null) },
                    trailing = { SelectionBead(selected) },
                    modifier = Modifier.testTag("forward-target-${target.chatId}").semantics { this.selected = selected },
                )
            }
        }
    }
}
