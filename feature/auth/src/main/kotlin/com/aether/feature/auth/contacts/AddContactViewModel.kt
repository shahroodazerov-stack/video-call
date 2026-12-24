package com.aether.feature.auth.contacts

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.log.SafeLogger
import com.aether.core.sync.discovery.AddContactResult
import com.aether.core.sync.discovery.ContactLink
import com.aether.feature.auth.profile.UsernameRules
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface DiscoveryStatus {
    data object Idle : DiscoveryStatus
    data object Running : DiscoveryStatus
    data class Done(val checked: Int, val found: Int) : DiscoveryStatus
    data object PermissionDenied : DiscoveryStatus
    data object Failed : DiscoveryStatus
}

enum class AddStatus { Idle, Searching, Added, NotFound, Self, InvalidCode, CameraDenied, Failed }

@Immutable
data class AddContactUiState(
    val contacts: ImmutableList<ContactRow> = persistentListOf(),
    val discovery: DiscoveryStatus = DiscoveryStatus.Idle,
    val username: String = "",
    val addStatus: AddStatus = AddStatus.Idle,
    /** This account's QR payload ([ContactLink.encode]); null until loaded. */
    val selfCode: String? = null,
    val scanning: Boolean = false,
) {
    val canAddUsername: Boolean get() = UsernameRules.normalize(username) != null && addStatus != AddStatus.Searching
}

/**
 * Phase 084 — find people: private address-book discovery (after the READ_CONTACTS grant), add by `@username`, and
 * show/scan contact QR codes. The contact list is the encrypted database's contacts, observed live.
 */
@HiltViewModel
class AddContactViewModel @Inject constructor(private val repository: ContactsRepository) : ViewModel() {
    private val local = MutableStateFlow(AddContactUiState())

    val state: StateFlow<AddContactUiState> = combine(local, repository.observeContacts()) { state, contacts ->
        state.copy(contacts = contacts.toImmutableList())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), AddContactUiState())

    init {
        viewModelScope.launch {
            val link = try {
                repository.selfLink()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "own code unavailable" }
                null
            }
            local.update { it.copy(selfCode = link?.encode()) }
        }
    }

    fun onContactsPermission(granted: Boolean) {
        if (!granted) {
            local.update { it.copy(discovery = DiscoveryStatus.PermissionDenied) }
            return
        }
        if (local.value.discovery == DiscoveryStatus.Running) return
        local.update { it.copy(discovery = DiscoveryStatus.Running) }
        viewModelScope.launch {
            val status = try {
                val result = repository.discoverFromAddressBook()
                DiscoveryStatus.Done(result.checked, result.found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "discovery failed" }
                DiscoveryStatus.Failed
            } catch (e: SecurityException) {
                SafeLogger.w(TAG, e) { "contacts permission revoked" }
                DiscoveryStatus.PermissionDenied
            }
            local.update { it.copy(discovery = status) }
        }
    }

    fun onUsernameChanged(value: String) {
        local.update { it.copy(username = value.trim().take(UsernameRules.MAX + 1), addStatus = AddStatus.Idle) }
    }

    fun addUsername() {
        val name = UsernameRules.normalize(local.value.username) ?: return
        add { repository.addByUsername(name) }
    }

    fun setScanning(scanning: Boolean) {
        local.update { it.copy(scanning = scanning, addStatus = if (scanning) AddStatus.Idle else it.addStatus) }
    }

    fun onCameraDenied() {
        local.update { it.copy(addStatus = AddStatus.CameraDenied) }
    }

    /** A scanned payload; returns true when it is an Aether contact code (scanning then stops). */
    fun onScanned(text: String): Boolean {
        val link = ContactLink.parse(text)
        if (link == null) {
            local.update { it.copy(addStatus = AddStatus.InvalidCode) }
            return false
        }
        local.update { it.copy(scanning = false) }
        add { repository.addByLink(link) }
        return true
    }

    private fun add(block: suspend () -> AddContactResult) {
        local.update { it.copy(addStatus = AddStatus.Searching) }
        viewModelScope.launch {
            val status = try {
                when (block()) {
                    is AddContactResult.Added -> AddStatus.Added
                    AddContactResult.NotFound -> AddStatus.NotFound
                    AddContactResult.Self -> AddStatus.Self
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "add contact failed" }
                AddStatus.Failed
            }
            local.update { it.copy(addStatus = status, username = if (status == AddStatus.Added) "" else it.username) }
        }
    }

    private companion object {
        const val TAG = "AddContact"
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
