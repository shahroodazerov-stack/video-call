package com.aether.feature.home.requests

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
import com.aether.feature.home.data.HomeRepository
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.ui.ChatRow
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
data class RequestsState(val rows: ImmutableList<ChatRowUi> = persistentListOf(), val loaded: Boolean = false)

/**
 * Message requests: 1:1 chats a non-contact started. Opening one shows the messages with Accept / Block / Delete in
 * place of the composer; nothing (no read receipt, no typing) goes back to the sender until it is accepted.
 */
@HiltViewModel
class RequestsViewModel @Inject constructor(repository: HomeRepository) : ViewModel() {
    val state: StateFlow<RequestsState> = repository.observeRequests()
        .map { RequestsState(it.toImmutableList(), loaded = true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), RequestsState())

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

object RequestsTestTags {
    const val LIST = "requests-list"
    const val EMPTY = "requests-empty"
}

@Composable
fun RequestsRoute(onOpenChat: (String) -> Unit, onBack: () -> Unit, viewModel: RequestsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    RequestsScreen(state, onOpenChat, onBack)
}

@Composable
fun RequestsScreen(state: RequestsState, onOpenChat: (String) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    AetherPage(
        title = stringResource(R.string.home_requests_title),
        onBack = onBack,
        modifier = modifier,
        listModifier = Modifier.testTag(RequestsTestTags.LIST),
    ) {
        item(key = "explainer") {
            Text(
                text = stringResource(R.string.home_requests_explainer),
                style = AetherTheme.typography.bodySmall,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        if (state.loaded && state.rows.isEmpty()) {
            item(key = "empty") {
                EmptyState(
                    icon = AetherIcon.PersonAdd.image,
                    title = stringResource(R.string.home_requests_empty),
                    modifier = Modifier.testTag(RequestsTestTags.EMPTY),
                )
            }
        }
        items(state.rows, key = { it.id }, contentType = { "chat" }) { row ->
            ChatRow(row = row, onClick = { onOpenChat(row.id) }, modifier = Modifier.animateItem())
        }
    }
}
