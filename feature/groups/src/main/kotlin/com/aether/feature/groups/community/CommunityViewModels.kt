package com.aether.feature.groups.community

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.sync.groups.CommunityRepository
import com.aether.core.sync.groups.GroupLimits
import com.aether.core.sync.groups.GroupRepository
import com.aether.core.sync.groups.NewCommunity
import com.aether.feature.groups.common.GroupErrors
import com.aether.feature.groups.create.ContactUi
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class TopicUi(val groupId: String, val name: String, val memberCount: Int, val isAnnouncement: Boolean)

@Immutable
data class CommunityUiState(
    val loading: Boolean = true,
    val name: String = "",
    val description: String? = null,
    val isAdmin: Boolean = false,
    val announcement: TopicUi? = null,
    val topics: ImmutableList<TopicUi> = persistentListOf(),
    /** Contacts who are not in the community yet. */
    val candidates: ImmutableList<ContactUi> = persistentListOf(),
    val working: Boolean = false,
    val left: Boolean = false,
    @StringRes val message: Int? = null,
)

/** What the community screen can ask for (implemented by [CommunityViewModel]; fakes in tests). */
interface CommunityActions {
    fun onAddTopic(name: String)

    fun onAddMembers(userIds: List<String>)

    fun onLeave()
}

/** Phase 113 — a community: announcement feed on top, topic groups below. */
@HiltViewModel
class CommunityViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val communities: CommunityRepository,
    groups: GroupRepository,
) : ViewModel(), CommunityActions {
    val communityId: Ulid = Ulid.parse(savedStateHandle.toRoute<AetherDestination.Community>().communityId)
    private val local = MutableStateFlow(CommunityUiState())

    val state: StateFlow<CommunityUiState> = combine(
        local,
        communities.observeCommunity(communityId),
        groups.observeContacts(),
    ) { ui, details, contacts ->
        if (details == null) return@combine ui
        ui.copy(
            loading = false,
            name = details.community.name,
            description = details.community.description,
            isAdmin = details.isAdmin,
            announcement = details.announcement?.let { TopicUi(it.id.toString(), it.name, it.memberCount, isAnnouncement = true) },
            topics = details.topics.map { TopicUi(it.id.toString(), it.name, it.memberCount, isAnnouncement = false) }.toImmutableList(),
            candidates = contacts.filter { it.userId !in details.memberIds }
                .map { ContactUi(it.userId, it.displayName, it.username, it.avatarPath) }.toImmutableList(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), CommunityUiState())

    override fun onAddTopic(name: String) = change { communities.addTopic(communityId, name) }

    override fun onAddMembers(userIds: List<String>) = change { communities.addMembers(communityId, userIds) }

    override fun onLeave() = change {
        communities.leaveCommunity(communityId)
        local.update { it.copy(left = true) }
    }

    private fun change(block: suspend () -> Unit) {
        local.update { it.copy(working = true) }
        viewModelScope.launch {
            runCatching { block() }
                .onSuccess { local.update { it.copy(working = false) } }
                .onFailure { error -> local.update { it.copy(working = false, message = GroupErrors.messageFor(error)) } }
        }
    }

    fun onMessageShown() = local.update { it.copy(message = null) }
}

@Immutable
data class CreateCommunityUiState(
    val name: String = "",
    val description: String = "",
    val contacts: ImmutableList<ContactUi> = persistentListOf(),
    val selected: ImmutableList<String> = persistentListOf(),
    val topics: ImmutableList<String> = NewCommunity.DEFAULT_TOPICS.toImmutableList(),
    val working: Boolean = false,
    @StringRes val message: Int? = null,
) {
    val canCreate: Boolean get() = GroupLimits.validName(name) && !working
}

/** What the create-community screen can ask for (implemented by [CreateCommunityViewModel]; fakes in tests). */
interface CreateCommunityActions {
    fun onName(value: String)

    fun onDescription(value: String)

    fun onToggleMember(userId: String)

    fun onToggleTopic(topic: String)

    fun onCreate()
}

/** Phase 113 — create a community with its announcement feed and starter topics. */
@HiltViewModel
class CreateCommunityViewModel @Inject constructor(
    private val communities: CommunityRepository,
    groups: GroupRepository,
) : ViewModel(), CreateCommunityActions {
    private val local = MutableStateFlow(CreateCommunityUiState())
    private val created = Channel<String>(Channel.BUFFERED)
    val createdEvents: Flow<String> = created.receiveAsFlow()

    val state: StateFlow<CreateCommunityUiState> = combine(local, groups.observeContacts()) { ui, contacts ->
        ui.copy(contacts = contacts.map { ContactUi(it.userId, it.displayName, it.username, it.avatarPath) }.toImmutableList())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), CreateCommunityUiState())

    override fun onName(value: String) = local.update { it.copy(name = value.take(GroupLimits.MAX_NAME_LENGTH)) }

    override fun onDescription(value: String) = local.update { it.copy(description = value.take(GroupLimits.MAX_DESCRIPTION_LENGTH)) }

    override fun onToggleMember(userId: String) = local.update { ui ->
        val next = if (userId in ui.selected) ui.selected - userId else ui.selected + userId
        ui.copy(selected = next.toImmutableList())
    }

    override fun onToggleTopic(topic: String) = local.update { ui ->
        val next = if (topic in ui.topics) ui.topics - topic else ui.topics + topic
        ui.copy(topics = NewCommunity.DEFAULT_TOPICS.filter { it in next }.toImmutableList())
    }

    override fun onCreate() {
        val ui = local.value
        if (!ui.canCreate) return
        local.update { it.copy(working = true) }
        viewModelScope.launch {
            runCatching { communities.createCommunity(NewCommunity(ui.name, ui.description, ui.selected, ui.topics)) }
                .onSuccess { id ->
                    local.update { it.copy(working = false) }
                    created.send(id.toString())
                }
                .onFailure { error -> local.update { it.copy(working = false, message = GroupErrors.messageFor(error)) } }
        }
    }

    fun onMessageShown() = local.update { it.copy(message = null) }
}

private const val STOP_TIMEOUT_MS = 5_000L
