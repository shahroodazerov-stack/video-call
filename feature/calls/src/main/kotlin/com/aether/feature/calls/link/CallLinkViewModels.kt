package com.aether.feature.calls.link

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.navigation.CallLink
import com.aether.core.common.toHex
import com.aether.core.sync.calls.CallLinks
import com.aether.core.webrtc.group.CallRoom
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.engine.CallTargetResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** [link] and [url] are set once the link exists. */
@Immutable
data class NewCallLinkUi(
    val video: Boolean = true,
    val busy: Boolean = false,
    val failed: Boolean = false,
    val link: CallLink? = null,
    val url: String = "",
)

@HiltViewModel
class NewCallLinkViewModel @Inject constructor(private val links: CallLinks) : ViewModel() {
    private val _state = MutableStateFlow(NewCallLinkUi())
    val state: StateFlow<NewCallLinkUi> = _state.asStateFlow()

    fun setVideo(video: Boolean) = _state.update { it.copy(video = video) }

    fun create() = working {
        val link = links.create(_state.value.video)
        _state.update { it.copy(link = link, url = links.url(link)) }
    }

    fun delete() = working {
        links.delete((_state.value.link ?: return@working).token)
        _state.update { NewCallLinkUi(video = it.video) }
    }

    private fun working(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, failed = false) }
        viewModelScope.launch {
            val failed = failsToReachGateway(block)
            _state.update { it.copy(busy = false, failed = failed) }
        }
    }
}

@Immutable
sealed interface JoinCallLinkUi {
    data object Loading : JoinCallLinkUi

    /** Unknown, expired or deleted, or the address is incomplete. */
    data object Gone : JoinCallLinkUi

    data object Failed : JoinCallLinkUi

    /** [creator] is `null` when this device does not know them. */
    data class Ready(val creator: String?, val participants: Int, val video: Boolean) : JoinCallLinkUi

    class Joining(val target: CallTarget.Group, val video: Boolean) : JoinCallLinkUi
}

@HiltViewModel
class JoinCallLinkViewModel @Inject constructor(private val links: CallLinks, private val targets: CallTargetResolver) : ViewModel() {
    private val _state = MutableStateFlow<JoinCallLinkUi>(JoinCallLinkUi.Loading)
    val state: StateFlow<JoinCallLinkUi> = _state.asStateFlow()
    private var link: CallLink? = null

    fun open(token: String, key: String) {
        if (link != null) return
        link = CallLink.of(token, key)
        load()
    }

    fun load() {
        val token = link?.token
        if (token == null) {
            _state.value = JoinCallLinkUi.Gone
            return
        }
        _state.value = JoinCallLinkUi.Loading
        viewModelScope.launch {
            val failed = failsToReachGateway {
                val info = links.find(token)
                val creator = info?.creator?.let(Ulid::parseOrNull)?.let { targets.participantName(it.toBytes().toHex()) }
                _state.value = if (info == null) JoinCallLinkUi.Gone else JoinCallLinkUi.Ready(creator, info.participants, info.video)
            }
            if (failed) _state.value = JoinCallLinkUi.Failed
        }
    }

    fun join(title: String, video: Boolean) {
        val link = link ?: return
        viewModelScope.launch {
            _state.value = JoinCallLinkUi.Joining(CallTarget.Group(CallRoom.Link(link), title, targets.selfName()), video)
        }
    }
}

private suspend fun failsToReachGateway(block: suspend () -> Unit): Boolean = try {
    block()
    false
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    SafeLogger.w("CallLinks", e) { "call link request failed" }
    true
}
