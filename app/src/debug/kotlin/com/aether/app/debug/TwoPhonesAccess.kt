package com.aether.app.debug

import com.aether.app.platform.AppLock
import com.aether.core.common.id.UlidGenerator
import com.aether.core.database.dao.CallLogDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.prefs.SecurityPreferencesRepository
import com.aether.core.database.search.MessageSearchEngine
import com.aether.core.media.transfer.download.ResumableMediaDownloader
import com.aether.core.media.transfer.upload.MediaUploadScheduler
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.relay.RelayClient
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.DeviceLinkManager
import com.aether.core.sync.account.HttpAccountApi
import com.aether.core.sync.chat.BroadcastLists
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.discovery.ContactDirectory
import com.aether.core.sync.groups.ChannelRepository
import com.aether.core.sync.groups.GroupRepository
import com.aether.core.sync.history.HistoryTransferService
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.stories.StoryRepository
import com.aether.core.webrtc.group.GroupCallManager
import com.aether.core.webrtc.session.CallManager
import com.aether.feature.home.data.ChatListActions
import com.aether.feature.settings.backup.BackupCoordinator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * The app's own objects for the two-phone test (`TwoPhonesTest`), which runs in this process. Only debug builds have it:
 * an entry point has to be compiled with the app's Hilt graph.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface TwoPhonesAccess {
    fun relay(): RelayClient
    fun accounts(): AccountManager

    fun accountApi(): HttpAccountApi

    fun directory(): ContactDirectory

    fun chatDao(): ChatDao

    fun groupDao(): GroupDao

    fun messageDao(): MessageDao

    fun callLogDao(): CallLogDao

    fun chats(): ChatRepository

    fun messages(): MessageRepository

    fun calls(): CallManager

    fun http(): AuthenticatedHttp

    fun groupCalls(): GroupCallManager

    fun backups(): BackupCoordinator

    fun ids(): UlidGenerator

    fun groups(): GroupRepository

    fun broadcasts(): BroadcastLists

    fun uploads(): MediaUploadScheduler

    fun downloads(): ResumableMediaDownloader

    fun linking(): DeviceLinkManager

    fun history(): HistoryTransferService

    fun outbox(): OutboxProcessor

    fun stories(): StoryRepository

    fun channels(): ChannelRepository

    fun search(): MessageSearchEngine

    fun chatList(): ChatListActions

    fun securityPreferences(): SecurityPreferencesRepository

    fun appLock(): AppLock
}
