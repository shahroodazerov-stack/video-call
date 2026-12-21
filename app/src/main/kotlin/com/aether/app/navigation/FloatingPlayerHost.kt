package com.aether.app.navigation

import androidx.compose.runtime.Composable
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.core.media.pip.FloatingPlayerController
import com.aether.core.media.pip.FloatingVideoPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Activity-scoped handle on the app-wide floating video player. */
@HiltViewModel
class FloatingPlayerHostViewModel @Inject constructor(val controller: FloatingPlayerController) : ViewModel() {
    override fun onCleared() = controller.close()
}

/**
 * The floating video window drawn above every screen, so a video started from the media viewer keeps playing while
 * the user goes back to the chat. Expanding it reopens the message in the viewer.
 */
@Composable
fun FloatingPlayerHost(navigator: AetherNavigator, viewModel: FloatingPlayerHostViewModel = hiltViewModel()) {
    FloatingVideoPlayer(
        controller = viewModel.controller,
        onExpand = { key ->
            val parts = key.split('/')
            if (parts.size == 2) {
                viewModel.controller.close()
                navigator.navigate(AetherDestination.MediaViewer(parts[0], parts[1]))
            }
        },
    )
}
