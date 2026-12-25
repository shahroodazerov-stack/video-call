package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.model.ChatType
import com.aether.core.sync.crdt.HybridLogicalClock
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/**
 * Broadcast lists: chats that exist only on this device. What is written in one reaches every member as an ordinary
 * 1:1 message (see [MessageDispatcher]); members do not learn of the list or of each other, and answer in the 1:1 chat.
 */
@Singleton
class BroadcastLists @Inject constructor(
    private val chats: ChatDao,
    private val transaction: DatabaseTransactionRunner,
    private val hlc: HybridLogicalClock,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) {
    data class BroadcastList(val name: String, val members: List<String>)

    /** The list behind [chatId], or null when that chat is something else. */
    suspend fun get(chatId: Ulid): BroadcastList? = withContext(dispatchers.io) {
        chats.get(chatId)?.takeIf { it.type == ChatType.BROADCAST }
            ?.let { BroadcastList(it.title.orEmpty(), chats.broadcastMembers(chatId)) }
    }

    /** Creates a list, or changes the one behind [chatId]; returns its chat. */
    suspend fun save(chatId: Ulid?, name: String, members: Collection<String>): Ulid = withContext(dispatchers.io) {
        val title = name.trim()
        val wanted = members.distinct()
        require(title.isNotEmpty() && title.length <= MAX_NAME_LENGTH) { "invalid list name" }
        require(wanted.size in 1..MAX_MEMBERS) { "invalid number of members" }
        val at = Instant.ofEpochMilli(clock.nowMillis())
        transaction {
            val id = if (chatId == null) {
                hlc.nextOperationId().also {
                    chats.insert(ChatEntity(id = it, type = ChatType.BROADCAST, title = title, createdAt = at, updatedAt = at))
                }
            } else {
                require(chats.get(chatId)?.type == ChatType.BROADCAST) { "not a broadcast list" }
                chats.setTitle(chatId, title, at)
                chatId
            }
            chats.setBroadcastMembers(id, wanted)
            id
        }
    }

    companion object {
        const val MAX_MEMBERS = 256
        const val MAX_NAME_LENGTH = 100
    }
}
