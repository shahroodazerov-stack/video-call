package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.AudienceSetting
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.network.nqe.NetworkPolicy
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.nqe.TypingIndicatorMode
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.PresenceUpdate
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.presenceUpdate
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 095 — ephemeral presence, typing/recording indicators, network throttling and privacy. */
@RunWith(RobolectricTestRunner::class)
class PresenceRepositoryTest {
    private val h = ChatHarness()
    private val sent = mutableListOf<PresenceUpdate>()
    private val profile = MutableStateFlow(NetworkProfile.entries.last())
    private val privacy = MutableStateFlow(ChatPrivacySettings())
    private val presence = PresenceRepository(
        MutableSharedFlow<ServerFrame>(),
        { update -> sent += update; true },
        profile,
        privacy,
        h.db.userDao(),
        h.addressing,
        h.clock,
        audience = { listOf(Fixtures.PEER) },
    )
    private val peer = Fixtures.PEER

    @After
    fun tearDown() = h.close()

    private fun update(state: PresenceUpdate.State, chat: String = Fixtures.SELF) = presenceUpdate {
        userId = Ulid.parse(peer).toByteString()
        this.state = state
        chatId = Ulid.parse(chat).toByteString()
    }

    @Test
    fun incomingTypingAndRecordingShowUntilTheyExpire(): Unit = runBlocking {
        presence.onIncoming(update(PresenceUpdate.State.ONLINE))
        presence.onIncoming(update(PresenceUpdate.State.TYPING))
        val typing = presence.observe(peer, peer).first()
        assertTrue(typing.online)
        assertEquals(mapOf(peer to ChatActivity.TYPING), typing.activities)

        presence.onIncoming(update(PresenceUpdate.State.RECORDING_VOICE))
        assertEquals(ChatActivity.RECORDING_VOICE, presence.observe(peer, peer).first().activities[peer])

        presence.onIncoming(update(PresenceUpdate.State.PAUSED))
        assertTrue(presence.observe(peer, peer).first().activities.isEmpty())
    }

    @Test
    fun groupTypingNamesTheOtherMembers(): Unit = runBlocking {
        val group = "01HZZZZZZZZZZZZZZZZZZZZZZG"
        val typing = PresenceRepository(
            MutableSharedFlow<ServerFrame>(),
            { update -> sent += update; true },
            MutableStateFlow(NetworkProfile.entries.first { NetworkPolicy.of(it).messaging.typing == TypingIndicatorMode.RealTime }),
            privacy,
            h.db.userDao(),
            h.addressing,
            h.clock,
            groupMembers = { scope -> if (scope == group) listOf(Fixtures.SELF, peer) else emptyList() },
        )

        assertTrue(typing.setOwnActivity(group, ChatActivity.TYPING))
        assertEquals(Ulid.parse(peer).toByteString(), sent.last().fanoutRecipients)

        assertTrue(typing.setOwnActivity(peer, ChatActivity.TYPING))
        assertTrue(sent.last().fanoutRecipients.isEmpty)
    }

    @Test
    fun allScopesAreObservableForTheChatList(): Unit = runBlocking {
        val group = "01HZZZZZZZZZZZZZZZZZZZZZZG"
        presence.onIncoming(update(PresenceUpdate.State.TYPING))
        presence.onIncoming(update(PresenceUpdate.State.RECORDING_VOICE, chat = group))
        assertEquals(
            mapOf(peer to mapOf(peer to ChatActivity.TYPING), group to mapOf(peer to ChatActivity.RECORDING_VOICE)),
            presence.observeActivities().first(),
        )
        presence.onIncoming(update(PresenceUpdate.State.PAUSED))
        assertEquals(setOf(group), presence.observeActivities().first().keys)
    }

    @Test
    fun goingOfflineRecordsLastSeen(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        val at = h.clock.nowMillis() - 60_000
        presence.onIncoming(
            presenceUpdate {
                userId = Ulid.parse(peer).toByteString()
                state = PresenceUpdate.State.OFFLINE
                lastSeen = at
            },
        )
        val state = presence.observe(peer, peer).first()
        assertFalse(state.online)
        assertEquals(at, state.lastSeenAt?.toEpochMilli())
    }

    @Test
    fun typingIsSuppressedOnSurvival2gAndWhenOffline(): Unit = runBlocking {
        profile.value = NetworkProfile.SURVIVAL_2G
        assertFalse(presence.setOwnActivity(peer, ChatActivity.TYPING))
        profile.value = NetworkProfile.OFFLINE
        assertFalse(presence.setOwnActivity(peer, ChatActivity.TYPING))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun realTimeTypingDeduplicatesAndReportsRecording(): Unit = runBlocking {
        assertTrue(presence.setOwnActivity(peer, ChatActivity.TYPING))
        assertFalse("same state within the refresh window", presence.setOwnActivity(peer, ChatActivity.TYPING))
        assertTrue(presence.setOwnActivity(peer, ChatActivity.RECORDING_VIDEO))
        assertTrue(presence.setOwnActivity(peer, ChatActivity.IDLE))
        assertEquals(
            listOf(PresenceUpdate.State.TYPING, PresenceUpdate.State.RECORDING_VOICE, PresenceUpdate.State.PAUSED),
            sent.map { it.state },
        )
    }

    @Test
    fun typingRespectsThePrivacySwitch(): Unit = runBlocking {
        privacy.value = ChatPrivacySettings(shareTyping = false)
        assertFalse(presence.setOwnActivity(peer, ChatActivity.TYPING))
        privacy.value = ChatPrivacySettings(shareOnlineStatus = false)
        assertFalse(presence.setOnline(true))
        privacy.value = ChatPrivacySettings(shareLastSeen = false)
        assertTrue(presence.setOnline(false))
        assertEquals(0L, sent.last().lastSeen)
    }

    @Test
    fun throttleAdmitsAtMostOnePerIntervalOnConstrainedLinks() {
        val mode = TypingIndicatorMode.Throttled(4_000)
        assertTrue(TypingThrottle.admit(mode, null, null, ChatActivity.TYPING, 0))
        assertFalse(TypingThrottle.admit(mode, ChatActivity.TYPING, 0, ChatActivity.IDLE, 1_000))
        assertTrue(TypingThrottle.admit(mode, ChatActivity.TYPING, 0, ChatActivity.IDLE, 4_000))
        assertFalse(TypingThrottle.admit(TypingIndicatorMode.Suppressed, null, null, ChatActivity.TYPING, 0))
        assertFalse(TypingThrottle.admit(TypingIndicatorMode.RealTime, null, null, ChatActivity.IDLE, 0))
    }

    @Test
    fun privacyDashboardMapsToChatSharing() {
        val defaults = ChatPrivacyRules.settingsOf(PrivacyPreferences())
        assertEquals(ChatPrivacySettings(), defaults)
        val restricted = PrivacyPreferences(
            audiences = PrivacyPreferences.DEFAULT_AUDIENCES + mapOf(
                PrivacySetting.LastSeen to AudienceSetting(AudienceRule.MyContacts),
                PrivacySetting.ReadReceipts to AudienceSetting(AudienceRule.Nobody),
            ),
        )
        val mapped = ChatPrivacyRules.settingsOf(restricted)
        assertTrue("contacts still see it", mapped.shareLastSeen && mapped.shareOnlineStatus)
        assertFalse(mapped.sendReadReceipts)
        assertEquals(PresenceVisibility(online = true, lastSeen = true), ChatPrivacyRules.visibilityOf(restricted, peer, true))
        assertEquals(
            "online can never be more visible than last seen",
            PresenceVisibility(online = false, lastSeen = false),
            ChatPrivacyRules.visibilityOf(restricted, peer, false),
        )
    }

    @Test
    fun presenceGoesOnlyToThoseAllowedToSeeIt(): Unit = runBlocking {
        val own = mutableListOf<PresenceUpdate>()
        val contact = h.fx.ulids.next().toString()
        val stranger = h.fx.ulids.next().toString()
        val perPeer = PresenceRepository(
            MutableSharedFlow(),
            { update -> own += update; true },
            profile,
            privacy,
            h.db.userDao(),
            h.addressing,
            h.clock,
            audience = { listOf(contact, stranger) },
            visibility = { user, _ -> PresenceVisibility(online = user == contact, lastSeen = user == contact) },
        )

        assertTrue(perPeer.setOnline(true))
        assertTrue(perPeer.setOnline(false))

        assertEquals(List(2) { Ulid.parse(contact).toByteString() }, own.map { it.chatId })
        assertTrue(own.last().lastSeen > 0)
    }

    @Test
    fun readReceiptsFollowThePerSenderAudience(): Unit = runBlocking {
        val chat = h.fx.seedChat(h.db)
        val id = h.fx.ulids.next()
        h.chats.markRead(chat.id, id, mapOf(peer to listOf(id)))
        assertEquals(OutboxKind.READ_RECEIPT, h.db.outboxDao().get(receiptIdFor(id))?.kind)
        assertEquals(1, receipts())

        h.privacyPreferences.setRule(PrivacySetting.ReadReceipts, AudienceRule.Nobody)
        val next = h.fx.ulids.next()
        h.chats.markRead(chat.id, next, mapOf(peer to listOf(next)))
        assertEquals("ReadReceipts = Nobody sends nothing", 1, receipts())
        assertEquals("the read position still reaches the user's own devices", 2, selfSyncs())
    }

    private suspend fun queued(kind: OutboxKind): Int =
        h.db.outboxDao().ready(h.fx.now().plusSeconds(3_600), limit = 10).count { it.kind == kind }

    private suspend fun receipts(): Int = queued(OutboxKind.READ_RECEIPT)

    private suspend fun selfSyncs(): Int = queued(OutboxKind.SELF_SYNC)

    private suspend fun receiptIdFor(messageId: Ulid): Ulid =
        h.db.outboxDao().ready(h.fx.now().plusSeconds(3_600), limit = 10).single { it.targetMessageId == messageId }.id

    @Test
    fun foregroundIsAnnouncedOnEveryConnectionAndBackgroundAsOffline(): Unit = runBlocking {
        val own = mutableListOf<PresenceUpdate>()
        val announcements = MutableStateFlow<Boolean?>(null)
        val announcing = PresenceRepository(
            MutableSharedFlow(),
            { update -> own += update; true },
            profile,
            privacy,
            h.db.userDao(),
            h.addressing,
            h.clock,
            announcements,
            audience = { h.db.chatDao().recentDirectPeers(PresenceRepository.ONLINE_AUDIENCE) },
        )
        h.fx.seedChat(h.db)
        val job = announcing.start(this)
        suspend fun awaitStates(vararg states: PresenceUpdate.State) = withTimeout(5_000) {
            while (own.map { it.state } != states.toList()) delay(10)
        }

        announcements.value = true
        awaitStates(PresenceUpdate.State.ONLINE)
        announcements.value = false
        awaitStates(PresenceUpdate.State.ONLINE, PresenceUpdate.State.OFFLINE)
        assertTrue("last seen travels with the offline update", own.last().lastSeen > 0)
        assertTrue("addressed to the 1:1 peer", own.all { it.chatId == Ulid.parse(peer).toByteString() })

        announcements.value = true
        awaitStates(PresenceUpdate.State.ONLINE, PresenceUpdate.State.OFFLINE, PresenceUpdate.State.ONLINE)
        // Disconnected: nothing to send. Reconnecting while still in the foreground announces online again.
        announcements.value = null
        delay(50)
        assertEquals(3, own.size)
        announcements.value = true
        awaitStates(PresenceUpdate.State.ONLINE, PresenceUpdate.State.OFFLINE, PresenceUpdate.State.ONLINE, PresenceUpdate.State.ONLINE)

        // Hiding the online status while online tells peers we are gone, without a last-seen time.
        privacy.value = ChatPrivacySettings(shareOnlineStatus = false)
        awaitStates(
            PresenceUpdate.State.ONLINE,
            PresenceUpdate.State.OFFLINE,
            PresenceUpdate.State.ONLINE,
            PresenceUpdate.State.ONLINE,
            PresenceUpdate.State.OFFLINE,
        )
        assertEquals(0L, own.last().lastSeen)
        job.cancel()
    }

    @Test
    fun aPeersOnlineLapsesWithoutARefresh(): Unit = runBlocking {
        val job = presence.start(this)
        presence.onIncoming(update(PresenceUpdate.State.ONLINE))
        assertTrue(presence.observe(peer, peer).first().online)
        h.clock.advanceBy(PresenceRepository.ONLINE_TTL_MILLIS + 1)
        withTimeout(5_000) { while (presence.observe(peer, peer).first().online) delay(50) }
        presence.onIncoming(update(PresenceUpdate.State.ONLINE))
        assertTrue("a refresh brings them back", presence.observe(peer, peer).first().online)
        job.cancel()
    }
}
