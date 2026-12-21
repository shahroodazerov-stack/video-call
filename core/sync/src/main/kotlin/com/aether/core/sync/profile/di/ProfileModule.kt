package com.aether.core.sync.profile.di

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.di.CryptoStorage
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.UserDao
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.sync.groups.ContentInterceptor
import com.aether.core.sync.groups.SelfUserId
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.profile.ProfileInterceptor
import com.aether.core.sync.profile.ProfileSharing
import com.aether.core.sync.stories.StoryMediaTransfer
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object ProfileModule {
    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideProfileSharing(
        @ApplicationContext context: Context,
        transaction: DatabaseTransactionRunner,
        users: UserDao,
        outbox: OutboxProcessor,
        @CryptoStorage blobs: SecureBlobStore,
        transfer: StoryMediaTransfer,
        self: SelfUserId,
        clock: Clock,
        dispatchers: AetherDispatchers,
        privacy: PrivacyPreferencesRepository,
    ): ProfileSharing = ProfileSharing(
        transaction,
        users,
        outbox,
        blobs,
        transfer,
        File(context.filesDir, "avatars"),
        self,
        clock,
        dispatchers,
        privacy.preferences,
    )

    @Provides
    @IntoSet
    fun provideProfileInterceptor(sharing: ProfileSharing): ContentInterceptor = ProfileInterceptor(sharing)
}
