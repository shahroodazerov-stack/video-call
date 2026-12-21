package com.aether.feature.groups.info

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.database.model.GroupRole
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.sync.groups.GroupAction
import com.aether.core.sync.groups.GroupDetails
import com.aether.core.sync.groups.GroupLimits
import com.aether.core.sync.groups.GroupMemberSummary
import com.aether.core.sync.groups.GroupPermissionEngine
import com.aether.core.sync.groups.GroupRepository
import com.aether.feature.groups.common.GroupAvatarUi
import com.aether.feature.groups.common.GroupErrors
import com.aether.feature.groups.common.IconCompressor
import com.aether.feature.groups.create.ContactUi
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext

@Immutable
data class MemberUi(
    val userId: String,
    val name: String,
    val username: String?,
    val avatarPath: String?,
    val role: GroupRole,
    val isSelf: Boolean,
)

@Immutable
data class GroupHeaderUi(
    val id: String,
    val name: String,
    val description: String?,
    val avatar: GroupAvatarUi,
    val memberCount: Int,
    val isMember: Boolean,
    val selfRole: GroupRole,
    val canEditInfo: Boolean,
    val canAddMembers: Boolean,
    val isAdmin: Boolean,
    val isStaff: Boolean,
    val pendingJoinRequests: Int,
    val isAnnouncement: Boolean,
    val communityId: String?,
)

/** A member the local user tapped, with what they are allowed to do to them. */
@Immutable
data class MemberActionsUi(
    val member: MemberUi,
    val assignableRoles: ImmutableList<GroupRole>,
    val canRemove: Boolean,
)

@Immutable
data class GroupInfoUiState(
    val loading: Boolean = true,
    val header: GroupHeaderUi? = null,
    val selectedMember: MemberActionsUi? = null,
    val addCandidates: ImmutableList<ContactUi> = persistentListOf(),
    val working: Boolean = false,
    @StringRes val message: Int? = null,
)

sealed interface GroupInfoEvent {
    data class OpenChat(val chatId: String) : GroupInfoEvent

    data object Left : GroupInfoEvent
}

/** Phase 110 — group profile: header, info/icon editing, virtualized member list, roles and membership. */
@HiltViewModel
class GroupInfoViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val groups: GroupRepository,
    private val dispatchers: AetherDispatchers,
    @ApplicationContext private val context: Context,
) : ViewModel(), GroupInfoActions {
    val groupId: Ulid = Ulid.parse(savedStateHandle.toRoute<AetherDestination.GroupInfo>().groupId)

    private val local = MutableStateFlow(GroupInfoUiState())
    private val events = Channel<GroupInfoEvent>(Channel.BUFFERED)
    val oneShotEvents: Flow<GroupInfoEvent> = events.receiveAsFlow()

    private val details: StateFlow<GroupDetails?> =
        groups.observeGroup(groupId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    val state: StateFlow<GroupInfoUiState> = combine(local, details, groups.observeContacts(), groups.observeActiveMembers(groupId)) {
            ui, group, contacts, members ->
        val memberIds = members.mapTo(HashSet()) { it.userId }
        ui.copy(
            loading = group == null && ui.loading,
            header = group?.toHeader(),
            addCandidates = contacts.filter { it.userId !in memberIds }
                .map { ContactUi(it.userId, it.displayName, it.username, it.avatarPath) }
                .toImmutableList(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), GroupInfoUiState())

    val members: Flow<PagingData<MemberUi>> = groups.members(groupId)
        .map { page -> page.map { it.toUi() } }
        .cachedIn(viewModelScope + dispatchers.default)

    override fun onMemberClick(member: MemberUi) {
        val group = details.value ?: return
        if (member.isSelf) return
        val actions = MemberActionsUi(
            member = member,
            assignableRoles = if (group.isMember) {
                GroupPermissionEngine.assignableRoles(group.selfRole, member.role).toImmutableList()
            } else {
                persistentListOf()
            },
            canRemove = group.isMember && GroupPermissionEngine.canRemove(group.selfRole, member.role),
        )
        local.update { it.copy(selectedMember = actions) }
    }

    override fun onDismissMember() = local.update { it.copy(selectedMember = null) }

    override fun onMessageMember(member: MemberUi) = run {
        local.update { it.copy(selectedMember = null) }
        groups.directChatWith(member.userId).also { events.send(GroupInfoEvent.OpenChat(it.toString())) }
    }

    override fun onSetRole(member: MemberUi, role: GroupRole) = run {
        local.update { it.copy(selectedMember = null) }
        groups.setRole(groupId, member.userId, role)
    }

    override fun onRemoveMember(member: MemberUi) = run {
        local.update { it.copy(selectedMember = null) }
        groups.removeMember(groupId, member.userId)
    }

    override fun onSaveInfo(name: String, description: String) = run { groups.updateInfo(groupId, name, description) }

    fun onIconPicked(uri: Uri) = run {
        val jpeg = withContext(dispatchers.io) { IconCompressor.compress(context.contentResolver, uri) }
        groups.setAvatar(groupId, jpeg)
    }

    fun onRemoveIcon() = run { groups.setAvatar(groupId, null) }

    override fun onAddMembers(userIds: List<String>) = run { groups.addMembers(groupId, userIds) }

    override fun onLeave() = run {
        groups.leave(groupId)
        events.send(GroupInfoEvent.Left)
    }

    fun onMessageShown() = local.update { it.copy(message = null) }

    private fun run(block: suspend () -> Unit) {
        local.update { it.copy(working = true) }
        viewModelScope.launch {
            runCatching { block() }
                .onSuccess { local.update { it.copy(working = false) } }
                .onFailure { error -> local.update { it.copy(working = false, message = GroupErrors.messageFor(error)) } }
        }
    }

    private fun GroupDetails.toHeader() = GroupHeaderUi(
        id = group.id.toString(),
        name = group.name,
        description = group.description,
        avatar = GroupAvatarUi(
            id = group.id.toString(),
            name = group.name,
            imagePath = groups.avatarPath(group),
            members = previewMembers.map { AvatarUiModel(it.userId, it.displayName, it.avatarPath) }.toImmutableList(),
        ),
        memberCount = group.memberCount,
        isMember = isMember,
        selfRole = selfRole,
        canEditInfo = can(GroupAction.EDIT_GROUP_INFO),
        canAddMembers = can(GroupAction.ADD_MEMBERS) && group.memberCount < GroupLimits.MAX_MEMBERS,
        isAdmin = isAdmin,
        isStaff = isStaff,
        pendingJoinRequests = pendingJoinRequests,
        isAnnouncement = group.isAnnouncement,
        communityId = group.communityId?.toString(),
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

internal fun GroupMemberSummary.toUi() = MemberUi(userId, displayName, username, avatarPath, role, isSelf)
