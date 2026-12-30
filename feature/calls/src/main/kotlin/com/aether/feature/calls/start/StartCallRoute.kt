package com.aether.feature.calls.start

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.calls.R
import com.aether.feature.calls.active.OutgoingCall
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.engine.CallTargetResolver
import com.aether.feature.calls.group.GroupCallRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Resolution of a "start call" request: still looking, a callable target, or a chat that cannot be called. */
sealed interface StartCallState {
    data object Resolving : StartCallState

    class Ready(val target: CallTarget) : StartCallState

    data object Unavailable : StartCallState
}

@HiltViewModel
class StartCallViewModel @Inject constructor(private val targets: CallTargetResolver) : ViewModel() {
    private val _state = MutableStateFlow<StartCallState>(StartCallState.Resolving)
    val state: StateFlow<StartCallState> = _state.asStateFlow()
    private var chatId: String? = null

    fun resolve(chatId: String) {
        if (this.chatId == chatId) return
        this.chatId = chatId
        viewModelScope.launch {
            _state.value = targets.resolve(chatId)?.let(StartCallState::Ready) ?: StartCallState.Unavailable
        }
    }
}

/**
 * The [com.aether.core.common.navigation.AetherDestination.StartCall] screen: resolves the chat, then becomes the 1:1
 * call screen (placing the call) or the group call screen (joining the group's room).
 */
@Composable
fun StartCallRoute(chatId: String, video: Boolean, onFinished: () -> Unit, viewModel: StartCallViewModel = hiltViewModel()) {
    LaunchedEffect(chatId) { viewModel.resolve(chatId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    when (val current = state) {
        StartCallState.Resolving -> Box(Modifier.fillMaxSize().background(Color.Black))
        StartCallState.Unavailable -> {
            LaunchedEffect(Unit) {
                delay(UNAVAILABLE_NOTICE_MS)
                onFinished()
            }
            Box(Modifier.fillMaxSize().background(Color.Black).padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.start_call_unavailable),
                    style = AetherTheme.typography.title,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
            }
        }
        is StartCallState.Ready -> when (val target = current.target) {
            is CallTarget.Direct -> {
                val outgoing = remember(target) { OutgoingCall(target.peerUserId, video) }
                OngoingCallRoute(onFinished = onFinished, outgoing = outgoing)
            }
            is CallTarget.Group -> GroupCallRoute(target = target, video = video, onFinished = onFinished)
        }
    }
}

private const val UNAVAILABLE_NOTICE_MS = 2_000L
