package com.aether.core.sync.history

import com.aether.core.common.id.Ulid
import com.aether.core.database.AetherDatabase
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.ChatType
import com.aether.core.sync.groups.GroupAvatarStore
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.flow.first

/** Reads and writes the transferable slice of the encrypted database (Phase 165). */
internal class HistoryStore(
    private val database: AetherDatabase,
    private val avatars: GroupAvatarStore,
    private val transaction: DatabaseTransactionRunner,
) {
    private val chats get() = database.chatDao()
    private val messages get() = database.messageDao()
    private val users get() = database.userDao()
    private val groups get() = database.groupDao()
    private val communities get() = database.communityDao()
    private val channels get() = database.channelDao()

    /**
     * Batch 0 holds the chats, their groups, communities and channels, and every user they reference; the following
     * batches hold messages, oldest first. Broadcast lists stay: they exist on the device that made them only.
     */
    suspend fun export(now: Instant, window: Duration = WINDOW, batchSize: Int = BATCH): List<HistoryBatch> {
        val chatRows = chats.transferable().filter { it.type != ChatType.BROADCAST }
        val chatIds = chatRows.map { it.id }.toSet()
        val since = now.minus(window)
        val messageBatches = mutableListOf<List<MessageEntity>>()
        var after = 0L
        while (true) {
            val page = messages.transferable(since, after, batchSize)
            if (page.isEmpty()) break
            messageBatches += page.filter { it.chatId in chatIds }
            after = page.last().localId
        }
        val groupRows = chatRows.filter { it.type != ChatType.DIRECT }.mapNotNull { groups.getByChat(it.id) }.map { group ->
            val icon = avatars.read(group.id, group.avatarRemoteId)?.let(Base64.getEncoder()::encodeToString)
            HistoryGroup.of(group, groups.activeMembers(group.id), icon)
        }
        val communityIds = groupRows.mapNotNull { it.communityId }.distinct()
        val referenced = chatRows.mapNotNull { it.peerUserId } + messageBatches.flatten().mapNotNull { it.senderUserId } +
            groupRows.flatMap { group -> group.members.map { it.userId } } +
            users.observeBlocked().first().map { it.id }
        val head = HistoryBatch(
            users = referenced.distinct().chunked(QUERY_IDS).flatMap { users.getAll(it) }.filterNot { it.isSelf }.map(HistoryUser::of),
            chats = chatRows.map(HistoryChat::of),
            communities = communityIds.mapNotNull { communities.get(Ulid.parse(it)) }.map(HistoryCommunity::of),
            groups = groupRows,
            channels = chatRows.filter { it.type == ChatType.CHANNEL }.mapNotNull { channels.get(it.id) }.map(HistoryChannel::of),
        )
        return listOf(head) + messageBatches.map { page -> HistoryBatch(messages = withContent(page)) }
    }

    private suspend fun withContent(page: List<MessageEntity>): List<HistoryMessage> {
        val rows = page.map { it.id }.chunked(QUERY_IDS).flatMap { messages.getWithRelations(it) }.associateBy { it.message.id }
        return page.map { HistoryMessage.of(it, rows[it.id]?.let(HistoryContent::of) ?: HistoryContent()) }
    }

    /**
     * Merges one batch: rows this device already has win; returns the number of new messages. A 1:1 chat has its own id
     * on every device and may exist here already, when a message came first: [chatIds] carries what the sender's ids
     * are called here from the first batch to the rest.
     */
    suspend fun import(batch: HistoryBatch, now: Instant, chatIds: MutableMap<Ulid, Ulid>): Int = transaction {
        batch.users.forEach {
            if (users.get(it.id) == null) users.upsert(it.toEntity(now)) else if (it.isBlocked) users.setBlocked(it.id, true, now)
        }
        importChats(batch, chatIds)
        importGroups(batch)
        val entities = batch.messages.map(HistoryMessage::toEntity).map { it.copy(chatId = chatIds[it.chatId] ?: it.chatId) }
        val added = messages.insertAll(entities).map { it != -1L }
        batch.messages.forEachIndexed { i, message -> if (added[i]) importContent(message.content, entities[i].id) }
        val inserted = added.count { it }
        entities.groupBy { it.chatId }.forEach { (chat, rows) ->
            val latest = rows.maxBy { it.timestamp }
            messages.updateChatSummary(chat, latest.id, latest.timestamp)
        }
        inserted
    }

    private suspend fun importContent(content: HistoryContent, id: Ulid) {
        if (content.attachments.isNotEmpty()) messages.upsertAttachments(content.attachments.map { it.toEntity(id) })
        if (content.mentions.isNotEmpty()) messages.insertMentions(content.mentions.map { it.toEntity(id) })
        content.linkPreview?.let { messages.upsertLinkPreview(it.toEntity(id)) }
        content.location?.let { messages.upsertLocation(it.toEntity(id)) }
        if (content.contacts.isNotEmpty()) messages.upsertContactCards(content.contacts.map { it.toEntity(id) })
        content.reactions.forEach { database.reactionDao().upsert(it.toEntity(id)) }
        content.poll?.let { database.pollDao().restore(it.toEntity(id), it.optionEntities(), it.voteEntities()) }
        if (content.checklist.isNotEmpty()) database.checklistDao().merge(content.checklist.map { it.toEntity(id) })
        content.star?.let { database.starDao().star(it.toEntity(id)) }
    }

    private suspend fun importChats(batch: HistoryBatch, chatIds: MutableMap<Ulid, Ulid>) {
        batch.chats.map(HistoryChat::toEntity).forEach { chat ->
            val peer = chat.peerUserId
            val existing = when {
                peer != null -> chats.findDirectChat(peer)
                chat.type == ChatType.NOTE_TO_SELF -> chats.transferable().firstOrNull { it.type == ChatType.NOTE_TO_SELF }
                else -> chats.get(chat.id)
            }
            if (existing == null) chats.upsert(chat) else chatIds[chat.id] = existing.id
        }
    }

    private suspend fun importGroups(batch: HistoryBatch) {
        batch.communities.map(HistoryCommunity::toEntity).forEach { community ->
            if (communities.get(community.id) != null) return@forEach
            communities.upsert(community.copy(announcementChatId = community.announcementChatId?.takeIf { chats.get(it) != null }))
        }
        batch.groups.forEach { group ->
            val id = Ulid.parse(group.id)
            if (groups.get(id) != null) return@forEach
            groups.upsert(group.toEntity(group.avatar?.let { avatars.write(id, Base64.getDecoder().decode(it)) }))
            groups.upsertMembers(group.members.map { it.toEntity(id) })
        }
        batch.channels.map(HistoryChannel::toEntity).forEach { channel ->
            if (channels.get(channel.id) != null) return@forEach
            channels.upsert(channel.copy(discussionGroupId = channel.discussionGroupId?.takeIf { groups.get(it) != null }))
        }
    }

    companion object {
        val WINDOW: Duration = Duration.ofDays(90)
        const val BATCH = 500

        /** SQLite allows 999 bound values on older Android versions. */
        private const val QUERY_IDS = 500
    }
}
