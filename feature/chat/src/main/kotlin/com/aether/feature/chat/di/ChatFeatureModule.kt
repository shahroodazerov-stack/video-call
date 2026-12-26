package com.aether.feature.chat.di

import com.aether.core.media.transfer.upload.MediaUploadScheduler
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.preview.LinkPreviewClient
import com.aether.core.network.preview.LinkPreviewResult
import com.aether.core.sync.chat.OutgoingLinkPreview
import com.aether.feature.chat.data.DataStoreQuickReactionStore
import com.aether.feature.chat.data.LinkPreviewLoader
import com.aether.feature.chat.data.MediaUploads
import com.aether.feature.chat.data.NetworkStatus
import com.aether.feature.chat.data.QuickReactionStore
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class ChatFeatureModule {
    @Binds
    abstract fun bindQuickReactionStore(impl: DataStoreQuickReactionStore): QuickReactionStore

    companion object {
        @Provides
        fun provideNetworkStatus(estimator: NetworkQualityEstimator): NetworkStatus = NetworkStatus { estimator.profile }

        @Provides
        fun provideLinkPreviewLoader(client: LinkPreviewClient): LinkPreviewLoader = LinkPreviewLoader { url ->
            (client.preview(url) as? LinkPreviewResult.Loaded)?.preview?.let {
                // The URL as typed, not the server's redirect target: it has to be found in the message text.
                OutgoingLinkPreview(url, it.title ?: it.siteName, it.description, it.thumbHash)
            }
        }

        @Provides
        fun provideMediaUploads(scheduler: MediaUploadScheduler): MediaUploads =
            MediaUploads { ids -> ids.forEach { scheduler.enqueue(it) } }
    }
}
