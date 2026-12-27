package com.aether.core.sync.selfsync

import com.aether.core.common.id.Ulid
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.DbMetaDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.DbMetaEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.OutboxKind
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.SelfSync
import com.aether.core.proto.wire.content
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.outbox.OutboxProcessor
import java.time.Instant

/** Blocking and unblocking a person. It belongs to the account, so it follows the user to their linked devices. */
fun interface BlockList {
    /** Returns false when the user is unknown. */
    suspend fun setBlocked(userId: String, blocked: Boolean): Boolean
}

/**
 * The single writer of the block flag: it lands in Room and, in the same transaction, is queued for the user's other
 * devices. The HLC of the latest change per person is kept so that an older change arriving late never wins.
 */
class SyncedBlockList(
    private val transaction: DatabaseTransactionRunner,
    private val hlc: HybridLogicalClock,
    private val outbox: OutboxProcessor,
    private val users: UserDao,
    private val meta: DbMetaDao,
) : BlockList {
    override suspend fun setBlocked(userId: String, blocked: Boolean): Boolean {
        val id = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(id)
        return transaction {
            if (users.setBlocked(userId, blocked, at(stamp)) == 0) return@transaction false
            remember(userId, stamp)
            val wireId = Ulid.parseOrNull(userId) ?: return@transaction true
            val body = content {
                selfSync = SelfSync.newBuilder()
                    .setHlc(stamp)
                    .setBlock(SelfSync.Block.newBuilder().setUserId(wireId.toByteString()).setBlocked(blocked))
                    .build()
            }
            outbox.enqueue(
                outbox.newOperation(
                    kind = OutboxKind.SELF_SYNC,
                    chatId = null,
                    targetMessageId = null,
                    recipients = emptyList(),
                    content = body.toByteArray(),
                    operationId = id,
                ),
            )
            true
        }
    }

    /** Applies a change made on another device of this account; false if a newer one is already in place. */
    suspend fun applyRemote(userId: String, blocked: Boolean, stamp: Long): Boolean {
        val latest = meta.get(key(userId))?.value?.toLongOrNull()
        if (latest != null && latest >= stamp) return false
        val at = at(stamp)
        if (users.get(userId) == null) {
            users.upsert(UserEntity(id = userId, displayName = userId, createdAt = at, updatedAt = at))
        }
        users.setBlocked(userId, blocked, at)
        remember(userId, stamp)
        return true
    }

    private suspend fun remember(userId: String, stamp: Long) = meta.put(DbMetaEntity(key(userId), stamp.toString(), at(stamp)))

    private fun key(userId: String) = "block_hlc:$userId"

    private fun at(stamp: Long): Instant = Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp))
}
