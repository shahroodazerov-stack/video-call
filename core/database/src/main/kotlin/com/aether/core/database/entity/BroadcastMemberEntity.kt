package com.aether.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.aether.core.common.id.Ulid

/** Someone who gets what is written in a broadcast list ([com.aether.core.database.model.ChatType.BROADCAST]). */
@Entity(
    tableName = "broadcast_members",
    primaryKeys = ["chat_id", "user_id"],
    foreignKeys = [
        ForeignKey(entity = ChatEntity::class, parentColumns = ["id"], childColumns = ["chat_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = UserEntity::class, parentColumns = ["id"], childColumns = ["user_id"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index(value = ["user_id"])],
)
data class BroadcastMemberEntity(
    @ColumnInfo(name = "chat_id") val chatId: Ulid,
    @ColumnInfo(name = "user_id") val userId: String,
)
