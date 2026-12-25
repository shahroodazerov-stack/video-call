package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.result.runCatchingCancellable
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.CommunityDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.entity.CommunityEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupPermissions
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** A community with its announcement feed and topic groups, as the UI renders it. */
data class CommunityDetails(
    val community: CommunityEntity,
    val announcement: GroupEntity?,
    val topics: List<GroupEntity>,
    /** Everyone in the community now, including this account. */
    val memberIds: Set<String> = emptySet(),
) {
    val id: Ulid get() = community.id
    val isAdmin: Boolean get() = GroupPermissionEngine.isAdmin(community.selfRole)
}

/** What the create-community flow collects. */
data class NewCommunity(
    val name: String,
    val description: String?,
    val memberIds: List<String>,
    val topics: List<String> = DEFAULT_TOPICS,
) {
    companion object {
        val DEFAULT_TOPICS = listOf("General", "Events", "Media")
    }
}

/**
 * Phase 113 — Communities: an umbrella over several E2EE topic groups plus a read-only announcement feed.
 *
 * Every topic is an ordinary group (its own membership, Sender Keys and permissions) tagged with the community id;
 * the announcement feed is a group with `is_announcement`, where only admins may post (enforced by
 * [GroupPostingPolicy] on send and [GroupPostingInterceptor] on receipt). Members learn about the community from the
 * `community_title` carried by any of its group snapshots.
 */
class CommunityRepository(
    private val communities: CommunityDao,
    private val groups: GroupDao,
    private val repository: GroupRepository,
    private val ulids: UlidGenerator,
    private val clock: Clock,
    private val self: SelfUserId,
) {
    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    fun observeCommunities(): Flow<List<CommunityDetails>> = communities.observeAll().map { all ->
        all.map { loaded -> details(loaded.community, loaded.groups) }
    }

    fun observeCommunity(id: Ulid): Flow<CommunityDetails?> = communities.observe(id).map { loaded ->
        loaded?.let { details(it.community, it.groups) }
    }

    /** Creates the community, its announcement feed and one group per topic, all with the same members. */
    suspend fun createCommunity(spec: NewCommunity): Ulid {
        val name = GroupLimits.normalizeName(spec.name)
        if (!GroupLimits.validName(name)) throw GroupException.Invalid("invalid community name")
        val topics = spec.topics.map(GroupLimits::normalizeName).filter(GroupLimits::validName).distinct()
        if (topics.size > MAX_TOPICS) throw GroupException.Invalid("too many topics")
        val id = ulids.next()
        val at = now()
        val description = spec.description?.trim()?.takeIf { it.isNotEmpty() }
        communities.upsert(
            CommunityEntity(
                id = id,
                name = name,
                description = description,
                selfRole = GroupRole.OWNER,
                createdBy = self(),
                createdAt = at,
                updatedAt = at,
            ),
        )
        val feed = repository.createGroup(
            NewGroup(
                name = name,
                description = description,
                memberIds = spec.memberIds,
                communityId = id,
                isAnnouncement = true,
                permissions = ANNOUNCEMENT_PERMISSIONS,
            ),
        )
        communities.get(id)?.let { communities.upsert(it.copy(announcementChatId = feed, updatedAt = now())) }
        topics.forEach { topic -> repository.createGroup(NewGroup(topic, null, spec.memberIds, communityId = id)) }
        return id
    }

    /** Leaves the feed and every topic; their chats stay as ones that were left. */
    suspend fun leaveCommunity(communityId: Ulid) {
        val loaded = communities.get(communityId) ?: throw GroupException.NotFound()
        groupsOf(loaded).forEach { repository.leave(it.id) }
        communities.delete(communityId)
    }

    /** Adds a topic group with every current community member (community admins only). */
    suspend fun addTopic(communityId: Ulid, name: String): Ulid {
        val community = communities.get(communityId) ?: throw GroupException.NotFound()
        if (!GroupPermissionEngine.isAdmin(selfRole(community))) throw GroupException.PermissionDenied("add topic")
        val members = members(community)
        return repository.createGroup(NewGroup(name, null, members, communityId = communityId))
    }

    /** Adds people to the announcement feed and every topic the local user may add members to. */
    suspend fun addMembers(communityId: Ulid, userIds: List<String>): List<String> {
        val loaded = communities.get(communityId) ?: throw GroupException.NotFound()
        val all = groupsOf(loaded)
        val added = linkedSetOf<String>()
        all.forEach { group ->
            runCatchingCancellable { repository.addMembers(group.id, userIds) }.onSuccess { added += it }
        }
        return added.toList()
    }

    /** Our role in the feed, which follows promotions and handed-over ownership; the stored one is from the invitation. */
    private suspend fun selfRole(community: CommunityEntity): GroupRole {
        val feed = community.announcementChatId?.let { groups.getByChat(it) } ?: return community.selfRole
        return groups.member(feed.id, self())?.takeIf { it.status == MemberStatus.ACTIVE }?.role ?: community.selfRole
    }

    private suspend fun members(community: CommunityEntity): List<String> {
        val feed = community.announcementChatId?.let { groups.getByChat(it) }
        val source = feed ?: groupsOf(community).firstOrNull() ?: return emptyList()
        return groups.activeMembers(source.id).map { it.userId }
    }

    private suspend fun groupsOf(community: CommunityEntity): List<GroupEntity> {
        val selfId = self()
        return communities.groupsOf(community.id).filter { groups.member(it.id, selfId)?.status == MemberStatus.ACTIVE }
    }

    private suspend fun details(community: CommunityEntity, all: List<GroupEntity>): CommunityDetails {
        val announcement = all.firstOrNull { it.isAnnouncement && it.chatId == community.announcementChatId }
            ?: all.firstOrNull { it.isAnnouncement }
        return CommunityDetails(
            community.copy(selfRole = selfRole(community)),
            announcement,
            all.filter { it != announcement }.sortedBy { it.createdAt },
            members(community).toSet(),
        )
    }

    companion object {
        const val MAX_TOPICS = 50

        /** Announcement feeds: members read (and react); only admins post. */
        const val ANNOUNCEMENT_PERMISSIONS = GroupPermissions.SEND_MESSAGES
    }
}
