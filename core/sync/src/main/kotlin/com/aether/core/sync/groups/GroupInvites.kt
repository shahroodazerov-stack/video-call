package com.aether.core.sync.groups

import com.aether.core.common.ConstantTime
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.DbMetaDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.DbMetaEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.GroupEvent
import com.aether.core.proto.wire.groupEvent
import com.aether.core.sync.fanout.SenderKeyDistributor
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * A group invite (Phase 112): `<group id>.<admin user id>.<secret>`. The admin named in the code receives the join
 * request pairwise and checks the secret, so the relay learns nothing about the group; resetting the link replaces the
 * secret and invalidates every earlier code and QR.
 */
data class GroupInvite(val groupId: Ulid, val adminId: String, val token: String) {
    val code: String get() = "$groupId.$adminId.$token"
    val uri: String get() = URI_PREFIX + code

    companion object {
        const val URI_PREFIX = "aether://join/"
        private const val TOKEN_BYTES = 16
        private val TOKEN = Regex("^[A-Za-z0-9_-]{16,64}$")

        fun newToken(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(CryptoRandom.bytes(TOKEN_BYTES))

        /** Parses a bare code or a full `aether://join/…` link (as scanned from a QR); `null` when malformed. */
        fun parse(raw: String): GroupInvite? {
            val code = raw.trim().removePrefix(URI_PREFIX)
            val parts = code.split('.')
            if (parts.size != 3) return null
            val group = Ulid.parseOrNull(parts[0]) ?: return null
            val admin = Ulid.parseOrNull(parts[1]) ?: return null
            if (!TOKEN.matches(parts[2])) return null
            return GroupInvite(group, admin.toString(), parts[2])
        }
    }
}

/** Where the local user stands with an invite they opened. */
enum class JoinState { IDLE, REQUESTED, JOINED }

/** Invite links, join requests and the approval queue (Phase 112). */
class GroupInviteRepository(
    private val transaction: DatabaseTransactionRunner,
    private val groups: GroupDao,
    private val users: UserDao,
    private val meta: DbMetaDao,
    private val repository: GroupRepository,
    private val events: GroupEventSender,
    private val distributor: SenderKeyDistributor,
    private val clock: Clock,
    private val self: SelfUserId,
) {
    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    /** The current invite of [groupId] as the local admin shares it, or `null` (no link, or not an admin). */
    fun observeInvite(groupId: Ulid): Flow<GroupInvite?> = flow { emit(self()) }.flatMapLatest { selfId ->
        groups.observeWithMembers(groupId).map { loaded ->
            val token = loaded?.group?.inviteLinkToken ?: return@map null
            val mine = loaded.members.firstOrNull { it.member.userId == selfId }?.member
            val admin = mine?.status == MemberStatus.ACTIVE && GroupPermissionEngine.isAdmin(mine.role)
            if (admin) GroupInvite(groupId, selfId, token) else null
        }
    }

    /** Creates or replaces the invite link (admins only); every earlier link stops working. */
    suspend fun resetLink(groupId: Ulid): GroupInvite {
        val token = GroupInvite.newToken()
        setToken(groupId, token)
        return GroupInvite(groupId, self(), token)
    }

    /** Revokes the invite link: nobody can use any earlier link or QR code to ask to join. */
    suspend fun revokeLink(groupId: Ulid) = setToken(groupId, null)

    private suspend fun setToken(groupId: Ulid, token: String?) {
        val selfId = self()
        val at = now()
        transaction {
            val (_, role) = repository.requireActive(groupId, selfId)
            if (!GroupPermissionEngine.isAdmin(role)) throw GroupException.PermissionDenied("invite link")
            groups.setInviteToken(groupId, token, at)
            val admins = groups.activeMembers(groupId).filter { it.userId != selfId && GroupPermissionEngine.isAdmin(it.role) }
            if (admins.isNotEmpty()) {
                events.send(
                    groupId,
                    admins.map { it.userId },
                    groupEvent {
                        this.groupId = groupId.toByteString()
                        type = GroupEvent.Type.INVITE_LINK_RESET
                        Ulid.parseOrNull(selfId)?.let { actor = it.toByteString() }
                        inviteToken = token.orEmpty()
                        ts = at.toEpochMilli()
                    },
                )
            }
        }
        repository.logAdminAction(groupId, AdminAction.INVITE_LINK_RESET, detail = if (token == null) "revoked" else "reset")
    }

    /** Sends a join request for [invite] to its admin (idempotent while pending; no-op when already a member). */
    suspend fun requestToJoin(invite: GroupInvite) {
        val selfId = self()
        if (invite.adminId == selfId) throw GroupException.Invalid("own invite")
        if (groups.member(invite.groupId, selfId)?.status == MemberStatus.ACTIVE) return
        val at = now()
        val name = users.get(selfId)?.displayName.orEmpty()
        transaction {
            meta.put(DbMetaEntity(pendingKey(invite.groupId), invite.adminId, at))
            events.sendWithoutChat(
                invite.groupId,
                listOf(invite.adminId),
                groupEvent {
                    groupId = invite.groupId.toByteString()
                    type = GroupEvent.Type.JOIN_REQUESTED
                    Ulid.parseOrNull(selfId)?.let { actor = it.toByteString() }
                    inviteToken = invite.token
                    title = name
                    ts = at.toEpochMilli()
                },
            )
        }
    }

    fun observeJoinState(groupId: Ulid): Flow<JoinState> = flow { emit(self()) }.flatMapLatest { selfId ->
        combine(groups.observeWithMembers(groupId), meta.observeValue(pendingKey(groupId))) { loaded, pending ->
            val joined = loaded?.members?.any { it.member.userId == selfId && it.member.status == MemberStatus.ACTIVE } == true
            when {
                joined -> JoinState.JOINED
                pending != null -> JoinState.REQUESTED
                else -> JoinState.IDLE
            }
        }
    }

    /** People waiting for approval, oldest first. */
    fun observeJoinRequests(groupId: Ulid): Flow<List<GroupMemberSummary>> = groups.observeJoinRequests(groupId).map { rows ->
        rows.map {
            GroupMemberSummary(
                userId = it.member.userId,
                displayName = it.user?.displayName ?: it.member.userId,
                username = it.user?.username,
                avatarPath = it.user?.avatarLocalPath,
                role = it.member.role,
                status = it.member.status,
                joinedAt = it.member.joinedAt,
                isSelf = false,
            )
        }
    }

    suspend fun approve(groupId: Ulid, userId: String) {
        val (group, _) = repository.requirePermission(groupId, GroupAction.APPROVE_JOIN_REQUESTS)
        val selfId = self()
        val at = now()
        transaction {
            val pending = groups.member(groupId, userId)?.takeIf { it.status == MemberStatus.PENDING_APPROVAL }
                ?: throw GroupException.NotFound()
            if (groups.activeMembers(groupId).size >= group.maxMembers) throw GroupException.Full(group.maxMembers)
            admit(groupId, selfId, pending, at)
        }
        repository.background("admit") { afterAdmission(groupId, userId) }
    }

    /**
     * Declines a pending request; the requester is not notified. They may ask again with a valid link, but the request
     * waits for approval from then on.
     */
    suspend fun decline(groupId: Ulid, userId: String) {
        repository.requirePermission(groupId, GroupAction.APPROVE_JOIN_REQUESTS)
        val at = now()
        transaction {
            val pending = groups.member(groupId, userId)?.takeIf { it.status == MemberStatus.PENDING_APPROVAL }
                ?: throw GroupException.NotFound()
            groups.applyMembershipChanges(groupId, listOf(pending.copy(status = MemberStatus.REMOVED)), at)
        }
    }

    // region Inbound (inside the sync engine's transaction)

    internal suspend fun onJoinRequested(context: GroupEventContext): Boolean {
        val event = context.event
        if (GroupPermissionEngine.isStaff(context.senderRole)) {
            // A fellow approver forwarded a request that needs approval.
            val requester = GroupEvents.unpackUsers(event.members).firstOrNull() ?: return false
            return recordPending(context, requester, event.title)
        }
        val requester = context.sender
        if (!mayAdmit(context, requester)) return false
        // Someone who was removed does not walk back in with a link they kept: an approver has to let them.
        val removed = groups.member(context.groupId, requester)?.status == MemberStatus.REMOVED
        if (context.group.joinApprovalRequired || removed) {
            if (!recordPending(context, requester, event.title)) return false
            forwardToStaff(context, requester, event.title)
            return true
        }
        ensureUser(requester, event.title, context.at)
        val row = groups.member(context.groupId, requester)
            ?: GroupMemberEntity(context.groupId, requester, GroupRole.MEMBER, MemberStatus.PENDING_APPROVAL, joinedAt = context.at)
        admit(context.groupId, context.selfId, row, context.at)
        repository.background("admit") { afterAdmission(context.groupId, requester) }
        return true
    }

    /** The link secret matches, we may approve, the requester is not a member yet and there is room. */
    private suspend fun mayAdmit(context: GroupEventContext, requester: String): Boolean {
        val group = context.group
        val expected = group.inviteLinkToken ?: return false
        val tokenOk = ConstantTime.equals(expected.encodeToByteArray(), context.event.inviteToken.encodeToByteArray())
        val self = groups.member(context.groupId, context.selfId)
        val selfRole = self?.takeIf { it.status == MemberStatus.ACTIVE }?.role ?: GroupRole.UNKNOWN
        return tokenOk &&
            GroupPermissionEngine.can(selfRole, group.permissions, GroupAction.APPROVE_JOIN_REQUESTS) &&
            groups.member(context.groupId, requester)?.status != MemberStatus.ACTIVE &&
            groups.activeMembers(context.groupId).size < group.maxMembers
    }

    internal suspend fun onInviteReset(context: GroupEventContext): Boolean {
        if (!GroupPermissionEngine.isAdmin(context.senderRole)) return false
        return groups.setInviteToken(context.groupId, context.event.inviteToken.ifEmpty { null }, context.at) > 0
    }

    // endregion

    private suspend fun recordPending(context: GroupEventContext, requester: String, name: String): Boolean {
        val existing = groups.member(context.groupId, requester)
        if (existing?.status == MemberStatus.ACTIVE || existing?.status == MemberStatus.PENDING_APPROVAL) return false
        ensureUser(requester, name, context.at)
        groups.upsertMembers(
            listOf(GroupMemberEntity(context.groupId, requester, GroupRole.MEMBER, MemberStatus.PENDING_APPROVAL, joinedAt = context.at)),
        )
        return true
    }

    private suspend fun forwardToStaff(context: GroupEventContext, requester: String, name: String) {
        val staff = groups.activeMembers(context.groupId)
            .filter { it.userId != context.selfId }
            .filter { GroupPermissionEngine.can(it.role, context.group.permissions, GroupAction.APPROVE_JOIN_REQUESTS) }
            .map { it.userId }
        if (staff.isEmpty()) return
        events.send(
            context.groupId,
            staff,
            groupEvent {
                groupId = context.groupId.toByteString()
                type = GroupEvent.Type.JOIN_REQUESTED
                Ulid.parseOrNull(context.selfId)?.let { actor = it.toByteString() }
                members = GroupEvents.packUsers(listOf(requester))
                title = name
                ts = context.at.toEpochMilli()
            },
        )
    }

    /** Activates [member] and tells everyone (JOIN_APPROVED) plus a snapshot for the newcomer. Inside a transaction. */
    private suspend fun admit(groupId: Ulid, actor: String, member: GroupMemberEntity, at: Instant) {
        val active = member.copy(status = MemberStatus.ACTIVE, role = GroupRole.MEMBER, addedBy = actor)
        groups.applyMembershipChanges(groupId, listOf(active), at)
        repository.announceNewMembers(groupId, actor, listOf(member.userId), GroupEvent.Type.JOIN_APPROVED, at)
    }

    private suspend fun afterAdmission(groupId: Ulid, userId: String) {
        distributor.refresh(groupId, repository.recipients(groupId))
        repository.logAdminAction(groupId, AdminAction.JOIN_APPROVED, listOf(userId))
    }

    private suspend fun ensureUser(userId: String, name: String, at: Instant) {
        if (users.get(userId) == null) users.upsert(GroupRepository.placeholderUser(userId, name.take(GroupLimits.MAX_NAME_LENGTH), at))
    }

    companion object {
        const val PENDING_PREFIX = "group.join.pending."

        internal fun pendingKey(groupId: Ulid) = "$PENDING_PREFIX$groupId"
    }
}

/** Routes JOIN_REQUESTED and INVITE_LINK_RESET to [GroupInviteRepository]. */
class GroupInviteEventHandler(private val invites: GroupInviteRepository) : GroupEventHandler {
    override val types: Set<GroupEvent.Type> = setOf(GroupEvent.Type.JOIN_REQUESTED, GroupEvent.Type.INVITE_LINK_RESET)

    override suspend fun apply(context: GroupEventContext): Boolean = when (context.event.type) {
        GroupEvent.Type.JOIN_REQUESTED -> invites.onJoinRequested(context)
        GroupEvent.Type.INVITE_LINK_RESET -> invites.onInviteReset(context)
        else -> false
    }
}
