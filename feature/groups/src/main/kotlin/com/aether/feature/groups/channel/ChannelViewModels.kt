package com.aether.feature.groups.channel

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.database.model.GroupRole
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.groups.ChannelInvite
import com.aether.core.sync.groups.ChannelPost
import com.aether.core.sync.groups.ChannelRepository
import com.aether.core.sync.groups.GroupInvite
import com.aether.core.sync.groups.GroupLimits
import com.aether.core.sync.groups.GroupRepository
import com.aether.core.sync.groups.NewChannel
import com.aether.feature.groups.common.GroupErrors
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class ReactionChipUi(val emoji: String, val count: Int)

@Immutable
data class ChannelPostUi(
    val id: String,
    val body: String,
    val time: String,
    val views: Int,
    val reactions: ImmutableList<ReactionChipUi>,
    val hasComments: Boolean,
    val hasMore: Boolean = false,
)

@Immutable
data class ChannelUiState(
    val loading: Boolean = true,
    val known: Boolean = false,
    val name: String = "",
    val handle: String? = null,
    val description: String? = null,
    val subscribers: Long = 0,
    val isOwner: Boolean = false,
    val subscribed: Boolean = false,
    val pending: Boolean = false,
    val canSubscribe: Boolean = false,
    val link: String? = null,
    val posts: ImmutableList<ChannelPostUi> = persistentListOf(),
    val draft: String = "",
    val working: Boolean = false,
    @StringRes val message: Int? = null,
)

/** Where "Comments" leads: the post's thread when we are in the discussion group, its invite otherwise. */
sealed interface ChannelNavigation {
    data class Thread(val chatId: String, val rootId: String) : ChannelNavigation

    /** The channel as a chat: media, and for the owner sending, editing and deleting any kind of post. */
    data class Chat(val chatId: String, val postId: String?) : ChannelNavigation

    data class JoinDiscussion(val inviteCode: String) : ChannelNavigation
}

/** What the channel screen can ask for (implemented by [ChannelViewModel]; fakes in tests). */
interface ChannelActions {
    fun onSubscribe()

    fun onUnsubscribe()

    fun onDraft(text: String)

    fun onPublish()

    fun onReact(postId: String, emoji: String)

    fun onComments(postId: String)

    fun onOpenChat(postId: String?)
}

/** Phase 114 — a broadcast channel: posts with view/reaction counters, comments in the discussion group. */
@HiltViewModel
class ChannelViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val channels: ChannelRepository,
    private val groups: GroupRepository,
    private val messages: MessageRepository,
) : ViewModel(), ChannelActions {
    private val argument = savedStateHandle.toRoute<AetherDestination.Channel>().channelId
    private val invite: ChannelInvite? = ChannelInvite.parse(argument)
    private val channelId: Ulid? = invite?.channelId ?: Ulid.parseOrNull(argument)
    private val local = MutableStateFlow(ChannelUiState())
    private val navigation = Channel<ChannelNavigation>(Channel.BUFFERED)
    val navigationEvents: Flow<ChannelNavigation> = navigation.receiveAsFlow()
    private val timeFormat = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
    private var latestPosts: List<ChannelPost> = emptyList()
    private var discussionInvite: String? = null
    private var discussionGroup: Ulid? = null

    val state: StateFlow<ChannelUiState> = combine(
        local,
        channelId?.let { channels.observeChannel(it) } ?: flowOf(null),
        channelId?.let { id -> channels.observePosts(id).onEach { latestPosts = it } } ?: flowOf(emptyList()),
    ) { ui, details, posts ->
        if (details == null) {
            return@combine ui.copy(loading = false, known = false, canSubscribe = invite != null && !ui.pending)
        }
        discussionInvite = details.discussionInvite
        discussionGroup = details.channel.discussionGroupId ?: details.discussionInvite?.let { GroupInvite.parse(it)?.groupId }
        if (details.subscribed && !details.isOwner) posts.firstOrNull()?.let { newest -> markViewed(newest.id) }
        ui.copy(
            loading = false,
            known = true,
            name = details.channel.name,
            handle = details.channel.handle,
            description = details.channel.description,
            subscribers = details.channel.subscriberCount,
            isOwner = details.isOwner,
            subscribed = details.subscribed,
            pending = details.pending || ui.pending,
            canSubscribe = !details.isOwner && !details.subscribed && invite != null,
            link = details.invite?.uri,
            posts = posts.map { it.toUi(discussionGroup != null) }.toImmutableList(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ChannelUiState())

    override fun onSubscribe() {
        val target = invite ?: return
        run {
            channels.subscribe(target)
            local.update { it.copy(pending = true) }
        }
    }

    override fun onUnsubscribe() {
        val id = channelId ?: return
        run { channels.unsubscribe(id) }
    }

    override fun onDraft(text: String) = local.update { it.copy(draft = text) }

    override fun onPublish() {
        val id = channelId ?: return
        val text = local.value.draft.trim()
        if (text.isEmpty()) return
        local.update { it.copy(draft = "") }
        run { channels.post(id, text) }
    }

    override fun onReact(postId: String, emoji: String) {
        val id = channelId ?: return
        val post = Ulid.parseOrNull(postId) ?: return
        run { messages.react(id, post, emoji, remove = false) }
    }

    override fun onComments(postId: String) {
        val root = latestPosts.firstOrNull { it.id.toString() == postId }?.discussionRoot ?: return
        val discussion = discussionGroup ?: return
        viewModelScope.launch {
            val member = groups.selfRole(discussion) != GroupRole.UNKNOWN
            val code = discussionInvite
            when {
                member -> navigation.send(ChannelNavigation.Thread(discussion.toString(), root.toString()))
                code != null -> navigation.send(ChannelNavigation.JoinDiscussion(code))
                else -> Unit
            }
        }
    }

    override fun onOpenChat(postId: String?) {
        val id = channelId ?: return
        navigation.trySend(ChannelNavigation.Chat(id.toString(), postId))
    }

    fun onMessageShown() = local.update { it.copy(message = null) }

    private fun markViewed(newest: Ulid) {
        val id = channelId ?: return
        viewModelScope.launch { runCatching { channels.markViewed(id, newest) } }
    }

    private fun run(block: suspend () -> Unit) {
        local.update { it.copy(working = true) }
        viewModelScope.launch {
            runCatching { block() }
                .onSuccess { local.update { it.copy(working = false) } }
                .onFailure { error -> local.update { it.copy(working = false, message = GroupErrors.messageFor(error)) } }
        }
    }

    private fun ChannelPost.toUi(commentsAvailable: Boolean) = ChannelPostUi(
        id = id.toString(),
        body = body.orEmpty(),
        time = timeFormat.format(at),
        views = views,
        reactions = reactions.entries.sortedByDescending { it.value }.map { ReactionChipUi(it.key, it.value) }.toImmutableList(),
        hasComments = commentsAvailable && discussionRoot != null,
        hasMore = hasMore,
    )
}

@Immutable
data class CreateChannelUiState(
    val name: String = "",
    val description: String = "",
    val handle: String = "",
    val withDiscussion: Boolean = true,
    val working: Boolean = false,
    @StringRes val message: Int? = null,
) {
    val canCreate: Boolean get() = GroupLimits.validName(name) && !working
}

interface CreateChannelActions {
    fun onName(value: String)

    fun onDescription(value: String)

    fun onHandle(value: String)

    fun onDiscussion(enabled: Boolean)

    fun onCreate()
}

/** Phase 114 — create a broadcast channel (optionally with a linked discussion group for comments). */
@HiltViewModel
class CreateChannelViewModel @Inject constructor(private val channels: ChannelRepository) : ViewModel(), CreateChannelActions {
    private val local = MutableStateFlow(CreateChannelUiState())
    val state: StateFlow<CreateChannelUiState> = local
    private val created = Channel<String>(Channel.BUFFERED)
    val createdEvents: Flow<String> = created.receiveAsFlow()

    override fun onName(value: String) = local.update { it.copy(name = value.take(GroupLimits.MAX_NAME_LENGTH)) }

    override fun onDescription(value: String) = local.update { it.copy(description = value.take(GroupLimits.MAX_DESCRIPTION_LENGTH)) }

    override fun onHandle(value: String) = local.update { state ->
        state.copy(handle = value.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' }.take(MAX_HANDLE))
    }

    override fun onDiscussion(enabled: Boolean) = local.update { it.copy(withDiscussion = enabled) }

    override fun onCreate() {
        val ui = local.value
        if (!ui.canCreate) return
        local.update { it.copy(working = true) }
        viewModelScope.launch {
            runCatching { channels.createChannel(NewChannel(ui.name, ui.description, ui.handle.ifBlank { null }, ui.withDiscussion)) }
                .onSuccess { id ->
                    local.update { it.copy(working = false) }
                    created.send(id.toString())
                }
                .onFailure { error -> local.update { it.copy(working = false, message = GroupErrors.messageFor(error)) } }
        }
    }

    fun onMessageShown() = local.update { it.copy(message = null) }
}

private const val STOP_TIMEOUT_MS = 5_000L

private const val MAX_HANDLE = 32
