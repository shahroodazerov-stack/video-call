package com.aether.core.sync.history

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.ChannelEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.CommunityEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChannelRole
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import java.time.Instant
import kotlinx.serialization.Serializable

/** Phase 165 wire model: one decrypted, decompressed chunk of history. Times are epoch millis. */
@Serializable
internal class HistoryBatch(
    val users: List<HistoryUser> = emptyList(),
    val chats: List<HistoryChat> = emptyList(),
    val messages: List<HistoryMessage> = emptyList(),
    val communities: List<HistoryCommunity> = emptyList(),
    val groups: List<HistoryGroup> = emptyList(),
    val channels: List<HistoryChannel> = emptyList(),
)

/** Where and how much: sealed like a chunk, at index [HistoryCodec.MANIFEST]. */
@Serializable
internal class HistoryManifest(val chunks: Int, val lanEndpoints: List<String>, val createdAtMillis: Long)

@Serializable
internal class HistoryUser(
    val id: String,
    val displayName: String,
    val username: String? = null,
    val about: String? = null,
    val isContact: Boolean = false,
    val createdAt: Long,
    val isBlocked: Boolean = false,
) {
    fun toEntity(now: Instant) = UserEntity(
        id = id,
        displayName = displayName,
        username = username,
        about = about,
        isContact = isContact,
        isBlocked = isBlocked,
        createdAt = Instant.ofEpochMilli(createdAt),
        updatedAt = now,
    )

    companion object {
        fun of(u: UserEntity) = HistoryUser(u.id, u.displayName, u.username, u.about, u.isContact, u.createdAt.toEpochMilli(), u.isBlocked)
    }
}

@Serializable
internal class HistoryChat(
    val id: String,
    val type: String,
    val peerUserId: String? = null,
    val title: String? = null,
    val pinnedAt: Long? = null,
    val isArchived: Boolean = false,
    val mutedUntil: Long? = null,
    val lastReadAt: Long? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val hlc: Long = 0,
) {
    fun toEntity() = ChatEntity(
        id = Ulid.parse(id),
        type = ChatType.valueOf(type),
        peerUserId = peerUserId,
        title = title,
        pinnedAt = pinnedAt?.let(Instant::ofEpochMilli),
        isArchived = isArchived,
        mutedUntil = mutedUntil?.let(Instant::ofEpochMilli),
        lastReadAt = lastReadAt?.let(Instant::ofEpochMilli),
        createdAt = Instant.ofEpochMilli(createdAt),
        updatedAt = Instant.ofEpochMilli(updatedAt),
        hlc = hlc,
    )

    companion object {
        fun of(c: ChatEntity) = HistoryChat(
            c.id.toString(),
            c.type.name,
            c.peerUserId,
            c.title,
            c.pinnedAt?.toEpochMilli(),
            c.isArchived,
            c.mutedUntil?.toEpochMilli(),
            c.lastReadAt?.toEpochMilli(),
            c.createdAt.toEpochMilli(),
            c.updatedAt.toEpochMilli(),
            c.hlc,
        )
    }
}

@Serializable
internal class HistoryMessage(
    val id: String,
    val chatId: String,
    val senderUserId: String? = null,
    val senderDeviceId: Int? = null,
    val isOutgoing: Boolean,
    val type: String,
    val body: String? = null,
    val status: String,
    val timestamp: Long,
    val serverTimestamp: Long? = null,
    val replyToMessageId: String? = null,
    val editedAt: Long? = null,
    val editVersion: Int = 0,
    val hlc: Long = 0,
    val threadRootId: String? = null,
    val threadReplyCount: Int = 0,
    val lastThreadReplyAt: Long? = null,
    val forwardCount: Int = 0,
    val mentionsEveryone: Boolean = false,
    val revokedByAdmin: Boolean = false,
    val systemEvent: String? = null,
    val systemValue: Long? = null,
    val systemArgs: String? = null,
    val content: HistoryContent = HistoryContent(),
) {
    fun toEntity() = MessageEntity(
        id = Ulid.parse(id),
        chatId = Ulid.parse(chatId),
        senderUserId = senderUserId,
        senderDeviceId = senderDeviceId,
        isOutgoing = isOutgoing,
        type = MessageType.valueOf(type),
        body = body,
        status = MessageStatus.valueOf(status),
        timestamp = Instant.ofEpochMilli(timestamp),
        serverTimestamp = serverTimestamp?.let(Instant::ofEpochMilli),
        replyToMessageId = replyToMessageId?.let(Ulid::parse),
        editedAt = editedAt?.let(Instant::ofEpochMilli),
        editVersion = editVersion,
        hlc = hlc,
        threadRootId = threadRootId?.let(Ulid::parse),
        threadReplyCount = threadReplyCount,
        lastThreadReplyAt = lastThreadReplyAt?.let(Instant::ofEpochMilli),
        forwardCount = forwardCount,
        mentionsEveryone = mentionsEveryone,
        revokedByAdmin = revokedByAdmin,
        systemEvent = systemEvent?.let(SystemEvent::valueOf) ?: SystemEvent.NONE,
        systemValue = systemValue,
        systemArgs = systemArgs,
    )

    companion object {
        fun of(m: MessageEntity, content: HistoryContent = HistoryContent()) = HistoryMessage(
            m.id.toString(),
            m.chatId.toString(),
            m.senderUserId,
            m.senderDeviceId,
            m.isOutgoing,
            m.type.name,
            m.body,
            m.status.name,
            m.timestamp.toEpochMilli(),
            m.serverTimestamp?.toEpochMilli(),
            m.replyToMessageId?.toString(),
            m.editedAt?.toEpochMilli(),
            m.editVersion,
            m.hlc,
            m.threadRootId?.toString(),
            m.threadReplyCount,
            m.lastThreadReplyAt?.toEpochMilli(),
            m.forwardCount,
            m.mentionsEveryone,
            m.revokedByAdmin,
            m.systemEvent.name,
            m.systemValue,
            m.systemArgs,
            content,
        )
    }
}

/** Without its groups a new device could show a group's messages, but neither take new ones nor write any. */
@Serializable
internal class HistoryGroup(
    val id: String,
    val chatId: String,
    val communityId: String? = null,
    val name: String,
    val description: String? = null,
    /** Base64 of the icon's JPEG. */
    val avatar: String? = null,
    val createdBy: String,
    val permissions: Long,
    val slowModeSeconds: Int = 0,
    val joinApproval: Boolean = false,
    val inviteToken: String? = null,
    val isAnnouncement: Boolean = false,
    val epoch: Long = 0,
    val createdAt: Long,
    val updatedAt: Long,
    val hlc: Long = 0,
    val members: List<HistoryMember> = emptyList(),
) {
    fun toEntity(avatarVersion: String?) = GroupEntity(
        id = Ulid.parse(id),
        chatId = Ulid.parse(chatId),
        communityId = communityId?.let(Ulid::parse),
        name = name,
        description = description,
        avatarRemoteId = avatarVersion,
        createdBy = createdBy,
        permissions = permissions,
        slowModeSeconds = slowModeSeconds,
        joinApprovalRequired = joinApproval,
        inviteLinkToken = inviteToken,
        isAnnouncement = isAnnouncement,
        memberCount = members.count { it.status == MemberStatus.ACTIVE.name },
        senderKeyEpoch = epoch,
        createdAt = Instant.ofEpochMilli(createdAt),
        updatedAt = Instant.ofEpochMilli(updatedAt),
        hlc = hlc,
    )

    companion object {
        fun of(g: GroupEntity, members: List<GroupMemberEntity>, avatar: String?) = HistoryGroup(
            g.id.toString(),
            g.chatId.toString(),
            g.communityId?.toString(),
            g.name,
            g.description,
            avatar,
            g.createdBy,
            g.permissions,
            g.slowModeSeconds,
            g.joinApprovalRequired,
            g.inviteLinkToken,
            g.isAnnouncement,
            g.senderKeyEpoch,
            g.createdAt.toEpochMilli(),
            g.updatedAt.toEpochMilli(),
            g.hlc,
            members.map { HistoryMember(it.userId, it.role.name, it.status.name, it.addedBy, it.joinedAt.toEpochMilli(), it.hlc) },
        )
    }
}

@Serializable
internal class HistoryMember(
    val userId: String,
    val role: String,
    val status: String,
    val addedBy: String? = null,
    val joinedAt: Long,
    val hlc: Long = 0,
) {
    fun toEntity(group: Ulid) = GroupMemberEntity(
        group,
        userId,
        GroupRole.valueOf(role),
        MemberStatus.valueOf(status),
        addedBy,
        Instant.ofEpochMilli(joinedAt),
        hlc,
    )
}

@Serializable
internal class HistoryCommunity(
    val id: String,
    val name: String,
    val description: String? = null,
    val announcementChatId: String? = null,
    val selfRole: String,
    val createdBy: String,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun toEntity() = CommunityEntity(
        id = Ulid.parse(id),
        name = name,
        description = description,
        announcementChatId = announcementChatId?.let(Ulid::parse),
        selfRole = GroupRole.valueOf(selfRole),
        createdBy = createdBy,
        createdAt = Instant.ofEpochMilli(createdAt),
        updatedAt = Instant.ofEpochMilli(updatedAt),
    )

    companion object {
        fun of(c: CommunityEntity) = HistoryCommunity(
            c.id.toString(),
            c.name,
            c.description,
            c.announcementChatId?.toString(),
            c.selfRole.name,
            c.createdBy,
            c.createdAt.toEpochMilli(),
            c.updatedAt.toEpochMilli(),
        )
    }
}

@Serializable
internal class HistoryChannel(
    val id: String,
    val handle: String? = null,
    val name: String,
    val description: String? = null,
    val subscribers: Long = 0,
    val selfRole: String,
    val discussionGroupId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun toEntity() = ChannelEntity(
        id = Ulid.parse(id),
        chatId = Ulid.parse(id),
        handle = handle,
        name = name,
        description = description,
        subscriberCount = subscribers,
        selfRole = ChannelRole.valueOf(selfRole),
        discussionGroupId = discussionGroupId?.let(Ulid::parse),
        createdAt = Instant.ofEpochMilli(createdAt),
        updatedAt = Instant.ofEpochMilli(updatedAt),
    )

    companion object {
        fun of(c: ChannelEntity) = HistoryChannel(
            c.id.toString(),
            c.handle,
            c.name,
            c.description,
            c.subscriberCount,
            c.selfRole.name,
            c.discussionGroupId?.toString(),
            c.createdAt.toEpochMilli(),
            c.updatedAt.toEpochMilli(),
        )
    }
}
