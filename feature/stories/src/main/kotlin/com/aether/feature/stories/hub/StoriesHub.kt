package com.aether.feature.stories.hub

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.relation.StoryAuthorSummary
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.stories.StoryRepository
import com.aether.feature.stories.R
import com.aether.feature.stories.common.ageLabel
import com.aether.feature.stories.data.MutedStories
import com.aether.feature.stories.viewer.StoryPlayback
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Duration
import java.time.Instant
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Immutable
data class StoryAuthorUi(
    val authorId: String,
    val name: String,
    val avatar: AvatarUiModel,
    val isSelf: Boolean,
    val unseen: Int,
    val latestMinutesAgo: Long,
)

@Immutable
data class StoriesHubUiState(
    val loading: Boolean = true,
    val mine: StoryAuthorUi? = null,
    val others: ImmutableList<StoryAuthorUi> = persistentListOf(),
    val muted: ImmutableList<StoryAuthorUi> = persistentListOf(),
)

object StoriesHubTestTags {
    const val ADD = "stories-add"
    const val MY_STORY = "stories-mine"
    const val EMPTY = "stories-empty"
    fun author(id: String) = "stories-author-$id"
}

/** Maps the Room author summaries (own first, then unseen, newest) to hub rows; pure and unit-tested. */
object StoriesHubMapper {
    fun map(
        authors: List<StoryAuthorSummary>,
        people: Map<String, UserEntity>,
        selfId: String?,
        now: Instant,
        muted: Set<String> = emptySet(),
    ): StoriesHubUiState {
        val rows = authors.map { author ->
            val base = StoryPlayback.avatarOf(author.authorUserId, people[author.authorUserId])
            StoryAuthorUi(
                authorId = author.authorUserId,
                name = base.displayName,
                avatar = base.copy(story = if (author.unseenCount > 0) StoryRingState.Unseen else StoryRingState.Seen),
                isSelf = author.authorUserId == selfId,
                unseen = author.unseenCount,
                latestMinutesAgo = Duration.between(author.latestAt, now).toMinutes().coerceAtLeast(0),
            )
        }
        val (mine, others) = rows.partition { it.isSelf }
        val (quiet, shown) = others.partition { it.authorId in muted }
        return StoriesHubUiState(
            loading = false,
            mine = mine.firstOrNull(),
            others = shown.toImmutableList(),
            muted = quiet.map { it.copy(avatar = it.avatar.copy(story = StoryRingState.Seen)) }.toImmutableList(),
        )
    }
}

@HiltViewModel
class StoriesHubViewModel @Inject constructor(
    repository: StoryRepository,
    private val users: UserDao,
    private val clock: Clock,
    dispatchers: AetherDispatchers,
    private val mutedStories: MutedStories,
) : ViewModel() {
    val state: StateFlow<StoriesHubUiState> = combine(
        repository.observeAuthors(),
        users.observeSelf(),
        mutedStories.authors,
    ) { authors, self, muted ->
        val people = users.getAll(authors.map { it.authorUserId }).associateBy { it.id }
        StoriesHubMapper.map(authors, people, self?.id, Instant.ofEpochMilli(clock.nowMillis()), muted)
    }
        .flowOn(dispatchers.default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), StoriesHubUiState())

    fun toggleMute(authorId: String) {
        viewModelScope.launch { mutedStories.toggle(authorId) }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

@Composable
fun StoriesHubRoute(onOpen: (String) -> Unit, onCreate: () -> Unit, onBack: () -> Unit, viewModel: StoriesHubViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    StoriesHubScreen(state, onOpen, onCreate, onBack, onToggleMute = viewModel::toggleMute)
}

/** The Stories tab: your story first, then contacts with unseen stories, then the ones already seen. */
@Composable
fun StoriesHubScreen(
    state: StoriesHubUiState,
    onOpen: (String) -> Unit,
    onCreate: () -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onToggleMute: (String) -> Unit = {},
) {
    val colors = AetherTheme.colors
    Column(modifier.fillMaxSize().background(colors.canvas).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.stories_back), tint = colors.ink) }
            }
            Text(
                stringResource(R.string.stories_title),
                Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
                style = AetherTheme.typography.headline,
                color = colors.ink,
            )
            IconButton(onCreate, Modifier.testTag(StoriesHubTestTags.ADD)) {
                Icon(Icons.Rounded.AddCircle, stringResource(R.string.stories_add), tint = colors.accent)
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            item(key = "mine") {
                val mine = state.mine
                AuthorRow(
                    avatar = mine?.avatar ?: AvatarUiModel(id = "self", displayName = stringResource(R.string.stories_my_story)),
                    title = stringResource(R.string.stories_my_story),
                    subtitle = mine?.let { ageLabel(it.latestMinutesAgo) } ?: stringResource(R.string.stories_add),
                    modifier = Modifier.testTag(StoriesHubTestTags.MY_STORY),
                    onClick = { if (mine != null) onOpen(mine.authorId) else onCreate() },
                )
            }
            if (!state.loading && state.others.isEmpty() && state.muted.isEmpty()) {
                item(key = "empty") {
                    Text(
                        stringResource(R.string.stories_empty),
                        Modifier.padding(24.dp).testTag(StoriesHubTestTags.EMPTY),
                        style = AetherTheme.typography.body,
                        color = colors.inkSecondary,
                    )
                }
            }
            items(state.others, key = { it.authorId }) { author ->
                val status = if (author.unseen > 0) {
                    pluralStringResource(R.plurals.stories_new_count, author.unseen, author.unseen)
                } else {
                    stringResource(R.string.stories_all_seen)
                }
                AuthorRow(
                    avatar = author.avatar,
                    title = author.name,
                    subtitle = "$status · ${ageLabel(author.latestMinutesAgo)}",
                    modifier = Modifier.testTag(StoriesHubTestTags.author(author.authorId)),
                    onClick = { onOpen(author.authorId) },
                    longClickLabel = stringResource(R.string.stories_mute),
                    onLongClick = { onToggleMute(author.authorId) },
                )
            }
            if (state.muted.isNotEmpty()) {
                item(key = "muted-header") {
                    Text(
                        stringResource(R.string.stories_muted),
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                        style = AetherTheme.typography.labelSmall,
                        color = colors.inkSecondary,
                    )
                }
            }
            items(state.muted, key = { it.authorId }) { author ->
                AuthorRow(
                    avatar = author.avatar,
                    title = author.name,
                    subtitle = ageLabel(author.latestMinutesAgo),
                    modifier = Modifier.testTag(StoriesHubTestTags.author(author.authorId)),
                    onClick = { onOpen(author.authorId) },
                    longClickLabel = stringResource(R.string.stories_unmute),
                    onLongClick = { onToggleMute(author.authorId) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AuthorRow(
    avatar: AvatarUiModel,
    title: String,
    subtitle: String,
    modifier: Modifier,
    onClick: () -> Unit,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = title,
                onLongClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        AetherAvatar(avatar, size = 56.dp, contentDescription = null)
        Spacer(Modifier.size(14.dp))
        Box(Modifier.weight(1f)) {
            Column {
                Text(title, style = AetherTheme.typography.bodyEmphasis, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = AetherTheme.typography.caption, color = colors.inkSecondary, maxLines = 1)
            }
        }
    }
}
