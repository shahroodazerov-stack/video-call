package com.aether.feature.stories.viewer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun StoryViewerRoute(
    onClose: () -> Unit,
    onOpenChat: (String) -> Unit,
    onReport: (String) -> Unit,
    viewModel: StoryViewerViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val close by rememberUpdatedState(onClose)
    val openChat by rememberUpdatedState(onOpenChat)
    val report by rememberUpdatedState(onReport)
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                StoryViewerEvent.Close -> close()
                is StoryViewerEvent.OpenChat -> openChat(event.chatId)
            }
        }
    }
    val actions = remember(viewModel) { viewModel.actions().copy(onReport = { report(viewModel.state.value.authorId) }) }
    StoryViewerScreen(state, actions)
}
