package com.aether.app

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.AccountState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the root of the UI shows, derived from the encrypted account record. */
@Immutable
sealed interface StartRoute {
    /** Account record not read yet: the system splash stays up. */
    data object Pending : StartRoute

    data class Graph(val start: AetherDestination) : StartRoute

    /** The Keystore-sealed account record exists but cannot be opened; never treated as a sign-out. */
    data object SecureStorageUnavailable : StartRoute
}

@HiltViewModel
class StartupViewModel @Inject constructor(private val accounts: AccountManager) : ViewModel() {
    val route: StateFlow<StartRoute> = accounts.state
        .runningFold(routeFor(accounts.state.value)) { previous, state -> next(previous, state) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, routeFor(accounts.state.value))

    init {
        viewModelScope.launch { accounts.load() }
    }

    fun retry() {
        viewModelScope.launch { accounts.load() }
    }

    companion object {
        /**
         * Like [routeFor], except that a registered account keeps the graph it is in: the auth flow continues with
         * profile setup and navigates to Home itself, instead of the whole NavHost being swapped out underneath it the
         * moment the OTP is accepted or the name is saved.
         */
        fun next(previous: StartRoute, state: AccountState): StartRoute {
            return if (previous is StartRoute.Graph && state is AccountState.Registered) previous else routeFor(state)
        }

        fun routeFor(state: AccountState): StartRoute = when (state) {
            AccountState.Loading -> StartRoute.Pending
            AccountState.Unregistered -> StartRoute.Graph(AetherDestination.Onboarding)
            is AccountState.Registered -> StartRoute.Graph(
                // Sign-up was interrupted before a name was saved: go on with its remaining steps. A linked device
                // gets the name from the primary one.
                if (state.isPrimary && state.displayName == null) AetherDestination.RestoreBackup else AetherDestination.Home,
            )
            is AccountState.Unavailable -> StartRoute.SecureStorageUnavailable
        }
    }
}
