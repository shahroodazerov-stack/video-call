package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.DraftDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.PinDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.DraftEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.relation.ChatListItem
import com.aether.core.database.relation.PinnedMessageWithMessage
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.wire.AckBatch
import com.aether.core.sync.crdt.LocalOperations
import com.aether.core.sync.groups.GroupPermissionEngine
import com.aether.core.sync.groups.GroupPosting
import com.aether.core.sync.groups.PostKind
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.selfsync.AccountStateSync
import com.aether.core.sync.selfsync.BlockList
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Conversation-level state (header, drafts, read markers, timers, pins). Reads are Room flows; writes are DB writes. */
interface ChatRepository {
    fun observeChat(chatId: Ulid): Flow<ChatSnapshot?>

    fun observeUser(userId: String): Flow<UserEntity?>

    /** Message requests: 1:1 chats started by non-contacts, newest first. */
    fun observeRequests(): Flow<List<ChatListItem>>

    fun observeRequestCount(): Flow<Int>

    /** Moves a request into the inbox; read receipts flow normally from then on. */
    suspend fun acceptRequest(chatId: Ulid)

    /** Deletes a message request with everything in it (no-op for an accepted chat). The sender isn't told. */
    suspend fun deleteRequest(chatId: Ulid)

    /** Users this account blocked, by name. */
    fun observeBlocked(): Flow<List<UserEntity>>

    /**
     * Blocks or unblocks [userId], on every device of this account. Blocking is silent: the peer is not told, their 1:1
     * traffic is dropped on arrival, their calls are rejected, their stories are hidden, they get no read receipts and
     * they cannot add this account to a group. Returns false when the user is unknown.
     */
    suspend fun setBlocked(userId: String, blocked: Boolean): Boolean

    /** Per-chat screen security: the window is FLAG_SECURE while this chat is on screen (no screenshots, blank in Recents). */
    suspend fun setScreenSecure(chatId: Ulid, secure: Boolean): Boolean

    /** Every non-vault chat (forward picker), pinned first. */
    fun observeChats(): Flow<List<ChatListItem>>

    fun observeDraft(chatId: Ulid): Flow<DraftEntity?>

    suspend fun saveDraft(chatId: Ulid, text: String, replyToMessageId: Ulid?)

    fun observePinned(chatId: Ulid): Flow<List<PinnedMessageWithMessage>>

    /**
     * Marks the chat read up to [lastMessageId], starts disappearing timers of everything read, and queues read
     * receipts for [incoming] (sender id → message ids) to every sender the read-receipt privacy rule allows.
     */
    suspend fun markRead(chatId: Ulid, lastMessageId: Ulid?, incoming: Map<String, List<Ulid>>)

    suspend fun setDisappearingTimer(chatId: Ulid, seconds: Long?)

    /** The 1:1 chat with [userId], if one exists. */
    suspend fun directChatWith(userId: String): Ulid?

    /** Groups that we and [userId] are both in. */
    fun observeGroupsInCommon(userId: String): Flow<List<GroupEntity>>

    /** The active members of a group chat who can be `@mentioned`; empty for other chats. */
    fun observeMentionCandidates(chatId: Ulid): Flow<List<MentionCandidate>>

    /** The 1:1 chat with [userId], created on first use. */
    suspend fun openDirectChat(userId: String): Ulid

    suspend fun selfUserId(): String
}

/** An owner or admin who is still in the group. */
internal fun GroupMemberEntity.isAdmin() = status == MemberStatus.ACTIVE && GroupPermissionEngine.isAdmin(role)

/** Who receives a chat's envelopes: the peer of a 1:1, active members of a group (minus self). */
@Singleton
class ChatAddressing @Inject constructor(
    private val chats: ChatDao,
    private val groups: GroupDao,
    private val credentials: DeviceCredentials,
) {
    private val selfLock = Mutex()

    @Volatile
    private var self: String? = null

    suspend fun selfUserId(): String = self ?: selfLock.withLock { self ?: credentials.userId().toString().also { self = it } }

    data class Route(val recipients: List<String>, val groupId: Ulid?)

    /** Whether this account may delete other people's messages in [chatId] for everyone. */
    suspend fun mayModerate(chatId: Ulid): Boolean =
        groups.getByChat(chatId)?.let { groups.member(it.id, selfUserId()) }?.isAdmin() == true

    suspend fun route(chatId: Ulid): Route {
        val chat = chats.get(chatId) ?: return Route(emptyList(), null)
        val me = selfUserId()
        return when (chat.type) {
            ChatType.DIRECT -> Route(listOfNotNull(chat.peerUserId), null)
            ChatType.NOTE_TO_SELF, ChatType.BROADCAST -> Route(emptyList(), null)
            else -> {
                val group = groups.getByChat(chatId) ?: return Route(emptyList(), chatId)
                Route(groups.activeMembers(group.id).map { it.userId }.filter { it != me }, group.id)
            }
        }
    }
}

@Singleton
class RoomChatRepository @Inject constructor(
    private val chats: ChatDao,
    private val users: UserDao,
    private val groups: GroupDao,
    private val drafts: DraftDao,
    private val pins: PinDao,
    private val messages: MessageDao,
    private val outbox: OutboxProcessor,
    private val addressing: ChatAddressing,
    private val expirations: ExpirationScheduler,
    private val privacy: ResolvedChatPrivacy,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val accountState: AccountStateSync,
    private val operations: LocalOperations,
    private val ulids: UlidGenerator,
    private val blocks: BlockList,
) : ChatRepository {
    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeChat(chatId: Ulid): Flow<ChatSnapshot?> = chats.observe(chatId).flatMapLatest { chat ->
        when {
            chat == null -> flowOf(null)
            chat.type == ChatType.DIRECT && chat.peerUserId != null -> users.observe(chat.peerUserId!!).map { peer ->
                ChatSnapshot(chat, peer, null, memberCount = 2)
            }
            chat.type in GROUP_TYPES -> groups.observeByChat(chatId)
                .flatMapLatest { group ->
                    if (group == null) {
                        flowOf(ChatSnapshot(chat, null, null, 0))
                    } else {
                        groups.observeWithMembers(group.id).map { withMembers ->
                            val active = withMembers?.members?.count { it.member.status == MemberStatus.ACTIVE } ?: 0
                            val self = selfUserId()
                            val me = withMembers?.members?.firstOrNull { it.member.userId == self }?.member
                            ChatSnapshot(chat, null, group, active, canModerate = me?.isAdmin() == true, readOnly = readOnly(group, me))
                        }
                    }
                }
            chat.type == ChatType.BROADCAST -> chats.observeBroadcastSize(chatId).map { ChatSnapshot(chat, null, null, it) }
            else -> flowOf(ChatSnapshot(chat, null, null, 1))
        }
    }

    private fun readOnly(group: GroupEntity, me: GroupMemberEntity?): ReadOnlyReason? {
        val role = me?.takeIf { it.status == MemberStatus.ACTIVE }?.role ?: GroupRole.UNKNOWN
        return when (GroupPosting.refusal(group, role, PostKind.MESSAGE)) {
            null -> null
            GroupPosting.NOT_A_MEMBER -> ReadOnlyReason.NOT_A_MEMBER
            else -> ReadOnlyReason.ADMINS_ONLY
        }
    }

    override fun observeUser(userId: String): Flow<UserEntity?> = users.observe(userId)

    override fun observeBlocked(): Flow<List<UserEntity>> = users.observeBlocked()

    override fun observeRequests(): Flow<List<ChatListItem>> = chats.observeRequests()

    override fun observeRequestCount(): Flow<Int> = chats.observeRequestCount()

    override suspend fun acceptRequest(chatId: Ulid) {
        withContext(dispatchers.io) { chats.acceptRequest(chatId, now()) }
    }

    override suspend fun deleteRequest(chatId: Ulid) {
        withContext(dispatchers.io) { if (chats.get(chatId)?.isRequest == true) chats.delete(chatId) }
    }

    override suspend fun setBlocked(userId: String, blocked: Boolean): Boolean =
        withContext(dispatchers.io) { blocks.setBlocked(userId, blocked) }

    override suspend fun setScreenSecure(chatId: Ulid, secure: Boolean): Boolean =
        withContext(dispatchers.io) { chats.setScreenSecure(chatId, secure, now()) > 0 }

    override fun observeChats(): Flow<List<ChatListItem>> =
        combine(
            chats.observeChatList(archived = false, includeLocked = false),
            chats.observeChatList(archived = true, includeLocked = false),
        ) {
                main,
                archived,
            ->
            main + archived
        }

    override fun observeDraft(chatId: Ulid): Flow<DraftEntity?> = drafts.observe(chatId)

    /** Drafts follow the user to their other devices (Phase 166). */
    override suspend fun saveDraft(chatId: Ulid, text: String, replyToMessageId: Ulid?) = withContext(dispatchers.io) {
        accountState.saveDraft(chatId, text, replyToMessageId, now())
    }

    override fun observePinned(chatId: Ulid): Flow<List<PinnedMessageWithMessage>> = pins.observePinned(chatId)

    override suspend fun markRead(chatId: Ulid, lastMessageId: Ulid?, incoming: Map<String, List<Ulid>>) {
        val at = now()
        // Everything unread is now read, not only what was on screen: jumping to the end skips messages.
        val unread = withContext(dispatchers.io) {
            val count = chats.get(chatId)?.unreadCount ?: 0
            if (count > 0) messages.lastReceived(chatId, count.coerceAtMost(MAX_READ_RECEIPTS)) else emptyList()
        }
        val started = withContext(dispatchers.io) {
            accountState.markRead(chatId, lastMessageId, at)
            messages.startDisappearingTimers(chatId, upTo = at, now = at)
        }
        if (started > 0) expirations.rearm()
        // An unanswered message request never tells the sender it was read.
        if (withContext(dispatchers.io) { chats.get(chatId)?.isRequest == true }) return
        val read = unread.groupBy({ it.senderUserId }, { it.id })
        (incoming.keys + read.keys).forEach { sender ->
            val ids = (incoming[sender].orEmpty() + read[sender].orEmpty()).distinct()
            val senderUlid = Ulid.parseOrNull(sender) ?: return@forEach
            val user = withContext(dispatchers.io) { users.get(sender) }
            // Blocking is silent: someone blocked learns nothing, not even that older messages were read.
            if (ids.isNotEmpty() && user?.isBlocked != true && privacy.allowsReadReceiptTo(sender, user?.isContact == true)) {
                outbox.enqueueReceipt(AckBatch.Kind.READ, chatId, senderUlid, ids)
            }
        }
    }

    override suspend fun setDisappearingTimer(chatId: Ulid, seconds: Long?) {
        require(DisappearingTimerPolicy.isValid(seconds)) { "unsupported timer" }
        val allowed = withContext(dispatchers.io) { DisappearingTimerPolicy.mayChange(chats, groups, chatId, selfUserId()) }
        check(allowed) { "not allowed to change this chat's timer" }
        val route = addressing.route(chatId)
        operations.setDisappearingTimer(chatId, seconds, route.recipients, route.groupId)
    }

    override fun observeMentionCandidates(chatId: Ulid): Flow<List<MentionCandidate>> =
        groups.observeByChat(chatId).flatMapLatest { group ->
            if (group == null) {
                flowOf(emptyList())
            } else {
                groups.observeWithMembers(group.id).map { withMembers ->
                    withMembers?.members.orEmpty()
                        .filter { it.member.status == MemberStatus.ACTIVE }
                        .mapNotNull { row -> row.user?.let { MentionCandidate(it.id, it.displayName, it.username) } }
                }
            }
        }

    override fun observeGroupsInCommon(userId: String): Flow<List<GroupEntity>> =
        flow { emit(selfUserId()) }.flatMapLatest { groups.observeInCommon(it, userId) }

    override suspend fun directChatWith(userId: String): Ulid? = withContext(dispatchers.io) { chats.findDirectChat(userId)?.id }

    override suspend fun openDirectChat(userId: String): Ulid = withContext(dispatchers.io) {
        chats.getOrCreateDirectChat(userId) {
            ChatEntity(id = ulids.next(), type = ChatType.DIRECT, peerUserId = userId, createdAt = now(), updatedAt = now())
        }.id
    }

    override suspend fun selfUserId(): String = addressing.selfUserId()

    /** Convenience for one-shot reads in workers. */
    suspend fun snapshot(chatId: Ulid): ChatSnapshot? = observeChat(chatId).first()

    private companion object {
        const val MAX_READ_RECEIPTS = 1_000
        val GROUP_TYPES = setOf(ChatType.GROUP, ChatType.COMMUNITY_ANNOUNCEMENTS, ChatType.CHANNEL)
    }
}
