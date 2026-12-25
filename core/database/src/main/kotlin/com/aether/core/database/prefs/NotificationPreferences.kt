package com.aether.core.database.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/** What a notification reveals on the lock screen (Phase 172). Read by the notification poster. */
@Serializable
enum class LockScreenPrivacy {
    /** Sender name and message text. */
    ShowNameAndMessage,

    /** Sender name with a generic "New message" body. */
    ShowNameOnly,

    /** "New message" only; no sender, no content (public version of the notification). */
    HideAllContent,
}

/**
 * A vibration waveform in `Vibrator`/`NotificationChannel` format: alternating off/on durations in milliseconds,
 * starting with an initial delay.
 */
@Serializable
data class VibrationPattern(val timings: List<Long>) {
    fun sanitized(): VibrationPattern {
        val clamped = timings.take(MAX_SEGMENTS).map { it.coerceIn(0L, MAX_SEGMENT_MILLIS) }
        var total = 0L
        val bounded = clamped.takeWhile { total += it; total <= MAX_TOTAL_MILLIS }
        return VibrationPattern(bounded.ifEmpty { DEFAULT.timings })
    }

    val totalMillis: Long get() = timings.sum()

    companion object {
        const val MAX_SEGMENTS = 16
        const val MAX_SEGMENT_MILLIS = 2_000L
        const val MAX_TOTAL_MILLIS = 5_000L
        val DEFAULT = VibrationPattern(listOf(0L, 180L, 120L, 180L))
        val SHORT = VibrationPattern(listOf(0L, 120L))
        val LONG = VibrationPattern(listOf(0L, 600L))
        val HEARTBEAT = VibrationPattern(listOf(0L, 90L, 110L, 140L, 600L, 90L, 110L, 140L))
    }
}

/**
 * Per-chat custom notification channel settings. Android freezes a channel's sound and vibration after creation, so
 * every change bumps [channelVersion] and the channel is recreated under a new id ([channelId]).
 */
@Serializable
data class ChatNotificationSettings(
    /** Tone URI; `null` = the global message tone; [SILENT_TONE] = no sound. */
    val toneUri: String? = null,
    /** `null` = the global vibration; an empty pattern = no vibration. */
    val vibration: VibrationPattern? = null,
    val highPriority: Boolean = true,
    val channelVersion: Int = 1,
) {
    fun channelId(chatId: String): String = NotificationChannelIds.forChat(chatId, channelVersion)

    companion object {
        const val SILENT_TONE = ""
    }
}

@Serializable
data class NotificationPreferences(
    val lockScreenPrivacy: LockScreenPrivacy = LockScreenPrivacy.ShowNameAndMessage,
    /** `null` = system default notification sound. */
    val messageToneUri: String? = null,
    val messageVibration: VibrationPattern = VibrationPattern.DEFAULT,
    val groupToneUri: String? = null,
    val groupVibration: VibrationPattern = VibrationPattern.DEFAULT,
    /** Bumped whenever the global tone/vibration changes (channels are immutable once created). */
    val globalChannelVersion: Int = 1,
    val inAppSounds: Boolean = true,
    val chats: Map<String, ChatNotificationSettings> = emptyMap(),
    /** The system's notification question was shown once; it is not repeated on every start. */
    val permissionAsked: Boolean = false,
    /** Likewise for calls that cover the lock screen (Android 14+). */
    val fullScreenCallsAsked: Boolean = false,
) {
    fun sanitized(): NotificationPreferences = copy(
        messageVibration = messageVibration.sanitizedAllowingEmpty(),
        groupVibration = groupVibration.sanitizedAllowingEmpty(),
        chats = chats.filterKeys { it.isNotBlank() }.mapValues { (_, c) -> c.copy(vibration = c.vibration?.sanitizedAllowingEmpty()) },
    )

    /** Channel a message of [chatId] must be posted to. */
    fun channelFor(chatId: String, isGroup: Boolean): String = chats[chatId]?.channelId(chatId)
        ?: if (isGroup) NotificationChannelIds.groups(globalChannelVersion) else NotificationChannelIds.messages(globalChannelVersion)
}

private fun VibrationPattern.sanitizedAllowingEmpty(): VibrationPattern = if (timings.isEmpty()) this else sanitized()

/** Stable notification channel/group ids shared by the settings UI (creates channels) and the poster (uses them). */
object NotificationChannelIds {
    const val GROUP_CONVERSATIONS = "aether.group.conversations"
    const val GROUP_CUSTOM = "aether.group.custom_chats"
    const val CALLS = "aether.calls"
    private const val MESSAGES_PREFIX = "aether.messages.v"
    private const val GROUPS_PREFIX = "aether.groups.v"
    const val CHAT_PREFIX = "aether.chat."

    fun messages(version: Int) = "$MESSAGES_PREFIX$version"
    fun groups(version: Int) = "$GROUPS_PREFIX$version"
    fun forChat(chatId: String, version: Int) = "$CHAT_PREFIX$chatId.v$version"

    /** Whether [id] is an Aether-managed channel id (anything else is left untouched by cleanup). */
    fun isManaged(id: String) = id.startsWith(MESSAGES_PREFIX) || id.startsWith(GROUPS_PREFIX) || id.startsWith(CHAT_PREFIX)
}

class NotificationPreferencesRepository(private val store: JsonPreferencesStore<NotificationPreferences>) {
    val preferences: Flow<NotificationPreferences> = store.data

    val lockScreenPrivacy: Flow<LockScreenPrivacy> = preferences.map { it.lockScreenPrivacy }.distinctUntilChanged()

    suspend fun setLockScreenPrivacy(mode: LockScreenPrivacy) = store.update { it.copy(lockScreenPrivacy = mode) }

    suspend fun setInAppSounds(enabled: Boolean) = store.update { it.copy(inAppSounds = enabled) }

    suspend fun setPermissionAsked() = store.update { it.copy(permissionAsked = true) }

    suspend fun setFullScreenCallsAsked() = store.update { it.copy(fullScreenCallsAsked = true) }

    suspend fun setMessageTone(uri: String?) =
        store.update { it.copy(messageToneUri = uri, globalChannelVersion = it.globalChannelVersion + 1) }

    suspend fun setMessageVibration(pattern: VibrationPattern) =
        store.update { it.copy(messageVibration = pattern, globalChannelVersion = it.globalChannelVersion + 1) }

    suspend fun setGroupTone(uri: String?) =
        store.update { it.copy(groupToneUri = uri, globalChannelVersion = it.globalChannelVersion + 1) }

    suspend fun setGroupVibration(pattern: VibrationPattern) =
        store.update { it.copy(groupVibration = pattern, globalChannelVersion = it.globalChannelVersion + 1) }

    /** Creates or edits a chat's custom channel; any change produces a new channel version. */
    suspend fun updateChat(chatId: String, transform: (ChatNotificationSettings) -> ChatNotificationSettings) = store.update { prefs ->
        val current = prefs.chats[chatId]
        val base = current ?: ChatNotificationSettings(channelVersion = 0)
        val next = transform(base)
        if (current != null && next == current) {
            prefs
        } else {
            prefs.copy(chats = prefs.chats + (chatId to next.copy(channelVersion = base.channelVersion + 1)))
        }
    }

    suspend fun removeChat(chatId: String) = store.update { it.copy(chats = it.chats - chatId) }

    companion object {
        const val FILE_NAME = "aether_notification_preferences.json"
        const val TAG = "NotificationPrefs"
        val DEFAULT = NotificationPreferences()
        val sanitize: (NotificationPreferences) -> NotificationPreferences = NotificationPreferences::sanitized
    }
}
