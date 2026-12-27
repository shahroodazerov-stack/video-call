package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.UserDao
import com.aether.core.database.prefs.AudiencePolicy
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.network.nqe.NetworkPolicy
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.nqe.TypingIndicatorMode
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.PresenceUpdate
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.presenceUpdate
import com.google.protobuf.ByteString
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What a participant is doing right now in a chat (Phase 095). */
enum class ChatActivity { IDLE, TYPING, RECORDING_VOICE, RECORDING_VIDEO }

/** Live presence of a chat for the header and the typing bubble. */
data class ChatPresence(
    val online: Boolean = false,
    val lastSeenAt: Instant? = null,
    /** userId → activity, only non-idle entries. */
    val activities: Map<String, ChatActivity> = emptyMap(),
)

/**
 * Chat-level view of the user's Privacy Control Center (`PrivacyPreferencesRepository`, Phase 167). Presence frames
 * are fanned out by the relay without a per-viewer filter, so online status and last seen are only broadcast when the
 * audience is "Everyone"; read receipts are decided per recipient (contacts, exceptions) with [allowsReadReceiptTo].
 */
class ResolvedChatPrivacy @Inject constructor(private val preferences: PrivacyPreferencesRepository) {
    val settings: Flow<ChatPrivacySettings> = preferences.preferences.map(ChatPrivacyRules::settingsOf).distinctUntilChanged()

    suspend fun allowsReadReceiptTo(userId: String, isContact: Boolean): Boolean =
        AudiencePolicy.allows(preferences.preferences.first(), PrivacySetting.ReadReceipts, userId, isContact)

    suspend fun presenceVisibility(userId: String, isContact: Boolean): PresenceVisibility =
        ChatPrivacyRules.visibilityOf(preferences.preferences.first(), userId, isContact)
}

/** What one person may see of our presence (and, by reciprocity, what we see of theirs). */
data class PresenceVisibility(val online: Boolean = true, val lastSeen: Boolean = true)

/** Pure mapping from the privacy dashboard to the chat sharing switches (unit-tested). */
object ChatPrivacyRules {
    fun settingsOf(preferences: PrivacyPreferences): ChatPrivacySettings {
        val lastSeen = preferences.audience(PrivacySetting.LastSeen).rule
        val online = preferences.audience(PrivacySetting.OnlineStatus).rule
        // Off only when nobody at all may see it; who does is decided per person with [visibilityOf].
        return ChatPrivacySettings(
            shareTyping = true,
            shareOnlineStatus = online != AudienceRule.Nobody && lastSeen != AudienceRule.Nobody,
            shareLastSeen = lastSeen != AudienceRule.Nobody,
            sendReadReceipts = preferences.audience(PrivacySetting.ReadReceipts).rule != AudienceRule.Nobody,
        )
    }

    fun visibilityOf(preferences: PrivacyPreferences, userId: String, isContact: Boolean) = PresenceVisibility(
        online = AudiencePolicy.allowsOnlineStatus(preferences, userId, isContact),
        lastSeen = AudiencePolicy.allows(preferences, PrivacySetting.LastSeen, userId, isContact),
    )
}

/**
 * Switches derived from the privacy settings. Last seen is reciprocal (like mainstream messengers): a user who hides
 * theirs does not see other people's either.
 */
data class ChatPrivacySettings(
    val shareTyping: Boolean = true,
    val shareOnlineStatus: Boolean = true,
    val shareLastSeen: Boolean = true,
    val sendReadReceipts: Boolean = true,
)

/** Sends ephemeral presence frames (the relay's P2 lane); abstracted for tests. */
fun interface PresenceSink {
    fun offer(update: PresenceUpdate): Boolean
}

/**
 * Phase 095 — ephemeral presence: incoming online/typing/recording states (typing expires after
 * [TYPING_TTL_MILLIS] without a refresh) and outgoing typing indicators throttled by the current [NetworkProfile]
 * (none on SURVIVAL_2G/OFFLINE, one per 4 s on CONSTRAINED_3G) and the user's privacy settings.
 *
 * Scope convention: 1:1 updates carry the *recipient's* user id as `chat_id`, groups carry the group id.
 * The wire enum has a single recording state, so both voice and video-circle recording travel as RECORDING_VOICE.
 */
class PresenceRepository(
    private val frames: SharedFlow<ServerFrame>,
    private val sink: PresenceSink,
    private val profile: StateFlow<NetworkProfile>,
    private val privacy: Flow<ChatPrivacySettings>,
    private val users: UserDao,
    private val addressing: ChatAddressing,
    private val clock: Clock,
    /**
     * What to announce about ourselves: true while the app is in the foreground, false in the background, null while
     * the relay is not connected (nothing can be sent, and the server already treats a dropped session as offline).
     */
    private val announcements: Flow<Boolean?> = emptyFlow(),
    /**
     * Who our online/offline state goes to: the relay routes presence to one user per frame (there is no server-side
     * contact list), so it is fanned out to the peers of recent 1:1 chats.
     */
    private val audience: suspend () -> List<String> = { emptyList() },
    /** A group scope's member user ids (empty for a 1:1 scope): the relay keeps no membership, so typing names them. */
    private val groupMembers: suspend (String) -> List<String> = { emptyList() },
    /** The per-person audience rules, applied to what we send each peer and to what we show of them. */
    private val visibility: suspend (userId: String, isContact: Boolean) -> PresenceVisibility = { _, _ -> PresenceVisibility() },
) {
    private data class Entry(val activity: ChatActivity, val expiresAtMillis: Long)

    private val activity = MutableStateFlow<Map<String, Map<String, Entry>>>(emptyMap())
    /** userId → when their ONLINE lapses (the relay does not announce dropped sessions, so it must be refreshed). */
    private val online = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val lastSent = HashMap<String, Pair<ChatActivity, Long>>()

    /** Collects incoming presence frames and expires stale typing states; run from the app's process scope. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        launch { announceOwnState() }
        launch {
            frames.collect { frame ->
                if (!frame.hasPresence()) return@collect
                // A presence frame that cannot be stored (last-seen write on a full disk) is dropped, not fatal.
                try {
                    onIncoming(frame.presence)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SafeLogger.w(TAG, e) { "presence update dropped" }
                }
            }
        }
        while (isActive) {
            delay(SWEEP_MILLIS)
            val now = clock.nowMillis()
            activity.update { all ->
                all.mapValues { (_, users) -> users.filterValues { it.expiresAtMillis > now } }.filterValues { it.isNotEmpty() }
            }
            if (online.value.values.any { it <= now }) online.update { all -> all.filterValues { it > now } }
        }
    }

    /**
     * Our own state: online (refreshed every [ONLINE_REFRESH_MILLIS] so peers can expire it) while visible and
     * connected, offline when backgrounded. A reconnect passes through null, so the state is announced again on every
     * new session; hiding the online status while online sends an offline without a last-seen time.
     */
    private suspend fun announceOwnState() {
        var announcedOnline = false
        combine(announcements.distinctUntilChanged(), privacy.map { it.shareOnlineStatus }.distinctUntilChanged()) { a, s -> a to s }
            .collectLatest { (visible, share) ->
                when {
                    visible == null -> Unit
                    !share -> if (announcedOnline && guarded { send(online = false) { 0L } }) announcedOnline = false
                    !visible -> {
                        guarded { setOnline(false) }
                        announcedOnline = false
                    }
                    else -> while (true) {
                        if (guarded { setOnline(true) }) announcedOnline = true
                        delay(ONLINE_REFRESH_MILLIS)
                    }
                }
            }
    }

    internal suspend fun onIncoming(update: PresenceUpdate) {
        val user = runCatching { update.userId.toUlidOrNull() }.getOrNull()?.toString() ?: return
        val scope = runCatching { update.chatId.toUlidOrNull() }.getOrNull()?.toString()
        val self = addressing.selfUserId()
        val key = if (scope == null || scope == self) user else scope
        when (update.state) {
            PresenceUpdate.State.ONLINE -> online.update { it + (user to clock.nowMillis() + ONLINE_TTL_MILLIS) }
            PresenceUpdate.State.OFFLINE -> {
                online.update { it - user }
                if (update.lastSeen > 0) users.updateLastSeen(user, Instant.ofEpochMilli(update.lastSeen))
                setActivity(key, user, ChatActivity.IDLE)
            }
            PresenceUpdate.State.TYPING -> setActivity(key, user, ChatActivity.TYPING)
            PresenceUpdate.State.RECORDING_VOICE -> setActivity(key, user, ChatActivity.RECORDING_VOICE)
            PresenceUpdate.State.PAUSED -> setActivity(key, user, ChatActivity.IDLE)
            else -> Unit
        }
    }

    private fun setActivity(scopeKey: String, user: String, value: ChatActivity) {
        val expires = clock.nowMillis() + TYPING_TTL_MILLIS
        activity.update { all ->
            val current = all[scopeKey].orEmpty()
            val next = if (value == ChatActivity.IDLE) current - user else current + (user to Entry(value, expires))
            if (next.isEmpty()) all - scopeKey else all + (scopeKey to next)
        }
    }

    /**
     * Every scope's non-idle activity (scope key → user id → activity), for the chat list's live second lines. Scope
     * keys follow the same convention as [observe]: the peer id for 1:1 chats, the group id for groups.
     */
    fun observeActivities(): Flow<Map<String, Map<String, ChatActivity>>> =
        activity.map { all -> all.mapValues { (_, users) -> users.mapValues { it.value.activity } } }.distinctUntilChanged()

    /**
     * Presence of a chat: for 1:1 pass the peer id as [scopeKey] and [peerUserId]; for groups the group id and null.
     */
    fun observe(scopeKey: String, peerUserId: String?): Flow<ChatPresence> = combine(
        activity.map { it[scopeKey].orEmpty() }.distinctUntilChanged(),
        online.map { peerUserId != null && peerUserId in it }.distinctUntilChanged(),
        peerUserId?.let { peer ->
            combine(users.observe(peer), privacy) { user, _ -> user?.lastSeenAt to visibility(peer, user?.isContact == true) }
        } ?: flowOf<Pair<Instant?, PresenceVisibility>>(null to PresenceVisibility()),
    ) { entries, isOnline, (lastSeen, visible) ->
        ChatPresence(
            online = isOnline && visible.online,
            lastSeenAt = lastSeen.takeIf { visible.lastSeen },
            activities = entries.mapValues { it.value.activity },
        )
    }

    /**
     * Offers the local user's activity in [chatScope] (peer id for 1:1, group id for groups). Returns whether a frame
     * was emitted after privacy, profile throttling and de-duplication.
     */
    suspend fun setOwnActivity(chatScope: String, value: ChatActivity): Boolean {
        if (!privacy.first().shareTyping) return false
        val mode = NetworkPolicy.of(profile.value).messaging.typing
        val now = clock.nowMillis()
        val previous = lastSent[chatScope]
        val admit = TypingThrottle.admit(mode, previous?.first, previous?.second, value, now)
        if (!admit) return false
        val scope = Ulid.parseOrNull(chatScope) ?: return false
        val self = Ulid.parseOrNull(addressing.selfUserId()) ?: return false
        val state = when (value) {
            ChatActivity.IDLE -> PresenceUpdate.State.PAUSED
            ChatActivity.TYPING -> PresenceUpdate.State.TYPING
            ChatActivity.RECORDING_VOICE, ChatActivity.RECORDING_VIDEO -> PresenceUpdate.State.RECORDING_VOICE
        }
        val members = groupMembers(chatScope).mapNotNull { Ulid.parseOrNull(it) }.filter { it != self }.take(MAX_FANOUT)
        val sent = sink.offer(
            presenceUpdate {
                userId = self.toByteString()
                this.state = state
                chatId = scope.toByteString()
                if (members.isNotEmpty()) {
                    fanoutRecipients = ByteString.copyFrom(members.flatMap { it.toByteString().toByteArray().asList() }.toByteArray())
                }
            },
        )
        if (sent) lastSent[chatScope] = value to now
        return sent
    }

    private suspend fun guarded(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SafeLogger.w(TAG, e) { "own presence not announced" }
        false
    }

    /**
     * Foreground/background transitions of the app, sent to each peer of [audience]; honours online and last-seen
     * privacy. Returns whether any frame was emitted.
     */
    suspend fun setOnline(isOnline: Boolean): Boolean {
        val settings = privacy.first()
        if (!settings.shareOnlineStatus) return false
        val now = clock.nowMillis()
        return send(isOnline) { peer ->
            val visible = visibility(peer, users.get(peer)?.isContact == true)
            val lastSeen = !isOnline && settings.shareLastSeen && visible.lastSeen
            when {
                lastSeen -> now
                visible.online -> 0L
                else -> null
            }
        }
    }

    /** [lastSeenFor] gives each peer's last-seen time (0 = none), or null to tell that peer nothing. */
    private suspend fun send(online: Boolean, lastSeenFor: suspend (peer: String) -> Long?): Boolean {
        val self = Ulid.parseOrNull(addressing.selfUserId()) ?: return false
        var sent = false
        for (peer in audience()) {
            val scope = Ulid.parseOrNull(peer) ?: continue
            val lastSeenAt = lastSeenFor(peer) ?: continue
            val offered = sink.offer(
                presenceUpdate {
                    userId = self.toByteString()
                    state = if (online) PresenceUpdate.State.ONLINE else PresenceUpdate.State.OFFLINE
                    chatId = scope.toByteString()
                    lastSeen = lastSeenAt
                },
            )
            sent = sent || offered
        }
        return sent
    }

    companion object {
        const val TYPING_TTL_MILLIS = 6_000L
        const val REFRESH_MILLIS = 4_000L

        /** Recent 1:1 peers that hear our online/offline state (bounded: one frame each on every transition). */
        const val ONLINE_AUDIENCE = 64

        /** A peer's ONLINE lapses after this without a refresh (their session may have dropped silently). */
        const val ONLINE_TTL_MILLIS = 300_000L
        const val ONLINE_REFRESH_MILLIS = 240_000L
        /** The relay's limit on one frame's recipient list. */
        private const val MAX_FANOUT = 1024
        private const val SWEEP_MILLIS = 1_000L
        private const val TAG = "Presence"
    }
}

/** Pure admission rule for outgoing typing indicators (unit-tested). */
object TypingThrottle {
    fun admit(mode: TypingIndicatorMode, lastState: ChatActivity?, lastAtMillis: Long?, next: ChatActivity, nowMillis: Long): Boolean {
        if (lastState == null && next == ChatActivity.IDLE) return false
        val elapsed = lastAtMillis?.let { nowMillis - it } ?: Long.MAX_VALUE
        return when (mode) {
            TypingIndicatorMode.Suppressed -> false
            is TypingIndicatorMode.Throttled -> elapsed >= mode.intervalMillis && (next != lastState || next != ChatActivity.IDLE)
            TypingIndicatorMode.RealTime -> next != lastState || (next != ChatActivity.IDLE && elapsed >= PresenceRepository.REFRESH_MILLIS)
        }
    }
}
