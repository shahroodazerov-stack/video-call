package com.aether.core.sync.groups

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.result.runCatchingCancellable
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.CommunityDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.SystemEvent
import com.aether.core.database.relation.GroupMemberWithUser
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.GroupEvent
import com.aether.core.proto.wire.groupEvent
import com.aether.core.sync.chat.SystemNotices
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.google.protobuf.ByteString
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Phase 110 — E2EE groups of up to 1,024 members.
 *
 * Every mutation writes the database first (SSOT) and queues the matching `GroupEvent` for all members in the same
 * transaction (durable outbox, pairwise E2EE). Sender Key work (initial distribution, rotation after a kick/leave)
 * runs afterwards on [scope] because it waits for relay acknowledgements; `GroupDao.applyMembershipChanges` bumps the
 * epoch synchronously, so even if that background work is interrupted, [SenderKeyDistributor.sealOnce] rotates
 * before the next group send.
 *
 * The group's id doubles as its timeline chat id (the inbound path addresses group traffic by `group_id`).
 */
@Suppress("LongParameterList") // Distinct collaborators of the groups data layer, all injected; grouping them would hide intent.
class GroupRepository(
    private val transaction: DatabaseTransactionRunner,
    private val groups: GroupDao,
    private val chats: ChatDao,
    private val users: UserDao,
    private val events: GroupEventSender,
    private val distributor: SenderKeyDistributor,
    private val avatars: GroupAvatarStore,
    private val hlc: HybridLogicalClock,
    private val ulids: UlidGenerator,
    private val clock: Clock,
    private val self: SelfUserId,
    private val scope: CoroutineScope,
    private val adminLog: GroupAdminLog,
    private val communities: CommunityDao,
    /** Where timeline notices of the local user's changes go (`null` writes none). */
    private val messages: MessageDao? = null,
) {
    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    /** Records the local user's change [event] in the group's timeline. Call inside the change's transaction. */
    private suspend fun notice(groupId: Ulid, selfId: String, at: Instant, event: SystemEvent, value: Long? = null, args: String? = null) {
        val dao = messages ?: return
        SystemNotices.record(dao, SystemNotices.Notice(ulids.next(), groupId, selfId, own = true, at = at), event, value, args)
    }

    // region Queries

    fun observeGroup(groupId: Ulid): Flow<GroupDetails?> = flow { emit(self()) }.flatMapLatest { selfId ->
        groups.observeWithMembers(groupId).map { loaded ->
            loaded ?: return@map null
            val members = loaded.members
            val mine = members.firstOrNull { it.member.userId == selfId }?.member
            val active = members.filter { it.member.status == MemberStatus.ACTIVE }
                .sortedWith(compareBy({ GroupPermissionEngine.rank(it.member.role) }, { it.member.joinedAt }))
            GroupDetails(
                group = loaded.group,
                selfRole = mine?.role ?: GroupRole.UNKNOWN,
                selfStatus = mine?.status ?: MemberStatus.UNKNOWN,
                previewMembers = active.take(PREVIEW_MEMBERS).map { it.toSummary(selfId) },
                pendingJoinRequests = members.count { it.member.status == MemberStatus.PENDING_APPROVAL },
            )
        }
    }

    /** Virtualized member list (owner/admins first): pages of 60 rows, at most 360 held in memory. */
    fun members(groupId: Ulid): Flow<PagingData<GroupMemberSummary>> = flow { emit(self()) }.flatMapLatest { selfId ->
        Pager(PagingConfig(pageSize = PAGE_SIZE, prefetchDistance = PAGE_SIZE / 2, enablePlaceholders = true, maxSize = MAX_IN_MEMORY)) {
            groups.membersPagingSource(groupId)
        }.flow.map { page -> page.map { it.toSummary(selfId) } }
    }

    /** Active members with profiles (for @mention autocomplete and role pickers). */
    fun observeActiveMembers(groupId: Ulid): Flow<List<GroupMemberSummary>> = flow { emit(self()) }.flatMapLatest { selfId ->
        groups.observeWithMembers(groupId).map { loaded ->
            loaded?.members.orEmpty()
                .filter { it.member.status == MemberStatus.ACTIVE }
                .sortedWith(compareBy({ GroupPermissionEngine.rank(it.member.role) }, { it.user?.displayName ?: it.member.userId }))
                .map { it.toSummary(selfId) }
        }
    }

    /** Contacts for the create-group / add-members picker (never the local user). */
    fun observeContacts(): Flow<List<ContactCandidate>> = flow { emit(self()) }.flatMapLatest { selfId ->
        users.observeContacts().map { list ->
            list.filter { it.id != selfId && !it.isSelf }.map {
                ContactCandidate(
                    it.id,
                    it.displayName,
                    it.username,
                    it.avatarLocalPath,
                    it.about,
                )
            }
        }
    }

    fun avatarPath(group: GroupEntity): String? = avatars.pathFor(group.id, group.avatarRemoteId)

    /** Every active member except the local user: the fan-out list of group traffic. */
    suspend fun recipients(groupId: Ulid): List<String> {
        val selfId = self()
        return groups.activeMembers(groupId).map { it.userId }.filter { it != selfId }
    }

    /** The 1:1 chat with [userId] ("Message" from a member row), created on first use. */
    suspend fun directChatWith(userId: String): Ulid {
        val at = now()
        return chats.getOrCreateDirectChat(userId) {
            ChatEntity(id = ulids.next(), type = ChatType.DIRECT, peerUserId = userId, createdAt = at, updatedAt = at)
        }.id
    }

    suspend fun selfRole(groupId: Ulid): GroupRole {
        val member = groups.member(groupId, self()) ?: return GroupRole.UNKNOWN
        return if (member.status == MemberStatus.ACTIVE) member.role else GroupRole.UNKNOWN
    }

    // endregion
    // region Creation & info

    /** Creates the group (local user = owner) and returns its id, which is also its chat id. */
    suspend fun createGroup(spec: NewGroup): Ulid {
        val selfId = self()
        val name = GroupLimits.normalizeName(spec.name)
        if (!GroupLimits.validName(name)) throw GroupException.Invalid("invalid group name")
        val description = spec.description?.trim()?.takeIf { it.isNotEmpty() }
        if ((description?.length ?: 0) > GroupLimits.MAX_DESCRIPTION_LENGTH) throw GroupException.Invalid("description too long")
        val others = spec.memberIds.distinct().filter { it != selfId }
        if (others.size + 1 > GroupLimits.MAX_MEMBERS) throw GroupException.Full(GroupLimits.MAX_MEMBERS)
        val id = ulids.next()
        val at = now()
        val avatarVersion = spec.avatarJpeg?.let { avatars.write(id, it) }
        val group = GroupEntity(
            id = id,
            chatId = id,
            communityId = spec.communityId,
            name = name,
            description = description,
            avatarRemoteId = avatarVersion,
            createdBy = selfId,
            permissions = spec.permissions ?: GroupPolicyFlags.DEFAULT_PERMISSIONS,
            isAnnouncement = spec.isAnnouncement,
            createdAt = at,
            updatedAt = at,
            hlc = hlc.now(),
        )
        val members = listOf(GroupMemberEntity(id, selfId, GroupRole.OWNER, MemberStatus.ACTIVE, addedBy = selfId, joinedAt = at)) +
            others.map { GroupMemberEntity(id, it, GroupRole.MEMBER, MemberStatus.ACTIVE, addedBy = selfId, joinedAt = at) }
        transaction {
            groups.create(ChatEntity(id = id, type = ChatType.GROUP, title = name, createdAt = at, updatedAt = at), group, members)
            notice(id, selfId, at, SystemEvent.GROUP_CREATED)
            // Also with nobody else in it: this account's other devices learn about the group from the same event.
            val community = spec.communityId?.let { communities.get(it) }
            events.send(id, others, GroupEvents.snapshot(group, members, selfId, spec.avatarJpeg, at.toEpochMilli(), community))
        }
        if (others.isNotEmpty()) background("distribute") { distributor.refresh(id, others) }
        adminLog.ensureKey(id).wipe()
        logAdminAction(id, AdminAction.GROUP_CREATED, others)
        return id
    }

    suspend fun updateInfo(groupId: Ulid, name: String, description: String?) {
        val (group, _) = requirePermission(groupId, GroupAction.EDIT_GROUP_INFO)
        val normalized = GroupLimits.normalizeName(name)
        if (!GroupLimits.validName(normalized)) throw GroupException.Invalid("invalid group name")
        val desc = description?.trim()?.takeIf { it.isNotEmpty() }
        if ((desc?.length ?: 0) > GroupLimits.MAX_DESCRIPTION_LENGTH) throw GroupException.Invalid("description too long")
        val at = now()
        val selfId = self()
        transaction {
            groups.setInfo(groupId, normalized, desc, at)
            chats.setTitle(groupId, normalized, at)
            when {
                normalized != group.name -> notice(groupId, selfId, at, SystemEvent.GROUP_RENAMED, args = normalized)
                desc != group.description -> notice(groupId, selfId, at, SystemEvent.GROUP_DESCRIPTION_CHANGED)
            }
            val icon = avatars.read(groupId, group.avatarRemoteId) ?: ByteArray(0)
            events.broadcast(groupId, recipients(groupId), metadataEvent(group, selfId, normalized, desc, icon, at))
        }
        logAdminAction(groupId, AdminAction.INFO_CHANGED, detail = "info")
    }

    /** Sets (or with `null` clears) the group icon. */
    suspend fun setAvatar(groupId: Ulid, jpeg: ByteArray?) {
        val (group, _) = requirePermission(groupId, GroupAction.EDIT_GROUP_INFO)
        val version = jpeg?.let { avatars.write(groupId, it) }
        val at = now()
        val selfId = self()
        transaction {
            groups.upsert(group.copy(avatarRemoteId = version, updatedAt = at))
            if (version != group.avatarRemoteId) notice(groupId, selfId, at, SystemEvent.GROUP_ICON_CHANGED)
            events.broadcast(
                groupId,
                recipients(groupId),
                metadataEvent(group, selfId, group.name, group.description, jpeg ?: ByteArray(0), at),
            )
        }
        logAdminAction(groupId, AdminAction.INFO_CHANGED, detail = "icon")
    }

    /**
     * Changes the permission toggles, Slow Mode and join approval (admins only). Toggle bits this client does not know
     * (set by a newer client) are preserved.
     */
    suspend fun setPolicy(groupId: Ulid, toggles: Long, slowMode: SlowMode, joinApproval: Boolean) {
        val selfId = self()
        val at = now()
        val changed = transaction {
            val (group, role) = requireActive(groupId, selfId)
            if (!GroupPermissionEngine.canEditPolicy(role)) throw GroupException.PermissionDenied("edit policy")
            val permissions = (group.permissions and GroupPolicyFlags.TOGGLE_MASK.inv()) or (toggles and GroupPolicyFlags.TOGGLE_MASK)
            val unchanged = permissions == group.permissions && slowMode.seconds == group.slowModeSeconds
            if (unchanged && joinApproval == group.joinApprovalRequired) return@transaction false
            val stamp = hlc.now()
            groups.setPolicy(groupId, permissions, slowMode.seconds, joinApproval, at, stamp)
            events.broadcast(
                groupId,
                recipients(groupId),
                groupEvent {
                    this.groupId = groupId.toByteString()
                    type = GroupEvent.Type.POLICY_CHANGED
                    Ulid.parseOrNull(selfId)?.let { actor = it.toByteString() }
                    this.permissions = permissions
                    slowModeS = slowMode.seconds
                    this.joinApproval = joinApproval
                    ts = at.toEpochMilli()
                },
            )
            true
        }
        if (changed) logAdminAction(groupId, AdminAction.POLICY_CHANGED, detail = policySummary(toggles, slowMode, joinApproval))
    }

    /** Admin Action Log of [groupId], newest first (empty unless the local user is an admin holding the log key). */
    fun observeAdminLog(groupId: Ulid): Flow<List<AdminLogEntry>> = adminLog.observe(groupId)

    // endregion
    // region Membership

    /** Adds contacts directly (requires the "add members" permission). Returns the users actually added. */
    suspend fun addMembers(groupId: Ulid, userIds: Collection<String>): List<String> {
        val (group, _) = requirePermission(groupId, GroupAction.ADD_MEMBERS)
        val selfId = self()
        val at = now()
        val added = mutableListOf<String>()
        val epoch = transaction {
            val candidates = userIds.distinct().filter { it != selfId && groups.member(groupId, it)?.status != MemberStatus.ACTIVE }
            if (candidates.isEmpty()) return@transaction group.senderKeyEpoch
            if (groups.activeMembers(groupId).size + candidates.size > group.maxMembers) throw GroupException.Full(group.maxMembers)
            val rows = candidates.map {
                GroupMemberEntity(
                    groupId,
                    it,
                    GroupRole.MEMBER,
                    MemberStatus.ACTIVE,
                    addedBy = selfId,
                    joinedAt = at,
                )
            }
            val newEpoch = groups.applyMembershipChanges(groupId, rows, at)
            added += candidates
            announceNewMembers(groupId, selfId, candidates, GroupEvent.Type.MEMBERS_ADDED, at)
            newEpoch
        }
        if (added.isNotEmpty()) {
            background("distribute") { distributor.refresh(groupId, recipients(groupId)) }
            logAdminAction(groupId, AdminAction.MEMBERS_ADDED, added)
        }
        return added
    }

    /** Sends MEMBERS_ADDED (or JOIN_APPROVED) to everyone and a full snapshot to the newcomers. Call inside a transaction. */
    internal suspend fun announceNewMembers(groupId: Ulid, actor: String, newcomers: List<String>, type: GroupEvent.Type, at: Instant) {
        val group = groups.get(groupId) ?: throw GroupException.NotFound()
        notice(groupId, actor, at, SystemEvent.MEMBERS_ADDED, args = SystemNotices.members(newcomers))
        val active = groups.activeMembers(groupId)
        val everyone = active.map { it.userId }.filter { it != actor && it !in newcomers }
        events.broadcast(
            groupId,
            everyone,
            groupEvent {
                this.groupId = groupId.toByteString()
                this.type = type
                epoch = group.senderKeyEpoch.toInt()
                Ulid.parseOrNull(actor)?.let { this.actor = it.toByteString() }
                members = GroupEvents.packUsers(newcomers)
                memberRoles += newcomers.map { GroupEvent.Role.MEMBER.number }
                ts = at.toEpochMilli()
            },
        )
        val avatar = avatars.read(groupId, group.avatarRemoteId)
        val community = group.communityId?.let { communities.get(it) }
        events.send(groupId, newcomers, GroupEvents.snapshot(group, active, actor, avatar, at.toEpochMilli(), community))
    }

    /** Removes (kicks) a member: bumps the Sender Key epoch and rotates our chain away from them. */
    suspend fun removeMember(groupId: Ulid, userId: String) {
        val selfId = self()
        if (userId == selfId) throw GroupException.Invalid("use leave() to leave a group")
        val at = now()
        val remaining = transaction {
            val (_, role) = requireActive(groupId, selfId)
            val target = groups.member(groupId, userId)?.takeIf { it.status == MemberStatus.ACTIVE } ?: throw GroupException.NotFound()
            if (!GroupPermissionEngine.canRemove(role, target.role)) throw GroupException.PermissionDenied("remove member")
            val newEpoch = groups.applyMembershipChanges(groupId, listOf(target.copy(status = MemberStatus.REMOVED, hlc = hlc.now())), at)
            val remaining = groups.activeMembers(groupId).map { it.userId }.filter { it != selfId }
            val removal = membershipEvent(groupId, GroupEvent.Type.MEMBERS_REMOVED, selfId, listOf(userId), newEpoch, at)
            notice(groupId, selfId, at, SystemEvent.MEMBERS_REMOVED, args = userId)
            // Remaining members get it under the rotated chain (sealing rotates first); the removed member pairwise only.
            if (remaining.isNotEmpty()) events.broadcast(groupId, remaining, removal)
            events.send(groupId, listOf(userId), removal)
            remaining
        }
        background("rotate") {
            distributor.forgetSenders(groupId, listOf(userId))
            distributor.refresh(groupId, remaining)
        }
        logAdminAction(groupId, AdminAction.MEMBER_REMOVED, listOf(userId))
    }

    /** Leaves the group; an owner first hands ownership to the most senior remaining member. */
    suspend fun leave(groupId: Ulid) {
        val selfId = self()
        val at = now()
        transaction {
            val (_, role) = requireActive(groupId, selfId)
            val others = groups.activeMembers(groupId).filter { it.userId != selfId }
            if (role == GroupRole.OWNER) {
                val successor = others.minWithOrNull(compareBy({ GroupPermissionEngine.rank(it.role) }, { it.joinedAt }))
                if (successor != null) {
                    val stamp = hlc.now()
                    groups.setRole(groupId, successor.userId, GroupRole.OWNER, stamp)
                    events.send(groupId, others.map { it.userId }, roleEvent(groupId, selfId, successor.userId, GroupRole.OWNER, at))
                    handOverAdminSecrets(groupId, selfId, successor.userId, at)
                }
            }
            val me = requireNotNull(groups.member(groupId, selfId))
            val epoch = groups.applyMembershipChanges(groupId, listOf(me.copy(status = MemberStatus.LEFT, hlc = hlc.now())), at)
            notice(groupId, selfId, at, SystemEvent.MEMBER_LEFT)
            events.send(
                groupId,
                others.map { it.userId },
                membershipEvent(groupId, GroupEvent.Type.MEMBER_LEFT, selfId, listOf(selfId), epoch, at),
            )
        }
        background("forget") { distributor.forgetSenders(groupId, groups.activeMembers(groupId).map { it.userId }) }
    }

    /** Promotes/demotes a member (owner → admin; admins ↔ moderator/member). */
    suspend fun setRole(groupId: Ulid, userId: String, role: GroupRole) {
        val selfId = self()
        val at = now()
        transaction {
            val (_, actorRole) = requireActive(groupId, selfId)
            val target = groups.member(groupId, userId)?.takeIf { it.status == MemberStatus.ACTIVE } ?: throw GroupException.NotFound()
            if (userId == selfId || !GroupPermissionEngine.canChangeRole(actorRole, target.role, role)) {
                throw GroupException.PermissionDenied("change role")
            }
            groups.setRole(groupId, userId, role, hlc.now())
            if (role == GroupRole.OWNER) groups.setRole(groupId, selfId, GroupRole.ADMIN, hlc.now())
            notice(groupId, selfId, at, SystemEvent.ROLE_CHANGED, value = role.code.toLong(), args = userId)
            events.broadcast(groupId, recipients(groupId), roleEvent(groupId, selfId, userId, role, at))
            if (GroupPermissionEngine.isAdmin(role)) handOverAdminSecrets(groupId, selfId, userId, at)
        }
        logAdminAction(groupId, AdminAction.ROLE_CHANGED, listOf(userId), role.name)
    }

    // endregion
    // region Helpers

    /** Loads the group and the local user's active role, or throws. */
    internal suspend fun requireActive(groupId: Ulid, selfId: String): Pair<GroupEntity, GroupRole> {
        val group = groups.get(groupId) ?: throw GroupException.NotFound()
        val member = groups.member(groupId, selfId)
        if (member == null || member.status != MemberStatus.ACTIVE) throw GroupException.PermissionDenied("not a member")
        return group to member.role
    }

    internal suspend fun requirePermission(groupId: Ulid, action: GroupAction): Pair<GroupEntity, GroupRole> {
        val (group, role) = requireActive(groupId, self())
        if (!GroupPermissionEngine.can(role, group.permissions, action)) throw GroupException.PermissionDenied(action.name)
        return group to role
    }

    private fun membershipEvent(groupId: Ulid, type: GroupEvent.Type, actor: String, users: List<String>, epoch: Long, at: Instant) =
        groupEvent {
            this.groupId = groupId.toByteString()
            this.type = type
            this.epoch = epoch.toInt()
            Ulid.parseOrNull(actor)?.let { this.actor = it.toByteString() }
            members = GroupEvents.packUsers(users)
            ts = at.toEpochMilli()
        }

    private fun roleEvent(groupId: Ulid, actor: String, userId: String, role: GroupRole, at: Instant) = groupEvent {
        this.groupId = groupId.toByteString()
        type = GroupEvent.Type.ROLE_CHANGED
        Ulid.parseOrNull(actor)?.let { this.actor = it.toByteString() }
        members = GroupEvents.packUsers(listOf(userId))
        this.role = GroupEvents.roleToWire(role)
        ts = at.toEpochMilli()
    }

    /** METADATA_CHANGED always carries the full icon state (JPEG bytes, or empty for "no icon"). */
    private fun metadataEvent(group: GroupEntity, actor: String, name: String, description: String?, avatar: ByteArray, at: Instant) =
        groupEvent {
            groupId = group.id.toByteString()
            type = GroupEvent.Type.METADATA_CHANGED
            Ulid.parseOrNull(actor)?.let { this.actor = it.toByteString() }
            title = name
            description?.let { this.description = it }
            encryptedMetadata = ByteString.copyFrom(avatar)
            ts = at.toEpochMilli()
        }

    /**
     * Gives a newly promoted admin what only admins hold (pairwise only): the current invite link, so sharing it does not
     * mean resetting it for everyone, and the Admin Action Log key. Call inside a transaction.
     */
    private suspend fun handOverAdminSecrets(groupId: Ulid, actor: String, userId: String, at: Instant) {
        groups.get(groupId)?.inviteLinkToken?.let { token ->
            events.send(
                groupId,
                listOf(userId),
                groupEvent {
                    this.groupId = groupId.toByteString()
                    type = GroupEvent.Type.INVITE_LINK_RESET
                    Ulid.parseOrNull(actor)?.let { this.actor = it.toByteString() }
                    inviteToken = token
                    ts = at.toEpochMilli()
                },
            )
        }
        handOverAdminLogKey(groupId, actor, userId, at)
    }

    private suspend fun handOverAdminLogKey(groupId: Ulid, actor: String, userId: String, at: Instant) {
        val key = adminLog.exportKey(groupId) ?: return
        try {
            events.send(
                groupId,
                listOf(userId),
                groupEvent {
                    this.groupId = groupId.toByteString()
                    type = GroupEvent.Type.ADMIN_LOG
                    Ulid.parseOrNull(actor)?.let { this.actor = it.toByteString() }
                    adminLogKey = ByteString.copyFrom(key)
                    ts = at.toEpochMilli()
                },
            )
        } finally {
            key.wipe()
        }
    }

    /**
     * Appends an entry to the encrypted Admin Action Log and shares it (pairwise) with the other admins. Only admins
     * hold the log key; for anyone else this is a no-op. Never fails the action it records.
     */
    internal suspend fun logAdminAction(groupId: Ulid, action: AdminAction, targets: List<String> = emptyList(), detail: String? = null) {
        runCatchingCancellable {
            val selfId = self()
            val sealed = adminLog.record(groupId, selfId, action, targets, detail) ?: return
            val admins = groups.activeMembers(groupId)
                .filter { it.userId != selfId && GroupPermissionEngine.isAdmin(it.role) }
                .map { it.userId }
            if (admins.isEmpty()) return
            transaction {
                events.send(
                    groupId,
                    admins,
                    groupEvent {
                        this.groupId = groupId.toByteString()
                        type = GroupEvent.Type.ADMIN_LOG
                        Ulid.parseOrNull(selfId)?.let { actor = it.toByteString() }
                        adminLog = ByteString.copyFrom(sealed)
                        ts = clock.nowMillis()
                    },
                )
            }
        }.onFailure { SafeLogger.w(TAG, it) { "admin log append failed" } }
    }

    internal fun background(what: String, block: suspend () -> Any) {
        scope.launch {
            runCatchingCancellable { block() }.onFailure { SafeLogger.w(TAG, it) { "group background $what failed" } }
        }
    }

    private fun GroupMemberWithUser.toSummary(selfId: String) = GroupMemberSummary(
        userId = member.userId,
        displayName = user?.displayName ?: member.userId,
        username = user?.username,
        avatarPath = user?.avatarLocalPath,
        role = member.role,
        status = member.status,
        joinedAt = member.joinedAt,
        isSelf = member.userId == selfId,
    )

    // endregion

    companion object {
        private const val TAG = "GroupRepository"
        const val PAGE_SIZE = 60
        const val MAX_IN_MEMORY = 360
        const val PREVIEW_MEMBERS = 4

        /** Compact, content-free summary of a policy for the log: `<toggle mask hex>/<slow mode s>/<approval 0|1>`. */
        fun policySummary(toggles: Long, slowMode: SlowMode, joinApproval: Boolean): String =
            "${(toggles and GroupPolicyFlags.TOGGLE_MASK).toString(16)}/${slowMode.seconds}/${if (joinApproval) 1 else 0}"

        /** Minimal profile row for a user first seen through a group (display name until contact sync). */
        fun placeholderUser(id: String, displayName: String?, at: Instant) =
            UserEntity(
                id = id,
                displayName = displayName?.takeIf { it.isNotBlank() } ?: id,
                isContact = false,
                createdAt = at,
                updatedAt = at,
            )
    }
}
