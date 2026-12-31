package com.aether.feature.auth.server

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.aether.core.network.server.ServerCode
import com.aether.core.network.server.ServerCodeStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ServerCodeProblem {
    NotACode,

    /** A signed-in account lives on one gateway; only its new address may replace the old one. */
    OtherServer,
}

@Immutable
data class ServerConnectUiState(
    val connected: Boolean = false,
    val problem: ServerCodeProblem? = null,
    /** The code was saved; the app has to start again to use it. */
    val saved: Boolean = false,
)

@HiltViewModel
class ServerConnectViewModel @Inject constructor(private val store: ServerCodeStore, savedState: SavedStateHandle) : ViewModel() {
    private val signedIn: Boolean = savedState[SIGNED_IN] ?: false
    private val mutable = MutableStateFlow(ServerConnectUiState(connected = store.load() != null))
    val state: StateFlow<ServerConnectUiState> = mutable.asStateFlow()

    /** `true` once the code is taken, which stops the scanner. */
    fun submit(text: String): Boolean {
        if (mutable.value.saved) return true
        val code = ServerCode.parse(text)
        val problem = when {
            code == null -> ServerCodeProblem.NotACode
            signedIn && store.load()?.pin != code.pin -> ServerCodeProblem.OtherServer
            else -> null
        }
        if (code == null || problem != null) {
            mutable.value = mutable.value.copy(problem = problem)
            return false
        }
        store.save(code)
        mutable.value = mutable.value.copy(problem = null, saved = true)
        return true
    }

    companion object {
        /** Navigation argument of [com.aether.core.common.navigation.AetherDestination.ServerConnect]. */
        const val SIGNED_IN = "signedIn"
    }
}
