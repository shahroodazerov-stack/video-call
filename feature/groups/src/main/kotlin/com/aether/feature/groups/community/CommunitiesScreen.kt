package com.aether.feature.groups.community

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.CommunityDetails
import com.aether.core.sync.groups.CommunityRepository
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsHeaderOrbAction
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTopBar
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@Immutable
data class CommunitySummaryUi(val id: String, val name: String, val description: String?, val topicCount: Int, val isAdmin: Boolean)

@Immutable
data class CommunitiesUiState(val loading: Boolean = true, val communities: ImmutableList<CommunitySummaryUi> = persistentListOf())

internal fun CommunityDetails.toSummary() = CommunitySummaryUi(
    id = id.toString(),
    name = community.name,
    description = community.description,
    topicCount = topics.size,
    isAdmin = isAdmin,
)

/** Every community this account belongs to, by name, so one can be reopened after it was created or joined. */
@HiltViewModel
class CommunitiesViewModel @Inject constructor(communities: CommunityRepository) : ViewModel() {
    val state: StateFlow<CommunitiesUiState> = communities.observeCommunities()
        .map { all -> CommunitiesUiState(false, all.map { it.toSummary() }.sortedBy { it.name.lowercase() }.toImmutableList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), CommunitiesUiState())

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

@Composable
fun CommunitiesRoute(
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onCreate: () -> Unit,
    viewModel: CommunitiesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    CommunitiesScreen(state, onBack, onOpen, onCreate)
}

@Composable
fun CommunitiesScreen(state: CommunitiesUiState, onBack: () -> Unit, onOpen: (String) -> Unit, onCreate: () -> Unit) {
    AetherScaffold(
        topBar = {
            GroupsTopBar(title = stringResource(R.string.groups_communities_title), onBack = onBack) {
                GroupsHeaderOrbAction(
                    icon = Icons.Rounded.Add,
                    contentDescription = stringResource(R.string.groups_communities_new),
                    onClick = onCreate,
                    style = OrbStyle.TurquoiseCrystal,
                    modifier = Modifier.testTag(CommunitiesTags.CREATE),
                )
            }
        },
    ) { padding ->
        when {
            state.loading -> Column(Modifier.padding(padding)) { repeat(SKELETON_ROWS) { ChatListItemSkeleton() } }
            state.communities.isEmpty() -> Box(Modifier.padding(padding).padding(top = 12.dp)) {
                GroupsCard(modifier = Modifier.testTag(CommunitiesTags.EMPTY), elevated = false) {
                    Text(
                        stringResource(R.string.groups_communities_empty),
                        style = AetherTheme.typography.body,
                        color = AetherTheme.colors.inkSecondary,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
            else -> LazyColumn(Modifier.fillMaxSize().testTag(CommunitiesTags.LIST), contentPadding = padding) {
                items(state.communities, key = { it.id }) { community ->
                    GroupsCard(Modifier.padding(vertical = 4.dp)) {
                        GroupsRow(
                            community.name,
                            subtitle = community.description?.takeIf { it.isNotBlank() }
                                ?: pluralStringResource(R.plurals.groups_communities_topics, community.topicCount, community.topicCount),
                            icon = Icons.Rounded.Groups,
                            onClick = { onOpen(community.id) },
                            modifier = Modifier.testTag(CommunitiesTags.row(community.id)),
                        )
                    }
                }
            }
        }
    }
}

object CommunitiesTags {
    const val LIST = "communities_list"
    const val EMPTY = "communities_empty"
    const val CREATE = "communities_create"

    fun row(id: String) = "communities_row_$id"
}

private const val SKELETON_ROWS = 4
