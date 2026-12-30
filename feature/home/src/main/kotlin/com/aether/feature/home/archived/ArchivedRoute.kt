package com.aether.feature.home.archived

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.data.ChatListActions
import com.aether.feature.home.data.HomeRepository
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.ui.SwipeableChatRow
import com.aether.feature.home.ui.homeTitleColor
import com.aether.feature.home.ui.orbIconTint
import com.aether.feature.home.ui.scrollDepthParallax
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
    val colors = AetherTheme.colors
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val haptics = AetherTheme.haptics
    val listState = rememberLazyListState()
    val parallaxEnabled = !AetherTheme.motion.reducedMotion && !AetherTheme.ecoMode
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().background(colors.canvas).testTag(ArchivedTestTags.LIST),
        contentPadding = PaddingValues(top = insets.calculateTopPadding(), bottom = insets.calculateBottomPadding() + 28.dp),
    ) {
        item(key = "top-bar") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AetherOrbButton(
                    onClick = onBack,
                    contentDescription = stringResource(R.string.search_back),
                    size = 48.dp,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = null,
                        tint = orbIconTint(colors),
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.home_archived_title),
                    style = AetherTheme.typography.title,
                    color = homeTitleColor(colors),
                    modifier = Modifier.semantics { heading() },
                )
            }
        }
        if (state.loaded && state.rows.isEmpty()) {
            item(key = "empty") {
                AetherCeramicCard(
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .testTag(ArchivedTestTags.EMPTY),
                ) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.home_archived_empty),
                            style = AetherTheme.typography.body,
                            color = colors.inkSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
        items(state.rows, key = { it.id }, contentType = { "chat" }) { row ->
            SwipeableChatRow(
                row = row,
                onClick = { onOpenChat(row.id) },
                onLongClick = { onOpenChat(row.id) },
                onAction = { onSwipe(row.id, it) },
                haptics = haptics,
                modifier = Modifier.scrollDepthParallax(row.id, listState, parallaxEnabled),
            )
        }
    }
}
