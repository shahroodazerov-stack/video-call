package com.aether.feature.auth.testing

import com.aether.core.sync.discovery.AddContactResult
import com.aether.core.sync.discovery.ContactLink
import com.aether.core.sync.discovery.DiscoveryResult
import com.aether.feature.auth.contacts.AddContactActions
import com.aether.feature.auth.contacts.AddContactUiState
import com.aether.feature.auth.contacts.AddStatus
import com.aether.feature.auth.contacts.ContactRow
import com.aether.feature.auth.contacts.ContactsRepository
import com.aether.feature.auth.contacts.DiscoveryStatus
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** In-memory contacts: discovery "finds" [onAether]; usernames resolve through [usernames]. */
class FakeContactsRepository : ContactsRepository {
    val contacts = MutableStateFlow<List<ContactRow>>(emptyList())
    val onAether = mutableListOf<ContactRow>()
    val usernames = mutableMapOf<String, String>()
    var discoveryFailure: Exception? = null
    var discoveryGate: CompletableDeferred<Unit>? = null
    var discoveries = 0
    val links = mutableListOf<ContactLink>()

    override fun observeContacts(): Flow<List<ContactRow>> = contacts

    override suspend fun discoverFromAddressBook(): DiscoveryResult {
        discoveries++
        discoveryGate?.await()
        discoveryFailure?.let { throw it }
        contacts.value = (contacts.value + onAether).distinctBy { it.id }
        return DiscoveryResult(checked = 42, found = onAether.size)
    }

    override suspend fun addByUsername(username: String): AddContactResult {
        if (username == "me") return AddContactResult.Self
        val id = usernames[username] ?: return AddContactResult.NotFound
        contacts.value = contacts.value + ContactRow(id, "@$username", username, null, null)
        return AddContactResult.Added(id)
    }

    override suspend fun addByLink(link: ContactLink): AddContactResult {
        links += link
        contacts.value = contacts.value + ContactRow(link.userId, link.username?.let { "@$it" }.orEmpty(), link.username, null, null)
        return AddContactResult.Added(link.userId)
    }

    override suspend fun selfLink(): ContactLink = ContactLink(SELF_ID, "ada_l")

    companion object {
        const val SELF_ID = "01HZY3J5X0T3V9G6M2Q8R4C7KD"
    }
}

object ContactSamples {
    val ada = ContactRow("01HZY3J5X0T3V9G6M2Q8R4C7KE", "Ada Lovelace", "ada_l", "+44 7400 123456", null)
    val grace = ContactRow("01HZY3J5X0T3V9G6M2Q8R4C7KF", "Grace Hopper", null, "+1 415-555-0100", null)
    private val code = ContactLink(FakeContactsRepository.SELF_ID, "me_myself").encode()

    val empty = AddContactUiState(selfCode = code)
    val found = AddContactUiState(
        contacts = persistentListOf(ada, grace),
        discovery = DiscoveryStatus.Done(checked = 214, found = 2),
        username = "linus",
        addStatus = AddStatus.NotFound,
        selfCode = code,
    )
    val denied = empty.copy(discovery = DiscoveryStatus.PermissionDenied)
    val scanning = empty.copy(scanning = true)

    fun actions(log: MutableList<String> = mutableListOf()) = AddContactActions(
        onFindContacts = { log += "find" },
        onUsernameChanged = { log += "username:$it" },
        onAddUsername = { log += "add" },
        onScan = { log += "scan" },
        onCloseScanner = { log += "close" },
        onOpenContact = { log += "open:$it" },
        onBack = { log += "back" },
    )
}
