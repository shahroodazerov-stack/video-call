package com.aether.core.database.di

import android.content.Context
import com.aether.core.database.AetherDatabase
import com.aether.core.database.AetherDatabaseBuilder
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.RoomTransactionRunner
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
import com.aether.core.database.security.DatabaseKeyProvider
import com.aether.core.database.security.SqlCipherOpenHelperFactory
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Provides the SQLCipher-encrypted [AetherDatabase] and its DAOs.
 *
 * Requires a [DatabaseKeyProvider] binding from the application graph (the Keystore-backed implementation in
 * `:core:crypto`, bound in `:app`). Building the database is cheap: no key is loaded and no file is opened
 * until the first query runs on Room's background executor.
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context, keyProvider: DatabaseKeyProvider): AetherDatabase =
        AetherDatabaseBuilder.build(context, SqlCipherOpenHelperFactory(keyProvider))

    @Provides
    fun provideDbMetaDao(db: AetherDatabase): DbMetaDao = db.dbMetaDao()

    @Provides
    fun provideMessageSearchDao(db: AetherDatabase): MessageSearchDao = db.messageSearchDao()

    @Provides
    fun provideMessageDao(db: AetherDatabase): MessageDao = db.messageDao()

    @Provides
    fun provideUserDao(db: AetherDatabase): UserDao = db.userDao()

    @Provides
    fun provideDeviceDao(db: AetherDatabase): DeviceDao = db.deviceDao()

    @Provides
    fun provideChatDao(db: AetherDatabase): ChatDao = db.chatDao()

    @Provides
    fun provideReactionDao(db: AetherDatabase): ReactionDao = db.reactionDao()

    @Provides
    fun provideAttachmentDao(db: AetherDatabase): AttachmentDao = db.attachmentDao()

    @Provides
    fun provideOutboxDao(db: AetherDatabase): OutboxDao = db.outboxDao()

    @Provides
    fun provideHandledEnvelopeDao(db: AetherDatabase): HandledEnvelopeDao = db.handledEnvelopeDao()

    @Provides
    fun provideReadReceiptDao(db: AetherDatabase): ReadReceiptDao = db.readReceiptDao()

    @Provides
    fun provideGroupDao(db: AetherDatabase): GroupDao = db.groupDao()

    @Provides
    fun provideCommunityDao(db: AetherDatabase): CommunityDao = db.communityDao()

    @Provides
    fun provideChannelDao(db: AetherDatabase): ChannelDao = db.channelDao()

    @Provides
    fun provideCallLogDao(db: AetherDatabase): CallLogDao = db.callLogDao()

    @Provides
    fun provideStoryDao(db: AetherDatabase): StoryDao = db.storyDao()

    @Provides
    fun providePollDao(db: AetherDatabase): PollDao = db.pollDao()

    @Provides
    fun provideChecklistDao(db: AetherDatabase): ChecklistDao = db.checklistDao()

    @Provides
    fun provideSyncStateDao(db: AetherDatabase): SyncStateDao = db.syncStateDao()

    @Provides
    fun providePinDao(db: AetherDatabase): PinDao = db.pinDao()

    @Provides
    fun provideStarDao(db: AetherDatabase): StarDao = db.starDao()

    @Provides
    fun provideDraftDao(db: AetherDatabase): DraftDao = db.draftDao()

    @Provides
    fun provideFolderDao(db: AetherDatabase): FolderDao = db.folderDao()

    @Provides
    fun provideBandwidthDao(db: AetherDatabase): BandwidthDao = db.bandwidthDao()
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class DatabaseBindingsModule {
    @Binds
    abstract fun bindTransactionRunner(impl: RoomTransactionRunner): DatabaseTransactionRunner
}
