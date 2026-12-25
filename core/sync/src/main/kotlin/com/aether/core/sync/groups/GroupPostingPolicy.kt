package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.Content
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.OutgoingGuard
import com.aether.core.sync.inbound.Opened
import java.time.Instant

/** What a new group post needs permission for (Phase 111). */
enum class PostKind { MESSAGE, MEDIA, POLL }

/** Shared posting rules: the outgoing guard and the inbound filter evaluate exactly the same predicate. */
object GroupPosting {
    const val NOT_A_MEMBER = "GROUP_NOT_A_MEMBER"
    const val ANNOUNCEMENT_ONLY = "GROUP_ANNOUNCEMENT_ONLY"
    const val NO_PERMISSION = "GROUP_NO_PERMISSION"
    const val EVERYONE_ADMIN_ONLY = "GROUP_EVERYONE_ADMIN_ONLY"

    fun kindOf(content: OutgoingContent): PostKind = when (content) {
        is OutgoingContent.Media -> PostKind.MEDIA
        is OutgoingContent.Poll -> PostKind.POLL
        else -> PostKind.MESSAGE
    }

    /** `null` for control content (reactions, edits, votes, receipts…) that is not a new post. */
    fun kindOf(content: Content): PostKind? = when {
        content.hasReaction() || content.hasEdit() || content.hasRevoke() || content.hasPollVote() || content.hasPin() -> null
        content.hasChecklist() && content.text.isEmpty() && content.attachmentsCount == 0 -> null
        content.attachmentsCount > 0 -> PostKind.MEDIA
        content.hasPoll() -> PostKind.POLL
        content.text.isNotEmpty() || content.hasLocation() || content.hasContact() || content.hasCalendar() -> PostKind.MESSAGE
        else -> null
    }

    /** Machine-readable refusal reason, or `null` when [role] may post [kind] in [group]. */
    fun refusal(group: GroupEntity, role: GroupRole, kind: PostKind): String? = when {
        role == GroupRole.UNKNOWN -> NOT_A_MEMBER
        group.isAnnouncement && !GroupPermissionEngine.isAdmin(role) -> ANNOUNCEMENT_ONLY
        !GroupPermissionEngine.canPost(role, group.permissions, group.isAnnouncement, media = kind == PostKind.MEDIA) -> NO_PERMISSION
        kind == PostKind.POLL && !GroupPermissionEngine.can(role, group.permissions, GroupAction.CREATE_POLLS) -> NO_PERMISSION
        else -> null
    }

    /** When Slow Mode lets the next post leave, or `null` if it may leave at [at]. Admins are exempt. */
    fun slowModeUntil(group: GroupEntity, role: GroupRole, lastPostAt: Instant?, at: Instant): Instant? {
        val mode = SlowMode.fromSeconds(group.slowModeSeconds)
        if (mode == SlowMode.OFF || GroupPermissionEngine.exemptFromSlowMode(role) || lastPostAt == null) return null
        return lastPostAt.plusMillis(mode.millis).takeIf { it.isAfter(at) }
    }
}

/**
 * [OutgoingGuard] for group chats: enforces the permission toggles and Slow Mode before a message is queued. Non-group
 * chats are always allowed. A throttled post is not rejected; it is scheduled for the moment Slow Mode allows it.
 */
class GroupPostingPolicy(
    private val groups: GroupDao,
    private val messages: MessageDao,
    private val self: SelfUserId,
) : OutgoingGuard {
    override suspend fun check(chatId: Ulid, content: OutgoingContent, at: Instant): OutgoingGuard.Verdict {
        val group = groups.getByChat(chatId) ?: return OutgoingGuard.Verdict.Allowed
        val member = groups.member(group.id, self())
        val role = member?.takeIf { it.status == MemberStatus.ACTIVE }?.role ?: GroupRole.UNKNOWN
        GroupPosting.refusal(group, role, GroupPosting.kindOf(content))?.let { return OutgoingGuard.Verdict.Denied(it) }
        val everyone = content is OutgoingContent.Text && content.mentions.any { it.isEveryone }
        if (everyone && !GroupPermissionEngine.canMentionEveryone(role)) {
            return OutgoingGuard.Verdict.Denied(GroupPosting.EVERYONE_ADMIN_ONLY)
        }
        val until = GroupPosting.slowModeUntil(group, role, messages.lastOutgoingAt(chatId), at)
        return if (until == null) OutgoingGuard.Verdict.Allowed else OutgoingGuard.Verdict.Delayed(until)
    }
}

/**
 * Inbound half of the posting rules: a post from someone the local state says may not post it (a muted member, a
 * member posting media while media is off, anyone but admins in an announcement feed) is dropped instead of being
 * stored, and so is anything from someone who is not a member. Slow Mode is not re-checked inbound: the sender's clock
 * and scheduled sends make it advisory there.
 */
class GroupPostingInterceptor(private val groups: GroupDao) : ContentInterceptor {
    override suspend fun intercept(item: Opened.Decrypted, receivedAt: Instant): Boolean? {
        val raw = item.envelope.groupId
        if (raw.isEmpty) return null
        val groupId = runCatching { raw.toUlidOrNull() }.getOrNull() ?: return null
        val group = groups.get(groupId) ?: return null
        val member = groups.member(groupId, item.senderUser)
        val role = member?.takeIf { it.status == MemberStatus.ACTIVE }?.role ?: GroupRole.UNKNOWN
        // Reactions, edits, votes and the like need no posting right, but only members have a say in the group.
        val kind = GroupPosting.kindOf(item.content) ?: return if (role == GroupRole.UNKNOWN) false else null
        return if (GroupPosting.refusal(group, role, kind) == null) null else false
    }
}

/**
 * `@everyone` (an empty `Mention.user_id`) notifies every member, so peers honour it only from group admins: from
 * anyone else, and outside groups, the mention is stripped before the message is stored.
 */
class EveryoneMentionFilter(private val groups: GroupDao) : ContentFilter {
    override suspend fun filter(item: Opened.Decrypted): Opened.Decrypted {
        val content = item.content
        if (content.mentionsList.none { it.userId.isEmpty }) return item
        val groupId = runCatching { item.envelope.groupId.toUlidOrNull() }.getOrNull()
        val role = groupId?.let { groups.member(it, item.senderUser) }?.takeIf { it.status == MemberStatus.ACTIVE }?.role
        if (role != null && GroupPermissionEngine.canMentionEveryone(role)) return item
        val stripped = content.toBuilder().clearMentions().addAllMentions(content.mentionsList.filter { !it.userId.isEmpty }).build()
        return Opened.Decrypted(item.envelope, item.senderUser, item.senderDevice, stripped)
    }
}
