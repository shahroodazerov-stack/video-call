package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.result.runCatchingCancellable
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChannelDao
import com.aether.core.database.dao.DbMetaDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.ReactionDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChannelEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.DbMetaEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.model.ChannelRole
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.OutboxKind
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.ChannelEvent
import com.aether.core.proto.wire.channelEvent
import com.aether.core.proto.wire.channelPostStats
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.reactionCount
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxProcessor
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Public subscribe link of a channel: `<channel id>.<owner id>` (channels are public, no secret). */
data class ChannelInvite(val channelId: Ulid, val ownerId: String) {
    val code: String get() = "$channelId.$ownerId"
    val uri: String get() = URI_PREFIX + code

    companion object {
        const val URI_PREFIX = "aether://channel/"

        fun parse(raw: String): ChannelInvite? {
            val parts = raw.trim().removePrefix(URI_PREFIX).split('.')
            if (parts.size != 2) return null
            val channel = Ulid.parseOrNull(parts[0]) ?: return null
            val owner = Ulid.parseOrNull(parts[1]) ?: return null
            return ChannelInvite(channel, owner.toString())
        }
    }
}

/** Aggregated counters of one post as last published by the owner. */
@Serializable
data class PostStat(val views: Int = 0, val reactions: Map<String, Int> = emptyMap(), val root: String? = null)

@Serializable
data class ChannelStats(val posts: Map<String, PostStat> = emptyMap())

/** The owner's raw counters: views per post and the discussion mirror of each post. */
@Serializable
private data class OwnerCounters(val views: Map<String, Int> = emptyMap(), val roots: Map<String, String> = emptyMap())

data class ChannelDetails(
    val channel: ChannelEntity,
    val isOwner: Boolean,
    val subscribed: Boolean,
    val pending: Boolean,
    val invite: ChannelInvite?,
    /** Subscribers: invite code of the discussion group (from the owner's welcome); owners: the group itself. */
    val discussionInvite: String?,
)

data class ChannelPost(
    val id: Ulid,
    val body: String?,
    val at: Instant,
    val views: Int,
    val reactions: Map<String, Int>,
    /** Root of the comment thread in the discussion group, when the owner mirrored the post there. */
    val discussionRoot: Ulid?,
    /** More than its text: photos, a file, a poll… which the chat view shows. */
    val hasMore: Boolean = false,
)

/** What the create-channel flow collects. */
data class NewChannel(val name: String, val description: String?, val handle: String?, val withDiscussion: Boolean)

/**
 * Phase 114 — broadcast channels (asymmetric 1-to-many).
 *
 * A channel is backed by an announcement-style group whose id is the channel id: the owner's copy lists every
 * subscriber, each subscriber's copy lists only the owner and themselves. A post is encrypted **once** with the
 * channel's Sender Key and fanned out by the relay (in envelopes of up to 1,024 accounts); unsubscribing bumps the
 * epoch so the leaver cannot read later posts. Subscribers never learn who else is subscribed.
 *
 * Counters are low-bandwidth deltas: subscribers report a single "seen up to" post id (`VIEWED`), reactions reach only
 * the owner, and the owner periodically broadcasts `STATS` containing just the posts whose counters changed.
 */
@Suppress("LongParameterList", "TooManyFunctions") // Data-layer facade over several DAOs; each collaborator is distinct.
class ChannelRepository(
    private val transaction: DatabaseTransactionRunner,
    private val channels: ChannelDao,
    private val groups: GroupDao,
    private val users: UserDao,
    private val messages: MessageDao,
    private val reactions: ReactionDao,
    private val meta: DbMetaDao,
    private val outbox: OutboxProcessor,
    private val distributor: SenderKeyDistributor,
    private val posting: MessageRepository,
    private val groupRepository: GroupRepository,
    private val invites: GroupInviteRepository,
    private val ulids: UlidGenerator,
    private val clock: Clock,
    private val self: SelfUserId,
    private val scope: CoroutineScope,
    private val statsDebounceMillis: Long = DEFAULT_STATS_DEBOUNCE_MS,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val flushScheduled = ConcurrentHashMap.newKeySet<Ulid>()

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    // region Queries

    fun observeChannels(): Flow<List<ChannelEntity>> = channels.observeAll()

    fun observeChannel(id: Ulid): Flow<ChannelDetails?> = flow { emit(self()) }.flatMapLatest { selfId ->
        combine(
            channels.observe(id),
            groups.observeWithMembers(id),
            meta.observeValue(pendingKey(id)),
            meta.observeValue(discussionKey(id)),
        ) { channel, backing, pending, discussion ->
            channel ?: return@combine null
            val isOwner = channel.selfRole == ChannelRole.OWNER
            val mine = backing?.members?.firstOrNull { it.member.userId == selfId }?.member
            ChannelDetails(
                channel = channel,
                isOwner = isOwner,
                subscribed = mine?.status == MemberStatus.ACTIVE,
                pending = pending != null && mine?.status != MemberStatus.ACTIVE,
                invite = if (isOwner) ChannelInvite(id, selfId) else null,
                discussionInvite = discussion,
            )
        }
    }

    /** Latest posts (newest first) with the counters last published by the owner. */
    fun observePosts(id: Ulid, limit: Int = MAX_STAT_POSTS): Flow<List<ChannelPost>> =
        combine(messages.observeLatest(id, limit), meta.observeValue(statsKey(id))) { latest, raw ->
            val stats = decodeStats(raw)
            latest.filter { it.message.threadRootId == null && !it.message.isRevoked && it.message.type != MessageType.SYSTEM }.map { row ->
                val stat = stats.posts[row.message.id.toString()]
                ChannelPost(
                    id = row.message.id,
                    body = row.message.body,
                    at = row.message.timestamp,
                    views = stat?.views ?: 0,
                    reactions = stat?.reactions.orEmpty(),
                    discussionRoot = stat?.root?.let(Ulid::parseOrNull),
                    hasMore = row.message.type != MessageType.TEXT,
                )
            }
        }

    // endregion
    // region Owner

    suspend fun createChannel(spec: NewChannel): Ulid {
        val name = GroupLimits.normalizeName(spec.name)
        if (!GroupLimits.validName(name)) throw GroupException.Invalid("invalid channel name")
        val handle = spec.handle?.trim()?.removePrefix("@")?.lowercase()?.takeIf { it.isNotEmpty() }
        if (handle != null && !HANDLE.matches(handle)) throw GroupException.Invalid("invalid handle")
        if (handle != null && channels.findByHandle(handle) != null) throw GroupException.Invalid("handle taken")
        val selfId = self()
        val id = ulids.next()
        val at = now()
        val description = spec.description?.trim()?.takeIf { it.isNotEmpty() }
        transaction {
            channels.create(
                ChatEntity(id = id, type = ChatType.CHANNEL, title = name, createdAt = at, updatedAt = at),
                ChannelEntity(
                    id = id,
                    chatId = id,
                    handle = handle,
                    name = name,
                    description = description,
                    selfRole = ChannelRole.OWNER,
                    createdAt = at,
                    updatedAt = at,
                ),
            )
            groups.upsert(backingGroup(id, name, selfId, at))
            groups.upsertMembers(listOf(GroupMemberEntity(id, selfId, GroupRole.OWNER, MemberStatus.ACTIVE, selfId, at)))
        }
        if (spec.withDiscussion) {
            val discussion = groupRepository.createGroup(NewGroup(name, description, emptyList()))
            invites.resetLink(discussion)
            channels.linkDiscussionGroup(id, discussion, now())
        }
        return id
    }

    /** Publishes a text post (owner only); mirrored into the discussion group as the root of its comment thread. */
    suspend fun post(channelId: Ulid, text: String): Ulid {
        val channel = requireOwner(channelId)
        val id = posting.send(channelId, OutgoingContent.Text(text)).messageId
        channel.discussionGroupId?.let { discussion ->
            val mirror = posting.send(discussion, OutgoingContent.Text(text)).messageId
            updateCounters(channelId) { it.copy(roots = it.roots + (id.toString() to mirror.toString())) }
            scheduleFlush(channelId)
        }
        return id
    }

    /**
     * Publishes the counters of recent posts that changed since the previous publication (owner only). Called on a
     * debounce after views and reactions arrive; returns how many posts were included.
     */
    suspend fun flushStats(channelId: Ulid): Int {
        flushScheduled.remove(channelId)
        val channel = channels.get(channelId) ?: return 0
        if (channel.selfRole != ChannelRole.OWNER) return 0
        val selfId = self()
        val counters = counters(channelId)
        val published = decodeStats(meta.get(statsKey(channelId))?.value)
        val current = recentPostIds(channelId).associate { id ->
            val reactionCounts = reactions.observeSummary(id, selfId).first().associate { it.emoji to it.count }
            id.toString() to PostStat(counters.views[id.toString()] ?: 0, reactionCounts, counters.roots[id.toString()])
        }
        val changed = current.filter { (id, stat) -> published.posts[id] != stat }
        if (changed.isEmpty()) return 0
        val subscribers = subscribers(channelId)
        val at = now()
        transaction {
            storeStats(channelId, ChannelStats(trim(published.posts + changed)), at)
            if (subscribers.isNotEmpty()) {
                send(channelId, subscribers, statsEvent(channelId, changed, at), broadcast = true, attached = true)
            }
        }
        return changed.size
    }

    // endregion
    // region Subscriber

    suspend fun subscribe(invite: ChannelInvite) {
        val selfId = self()
        if (invite.ownerId == selfId) throw GroupException.Invalid("own channel")
        if (groups.member(invite.channelId, selfId)?.status == MemberStatus.ACTIVE) return
        val at = now()
        val name = users.get(selfId)?.displayName.orEmpty()
        transaction {
            meta.put(DbMetaEntity(pendingKey(invite.channelId), invite.ownerId, at))
            send(
                invite.channelId,
                listOf(invite.ownerId),
                channelEvent {
                    channelId = invite.channelId.toByteString()
                    type = ChannelEvent.Type.SUBSCRIBE
                    title = name
                    ts = at.toEpochMilli()
                },
                broadcast = false,
                attached = false,
            )
        }
    }

    suspend fun unsubscribe(channelId: Ulid) {
        val selfId = self()
        val owner = ownerOf(channelId) ?: throw GroupException.NotFound()
        if (owner == selfId) throw GroupException.Invalid("owners cannot unsubscribe")
        val at = now()
        transaction {
            val me = groups.member(channelId, selfId)?.takeIf { it.status == MemberStatus.ACTIVE } ?: return@transaction
            groups.applyMembershipChanges(channelId, listOf(me.copy(status = MemberStatus.LEFT)), at)
            send(
                channelId,
                listOf(owner),
                channelEvent {
                    this.channelId = channelId.toByteString()
                    type = ChannelEvent.Type.UNSUBSCRIBE
                    ts = at.toEpochMilli()
                },
                broadcast = false,
                attached = true,
            )
        }
        distributor.forgetSenders(channelId, listOf(owner))
    }

    /** Reports that every post up to [upTo] was seen; only sent when the watermark moves forward. */
    suspend fun markViewed(channelId: Ulid, upTo: Ulid) {
        val owner = ownerOf(channelId) ?: return
        if (owner == self()) return
        val previous = meta.get(seenKey(channelId))?.value?.let(Ulid::parseOrNull)
        if (previous != null && previous >= upTo) return
        val at = now()
        transaction {
            meta.put(DbMetaEntity(seenKey(channelId), upTo.toString(), at))
            send(
                channelId,
                listOf(owner),
                channelEvent {
                    this.channelId = channelId.toByteString()
                    type = ChannelEvent.Type.VIEWED
                    viewedUpTo = upTo.toByteString()
                    ts = at.toEpochMilli()
                },
                broadcast = false,
                attached = true,
            )
        }
    }

    // endregion
    // region Inbound (inside the sync engine's transaction)

    internal suspend fun onEvent(item: Opened.Decrypted, receivedAt: Instant): Boolean {
        val event = item.content.channel
        val channelId = runCatching { event.channelId.toUlidOrNull() }.getOrNull() ?: return false
        val at = event.ts.takeIf { it > 0 }?.let(Instant::ofEpochMilli) ?: receivedAt
        return when (event.type) {
            ChannelEvent.Type.SUBSCRIBE -> onSubscribe(channelId, item.senderUser, event.title, at)
            ChannelEvent.Type.UNSUBSCRIBE -> onUnsubscribe(channelId, item.senderUser, at)
            ChannelEvent.Type.VIEWED -> onViewed(channelId, item.senderUser, event)
            ChannelEvent.Type.SUBSCRIBED -> onSubscribed(channelId, item.senderUser, event, at)
            ChannelEvent.Type.STATS -> onStats(channelId, item.senderUser, event, at)
            else -> false
        }
    }

    /** A reaction to one of our channel posts: counters change, so schedule a publication. */
    internal suspend fun onReaction(channelId: Ulid) {
        if (channels.get(channelId)?.selfRole == ChannelRole.OWNER) scheduleFlush(channelId)
    }

    private suspend fun onSubscribe(channelId: Ulid, subscriber: String, name: String, at: Instant): Boolean {
        val channel = channels.get(channelId)?.takeIf { it.selfRole == ChannelRole.OWNER } ?: return false
        val existing = groups.member(channelId, subscriber)
        if (existing?.status == MemberStatus.ACTIVE) return false
        if (users.get(subscriber) == null) {
            users.upsert(GroupRepository.placeholderUser(subscriber, name.take(GroupLimits.MAX_NAME_LENGTH), at))
        }
        val row = (existing ?: GroupMemberEntity(channelId, subscriber, GroupRole.MEMBER, MemberStatus.ACTIVE, joinedAt = at))
            .copy(status = MemberStatus.ACTIVE, role = GroupRole.MEMBER)
        groups.applyMembershipChanges(channelId, listOf(row), at)
        val count = subscribers(channelId).size.toLong()
        channels.setSubscriberCount(channelId, count, at)
        val discussion = channel.discussionGroupId?.let { groups.get(it) }
        val discussionCode = discussion?.inviteLinkToken?.let { GroupInvite(discussion.id, self(), it).code }
        send(
            channelId,
            listOf(subscriber),
            channelEvent {
                this.channelId = channelId.toByteString()
                type = ChannelEvent.Type.SUBSCRIBED
                title = channel.name
                channel.description?.let { description = it }
                channel.handle?.let { handle = it }
                subscribers = count
                discussion?.let { discussionGroupId = it.id.toByteString() }
                discussionCode?.let { discussionInvite = it }
                ts = at.toEpochMilli()
            },
            broadcast = false,
            attached = true,
        )
        groupRepository.background("channel-key") { distributor.refresh(channelId, subscribers(channelId)) }
        return true
    }

    private suspend fun onUnsubscribe(channelId: Ulid, subscriber: String, at: Instant): Boolean {
        if (channels.get(channelId)?.selfRole != ChannelRole.OWNER) return false
        val member = groups.member(channelId, subscriber)?.takeIf { it.status == MemberStatus.ACTIVE && it.role != GroupRole.OWNER }
            ?: return false
        groups.applyMembershipChanges(channelId, listOf(member.copy(status = MemberStatus.LEFT)), at)
        channels.setSubscriberCount(channelId, subscribers(channelId).size.toLong(), at)
        meta.put(DbMetaEntity(markKey(channelId, subscriber), "", at))
        // The epoch bump rotates our chain away from the leaver before the next post.
        groupRepository.background("channel-rotate") { distributor.refresh(channelId, subscribers(channelId)) }
        return true
    }

    private suspend fun onViewed(channelId: Ulid, subscriber: String, event: ChannelEvent): Boolean {
        if (channels.get(channelId)?.selfRole != ChannelRole.OWNER) return false
        if (groups.member(channelId, subscriber)?.status != MemberStatus.ACTIVE) return false
        val upTo = runCatching { event.viewedUpTo.toUlidOrNull() }.getOrNull() ?: return false
        val previous = meta.get(markKey(channelId, subscriber))?.value?.let(Ulid::parseOrNull)
        if (previous != null && previous >= upTo) return false
        val newlySeen = recentPostIds(channelId).filter { it <= upTo && (previous == null || it > previous) }
        meta.put(DbMetaEntity(markKey(channelId, subscriber), upTo.toString(), now()))
        if (newlySeen.isEmpty()) return false
        updateCounters(channelId) { counters ->
            val views = counters.views.toMutableMap()
            newlySeen.forEach { views[it.toString()] = (views[it.toString()] ?: 0) + 1 }
            counters.copy(views = views)
        }
        scheduleFlush(channelId)
        return true
    }

    private suspend fun onSubscribed(channelId: Ulid, owner: String, event: ChannelEvent, at: Instant): Boolean {
        if (meta.get(pendingKey(channelId))?.value != owner) return false
        val selfId = self()
        val name = GroupLimits.normalizeName(event.title)
        if (!GroupLimits.validName(name)) return false
        val existing = channels.get(channelId)
        val handle = event.handle.takeIf { HANDLE.matches(it) }
            ?.takeIf { channels.findByHandle(it).let { other -> other == null || other.id == channelId } }
        val entity = ChannelEntity(
            id = channelId,
            chatId = channelId,
            handle = handle,
            name = name,
            description = event.description.takeIf { it.isNotEmpty() },
            subscriberCount = event.subscribers,
            selfRole = ChannelRole.SUBSCRIBER,
            createdAt = existing?.createdAt ?: at,
            updatedAt = at,
        )
        if (existing == null) {
            channels.create(ChatEntity(id = channelId, type = ChatType.CHANNEL, title = name, createdAt = at, updatedAt = at), entity)
        } else {
            channels.upsert(entity)
        }
        if (groups.get(channelId) == null) groups.upsert(backingGroup(channelId, name, owner, at))
        groups.applyMembershipChanges(
            channelId,
            listOf(
                GroupMemberEntity(channelId, owner, GroupRole.OWNER, MemberStatus.ACTIVE, owner, at),
                GroupMemberEntity(channelId, selfId, GroupRole.MEMBER, MemberStatus.ACTIVE, owner, at),
            ),
            at,
        )
        if (users.get(owner) == null) users.upsert(GroupRepository.placeholderUser(owner, null, at))
        event.discussionInvite.takeIf { GroupInvite.parse(it) != null }?.let {
            meta.put(DbMetaEntity(discussionKey(channelId), it, at))
        }
        return true
    }

    private suspend fun onStats(channelId: Ulid, sender: String, event: ChannelEvent, at: Instant): Boolean {
        val ownerRow = groups.member(channelId, sender)
        if (ownerRow?.role != GroupRole.OWNER || ownerRow.status != MemberStatus.ACTIVE) return false
        if (channels.get(channelId)?.selfRole == ChannelRole.OWNER) return false
        val current = decodeStats(meta.get(statsKey(channelId))?.value)
        val delta = event.statsList.mapNotNull { wire ->
            val id = runCatching { wire.postId.toUlidOrNull() }.getOrNull() ?: return@mapNotNull null
            val root = runCatching { wire.discussionRoot.toUlidOrNull() }.getOrNull()
            id.toString() to PostStat(wire.views, wire.reactionsList.associate { it.emoji to it.count }, root?.toString())
        }.toMap()
        if (delta.isEmpty()) return false
        storeStats(channelId, ChannelStats(trim(current.posts + delta)), at)
        if (event.subscribers > 0) channels.setSubscriberCount(channelId, event.subscribers, at)
        return true
    }

    // endregion
    // region Helpers

    private suspend fun requireOwner(channelId: Ulid): ChannelEntity {
        val channel = channels.get(channelId) ?: throw GroupException.NotFound()
        if (channel.selfRole != ChannelRole.OWNER) throw GroupException.PermissionDenied("post to channel")
        return channel
    }

    private suspend fun ownerOf(channelId: Ulid): String? =
        groups.activeMembers(channelId).firstOrNull { it.role == GroupRole.OWNER }?.userId

    private suspend fun subscribers(channelId: Ulid): List<String> {
        val selfId = self()
        return groups.activeMembers(channelId).map { it.userId }.filter { it != selfId }
    }

    private suspend fun recentPostIds(channelId: Ulid): List<Ulid> =
        messages.observeLatest(channelId, MAX_STAT_POSTS).first()
            .filter { it.message.isOutgoing && it.message.threadRootId == null }
            .map { it.message.id }

    private fun scheduleFlush(channelId: Ulid) {
        if (!flushScheduled.add(channelId)) return
        scope.launch {
            delay(statsDebounceMillis)
            runCatchingCancellable { flushStats(channelId) }.onFailure {
                flushScheduled.remove(channelId)
                SafeLogger.w(TAG, it) { "channel stats publication failed" }
            }
        }
    }

    private fun statsEvent(channelId: Ulid, changed: Map<String, PostStat>, at: Instant) = channelEvent {
        this.channelId = channelId.toByteString()
        type = ChannelEvent.Type.STATS
        changed.forEach { (id, stat) ->
            val postId = Ulid.parseOrNull(id) ?: return@forEach
            stats += channelPostStats {
                this.postId = postId.toByteString()
                views = stat.views
                stat.reactions.forEach { (emoji, count) ->
                    reactions += reactionCount {
                        this.emoji = emoji
                        this.count = count
                    }
                }
                stat.root?.let(Ulid::parseOrNull)?.let { discussionRoot = it.toByteString() }
            }
        }
        ts = at.toEpochMilli()
    }

    private suspend fun send(channelId: Ulid, recipients: List<String>, event: ChannelEvent, broadcast: Boolean, attached: Boolean) {
        val entry = outbox.newOperation(
            kind = OutboxKind.GROUP_EVENT,
            chatId = if (attached) channelId else null,
            targetMessageId = null,
            recipients = recipients.distinct(),
            content = content { channel = event }.toByteArray(),
            groupId = channelId,
            senderKeyDistribution = if (broadcast) channelId else null,
        )
        outbox.enqueue(entry)
    }

    private fun backingGroup(id: Ulid, name: String, owner: String, at: Instant) = GroupEntity(
        id = id,
        chatId = id,
        name = name,
        createdBy = owner,
        maxMembers = MAX_SUBSCRIBERS,
        permissions = 0,
        isAnnouncement = true,
        createdAt = at,
        updatedAt = at,
    )

    private suspend fun counters(channelId: Ulid): OwnerCounters =
        meta.get(countersKey(channelId))?.value
            ?.let { runCatching { json.decodeFromString(OwnerCounters.serializer(), it) }.getOrNull() }
            ?: OwnerCounters()

    private suspend fun updateCounters(channelId: Ulid, change: (OwnerCounters) -> OwnerCounters) {
        val next = change(counters(channelId))
        val trimmed = next.copy(views = newest(next.views), roots = newest(next.roots))
        meta.put(DbMetaEntity(countersKey(channelId), json.encodeToString(OwnerCounters.serializer(), trimmed), now()))
    }

    private fun decodeStats(raw: String?): ChannelStats =
        raw?.let { runCatching { json.decodeFromString(ChannelStats.serializer(), it) }.getOrNull() } ?: ChannelStats()

    private suspend fun storeStats(channelId: Ulid, stats: ChannelStats, at: Instant) {
        meta.put(DbMetaEntity(statsKey(channelId), json.encodeToString(ChannelStats.serializer(), stats), at))
    }

    private fun trim(posts: Map<String, PostStat>): Map<String, PostStat> = newest(posts)

    /** Keeps the entries of the newest [MAX_STAT_POSTS] posts (keys are post ULIDs, which sort by time). */
    private fun <V> newest(map: Map<String, V>): Map<String, V> =
        map.entries.sortedByDescending { it.key }.take(MAX_STAT_POSTS).associate { it.toPair() }

    private fun pendingKey(id: Ulid) = "channel.pending.$id"

    private fun discussionKey(id: Ulid) = "channel.discussion.$id"

    private fun statsKey(id: Ulid) = "channel.stats.$id"

    private fun countersKey(id: Ulid) = "channel.counters.$id"

    private fun seenKey(id: Ulid) = "channel.seen.$id"

    private fun markKey(id: Ulid, user: String) = "channel.mark.$id.$user"

    // endregion

    companion object {
        private const val TAG = "Channels"
        const val MAX_SUBSCRIBERS = 100_000
        const val MAX_STAT_POSTS = 200
        const val DEFAULT_STATS_DEBOUNCE_MS = 5_000L
        private val HANDLE = Regex("^[a-z0-9_]{3,32}$")
    }
}

/** Routes `Content.channel` to [ChannelRepository] and wakes the owner's counters when a post gets a reaction. */
class ChannelEventInterceptor(private val channels: ChannelRepository) : ContentInterceptor {
    override suspend fun intercept(item: Opened.Decrypted, receivedAt: Instant): Boolean? {
        if (item.content.hasChannel()) return channels.onEvent(item, receivedAt)
        if (item.content.hasReaction() && !item.envelope.groupId.isEmpty) {
            runCatching { item.envelope.groupId.toUlidOrNull() }.getOrNull()?.let { channels.onReaction(it) }
        }
        return null
    }
}
