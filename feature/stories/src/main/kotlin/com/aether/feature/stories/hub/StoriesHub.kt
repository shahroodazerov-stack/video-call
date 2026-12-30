package com.aether.feature.stories.hub

import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.itemsIndexed
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import com.aether.core.designsystem.controls.AetherHeader
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.scaffold.AetherScaffold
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
import kotlin.math.max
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

/**
 * Everybody's day as a raft of bubbles: yours first, then the ones you have not looked into, which are larger and
 * alive, then the ones already seen. The middle column hangs lower, so they pack like foam.
 */
@Composable
fun StoriesHubScreen(
    state: StoriesHubUiState,
    onOpen: (String) -> Unit,
    onCreate: () -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onToggleMute: (String) -> Unit = {},
) {
    val raft = if (state.others.size + state.muted.size <= FEW || LocalDensity.current.fontScale >= LARGE_TYPE) Raft.Roomy else Raft.Full
    AetherScaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            AetherHeader(stringResource(R.string.stories_title), onBack = onBack) {
                AetherPebble(
                    onClick = onCreate,
                    contentDescription = stringResource(R.string.stories_add),
                    modifier = Modifier.testTag(StoriesHubTestTags.ADD),
                    style = PebbleStyle.Mine,
                    haptic = HapticEvent.PrimaryTap,
                ) {
                    Icon(AetherIcon.Add.image, contentDescription = null, modifier = Modifier.size(24.dp))
                }
            }
        },
    ) { insets ->
        LazyVerticalStaggeredGrid(
            columns = StaggeredGridCells.Fixed(raft.columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = insets.calculateTopPadding() + 12.dp,
                bottom = insets.calculateBottomPadding() + 32.dp,
            ),
            verticalItemSpacing = 22.dp,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item(key = "mine") { MyStory(state.mine, raft, onOpen, onCreate) }
            itemsIndexed(state.others, key = { _, it -> it.authorId }) { index, author ->
                AuthorBubble(
                    author = author,
                    raft = raft,
                    status = if (author.unseen > 0) {
                        pluralStringResource(R.plurals.stories_new_count, author.unseen, author.unseen)
                    } else {
                        stringResource(R.string.stories_all_seen)
                    },
                    longClickLabel = stringResource(R.string.stories_mute),
                    onOpen = onOpen,
                    onToggleMute = onToggleMute,
                    modifier = if (index == 0) Modifier.padding(top = raft.large * HANG) else Modifier,
                )
            }
            if (!state.loading && state.others.isEmpty() && state.muted.isEmpty()) {
                item(key = "empty", span = StaggeredGridItemSpan.FullLine) {
                    Text(
                        text = stringResource(R.string.stories_empty),
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 20.dp).testTag(StoriesHubTestTags.EMPTY),
                        style = AetherTheme.typography.body,
                        color = AetherTheme.colors.inkSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            if (state.muted.isNotEmpty()) {
                item(key = "muted-header", span = StaggeredGridItemSpan.FullLine) {
                    SectionTitle(stringResource(R.string.stories_muted))
                }
            }
            items(state.muted, key = { it.authorId }) { author ->
                AuthorBubble(
                    author = author,
                    raft = raft,
                    status = null,
                    longClickLabel = stringResource(R.string.stories_unmute),
                    onOpen = onOpen,
                    onToggleMute = onToggleMute,
                    muted = true,
                )
            }
        }
    }
}

/** How large the bubbles are: a few people get more room than a crowd. */
private enum class Raft(val columns: Int, val large: Dp, val small: Dp) {
    Roomy(2, 156.dp, 118.dp),
    Full(3, 108.dp, 84.dp),
}

@Composable
private fun MyStory(mine: StoryAuthorUi?, raft: Raft, onOpen: (String) -> Unit, onCreate: () -> Unit) {
    val press = rememberPress()
    StoryBubble(
        title = stringResource(R.string.stories_my_story),
        subtitle = mine?.let { ageLabel(it.latestMinutesAgo) } ?: stringResource(R.string.stories_add),
        press = press,
        onClick = { if (mine != null) onOpen(mine.authorId) else onCreate() },
        modifier = Modifier.testTag(StoriesHubTestTags.MY_STORY),
    ) {
        if (mine != null) {
            AetherAvatar(mine.avatar, size = raft.large, contentDescription = null, press = press)
        } else {
            Box(Modifier.size(raft.large).soapBubble(flowing = true, seed = 5.2f, press = press), contentAlignment = Alignment.Center) {
                Icon(AetherIcon.Add.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(32.dp))
            }
        }
    }
}

@Composable
private fun AuthorBubble(
    author: StoryAuthorUi,
    raft: Raft,
    status: String?,
    longClickLabel: String,
    onOpen: (String) -> Unit,
    onToggleMute: (String) -> Unit,
    modifier: Modifier = Modifier,
    muted: Boolean = false,
) {
    val press = rememberPress()
    val age = ageLabel(author.latestMinutesAgo)
    StoryBubble(
        title = author.name,
        subtitle = if (status == null) age else "$status · $age",
        press = press,
        onClick = { onOpen(author.authorId) },
        onLongClick = { onToggleMute(author.authorId) },
        longClickLabel = longClickLabel,
        modifier = modifier.testTag(StoriesHubTestTags.author(author.authorId)),
    ) {
        AetherAvatar(
            model = author.avatar,
            size = if (author.unseen > 0 && !muted) raft.large else raft.small,
            contentDescription = null,
            press = press,
            modifier = if (muted) Modifier.alpha(MUTED) else Modifier,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StoryBubble(
    title: String,
    subtitle: String,
    press: PressState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    bubble: @Composable () -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .squish(press, give = Give.Soft, haptic = HapticEvent.StoryOpen)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClickLabel = title,
                onLongClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        bubble()
        Spacer(Modifier.height(10.dp))
        Text(
            title,
            style = AetherTheme.typography.label,
            color = AetherTheme.colors.ink,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            subtitle,
            style = AetherTheme.typography.labelSmall,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

private const val LARGE_TYPE = 1.5f
private const val MUTED = 0.6f
private const val FEW = 6

/** The second column starts this much of a bubble lower, so that the raft does not stand in rows. */
private const val HANG = 0.42f
