package com.aether.feature.home.archived

import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.data.ChatListActions
import com.aether.feature.home.data.HomeRepository
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.ui.SwipeableChatRow
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Immutable
data class ArchivedState(val rows: ImmutableList<ChatRowUi> = persistentListOf(), val loaded: Boolean = false)

/** The Archive (reached from Home's "Archived (n)" row): the same rows and swipe actions as Home, read from Room. */
@HiltViewModel
class ArchivedViewModel @Inject constructor(
    repository: HomeRepository,
    private val actions: ChatListActions,
) : ViewModel() {
    val state: StateFlow<ArchivedState> = repository.observeArchived()
        .map { ArchivedState(it.toImmutableList(), loaded = true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ArchivedState())

    /** Swiping applies the row action; [ChatSwipeAction.ToggleArchive] moves the chat back to the main list. */
    fun onSwipe(chatId: String, action: ChatSwipeAction) {
        viewModelScope.launch { actions.apply(chatId, action) }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

object ArchivedTestTags {
    const val LIST = "archived-list"
    const val EMPTY = "archived-empty"
}

@Composable
fun ArchivedRoute(onOpenChat: (String) -> Unit, onBack: () -> Unit, viewModel: ArchivedViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ArchivedScreen(state, onOpenChat, viewModel::onSwipe, onBack)
}

@Composable
fun ArchivedScreen(
    state: ArchivedState,
    onOpenChat: (String) -> Unit,
    onSwipe: (String, ChatSwipeAction) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = AetherTheme.haptics
    AetherPage(
        title = stringResource(R.string.home_archived_title),
        onBack = onBack,
        modifier = modifier,
        listModifier = Modifier.testTag(ArchivedTestTags.LIST),
    ) {
        if (state.loaded && state.rows.isEmpty()) {
            item(key = "empty") {
                EmptyState(
                    icon = AetherIcon.Archive.image,
                    title = stringResource(R.string.home_archived_empty),
                    modifier = Modifier.testTag(ArchivedTestTags.EMPTY),
                )
            }
        }
        items(state.rows, key = { it.id }, contentType = { "chat" }) { row ->
            SwipeableChatRow(
                row = row,
                onClick = { onOpenChat(row.id) },
                onLongClick = { onOpenChat(row.id) },
                onAction = { onSwipe(row.id, it) },
                haptics = haptics,
                modifier = Modifier.animateItem(),
            )
        }
    }
}
