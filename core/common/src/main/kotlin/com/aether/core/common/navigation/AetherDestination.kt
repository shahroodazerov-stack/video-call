package com.aether.core.common.navigation

import kotlinx.serialization.Serializable

/**
 * Type-safe navigation contract shared by every feature module.
 *
 * Features never depend on each other; a feature that needs to open another feature's screen asks the
 * [AetherNavigator] for the destination below, and `:app` (which owns the NavHost) routes it. Each
 * destination is `@Serializable` so it can be used directly as a Navigation-Compose type-safe route.
 * IDs are canonical ULID strings.
 */
sealed interface AetherDestination {
    // --- :feature:auth ---
    @Serializable data object Onboarding : AetherDestination
    @Serializable data object PhoneAuth : AetherDestination

    /** Scans the connection code of a self-hosted gateway; [signedIn] only takes a new address of the same one. */
    @Serializable data class ServerConnect(val signedIn: Boolean = false) : AetherDestination
    @Serializable data object ProfileSetup : AetherDestination

    /** The same profile editor after onboarding (Settings → your profile): saves and returns. */
    @Serializable data object EditProfile : AetherDestination
    @Serializable data object AddContact : AetherDestination
    @Serializable data class LinkDeviceScanner(val fromSettings: Boolean = false) : AetherDestination

    // --- :feature:home ---
    @Serializable data object Home : AetherDestination
    @Serializable data class Search(val chatId: String? = null) : AetherDestination
    @Serializable data object Archived : AetherDestination

    /** Chats a non-contact started, waiting to be accepted, blocked or deleted. */
    @Serializable data object MessageRequests : AetherDestination
    @Serializable data object NewChat : AetherDestination

    // --- :feature:chat ---
    /** [startVoiceNote] opens the composer already recording (Quick Voice Note widget, Phase 178). */
    @Serializable data class Chat(
        val chatId: String,
        val focusMessageId: String? = null,
        val startVoiceNote: Boolean = false,
    ) : AetherDestination
    @Serializable data class Thread(val chatId: String, val rootMessageId: String) : AetherDestination
    @Serializable data class ContactInfo(val userId: String) : AetherDestination
    @Serializable data class SafetyNumber(val userId: String) : AetherDestination
    @Serializable data class SharedMedia(val chatId: String) : AetherDestination
    @Serializable data object StarredMessages : AetherDestination
    @Serializable data class ScheduledMessages(val chatId: String) : AetherDestination
    @Serializable data class Forward(val messageIds: List<String>) : AetherDestination
    /** [index] is the album item to open first. */
    @Serializable data class MediaViewer(val chatId: String, val messageId: String, val index: Int = 0) : AetherDestination
    @Serializable data class Camera(val chatId: String? = null, val videoCircle: Boolean = false) : AetherDestination

    // --- :feature:groups ---
    @Serializable data object CreateGroup : AetherDestination

    /** Creates a broadcast list, or edits the one behind [chatId]. */
    @Serializable data class BroadcastList(val chatId: String? = null) : AetherDestination
    @Serializable data class GroupInfo(val groupId: String) : AetherDestination
    @Serializable data class GroupPermissions(val groupId: String) : AetherDestination
    @Serializable data class GroupInvite(val groupId: String) : AetherDestination
    @Serializable data class JoinGroup(val inviteCode: String) : AetherDestination
    @Serializable data object Communities : AetherDestination
    @Serializable data class Community(val communityId: String) : AetherDestination
    @Serializable data object CreateCommunity : AetherDestination
    @Serializable data class Channel(val channelId: String) : AetherDestination
    @Serializable data object CreateChannel : AetherDestination
    @Serializable data class ShareLocation(val chatId: String) : AetherDestination
    @Serializable data class ShareContact(val chatId: String) : AetherDestination
    @Serializable data class CreateEvent(val chatId: String) : AetherDestination
    @Serializable data class CalendarEvent(val chatId: String, val messageId: String) : AetherDestination
    @Serializable data class ChatMute(val chatId: String) : AetherDestination
    @Serializable data class ChatExport(val chatId: String) : AetherDestination

    // --- :feature:calls ---
    @Serializable data object CallHistory : AetherDestination

    /** [answer]: the user pressed Answer in the notification, so the screen picks up. */
    @Serializable data class ActiveCall(val callId: String, val answer: Boolean = false) : AetherDestination
    @Serializable data class StartCall(val chatId: String, val video: Boolean) : AetherDestination

    /** Makes a link that others join a call with. */
    @Serializable data object NewCallLink : AetherDestination

    /** Someone opened a [CallLink]: shows whose it is and asks before joining. */
    @Serializable data class JoinCallLink(val token: String, val key: String) : AetherDestination
    @Serializable data class PushToTalk(val chatId: String) : AetherDestination

    // --- :feature:stories ---
    @Serializable data object Stories : AetherDestination
    @Serializable data class StoryViewer(val authorId: String, val storyId: String? = null) : AetherDestination
    @Serializable data object StoryCreator : AetherDestination

    // --- :app platform surfaces (share sheet, widgets, launcher shortcuts) ---
    /**
     * Picks the conversation that receives pending shared content (Direct Share fallback, camera shortcut) or, with
     * [voiceNote], the chat a Quick Voice Note is recorded in. [chatId] preselects the Direct Share target.
     */
    @Serializable data class ChatPicker(val voiceNote: Boolean = false, val chatId: String? = null) : AetherDestination

    // --- :feature:settings ---
    @Serializable data object Settings : AetherDestination
    @Serializable data object PrivacyDashboard : AetherDestination
    @Serializable data object SecurityCenter : AetherDestination

    /** Moves the account to another phone number (registered by `:feature:auth`). */
    @Serializable data object ChangeNumber : AetherDestination
    @Serializable data object ThemeStudio : AetherDestination
    @Serializable data class ChatAppearance(val chatId: String) : AetherDestination
    @Serializable data object Notifications : AetherDestination
    @Serializable data object StorageAndData : AetherDestination
    @Serializable data object Backup : AetherDestination

    /** Between registration and [ProfileSetup]: brings the chats back if the account has a backup, else goes on. */
    @Serializable data object RestoreBackup : AetherDestination
    @Serializable data object LinkedDevices : AetherDestination
    @Serializable data object Language : AetherDestination
    @Serializable data object Accessibility : AetherDestination
    @Serializable data object Diagnostics : AetherDestination
    @Serializable data object NetworkLab : AetherDestination
    @Serializable data object StealthBridges : AetherDestination

    /**
     * Reports (and blocks) [userId]. With [messageId] that message goes with the report, with only [chatId] their last
     * few messages there; the user sees them and can leave them out.
     */
    @Serializable data class Report(val userId: String, val chatId: String? = null, val messageId: String? = null) : AetherDestination
}

/** Implemented by `:app`; injected into feature screens/view models via CompositionLocal or Hilt. */
interface AetherNavigator {
    fun navigate(destination: AetherDestination, popUpToHome: Boolean = false)
    fun back()
}
