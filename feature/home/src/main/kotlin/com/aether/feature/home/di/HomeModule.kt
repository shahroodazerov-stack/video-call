package com.aether.feature.home.di

import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.PresenceRepository
import com.aether.feature.home.data.ChatActivitySource
import com.aether.feature.home.data.ChatListActions
import com.aether.feature.home.data.HomeRepository
import com.aether.feature.home.data.ReadMarker
import com.aether.feature.home.data.RoomChatListActions
import com.aether.feature.home.data.RoomHomeRepository
import com.aether.feature.home.search.GlobalSearch
import com.aether.feature.home.search.RoomGlobalSearch
import com.aether.feature.home.vault.ManagedVaultGateway
import com.aether.feature.home.vault.RoomVaultChats
import com.aether.feature.home.vault.VaultChats
import com.aether.feature.home.vault.VaultGateway
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class HomeModule {
    @Binds
    abstract fun bindHomeRepository(impl: RoomHomeRepository): HomeRepository

    @Binds
    abstract fun bindChatListActions(impl: RoomChatListActions): ChatListActions

    @Binds
    abstract fun bindGlobalSearch(impl: RoomGlobalSearch): GlobalSearch

    @Binds
    abstract fun bindVaultGateway(impl: ManagedVaultGateway): VaultGateway

    @Binds
    abstract fun bindVaultChats(impl: RoomVaultChats): VaultChats
}

@Module
@InstallIn(SingletonComponent::class)
object HomeActivityModule {
    @Provides
    fun provideChatActivitySource(presence: PresenceRepository): ChatActivitySource = ChatActivitySource(presence::observeActivities)

    @Provides
    fun provideReadMarker(chats: ChatRepository): ReadMarker = ReadMarker(chats::markRead)
}
