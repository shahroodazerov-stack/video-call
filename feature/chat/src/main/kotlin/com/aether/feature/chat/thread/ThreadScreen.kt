package com.aether.feature.chat.thread

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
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
import androidx.paging.compose.itemKey
import androidx.paging.map
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.SendOptions
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ComposerUi
import com.aether.feature.chat.conversation.SecureChatWindow
import com.aether.feature.chat.conversation.TimelineMath
import com.aether.feature.chat.conversation.components.ComposerCallbacks
import com.aether.feature.chat.conversation.components.ComposerDock
import com.aether.feature.chat.conversation.components.ComposerDrawer
import com.aether.feature.chat.conversation.components.MessageContentActions
import com.aether.feature.chat.conversation.components.MessageRow
import com.aether.feature.chat.conversation.components.MessageRowCallbacks
import com.aether.feature.chat.conversation.components.MessageRowState
import com.aether.feature.chat.conversation.components.RecordMode
import com.aether.feature.chat.emoji.EmojiCatalog
import com.aether.feature.chat.emoji.EmojiRepository
import com.aether.feature.chat.media.ChatMediaViewModel
import com.aether.feature.chat.media.LocalChatMediaHost
import com.aether.feature.chat.model.MessageUiMapper
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.ReplyPreviewUi
import com.aether.feature.chat.model.TimelineItem
import com.aether.feature.chat.sheets.EmojiPicker
import com.aether.feature.chat.ui.ChatFormatters
import com.aether.feature.chat.ui.ChatTopBar
import com.aether.feature.chat.ui.EmptyNote
import com.aether.feature.chat.ui.rememberChatFormatters
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

@Immutable
data class ThreadUiState(val root: MessageUiModel? = null, val composer: ComposerUi = ComposerUi(), val selfUserId: String = "")

/**
 * Phase 106 — a nested thread under [rootId]: the root bubble pinned on top, replies paged newest-first, and its own
 * composer whose sends carry `threadRootId` (so they never clutter the main timeline but bump the root's counter).
 */
@HiltViewModel
class ThreadViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val chats: ChatRepository,
    private val messages: MessageRepository,
    private val clock: Clock,
    private val emoji: EmojiRepository,
    dispatchers: AetherDispatchers,
) : ViewModel() {
    val chatId: Ulid = Ulid.parse(requireNotNull(savedStateHandle.get<String>(ARG_CHAT_ID)))
    private val rootId: Ulid = Ulid.parse(requireNotNull(savedStateHandle.get<String>(ARG_ROOT_ID)))
    private val text = MutableStateFlow("")
    private val reply = MutableStateFlow<ReplyPreviewUi?>(null)
    private val self = MutableStateFlow("")

    private suspend fun mapper(): MessageUiMapper {
        val id = chats.selfUserId()
        self.value = id
        return MessageUiMapper(id) { Instant.ofEpochMilli(clock.nowMillis()) }
    }

    val state: StateFlow<ThreadUiState> = combine(
        flow { val m = mapper(); emitAll(messages.observeMessage(rootId).map { row -> row?.let(m::map) }) },
        text,
        reply,
        self,
    ) { root, t, r, s -> ThreadUiState(root, ComposerUi(text = t, replyTo = r), s) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), ThreadUiState())

    /** Mapped (Markdown included) in the page cache, which runs on the default dispatcher, not the main thread. */
    val replies: Flow<PagingData<TimelineItem>> = flow {
        val m = mapper()
        emitAll(messages.thread(chatId, rootId).map { page -> page.map<_, TimelineItem> { TimelineItem.Message(m.map(it)) } })
    }.cachedIn(viewModelScope + dispatchers.default)

    private val catalog = MutableStateFlow<EmojiCatalog?>(null)

    /** Loaded on the first opening of the emoji drawer. */
    val emojiCatalog: StateFlow<EmojiCatalog?> = catalog

    fun onTextChange(value: String) {
        text.value = value
    }

    fun loadEmojiCatalog() {
        if (catalog.value == null) viewModelScope.launch { catalog.value = emoji.catalog() }
    }

    fun insertEmoji(glyph: String) {
        text.value += glyph
    }

    fun startReply(message: MessageUiModel) {
        reply.value = ReplyPreviewUi(
            message.id,
            message.senderId,
            message.isOutgoing,
            message.copyableText.orEmpty().take(SNIPPET),
            message.kind,
        )
    }

    fun cancelReply() {
        reply.value = null
    }

    fun send() {
        val body = text.value
        if (body.isBlank()) return
        val replyTo = reply.value?.messageId?.let(Ulid::parseOrNull)
        text.value = ""
        reply.value = null
        viewModelScope.launch { messages.send(
            chatId,
            OutgoingContent.Text(body),
            SendOptions(replyToMessageId = replyTo, threadRootId = rootId),
        ) }
    }

    fun toggleReaction(message: MessageUiModel, emoji: String) {
        val own = message.reactions.any { it.emoji == emoji && it.includesSelf }
        viewModelScope.launch { messages.react(chatId, Ulid.parse(message.id), emoji, remove = own) }
    }

    fun retry(message: MessageUiModel) {
        viewModelScope.launch { messages.retry(Ulid.parse(message.id)) }
    }

    fun vote(message: MessageUiModel, options: Set<Int>) {
        val poll = message.poll ?: return
        viewModelScope.launch { messages.vote(chatId, Ulid.parse(poll.pollId), options) }
    }

    fun toggleChecklistItem(message: MessageUiModel, itemId: String, checked: Boolean) {
        viewModelScope.launch { messages.setChecklistItemChecked(chatId, Ulid.parse(message.id), Ulid.parse(itemId), checked) }
    }

    fun addChecklistItem(message: MessageUiModel, value: String) {
        if (value.isNotBlank()) viewModelScope.launch { messages.addChecklistItem(chatId, Ulid.parse(message.id), value.trim()) }
    }

    fun removeChecklistItem(message: MessageUiModel, itemId: String) {
        viewModelScope.launch { messages.removeChecklistItem(chatId, Ulid.parse(message.id), Ulid.parse(itemId)) }
    }

    companion object {
        const val ARG_CHAT_ID = "chatId"
        const val ARG_ROOT_ID = "rootMessageId"
        private const val STOP_MILLIS = 5_000L
        private const val SNIPPET = 120
    }
}

@Composable
fun ThreadRoute(
    onBack: () -> Unit,
    onNavigate: (AetherDestination) -> Unit = {},
    viewModel: ThreadViewModel = hiltViewModel(),
    media: ChatMediaViewModel = hiltViewModel(),
) {
    SecureChatWindow(viewModel.chatId.toString())
    val state by viewModel.state.collectAsStateWithLifecycle()
    val replies = viewModel.replies.collectAsLazyPagingItems()
    val catalog by viewModel.emojiCatalog.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalChatMediaHost provides media) {
        ThreadScreen(
            state,
            replies,
            viewModel,
            onBack,
            emojiCatalog = catalog,
            onOpenMedia = { message, index -> onNavigate(AetherDestination.MediaViewer(viewModel.chatId.toString(), message.id, index)) },
        )
    }
}

@Composable
fun ThreadScreen(
    state: ThreadUiState,
    replies: LazyPagingItems<TimelineItem>,
    vm: ThreadViewModel,
    onBack: () -> Unit,
    emojiCatalog: EmojiCatalog? = null,
    onOpenMedia: (MessageUiModel, Int) -> Unit = { _, _ -> },
) {
    val formatters = rememberChatFormatters()
    val uriHandler = LocalUriHandler.current
    val host = LocalChatMediaHost.current
    var drawer by remember { mutableStateOf(ComposerDrawer.NONE) }
    val callbacks = remember(vm, host) {
        threadCallbacks(vm, uriHandler::openUri, onOpenMedia) { message -> host?.playVoice(message, listOf(message)) }
    }
    AetherScaffold(
        modifier = Modifier.testTag("thread"),
        background = { AetherChatWallpaper() },
        topBar = { ChatTopBar(stringResource(R.string.chat_thread_title), onBack) },
        bottomBar = {
            ComposerDock(
                state = state.composer,
                recordMode = RecordMode.VOICE,
                drawer = drawer,
                replyAuthor = state.composer.replyTo?.let { if (it.isOwn) stringResource(R.string.chat_you) else it.authorId.orEmpty() },
                callbacks = ComposerCallbacks(
                    onTextChange = vm::onTextChange,
                    onSend = vm::send,
                    onSendOptions = {},
                    onCancelReply = vm::cancelReply,
                    onCancelEdit = vm::cancelReply,
                    onAttach = {},
                    onRecord = {},
                    onToggleRecordMode = {},
                    onOpenScheduled = {},
                    onToggleDrawer = {
                        drawer = if (drawer == ComposerDrawer.NONE) ComposerDrawer.EMOJI else ComposerDrawer.NONE
                        if (drawer == ComposerDrawer.EMOJI) vm.loadEmojiCatalog()
                    },
                ),
                showAttach = false,
                showRecorder = false,
                drawerContent = {
                    AetherGlassSurface(Modifier.fillMaxSize(), shape = RoundedCornerShape(24.dp)) {
                        EmojiPicker(emojiCatalog, persistentListOf(), onPick = vm::insertEmoji)
                    }
                },
            )
        },
    ) { padding ->
        ThreadList(state, replies, formatters, callbacks, padding)
    }
}

@Composable
private fun ThreadList(
    state: ThreadUiState,
    replies: LazyPagingItems<TimelineItem>,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    padding: PaddingValues,
) {
    LazyColumn(
        reverseLayout = true,
        contentPadding = PaddingValues(top = padding.calculateTopPadding() + 8.dp, bottom = padding.calculateBottomPadding() + 8.dp),
        modifier = Modifier.fillMaxSize().testTag("thread-list"),
    ) {
        items(count = replies.itemCount, key = replies.itemKey { it.key }) { index ->
            val message = (replies[index] as? TimelineItem.Message)?.message ?: return@items
            val newer = if (index > 0) replies.peek(index - 1) else null
            val older = if (index + 1 < replies.itemCount) replies.peek(index + 1) else null
            val position = TimelineMath.clusterPosition(newer, message, older)
            MessageRow(
                message,
                MessageRowState(position, showSender = !message.isOutgoing && !position.joinsPrevious, false, false, false),
                formatters,
                callbacks,
            )
        }
        item(key = "thread-header") {
            Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                state.root?.let { root ->
                    MessageRow(
                        root.copy(threadReplyCount = 0),
                        MessageRowState(
                            ClusterPosition.Single,
                            showSender = !root.isOutgoing,
                            highlighted = false,
                            selecting = false,
                            selected = false,
                        ),
                        formatters,
                        callbacks,
                        Modifier.testTag("thread-root"),
                    )
                }
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    val count = replies.itemCount
                    Text(
                        if (count == 0) stringResource(R.string.chat_thread_empty) else pluralStringResource(
                            R.plurals.chat_thread_replies,
                            count,
                            count,
                        ),
                        style = AetherTheme.typography.labelSmall,
                        color = AetherTheme.colors.inkSecondary,
                    )
                }
            }
        }
        if (state.root == null && replies.itemCount == 0) item(key = "empty") { EmptyNote(stringResource(R.string.chat_thread_empty)) }
    }
}

private fun threadCallbacks(
    vm: ThreadViewModel,
    openUri: (String) -> Unit,
    openMedia: (MessageUiModel, Int) -> Unit,
    playVoice: (MessageUiModel) -> Unit,
) = MessageRowCallbacks(
    onTap = {},
    onDoubleTap = { vm.toggleReaction(it, DEFAULT_REACTION) },
    onLongPress = { message, _ -> vm.startReply(message) },
    onSwipeReply = vm::startReply,
    onQuoteClick = {},
    onToggleReaction = vm::toggleReaction,
    onShowReactors = {},
    onRetry = vm::retry,
    onOpenThread = {},
    replyAuthor = { it.authorId.orEmpty() },
    content = MessageContentActions(
        onVote = vm::vote,
        onClosePoll = {},
        onShowVoters = {},
        onChecklistToggle = vm::toggleChecklistItem,
        onChecklistAdd = vm::addChecklistItem,
        onChecklistRemove = vm::removeChecklistItem,
        onOpenMedia = openMedia,
        onOpenViewOnce = {},
        onOpenLocation = { openUri("geo:${it.latitude},${it.longitude}") },
        onOpenContact = {},
        onOpenLink = openUri,
        onPlayVoice = playVoice,
    ),
)

private const val DEFAULT_REACTION = "\u2764\uFE0F"
