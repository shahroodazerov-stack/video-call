package com.aether.feature.stories.viewer

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.UserDao
import com.aether.core.database.relation.StoryWithViews
import com.aether.core.sync.stories.StoryPrefetcher
import com.aether.core.sync.stories.StoryRepository
import com.aether.feature.stories.data.MutedStories
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Phase 162 — the full-bleed story viewer. Stories of one author are observed from Room (offline-first); the viewer
 * marks each shown story seen (a view receipt leaves only if the read-receipt privacy rule allows it), asks the
 * [StoryPrefetcher] for the current and upcoming media per network profile, and continues with the next author of the
 * story strip after the last story. Replies go privately into the 1:1 chat.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class StoryViewerViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val repository: StoryRepository,
    private val prefetcher: StoryPrefetcher,
    private val users: UserDao,
    private val replies: StoryReplySender,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val mutedStories: MutedStories,
) : ViewModel() {
    private val route = savedState.toRoute<AetherDestination.StoryViewer>()
    private val authorId = MutableStateFlow(route.authorId)
    private var requestedStory: String? = route.storyId
    private val index = MutableStateFlow(UNPOSITIONED)
    private val flags = MutableStateFlow(Flags())
    private val _events = Channel<StoryViewerEvent>(Channel.BUFFERED)
    val events: Flow<StoryViewerEvent> = _events.receiveAsFlow()

    private data class Flags(
        val held: Boolean = false,
        val replying: Boolean = false,
        val viewers: Boolean = false,
        val reaction: String? = null,
    )

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    private val stories: StateFlow<List<StoryWithViews>?> = authorId
        .flatMapLatest { repository.observeStories(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val slides = stories.map { list -> list.orEmpty().map { StoryPlayback.slide(it, now()) }.toImmutableList() }
        .flowOn(dispatchers.default)

    private val author = authorId.flatMapLatest { id -> users.observe(id).map { StoryPlayback.avatarOf(id, it) } }

    private val viewers = combine(stories, index) { list, i -> list?.getOrNull(i)?.story?.takeIf { it.isOutgoing }?.id }
        .distinctUntilChanged()
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(persistentListOf())
            } else {
                repository.observeViews(id).map { views ->
                    val people = users.getAll(views.map { it.viewerUserId }).associateBy { it.id }
                    views.map { StoryPlayback.viewer(it, people[it.viewerUserId], now()) }.toImmutableList()
                }
            }
        }
        .flowOn(dispatchers.default)

    val state: StateFlow<StoryViewerUiState> = combine(slides, author, index, flags, viewers) { slides, author, i, f, viewers ->
        StoryViewerUiState(
            loading = i == UNPOSITIONED,
            authorId = author.id,
            author = author,
            isOwn = stories.value?.firstOrNull()?.story?.isOutgoing == true,
            slides = slides,
            index = i.coerceAtLeast(0),
            paused = f.held || f.replying || f.viewers,
            replying = f.replying,
            showingViewers = f.viewers,
            viewers = viewers,
            sentReaction = f.reaction,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), StoryViewerUiState())

    init {
        viewModelScope.launch {
            stories.collect { list ->
                if (list == null) return@collect
                if (list.isEmpty()) {
                    _events.send(StoryViewerEvent.Close)
                } else if (index.value == UNPOSITIONED || index.value >= list.size) {
                    index.value = if (index.value == UNPOSITIONED) StoryPlayback.startIndex(list, requestedStory) else list.lastIndex
                    requestedStory = null
                }
            }
        }
        viewModelScope.launch {
            combine(stories, index) { list, i -> list?.getOrNull(i)?.story?.id?.let { it to list } }
                .distinctUntilChanged { a, b -> a?.first == b?.first }
                .collect { pair -> pair?.let { (id, list) -> onShown(id, list) } }
        }
    }

    private fun onShown(id: Ulid, list: List<StoryWithViews>) {
        flags.update { it.copy(reaction = null) }
        viewModelScope.launch { repository.markViewed(id) }
        viewModelScope.launch { prefetcher.prefetchAround(list.map { it.story.id }, list.indexOfFirst { it.story.id == id }) }
    }

    fun next() {
        val count = stories.value?.size ?: return
        viewModelScope.launch {
            val authors = repository.observeAuthors().first().map { it.authorUserId }
            val order = StoryPlayback.authorOrder(authors, mutedStories.authors.first(), authorId.value)
            apply(StoryPlayback.next(index.value, count, order, authorId.value))
        }
    }

    fun previous() = apply(StoryPlayback.previous(index.value))

    private fun apply(step: StoryPlayback.Step) {
        when (step) {
            is StoryPlayback.Step.Show -> index.value = step.index
            is StoryPlayback.Step.NextAuthor -> {
                val nextAuthor = step.authorId
                if (nextAuthor == null) {
                    _events.trySend(StoryViewerEvent.Close)
                } else {
                    index.value = UNPOSITIONED
                    authorId.value = nextAuthor
                }
            }
        }
    }

    fun hold(held: Boolean) = flags.update { it.copy(held = held) }

    fun startReply() = flags.update { it.copy(replying = true) }

    fun cancelReply() = flags.update { it.copy(replying = false) }

    fun showViewers(show: Boolean) = flags.update { it.copy(viewers = show) }

    fun sendReply(text: String) {
        if (text.isBlank()) return
        val target = authorId.value
        flags.update { it.copy(replying = false) }
        viewModelScope.launch { _events.send(StoryViewerEvent.OpenChat(replies.reply(target, text))) }
    }

    fun react(emoji: String) {
        val id = currentId() ?: return
        flags.update { it.copy(reaction = emoji) }
        viewModelScope.launch { repository.markViewed(id, emoji) }
    }

    fun deleteCurrent() {
        val id = currentId() ?: return
        flags.update { it.copy(viewers = false) }
        viewModelScope.launch { repository.delete(id) }
    }

    private fun currentId(): Ulid? = stories.value?.getOrNull(index.value)?.story?.id

    fun actions(): StoryViewerActions = StoryViewerActions(
        onNext = ::next,
        onPrevious = ::previous,
        onHold = ::hold,
        onClose = { _events.trySend(StoryViewerEvent.Close) },
        onStartReply = ::startReply,
        onCancelReply = ::cancelReply,
        onSendReply = ::sendReply,
        onReact = ::react,
        onShowViewers = ::showViewers,
        onDelete = ::deleteCurrent,
    )

    private companion object {
        const val UNPOSITIONED = -1
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
