package com.aether.app.calls

import com.aether.app.di.ApplicationScope
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.navigation.CallLink
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.network.http.ApiException
import com.aether.core.network.relay.RelayClient
import com.aether.core.proto.wire.CallSignal
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.account.AccountStore
import com.aether.core.sync.calls.CallKeyInbox
import com.aether.core.sync.calls.CallKeySender
import com.aether.core.sync.calls.CallLinks
import com.aether.core.sync.calls.CallSignalCipher
import com.aether.core.sync.calls.GroupCallRooms
import com.aether.core.sync.engine.ServerAckSink
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.e2ee.CallKeyEnvelope
import com.aether.core.webrtc.e2ee.IncomingCallKey
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.GroupCallDirectory
import com.aether.core.webrtc.group.GroupCallGrant
import com.aether.core.webrtc.group.GroupCallInfo
import com.aether.core.webrtc.group.GroupCallRefused
import com.aether.core.webrtc.group.GroupCallTokenProvider
import com.aether.core.webrtc.ice.CallPrivacyPolicy
import com.aether.core.webrtc.session.CallPeerResolver
import com.aether.core.webrtc.session.CallScreening
import com.aether.core.webrtc.session.LocalCallIdentity
import com.aether.core.webrtc.signaling.CallSignalingTransport
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.shareIn

/**
 * Call signaling over the relay stream: `ClientFrame.call` out, `ServerFrame.call` in (P0 lane on the gateway). SDP and
 * ICE are end-to-end sealed per callee device by [CallSignalCipher]; incoming signals are opened exactly once (shared
 * upstream: a ratchet message key can only be used once, and both the call manager and TURN lookups collect). A signal
 * the gateway stored for us is acknowledged once opened, so it is not delivered again.
 */
@Singleton
class RelayCallSignalingTransport @Inject constructor(
    private val relay: RelayClient,
    private val cipher: CallSignalCipher,
    private val acks: ServerAckSink,
    @ApplicationScope scope: CoroutineScope,
) : CallSignalingTransport {
    override suspend fun send(signal: CallSignal) {
        cipher.seal(signal).forEach { relay.post(ClientFrame.newBuilder().setCall(it).build()) }
    }

    override val incoming: Flow<CallSignal> = relay.calls.filter { it.hasCall() }
        .mapNotNull { frame ->
            val opened = cipher.open(frame.call)
            if (!frame.mailboxId.isEmpty) acks.acknowledge(listOf(frame.mailboxId))
            opened
        }
        .shareIn(scope, SharingStarted.WhileSubscribed())
}

/**
 * SFrame call keys travel as Signal-encrypted `Content.call_key` through the outbox (pairwise Double Ratchet per
 * recipient device, never a chat message). Malformed envelopes are dropped, never surfaced to the engine.
 */
@Singleton
class SignalCallKeyDistributor @Inject constructor(
    private val sender: CallKeySender,
    inbox: CallKeyInbox,
) : CallKeyDistributor {
    override suspend fun send(callId: ByteArray, recipients: List<String>, envelope: CallKeyEnvelope) {
        val users = recipients.mapNotNull(CallParticipants::userOf).distinct()
        sender.send(users, envelope.encode())
    }

    override val incoming: Flow<IncomingCallKey> = inbox.keys.mapNotNull { received ->
        val participant = CallParticipants.participantId(received.senderUser, received.senderDevice) ?: return@mapNotNull null
        val envelope = runCatching { CallKeyEnvelope.decode(received.envelope) }
            .onFailure { SafeLogger.w(TAG, it) { "dropping malformed call key envelope" } }
            .getOrNull() ?: return@mapNotNull null
        IncomingCallKey(participant, envelope)
    }

    private companion object {
        const val TAG = "CallKeys"
    }
}

/** This device's call identity, read from the registered account. Calls are only reachable once registered. */
@Singleton
class AccountCallIdentity @Inject constructor(private val accounts: AccountStore) : LocalCallIdentity {
    private val registered: AccountState.Registered
        get() = checkNotNull(accounts.state.value as? AccountState.Registered) { "calls need a registered account" }

    override val userId: ByteArray get() = registered.userId.toBytes()
    override val deviceId: Int get() = registered.deviceId
}

/**
 * Display name for notifications / Telecom (the local contact name, else a neutral fallback from the account id) and
 * incoming-call screening from the block list and the privacy settings.
 */
@Singleton
class RoomCallPeerResolver @Inject constructor(
    private val users: UserDao,
    private val privacy: PrivacyPreferencesRepository,
) : CallPeerResolver {
    override suspend fun displayName(userId: ByteArray): String {
        val id = Ulid.fromBytes(userId).toString()
        return users.get(id)?.displayName?.takeIf { it.isNotBlank() } ?: id.takeLast(SHORT_ID).uppercase()
    }

    /** Blocked callers are dropped; with "Silence unknown callers" on, anyone not in contacts is logged as missed. */
    override suspend fun screen(userId: ByteArray): CallScreening {
        val user = users.get(Ulid.fromBytes(userId).toString())
        return when {
            user?.isBlocked == true -> CallScreening.DROP
            user?.isContact != true && privacy.silenceUnknownCallers.first() -> CallScreening.SILENCE
            else -> CallScreening.RING
        }
    }

    private companion object {
        const val SHORT_ID = 6
    }
}

/** LiveKit admissions from the gateway's room broker; the room id doubles as the E2EE call id. */
@Singleton
class GatewayGroupCallTokens @Inject constructor(
    private val rooms: GroupCallRooms,
    private val links: CallLinks,
) : GroupCallTokenProvider {
    override suspend fun grant(room: CallRoom, video: Boolean): GroupCallGrant {
        val grant = try {
            when (room) {
                is CallRoom.Group -> rooms.join(room.groupId)
                is CallRoom.Link -> links.join(room.link.token)
            }
        } catch (e: ApiException) {
            throw if (e.status in REFUSED) GroupCallRefused(e) else e
        }
        return GroupCallGrant(url = grant.url, token = grant.token, callId = grant.room.toBytes())
    }

    override suspend fun release(grant: GroupCallGrant) = rooms.leave(Ulid.fromBytes(grant.callId))

    override suspend fun newLink(video: Boolean): CallLink = links.create(video)

    private companion object {
        /** Forbidden, or the link or room is gone for good. */
        val REFUSED = setOf(403, 404, 410)
    }
}

/** The group and its active members from Room. A group this account has left, or never was in, is not found. */
@Singleton
class RoomGroupCallDirectory @Inject constructor(
    private val groups: GroupDao,
    private val users: UserDao,
    private val identity: LocalCallIdentity,
) : GroupCallDirectory {
    override suspend fun find(groupId: ByteArray): GroupCallInfo? {
        val id = groupId.takeIf { it.size == Ulid.BYTES }?.let(Ulid::fromBytes) ?: return null
        val group = groups.get(id) ?: return null
        val members = groups.activeMembers(id).mapNotNull { Ulid.parseOrNull(it.userId)?.toBytes() }
        return GroupCallInfo(group.name, users.observeSelf().first()?.displayName.orEmpty(), members)
            .takeIf { it.hasMember(identity.userId) }
    }
}

/** "Protect IP address in calls" (Privacy dashboard) or Stealth Mode → relay-only ICE for 1:1, group and push-to-talk calls. */
@Singleton
class PreferenceCallPrivacyPolicy @Inject constructor(
    private val privacy: PrivacyPreferencesRepository,
    private val bridgePool: com.aether.core.network.stealth.BridgePool,
    private val network: com.aether.core.network.http.NetworkConfig,
    private val client: dagger.Lazy<okhttp3.OkHttpClient>,
    private val turn: dagger.Lazy<com.aether.core.webrtc.ice.TurnCredentialProvider>,
    private val servers: com.aether.core.network.server.ServerCodeStore,
) : CallPrivacyPolicy {
    private val tunnel by lazy {
        network.pinnedServer?.let { own ->
            // The newest addresses the gateway has given, which may be newer than the ones the process started with.
            val code = servers.load() ?: own.code
            com.aether.core.network.server.LocalRelayTunnel(code, client.get(), servers::save)
        }
    }

    override val callsAllowed: Boolean get() = !network.maxPrivacy

    override fun ownRelayUrls(): List<String> = if (callsAllowed) listOfNotNull(tunnel?.url) else emptyList()

    override suspend fun ownRoom(callId: ByteArray): com.aether.core.webrtc.ice.OwnRoom? {
        val urls = ownRelayUrls().ifEmpty { return null }
        val relay = com.aether.core.webrtc.ice.IceServerPlanner.ownRelay(urls, turn.get().get(callId))
        return com.aether.core.webrtc.ice.OwnRoom(client.get(), relay)
    }

    override suspend fun relayOnly(): Boolean =
        network.pinnedServer != null || bridgePool.forceRelayCalls || privacy.protectIpAddressInCalls.first()
}
