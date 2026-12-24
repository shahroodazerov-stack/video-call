package com.aether.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.aether.core.database.converter.CoreConverters
import com.aether.core.database.converter.EnumConverters
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.dao.BandwidthDao
import com.aether.core.database.dao.CallLogDao
import com.aether.core.database.dao.ChannelDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.ChecklistDao
import com.aether.core.database.dao.CommunityDao
import com.aether.core.database.dao.DbMetaDao
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.DraftDao
import com.aether.core.database.dao.FolderDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.HandledEnvelopeDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.MessageSearchDao
import com.aether.core.database.dao.OutboxDao
import com.aether.core.database.dao.PinDao
import com.aether.core.database.dao.PollDao
import com.aether.core.database.dao.ReactionDao
import com.aether.core.database.dao.ReadReceiptDao
import com.aether.core.database.dao.StarDao
import com.aether.core.database.dao.StoryDao
import com.aether.core.database.dao.SyncStateDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.AttachmentChunkEntity
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.BandwidthUsageEntity
import com.aether.core.database.entity.BroadcastMemberEntity
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.entity.ChannelEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.ChatFolderEntity
import com.aether.core.database.entity.ChatFolderMemberEntity
import com.aether.core.database.entity.ChecklistItemEntity
import com.aether.core.database.entity.CommunityEntity
import com.aether.core.database.entity.ContactCardEntity
import com.aether.core.database.entity.DbMetaEntity
import com.aether.core.database.entity.DeviceEntity
import com.aether.core.database.entity.DraftEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.HandledEnvelopeEntity
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.entity.MentionEntity
import com.aether.core.database.entity.MessageEditEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.MessageFtsEntity
import com.aether.core.database.entity.MessageLocationEntity
import com.aether.core.database.entity.MessageReminderEntity
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.entity.PinTombstoneEntity
import com.aether.core.database.entity.PinnedMessageEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.entity.PollOptionEntity
import com.aether.core.database.entity.PollVoteEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.database.entity.ReactionTombstoneEntity
import com.aether.core.database.entity.ReadReceiptEntity
import com.aether.core.database.entity.StarredMessageEntity
import com.aether.core.database.entity.StoryAudienceMemberEntity
import com.aether.core.database.entity.StoryEntity
import com.aether.core.database.entity.StoryViewEntity
import com.aether.core.database.entity.SyncStateEntity
import com.aether.core.database.entity.UserEntity

/**
 * The single encrypted local source of truth (law 2). Schema JSON is exported to `core/database/schemas`
 * and every version bump must ship a [androidx.room.migration.Migration] covered by `MigrationTestHelper`.
 */
@Database(
    entities = [
        DbMetaEntity::class,
        UserEntity::class,
        DeviceEntity::class,
        ChatEntity::class,
        MessageEntity::class,
        ReactionEntity::class,
        AttachmentEntity::class,
        OutboxEntity::class,
        ReadReceiptEntity::class,
        GroupEntity::class,
        GroupMemberEntity::class,
        CommunityEntity::class,
        ChannelEntity::class,
        CallLogEntity::class,
        StoryEntity::class,
        StoryViewEntity::class,
        StoryAudienceMemberEntity::class,
        PollEntity::class,
        PollOptionEntity::class,
        PollVoteEntity::class,
        ChecklistItemEntity::class,
        SyncStateEntity::class,
        MessageEditEntity::class,
        PinnedMessageEntity::class,
        StarredMessageEntity::class,
        MessageReminderEntity::class,
        MentionEntity::class,
        LinkPreviewEntity::class,
        MessageLocationEntity::class,
        ContactCardEntity::class,
        DraftEntity::class,
        ChatFolderEntity::class,
        ChatFolderMemberEntity::class,
        AttachmentChunkEntity::class,
        BandwidthUsageEntity::class,
        MessageFtsEntity::class,
        ReactionTombstoneEntity::class,
        PinTombstoneEntity::class,
        HandledEnvelopeEntity::class,
        BroadcastMemberEntity::class,
    ],
    version = AetherDatabase.VERSION,
    exportSchema = true,
)
@TypeConverters(CoreConverters::class, EnumConverters::class)
abstract class AetherDatabase : RoomDatabase() {
    abstract fun dbMetaDao(): DbMetaDao

    abstract fun messageSearchDao(): MessageSearchDao

    abstract fun messageDao(): MessageDao

    abstract fun handledEnvelopeDao(): HandledEnvelopeDao

    abstract fun userDao(): UserDao

    abstract fun deviceDao(): DeviceDao

    abstract fun chatDao(): ChatDao

    abstract fun reactionDao(): ReactionDao

    abstract fun attachmentDao(): AttachmentDao

    abstract fun outboxDao(): OutboxDao

    abstract fun readReceiptDao(): ReadReceiptDao

    abstract fun groupDao(): GroupDao

    abstract fun communityDao(): CommunityDao

    abstract fun channelDao(): ChannelDao

    abstract fun callLogDao(): CallLogDao

    abstract fun storyDao(): StoryDao

    abstract fun pollDao(): PollDao

    abstract fun checklistDao(): ChecklistDao

    abstract fun syncStateDao(): SyncStateDao

    abstract fun pinDao(): PinDao

    abstract fun starDao(): StarDao

    abstract fun draftDao(): DraftDao

    abstract fun folderDao(): FolderDao

    abstract fun bandwidthDao(): BandwidthDao

    companion object {
        const val VERSION = 10
    }
}
