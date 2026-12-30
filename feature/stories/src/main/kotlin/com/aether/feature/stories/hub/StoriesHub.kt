package com.aether.feature.stories.hub

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.stories.StoryRepository
import com.aether.feature.stories.R
import com.aether.feature.stories.common.StoryHubCard
import com.aether.feature.stories.common.StoryHubCardShape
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

private val HubTopBarShape = RoundedCornerShape(24.dp)
private val HubTopBarGlassSpec = GlassSpec(
    blurRadius = 26.dp,
    noiseAlpha = 0.04f,
    highlightAlpha = 0.24f,
    highlightFalloff = 20.dp,
    fallbackMinAlpha = 0.90f,
    hairlineWidth = 0.8.dp,
)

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
    AetherScaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = colors.canvas,
        background = { StoriesHubAtmosphere() },
        topBar = { StoriesHubTopBar(onBack = onBack, onCreate = onCreate) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "mine") {
                val mine = state.mine
                StoryHubCard(
                    avatar = mine?.avatar ?: AvatarUiModel(id = "self", displayName = stringResource(R.string.stories_my_story)),
                    title = stringResource(R.string.stories_my_story),
                    subtitle = mine?.let { ageLabel(it.latestMinutesAgo) } ?: stringResource(R.string.stories_add),
                    hasUnseen = mine != null && mine.unseen > 0,
                    showCreateBadge = mine == null,
                    modifier = Modifier.testTag(StoriesHubTestTags.MY_STORY),
                    onClick = { if (mine != null) onOpen(mine.authorId) else onCreate() },
                )
            }
            if (!state.loading && state.others.isEmpty() && state.muted.isEmpty()) {
                item(key = "empty") {
                    AetherCeramicCard(shape = StoryHubCardShape) {
                        Text(
                            text = stringResource(R.string.stories_empty),
                            modifier = Modifier.fillMaxWidth().padding(24.dp).testTag(StoriesHubTestTags.EMPTY),
                            style = AetherTheme.typography.body,
                            color = colors.inkSecondary,
                        )
                    }
                }
            }
            items(state.others, key = { it.authorId }) { author ->
                val status = if (author.unseen > 0) {
                    pluralStringResource(R.plurals.stories_new_count, author.unseen, author.unseen)
                } else {
                    stringResource(R.string.stories_all_seen)
                }
                StoryHubCard(
                    avatar = author.avatar,
                    title = author.name,
                    subtitle = "$status · ${ageLabel(author.latestMinutesAgo)}",
                    hasUnseen = author.unseen > 0,
                    modifier = Modifier.testTag(StoriesHubTestTags.author(author.authorId)),
                    onClick = { onOpen(author.authorId) },
                    longClickLabel = stringResource(R.string.stories_mute),
                    onLongClick = { onToggleMute(author.authorId) },
                )
            }
            if (state.muted.isNotEmpty()) {
                item(key = "muted-header") {
                    Text(
                        text = stringResource(R.string.stories_muted),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp).semantics { heading() },
                        style = AetherTheme.typography.labelSmall,
                        color = if (colors.isDark) colors.specularHighlight else colors.inkSecondary,
                    )
                }
            }
            items(state.muted, key = { it.authorId }) { author ->
                StoryHubCard(
                    avatar = author.avatar,
                    title = author.name,
                    subtitle = ageLabel(author.latestMinutesAgo),
                    hasUnseen = false,
                    muted = true,
                    modifier = Modifier.testTag(StoriesHubTestTags.author(author.authorId)),
                    onClick = { onOpen(author.authorId) },
                    longClickLabel = stringResource(R.string.stories_unmute),
                    onLongClick = { onToggleMute(author.authorId) },
                )
            }
        }
    }
}

@Composable
private fun StoriesHubTopBar(onBack: (() -> Unit)?, onCreate: () -> Unit) {
    val colors = AetherTheme.colors
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        AetherGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = HubTopBarShape,
            tint = colors.surfaceGlass,
            spec = HubTopBarGlassSpec,
            shadowElevation = 10.dp,
            border = colors.hairline.copy(alpha = 0.5f),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onBack != null) {
                    AetherOrbButton(
                        onClick = onBack,
                        contentDescription = stringResource(R.string.stories_back),
                        size = 40.dp,
                        style = OrbStyle.SmokedGlass,
                        haptic = HapticEvent.CeramicTap,
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                } else {
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = stringResource(R.string.stories_title),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = AetherTheme.typography.headline,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(10.dp))
                AetherOrbButton(
                    onClick = onCreate,
                    contentDescription = stringResource(R.string.stories_add),
                    modifier = Modifier.testTag(StoriesHubTestTags.ADD),
                    size = 44.dp,
                    style = OrbStyle.TurquoiseCrystal,
                    haptic = HapticEvent.CrystalSendPop,
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun StoriesHubAtmosphere() {
    val colors = AetherTheme.colors
    if (AetherTheme.ecoMode) return
    val glowAlpha = if (colors.isDark) 0.08f else 0.05f
    val goldAlpha = if (colors.isDark) 0.05f else 0.04f
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                val radius = max(size.width, size.height) * 0.65f
                drawRect(
                    brush = Brush.radialGradient(
                        0.0f to colors.causticGlow.copy(alpha = glowAlpha),
                        0.55f to Color.Transparent,
                        center = Offset(size.width * 0.18f, size.height * 0.08f),
                        radius = radius.coerceAtLeast(1f),
                    ),
                )
                drawRect(
                    brush = Brush.radialGradient(
                        0.0f to colors.specularHighlight.copy(alpha = goldAlpha),
                        0.55f to Color.Transparent,
                        center = Offset(size.width * 0.88f, size.height * 0.22f),
                        radius = radius.coerceAtLeast(1f),
                    ),
                )
            },
    )
}
