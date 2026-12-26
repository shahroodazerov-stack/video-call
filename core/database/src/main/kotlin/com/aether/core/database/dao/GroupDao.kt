package com.aether.core.database.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.ChannelEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.CommunityEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.relation.CommunityWithGroups
import com.aether.core.database.relation.GroupMemberWithUser
import com.aether.core.database.relation.GroupWithMembers
import java.time.Instant
import kotlinx.coroutines.flow.Flow

/** Groups (≤ 1,024 members) and their membership; membership changes bump the Sender Key epoch. */
@Dao
abstract class GroupDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertChat(chat: ChatEntity)

    @Upsert
    abstract suspend fun upsert(group: GroupEntity)

    /** Creates a group together with its timeline chat and initial members. */
    @Transaction
    open suspend fun create(chat: ChatEntity, group: GroupEntity, members: List<GroupMemberEntity>) {
        require(group.chatId == chat.id) { "group must own the given chat" }
        require(members.size <= group.maxMembers) { "group exceeds ${group.maxMembers} members" }
        insertChat(chat)
        upsert(group.copy(memberCount = members.count { it.status == MemberStatus.ACTIVE }))
        upsertMembers(members)
    }

    @Query("SELECT * FROM groups WHERE id = :id")
    abstract suspend fun get(id: Ulid): GroupEntity?

    @Query("SELECT * FROM groups WHERE chat_id = :chatId")
    abstract suspend fun getByChat(chatId: Ulid): GroupEntity?

    @Query("SELECT * FROM groups WHERE chat_id = :chatId")
    abstract fun observeByChat(chatId: Ulid): Flow<GroupEntity?>

    @Transaction
    @Query("SELECT * FROM groups WHERE id = :id")
    abstract fun observeWithMembers(id: Ulid): Flow<GroupWithMembers?>

    @Query("SELECT * FROM groups WHERE invite_link_token = :token")
    abstract suspend fun findByInviteToken(token: String): GroupEntity?

    /** Groups that both users are active members of, by name. */
    @Query(
        """
        SELECT g.* FROM groups g
        JOIN group_members a ON a.group_id = g.id AND a.user_id = :selfId AND a.status = 1
        JOIN group_members b ON b.group_id = g.id AND b.user_id = :userId AND b.status = 1
        ORDER BY g.name COLLATE NOCASE
        """,
    )
    abstract fun observeInCommon(selfId: String, userId: String): Flow<List<GroupEntity>>

    /** Virtualized member list: owner/admins first, then by join time. */
    @Transaction
    @Query("SELECT * FROM group_members WHERE group_id = :groupId AND status = 1 ORDER BY role ASC, joined_at ASC")
    abstract fun membersPagingSource(groupId: Ulid): PagingSource<Int, GroupMemberWithUser>

    @Query("SELECT * FROM group_members WHERE group_id = :groupId AND status = 1")
    abstract suspend fun activeMembers(groupId: Ulid): List<GroupMemberEntity>

    @Query("SELECT * FROM group_members WHERE group_id = :groupId AND user_id = :userId")
    abstract suspend fun member(groupId: Ulid, userId: String): GroupMemberEntity?

    /** Admin join-approval queue (Phase 112). */
    @Transaction
    @Query("SELECT * FROM group_members WHERE group_id = :groupId AND status = 2 ORDER BY joined_at ASC")
    abstract fun observeJoinRequests(groupId: Ulid): Flow<List<GroupMemberWithUser>>

    @Upsert
    abstract suspend fun upsertMembers(members: List<GroupMemberEntity>)

    @Query("SELECT COUNT(*) FROM group_members WHERE group_id = :groupId AND status = 1")
    protected abstract suspend fun countActive(groupId: Ulid): Int

    @Query(
        """
        UPDATE groups SET member_count = :count, sender_key_epoch = sender_key_epoch + :epochBump, updated_at = :at
        WHERE id = :groupId
        """,
    )
    protected abstract suspend fun updateMembership(groupId: Ulid, count: Int, epochBump: Int, at: Instant)

    /**
     * Applies membership changes (add, approve, leave, remove) atomically. Any change that removes an active member
     * bumps `sender_key_epoch` so the crypto layer rotates Sender Keys before the next send. Returns the new epoch.
     */
    @Transaction
    open suspend fun applyMembershipChanges(groupId: Ulid, changes: List<GroupMemberEntity>, at: Instant): Long {
        val group = requireNotNull(get(groupId)) { "unknown group" }
        val previous = changes.mapNotNull { member(groupId, it.userId) }.associateBy { it.userId }
        val removedActive = changes.any { change ->
            previous[change.userId]?.status == MemberStatus.ACTIVE && change.status != MemberStatus.ACTIVE
        }
        upsertMembers(changes.map { it.copy(groupId = groupId) })
        val count = countActive(groupId)
        require(count <= group.maxMembers) { "group exceeds ${group.maxMembers} members" }
        updateMembership(groupId, count, if (removedActive) 1 else 0, at)
        return group.senderKeyEpoch + if (removedActive) 1 else 0
    }

    @Query("UPDATE group_members SET role = :role, hlc = :hlc WHERE group_id = :groupId AND user_id = :userId AND hlc < :hlc")
    abstract suspend fun setRole(groupId: Ulid, userId: String, role: GroupRole, hlc: Long): Int

    @Query(
        """
        UPDATE groups SET permissions = :permissions, slow_mode_seconds = :slowModeSeconds, join_approval_required = :approval,
            updated_at = :at, hlc = :hlc
        WHERE id = :id AND hlc < :hlc
        """,
    )
    /** Last-writer-wins on the group's HLC: concurrent policy edits by two admins converge on every device. */
    abstract suspend fun setPolicy(id: Ulid, permissions: Long, slowModeSeconds: Int, approval: Boolean, at: Instant, hlc: Long): Int

    @Query("UPDATE groups SET invite_link_token = :token, updated_at = :at WHERE id = :id")
    abstract suspend fun setInviteToken(id: Ulid, token: String?, at: Instant): Int

    @Query("UPDATE groups SET name = :name, description = :description, updated_at = :at WHERE id = :id")
    abstract suspend fun setInfo(id: Ulid, name: String, description: String?, at: Instant): Int
}

@Dao
interface CommunityDao {
    @Upsert
    suspend fun upsert(community: CommunityEntity)

    @Query("SELECT * FROM communities WHERE id = :id")
    suspend fun get(id: Ulid): CommunityEntity?

    @Transaction
    @Query("SELECT * FROM communities WHERE id = :id")
    fun observe(id: Ulid): Flow<CommunityWithGroups?>

    @Transaction
    @Query("SELECT * FROM communities ORDER BY name COLLATE NOCASE")
    fun observeAll(): Flow<List<CommunityWithGroups>>

    @Query("SELECT * FROM groups WHERE community_id = :id ORDER BY created_at ASC")
    suspend fun groupsOf(id: Ulid): List<GroupEntity>

    @Query("UPDATE groups SET community_id = :communityId, updated_at = :at WHERE id = :groupId")
    suspend fun attachGroup(groupId: Ulid, communityId: Ulid?, at: Instant): Int

    @Query("DELETE FROM communities WHERE id = :id")
    suspend fun delete(id: Ulid): Int
}

@Dao
abstract class ChannelDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertChat(chat: ChatEntity)

    @Upsert
    abstract suspend fun upsert(channel: ChannelEntity)

    /** Subscribes/creates a channel together with its post timeline chat. */
    @Transaction
    open suspend fun create(chat: ChatEntity, channel: ChannelEntity) {
        require(channel.chatId == chat.id) { "channel must own the given chat" }
        insertChat(chat)
        upsert(channel)
    }

    @Query("SELECT * FROM channels WHERE id = :id")
    abstract suspend fun get(id: Ulid): ChannelEntity?

    @Query("SELECT * FROM channels WHERE id = :id")
    abstract fun observe(id: Ulid): Flow<ChannelEntity?>

    @Query("SELECT * FROM channels WHERE handle = :handle")
    abstract suspend fun findByHandle(handle: String): ChannelEntity?

    @Query("SELECT * FROM channels ORDER BY name COLLATE NOCASE")
    abstract fun observeAll(): Flow<List<ChannelEntity>>

    @Query("UPDATE channels SET poll_cursor = :cursor, updated_at = :at WHERE id = :id")
    abstract suspend fun setPollCursor(id: Ulid, cursor: String?, at: Instant): Int

    @Query("UPDATE channels SET subscriber_count = :count, updated_at = :at WHERE id = :id")
    abstract suspend fun setSubscriberCount(id: Ulid, count: Long, at: Instant): Int

    @Query("UPDATE channels SET discussion_group_id = :groupId, updated_at = :at WHERE id = :id")
    abstract suspend fun linkDiscussionGroup(id: Ulid, groupId: Ulid?, at: Instant): Int
}
