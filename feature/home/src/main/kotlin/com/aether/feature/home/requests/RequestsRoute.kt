package com.aether.feature.home.requests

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
import com.aether.feature.home.data.HomeRepository
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.ui.ChatRow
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
    val colors = AetherTheme.colors
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val listState = rememberLazyListState()
    val parallaxEnabled = !AetherTheme.motion.reducedMotion && !AetherTheme.ecoMode
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().background(colors.canvas).testTag(RequestsTestTags.LIST),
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
                    text = stringResource(R.string.home_requests_title),
                    style = AetherTheme.typography.title,
                    color = homeTitleColor(colors),
                    modifier = Modifier.semantics { heading() },
                )
            }
        }
        item(key = "explainer") {
            Text(
                text = stringResource(R.string.home_requests_explainer),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        if (state.loaded && state.rows.isEmpty()) {
            item(key = "empty") {
                AetherCeramicCard(
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .testTag(RequestsTestTags.EMPTY),
                ) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.home_requests_empty),
                            style = AetherTheme.typography.body,
                            color = colors.inkSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
        items(state.rows, key = { it.id }, contentType = { "chat" }) { row ->
            ChatRow(
                row = row,
                onClick = { onOpenChat(row.id) },
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .scrollDepthParallax(row.id, listState, parallaxEnabled),
            )
        }
    }
}
