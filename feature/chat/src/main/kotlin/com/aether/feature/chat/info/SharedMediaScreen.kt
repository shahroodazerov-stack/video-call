package com.aether.feature.chat.info

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.filter
import androidx.paging.map
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.feature.chat.R
import com.aether.feature.chat.model.MessageUiMapper
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.ui.ChatTopBar
import com.aether.feature.chat.ui.rememberChatFormatters
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.plus

@Immutable
data class SharedMediaUiState(val chatId: String, val title: String = "", val tab: SharedTab = SharedTab.MEDIA)

/** Media, documents, links and voice shared in any chat (groups and channels included), newest first. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SharedMediaViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    chats: ChatRepository,
    messages: MessageRepository,
    clock: Clock,
    dispatchers: AetherDispatchers,
) : ViewModel() {
    private val chatId: Ulid = Ulid.parse(requireNotNull(savedStateHandle.get<String>(ARG_CHAT_ID)) { "chatId argument missing" })
    private val tab = MutableStateFlow(SharedTab.MEDIA)

    val state: StateFlow<SharedMediaUiState> = combine(chats.observeChat(chatId), tab) { snap, t ->
        val title = snap?.group?.name ?: snap?.peer?.displayName ?: snap?.chat?.title.orEmpty()
        SharedMediaUiState(chatId.toString(), title, t)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), SharedMediaUiState(chatId.toString()))

    val shared: Flow<PagingData<MessageUiModel>> = tab.flatMapLatest { t ->
        val mapper = MessageUiMapper(chats.selfUserId()) { Instant.ofEpochMilli(clock.nowMillis()) }
        messages.sharedMedia(chatId, t.types).map { page ->
            val mapped = page.map(mapper::map)
            if (t == SharedTab.LINKS) mapped.filter { it.linkPreview != null } else mapped
        }
    }.cachedIn(viewModelScope + dispatchers.default)

    fun selectTab(value: SharedTab) {
        tab.value = value
    }

    companion object {
        /** The [AetherDestination.SharedMedia] argument name. */
        const val ARG_CHAT_ID = "chatId"
        private const val STOP_MILLIS = 5_000L
    }
}

@Composable
fun SharedMediaRoute(onNavigate: (AetherDestination) -> Unit, onBack: () -> Unit, viewModel: SharedMediaViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SharedMediaScreen(state, viewModel.shared.collectAsLazyPagingItems(), onNavigate, viewModel::selectTab, onBack)
}

@Composable
fun SharedMediaScreen(
    state: SharedMediaUiState,
    shared: LazyPagingItems<MessageUiModel>,
    onNavigate: (AetherDestination) -> Unit,
    onTab: (SharedTab) -> Unit,
    onBack: () -> Unit,
) {
    val formatters = rememberChatFormatters()
    AetherScaffold(
        modifier = Modifier.testTag("shared-media"),
        topBar = { ChatTopBar(state.title.ifEmpty { stringResource(R.string.chat_shared_media_title) }, onBack) },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 16.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "tabs") { SharedTabs(state.tab, onTab) }
            sharedItems(state.chatId, state.tab, shared, formatters, onNavigate)
        }
    }
}
