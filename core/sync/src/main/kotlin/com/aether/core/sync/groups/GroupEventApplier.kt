package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.result.runCatchingCancellable
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.CommunityDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.CommunityEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.SystemEvent
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.GroupEvent
import com.aether.core.proto.wire.groupEvent
import com.aether.core.sync.chat.SystemNotices
import com.aether.core.sync.chat.SystemNotices.Notice
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.aether.core.sync.inbound.InboundApplier
import com.aether.core.sync.inbound.Opened
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Everything a handler needs to validate and apply one received group event. */
class GroupEventContext(
    val groupId: Ulid,
    val group: GroupEntity,
    val event: GroupEvent,
    val sender: String,
    /** The sender's role according to our local state (never what the event claims). */
    val senderRole: GroupRole,
    /** Packed HLC of the event (from its operation ULID) for last-writer-wins columns. */
    val stamp: Long,
    val at: Instant,
    val selfId: String,
    /** The event's operation id, which its timeline notice reuses. */
    val operationId: Ulid,
)

/** Handles group event types owned by later phases (policy, admin log, invite links). */
interface GroupEventHandler {
    val types: Set<GroupEvent.Type>

    suspend fun apply(context: GroupEventContext): Boolean
}

/**
 * Applies received `GroupEvent`s (inside the sync engine's batch transaction). Every event is authorized against the
 * sender's **locally known** role with [GroupPermissionEngine] — the same rules the sending repository enforced — so a
 * member cannot forge admin actions. Removed members' Sender Key chains are dropped immediately; our own chain is
 * rotated lazily before our next group send ([SenderKeyDistributor.ensureCurrent]).
 */
class GroupEventApplier(
    private val groups: GroupDao,
    private val chats: ChatDao,
    private val users: UserDao,
    private val communities: CommunityDao,
    private val avatars: GroupAvatarStore,
    private val distributor: SenderKeyDistributor,
    private val hlc: HybridLogicalClock,
    private val self: SelfUserId,
    private val scope: CoroutineScope,
    private val handlers: Set<GroupEventHandler> = emptySet(),
    /** Where timeline notices of applied changes go (`null` writes none). */
    private val messages: MessageDao? = null,
    private val addPolicy: GroupAddPolicy,
    private val events: GroupEventSender,
) {
    suspend fun apply(item: Opened.Decrypted, receivedAt: Instant): Boolean {
        val event = item.content.groupEvent
        val groupId = runCatching { event.groupId.toUlidOrNull() }.getOrNull() ?: return false
        val operationId = runCatching { item.envelope.id.toUlidOrNull() }.getOrNull() ?: return false
        val stamp = HybridLogicalClock.of(operationId)
        hlc.observe(stamp)
        val at = event.ts.takeIf { it > 0 }?.let(Instant::ofEpochMilli) ?: receivedAt
        val selfId = self()
        if (event.type == GroupEvent.Type.CREATED) return applySnapshot(groupId, event, item.senderUser, selfId, at, operationId, stamp)
        if (event.type == GroupEvent.Type.JOIN_REQUESTED && item.senderUser == selfId) {
            addPolicy.requested(groupId, at)
            return true
        }
        val group = groups.get(groupId) ?: return false
        val senderMember = groups.member(groupId, item.senderUser)
        val senderRole = senderMember?.takeIf { it.status == MemberStatus.ACTIVE }?.role ?: GroupRole.UNKNOWN
        val context = GroupEventContext(groupId, group, event, item.senderUser, senderRole, stamp, at, selfId, operationId)
        return when (event.type) {
            GroupEvent.Type.MEMBERS_ADDED -> addMembers(context, GroupAction.ADD_MEMBERS)
            GroupEvent.Type.JOIN_APPROVED -> addMembers(context, GroupAction.APPROVE_JOIN_REQUESTS)
            GroupEvent.Type.MEMBERS_REMOVED -> removeMembers(context)
            GroupEvent.Type.MEMBER_LEFT -> memberLeft(context)
            GroupEvent.Type.ROLE_CHANGED -> roleChanged(context)
            GroupEvent.Type.METADATA_CHANGED -> metadataChanged(context)
            GroupEvent.Type.DELETED -> deleted(context)
            GroupEvent.Type.POLICY_CHANGED -> policyChanged(context)
            GroupEvent.Type.SENDER_KEY_ROTATED -> senderRole != GroupRole.UNKNOWN
            else -> handlers.firstOrNull { event.type in it.types }?.apply(context) ?: false
        }
    }

    @Suppress("LongParameterList") // The snapshot's identity, author and time, each used.
    private suspend fun applySnapshot(
        groupId: Ulid,
        event: GroupEvent,
        sender: String,
        selfId: String,
        at: Instant,
        id: Ulid,
        stamp: Long,
    ): Boolean {
        val listed = GroupEvents.unpackUsers(event.members)
        val roles = listed.mapIndexed { i, user -> user to GroupEvents.roleFromNumber(event.memberRolesList.getOrElse(i) { 0 }) }.toMap()
        val existing = groups.get(groupId)
        // A first snapshot comes from whoever admitted us: an admin, or a moderator approving a join request (Phase 112).
        // Overwriting a group we already know (policy included) stays admin-only.
        val trusted = if (existing == null) {
            GroupPermissionEngine.isStaff(roles[sender] ?: GroupRole.UNKNOWN)
        } else {
            groups.member(groupId, sender)?.takeIf { it.status == MemberStatus.ACTIVE }?.role?.let(GroupPermissionEngine::isAdmin) == true
        }
        if (!trusted || selfId !in roles) return false
        val alreadyIn = groups.member(groupId, selfId)?.status == MemberStatus.ACTIVE
        if (!alreadyIn && !addPolicy.allows(groupId, sender)) {
            decline(groupId, selfId, listed, event.epoch, at)
            return false
        }
        addPolicy.joined(groupId)
        val title = GroupLimits.normalizeName(event.title).ifEmpty { groupId.toString() }
        val avatarVersion = event.encryptedMetadata.takeIf { !it.isEmpty }?.let { avatars.write(groupId, it.toByteArray()) }
        val base = existing ?: GroupEntity(
            id = groupId,
            chatId = groupId,
            name = title,
            createdBy = roles.entries.firstOrNull { it.value == GroupRole.OWNER }?.key ?: sender,
            createdAt = at,
            updatedAt = at,
        )
        val community = runCatching { event.communityId.toUlidOrNull() }.getOrNull()
        val group = base.copy(
            name = title,
            description = event.description.takeIf { it.isNotEmpty() },
            avatarRemoteId = avatarVersion ?: base.avatarRemoteId,
            permissions = event.permissions,
            slowModeSeconds = SlowMode.fromSeconds(event.slowModeS).seconds,
            joinApprovalRequired = event.joinApproval,
            communityId = community ?: base.communityId,
            isAnnouncement = event.announcement,
            senderKeyEpoch = maxOf(base.senderKeyEpoch, event.epoch.toLong()),
            updatedAt = at,
        )
        val chat = chats.get(groupId)
        if (chat == null) {
            chats.insert(ChatEntity(id = groupId, type = ChatType.GROUP, title = title, createdAt = at, updatedAt = at))
        } else {
            chats.upsert(chat.copy(type = ChatType.GROUP, title = title, updatedAt = at))
        }
        // A topic group points at its community, which must exist before the foreign key is satisfied: the snapshot
        // carries the community's name so the umbrella can be built from any of its groups (Phase 113).
        val umbrella = community?.let { ensureCommunity(it, event, roles[selfId] ?: GroupRole.MEMBER, sender, at) }
        groups.upsert(if (community != null && umbrella == null) group.copy(communityId = null) else group)
        if (umbrella != null && event.announcement && umbrella.announcementChatId != groupId) {
            communities.upsert(umbrella.copy(announcementChatId = groupId, selfRole = roles[selfId] ?: umbrella.selfRole, updatedAt = at))
        }
        val known = listed.filter { groups.member(groupId, it)?.status == MemberStatus.ACTIVE }.toSet()
        // Joining, or rejoining after being out: whatever roster we still hold missed every change made meanwhile, so the
        // snapshot replaces it. Anyone it no longer lists must not receive our sender key or our messages.
        val rows = listed.filter { !alreadyIn || it !in known }.map {
            GroupMemberEntity(groupId, it, roles.getValue(it), MemberStatus.ACTIVE, addedBy = sender, joinedAt = at)
        }
        val gone = if (alreadyIn) emptyList() else groups.activeMembers(groupId).filter { it.userId !in roles }
        ensureUsers(listed, at)
        groups.applyMembershipChanges(groupId, rows + gone.map { it.copy(status = MemberStatus.LEFT, hlc = stamp) }, at)
        if (gone.isNotEmpty()) distributor.forgetSenders(groupId, gone.map { it.userId })
        // Joining (or being re-added to) a group: every other member needs our sender key.
        if (existing == null || selfId !in known) {
            distributeLater(groupId, listed.filter { it != selfId })
            messages?.let {
                SystemNotices.record(it, Notice(id, groupId, sender, sender == selfId, at), SystemEvent.MEMBERS_ADDED, args = selfId)
            }
        }
        return true
    }

    /** Not joining: the members, who were told we are in, see us leave. */
    private suspend fun decline(groupId: Ulid, selfId: String, members: List<String>, epoch: Int, at: Instant) {
        val leave = groupEvent {
            this.groupId = groupId.toByteString()
            type = GroupEvent.Type.MEMBER_LEFT
            this.epoch = epoch
            Ulid.parseOrNull(selfId)?.let { actor = it.toByteString() }
            this.members = GroupEvents.packUsers(listOf(selfId))
            ts = at.toEpochMilli()
        }
        events.sendWithoutChat(groupId, members.filter { it != selfId }, leave)
    }

    private fun distributeLater(groupId: Ulid, members: List<String>) {
        if (members.isEmpty()) return
        scope.launch {
            runCatchingCancellable { distributor.refresh(groupId, members) }
                .onFailure { SafeLogger.w(TAG, it) { "sender key distribution failed" } }
        }
    }

    private suspend fun ensureCommunity(id: Ulid, event: GroupEvent, role: GroupRole, sender: String, at: Instant): CommunityEntity? {
        communities.get(id)?.let { return it }
        val name = GroupLimits.normalizeName(event.communityTitle)
        if (!GroupLimits.validName(name)) return null
        val created = CommunityEntity(
            id = id,
            name = name,
            description = event.communityDescription.takeIf { it.isNotEmpty() },
            selfRole = role,
            createdBy = sender,
            createdAt = at,
            updatedAt = at,
        )
        communities.upsert(created)
        return created
    }

    private suspend fun addMembers(context: GroupEventContext, action: GroupAction): Boolean {
        if (!GroupPermissionEngine.can(context.senderRole, context.group.permissions, action)) return false
        val added = GroupEvents.unpackUsers(context.event.members)
            .filter { groups.member(context.groupId, it)?.status != MemberStatus.ACTIVE }
        if (added.isEmpty()) return false
        ensureUsers(added, context.at)
        val rows = added.map {
            GroupMemberEntity(
                context.groupId,
                it,
                GroupRole.MEMBER,
                MemberStatus.ACTIVE,
                context.sender,
                context.at,
                context.stamp,
            )
        }
        groups.applyMembershipChanges(context.groupId, rows, context.at)
        notice(context, SystemEvent.MEMBERS_ADDED, args = SystemNotices.members(added))
        val selfActive = groups.member(context.groupId, context.selfId)?.status == MemberStatus.ACTIVE
        if (selfActive) {
            distributeLater(
                context.groupId,
                groups.activeMembers(context.groupId).map { it.userId }.filter { it != context.selfId },
            )
        }
        return true
    }

    private suspend fun removeMembers(context: GroupEventContext): Boolean {
        val targets = GroupEvents.unpackUsers(context.event.members).mapNotNull { groups.member(context.groupId, it) }
            .filter { it.status == MemberStatus.ACTIVE && GroupPermissionEngine.canRemove(context.senderRole, it.role) }
        if (targets.isEmpty()) return false
        groups.applyMembershipChanges(
            context.groupId,
            targets.map { it.copy(status = MemberStatus.REMOVED, hlc = context.stamp) },
            context.at,
        )
        distributor.forgetSenders(context.groupId, targets.map { it.userId })
        notice(context, SystemEvent.MEMBERS_REMOVED, args = SystemNotices.members(targets.map { it.userId }))
        return true
    }

    private suspend fun memberLeft(context: GroupEventContext): Boolean {
        val leaving = groups.member(context.groupId, context.sender)?.takeIf { it.status == MemberStatus.ACTIVE } ?: return false
        groups.applyMembershipChanges(context.groupId, listOf(leaving.copy(status = MemberStatus.LEFT, hlc = context.stamp)), context.at)
        distributor.forgetSenders(context.groupId, listOf(context.sender))
        notice(context, SystemEvent.MEMBER_LEFT)
        return true
    }

    private suspend fun roleChanged(context: GroupEventContext): Boolean {
        val targetId = GroupEvents.unpackUsers(context.event.members).firstOrNull() ?: return false
        val target = groups.member(context.groupId, targetId)?.takeIf { it.status == MemberStatus.ACTIVE } ?: return false
        val newRole = GroupEvents.roleFromWire(context.event.role)
        if (targetId == context.sender || !GroupPermissionEngine.canChangeRole(context.senderRole, target.role, newRole)) return false
        val changed = groups.setRole(context.groupId, targetId, newRole, context.stamp) > 0
        if (changed && newRole == GroupRole.OWNER) groups.setRole(context.groupId, context.sender, GroupRole.ADMIN, context.stamp)
        if (changed) notice(context, SystemEvent.ROLE_CHANGED, value = newRole.code.toLong(), args = targetId)
        return changed
    }

    private suspend fun metadataChanged(context: GroupEventContext): Boolean {
        if (!GroupPermissionEngine.can(context.senderRole, context.group.permissions, GroupAction.EDIT_GROUP_INFO)) return false
        val event = context.event
        val title = GroupLimits.normalizeName(event.title)
        if (!GroupLimits.validName(title)) return false
        val description = event.description.takeIf { it.isNotEmpty() }
        groups.setInfo(context.groupId, title, description, context.at)
        chats.setTitle(context.groupId, title, context.at)
        // METADATA_CHANGED always carries the complete icon state: the JPEG, or empty for "no icon".
        val bytes = event.encryptedMetadata
        val version = if (bytes.isEmpty) null else avatars.write(context.groupId, bytes.toByteArray())
        groups.get(context.groupId)?.let { groups.upsert(it.copy(avatarRemoteId = version, updatedAt = context.at)) }
        val before = context.group
        when {
            title != before.name -> notice(context, SystemEvent.GROUP_RENAMED, args = title)
            version != before.avatarRemoteId -> notice(context, SystemEvent.GROUP_ICON_CHANGED)
            description != before.description -> notice(context, SystemEvent.GROUP_DESCRIPTION_CHANGED)
        }
        return true
    }

    private suspend fun notice(context: GroupEventContext, event: SystemEvent, value: Long? = null, args: String? = null) {
        val dao = messages ?: return
        val notice = Notice(context.operationId, context.groupId, context.sender, context.sender == context.selfId, context.at)
        SystemNotices.record(dao, notice, event, value, args)
    }

    private suspend fun policyChanged(context: GroupEventContext): Boolean {
        if (!GroupPermissionEngine.canEditPolicy(context.senderRole)) return false
        val event = context.event
        val slowMode = SlowMode.fromSeconds(event.slowModeS)
        return groups.setPolicy(context.groupId, event.permissions, slowMode.seconds, event.joinApproval, context.at, context.stamp) > 0
    }

    private suspend fun deleted(context: GroupEventContext): Boolean {
        if (context.senderRole != GroupRole.OWNER) return false
        val members = groups.activeMembers(context.groupId)
        groups.applyMembershipChanges(context.groupId, members.map { it.copy(status = MemberStatus.LEFT, hlc = context.stamp) }, context.at)
        return true
    }

    private suspend fun ensureUsers(ids: Collection<String>, at: Instant) {
        val known = users.getAll(ids.toList()).map { it.id }.toSet()
        val missing = ids.filter { it !in known }
        if (missing.isNotEmpty()) users.upsertAll(missing.map { GroupRepository.placeholderUser(it, null, at) })
    }

    private companion object {
        const val TAG = "GroupEventApplier"
    }
}

/**
 * A content interceptor gets the first look at each decrypted envelope; returning non-null means "handled" (the value
 * is whether local state changed) and the default [InboundApplier] is skipped.
 */
fun interface ContentInterceptor {
    suspend fun intercept(item: Opened.Decrypted, receivedAt: Instant): Boolean?
}

/** Rewrites a decrypted item before it is applied (e.g. strips an `@everyone` a non-admin was not allowed to send). */
fun interface ContentFilter {
    suspend fun filter(item: Opened.Decrypted): Opened.Decrypted
}

/**
 * Wraps the production `ContentApplier`: group events (and the other power-feature control content registered as
 * [interceptors]) are applied by their owners instead of being stored as chat bubbles. The engine ends a batch at a group
 * event, so the event is applied last: what arrived before it was written under the memberships before it.
 */
class PowerFeaturesInboundApplier(
    private val delegate: InboundApplier,
    private val groupEvents: GroupEventApplier,
    private val interceptors: List<ContentInterceptor> = emptyList(),
    private val filters: List<ContentFilter> = emptyList(),
) : InboundApplier {
    override suspend fun apply(item: Opened.Decrypted, receivedAt: Instant): Boolean {
        if (item.content.hasGroupEvent()) return groupEvents.apply(item, receivedAt)
        val filtered = filters.fold(item) { current, filter -> filter.filter(current) }
        interceptors.forEach { interceptor -> interceptor.intercept(filtered, receivedAt)?.let { return it } }
        return delegate.apply(filtered, receivedAt)
    }

    override fun order(items: List<Opened.Decrypted>): List<Opened.Decrypted> {
        val (events, rest) = items.partition { it.content.hasGroupEvent() }
        return delegate.order(rest) + events
    }
}
