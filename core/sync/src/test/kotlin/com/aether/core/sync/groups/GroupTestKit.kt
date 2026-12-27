package com.aether.core.sync.groups

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.group.PersistentSenderKeyStore
import com.aether.core.crypto.identity.LocalKeyBootstrapper
import com.aether.core.crypto.identity.PersistentIdentityStore
import com.aether.core.crypto.identity.PersistentPreKeyStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.pqxdh.PreKeyBundleFactory
import com.aether.core.crypto.session.PersistentSessionStore
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.DeviceEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.AudienceSetting
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.network.codec.FrameHeader
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.network.codec.ZstdDictionarySource
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.serverError
import com.aether.core.proto.wire.serverFrame
import com.aether.core.proto.wire.serverReceipt
import com.aether.core.sync.chat.ChatAddressing
import com.aether.core.sync.chat.ExpirationScheduler
import com.aether.core.sync.chat.MessageDispatcher
import com.aether.core.sync.chat.RoomMessageRepository
import com.aether.core.sync.chat.ScheduledSendScheduler
import com.aether.core.sync.chat.SecureFileShredder
import com.aether.core.sync.crdt.CrdtOperationApplier
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.crdt.LocalOperations
import com.aether.core.sync.fanout.GroupCryptoSession
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.aether.core.sync.fanout.SenderKeyEnvelopeOpener
import com.aether.core.sync.fanout.SenderKeyFanOutSealer
import com.aether.core.sync.fanout.SenderKeyShareLedger
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.inbound.SessionEnvelopeOpener
import com.aether.core.sync.location.LiveLocationInterceptor
import com.aether.core.sync.location.LiveLocationRepository
import com.aether.core.sync.location.LocationCadence
import com.aether.core.sync.location.LocationFix
import com.aether.core.sync.location.LocationSource
import com.aether.core.sync.location.MapThumbnails
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.SessionEnvelopeSealer
import com.aether.core.sync.selfsync.AccountStateSync
import com.aether.core.sync.selfsync.ChatRefs
import com.aether.core.sync.share.CalendarRepository
import com.aether.core.sync.share.CalendarRsvpInterceptor
import com.aether.core.sync.stories.StoryAudienceResolver
import com.aether.core.sync.stories.StoryDistributions
import com.aether.core.sync.stories.StoryFiles
import com.aether.core.sync.stories.StoryInterceptor
import com.aether.core.sync.stories.StoryMediaPointer
import com.aether.core.sync.stories.StoryMediaTransfer
import com.aether.core.sync.stories.StoryRepository
import com.aether.core.sync.stories.StorySenderKeyPolicy
import com.aether.core.sync.testing.RecordingTimer
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The production chat_v1 dictionary codec, shared by every simulated device. */
internal val testCompressor: ZstdDictionaryCompressor by lazy {
    val dictionary = File("../network/src/main/assets/zdict/chat_v1.zdict").readBytes()
    ZstdDictionaryCompressor(ZstdDictionarySource { v -> dictionary.takeIf { v == FrameHeader.DICT_CHAT_V1 } })
}

/**
 * In-process stand-in for the relay's routing rules (`backend-rs/crates/relay`): the server stamps the sender,
 * addressed sends go to one or every device of the recipient, and a `SENDER_KEY` envelope with `fanout_recipients` is
 * copied to every device of every listed user except the sending device (list stripped, recipient = distribution).
 * One mailbox per device, in arrival order; ids already delivered to a device are dropped (mailbox de-duplication).
 */
class SimRelay(private val clock: FakeClock) {
    /** `false` behaves like the Go gateway, which stamps the sender even on `SENDER_HIDDEN` fan-out. */
    var honourSenderHidden = true

    private val directory = LinkedHashMap<String, MutableList<Int>>()
    private val mailboxes = LinkedHashMap<ProtocolAddress, MutableList<EncryptedMessage>>()
    private val seen = HashMap<ProtocolAddress, MutableSet<com.google.protobuf.ByteString>>()

    /** Every accepted client send (what went over the sender's uplink). */
    val uplink = mutableListOf<EncryptedMessage>()

    fun register(address: ProtocolAddress) {
        directory.getOrPut(address.name) { mutableListOf() } += address.deviceId
    }

    fun unregister(address: ProtocolAddress) {
        directory[address.name]?.remove(address.deviceId)
        mailboxes.remove(address)
    }

    fun accept(from: ProtocolAddress, message: EncryptedMessage): ServerFrame {
        uplink += message
        val named = message.recipientDevice.takeIf { it != 0 }
            ?.let { ProtocolAddress(Ulid.fromBytes(message.recipient.toByteArray()).toString(), it) }
        if (named != null && named !in devicesOf(named.name)) {
            return serverFrame { error = serverError { code = ServerError.Code.UNKNOWN_RECIPIENT } }
        }
        val stamped = message.toBuilder().setServerTs(clock.nowMillis())
        // Like the Rust relay: a SENDER_HIDDEN fan-out is stored without its sender (the Go gateway stamps it anyway).
        val hidden = !message.fanoutRecipients.isEmpty && message.flags and EncryptedMessage.Flag.SENDER_HIDDEN_VALUE != 0
        if (!(hidden && honourSenderHidden)) {
            stamped.setSenderUser(Ulid.parse(from.name).toByteString()).setSenderDevice(from.deviceId)
        }
        val targets: List<ProtocolAddress> = if (!message.fanoutRecipients.isEmpty) {
            require(message.type == EncryptedMessage.Type.SENDER_KEY) { "fan-out requires SENDER_KEY" }
            stamped.clearFanoutRecipients()
            WireIds.unpackIds(message.fanoutRecipients).map { it.toString() }.distinct().flatMap { devicesOf(it) }
        } else {
            val user = Ulid.fromBytes(message.recipient.toByteArray()).toString()
            devicesOf(user).filter { message.recipientDevice == 0 || it.deviceId == message.recipientDevice }
        }.filter { it != from }
        val delivered = stamped.build()
        targets.forEach { device ->
            if (seen.getOrPut(device) { HashSet() }.add(delivered.id)) mailboxes.getOrPut(device) { mutableListOf() } += delivered
        }
        return serverFrame { receipt = serverReceipt { messageId = message.id; queuedDevices = targets.size } }
    }

    /** Receipts in arrival order, stamped with their sender like the relay does; tests hand them out. */
    val receipts = mutableListOf<AckBatch>()

    fun acceptReceipt(from: ProtocolAddress, ack: AckBatch): ServerFrame {
        receipts += ack.toBuilder().setSenderUser(Ulid.parse(from.name).toByteString()).setSenderDevice(from.deviceId).build()
        receiptTargets += Ulid.fromBytes(ack.senderUser.toByteArray()).toString()
        return serverFrame { }
    }

    /** The account each of [receipts] is for. */
    val receiptTargets = mutableListOf<String>()

    fun take(device: ProtocolAddress): List<EncryptedMessage> = mailboxes.remove(device).orEmpty()

    fun pending(): Int = mailboxes.values.sumOf { it.size }

    private fun devicesOf(user: String) = directory[user].orEmpty().map { ProtocolAddress(user, it) }
}

/**
 * A simulated deployment for Phase 110: every [Device] has its own Room database, Signal-protocol stores, Sender Key
 * store, **real** outbox (pairwise + Sender-Key sealing), real opener and real appliers, connected by [SimRelay].
 */
class GroupNetwork(val clock: FakeClock = FakeClock()) {
    val devices = mutableListOf<Device>()
    val relay = SimRelay(clock)
    val media = SimMediaServer()
    private val ulids = UlidGenerator(clock)

    fun device(name: String, userId: String = ulids.next().toString(), deviceId: Int = 1): Device =
        Device(this, name, userId, deviceId).also {
            devices += it
            relay.register(it.address)
        }

    /** Registers every account and device everywhere and opens pairwise sessions between all devices. */
    suspend fun connectAll() {
        val users = devices.distinctBy { it.userId }.map {
            UserEntity(id = it.userId, displayName = it.name, isContact = true, createdAt = now(), updatedAt = now())
        }
        val rows = devices.map { DeviceEntity(userId = it.userId, deviceId = it.address.deviceId, registrationId = 1, linkedAt = now()) }
        devices.forEach { d ->
            d.db.userDao().upsertAll(users.map { if (it.id == d.userId) it.copy(isSelf = true, isContact = false) else it })
            d.db.deviceDao().upsertAll(rows)
        }
        for (a in devices) for (b in devices) if (a !== b) a.connect(b.address, b.sessions, b.identity, b.preKeys)
    }

    fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    /**
     * Drains every outbox and delivers every mailbox until nothing moves. Returns the number of envelopes that changed
     * local state on their recipients.
     */
    suspend fun deliverAll(): Int {
        var applied = 0
        var rounds = 0
        do {
            // A delivery loop that never settles fails here with what is still queued, instead of hanging the suite.
            check(++rounds <= MAX_DELIVERY_ROUNDS) {
                "deliveries did not settle after $MAX_DELIVERY_ROUNDS rounds; ${relay.pending()} envelopes still queued"
            }
            // Background group work (key rotation, distribution) resumes on Room's threads: let it finish first.
            var busy = devices.sumOf { it.idle() }
            devices.forEach { it.outbox.drain() }
            var moved = 0
            devices.forEach { device ->
                relay.take(device.address).forEach { envelope ->
                    moved++
                    if (device.receive(envelope)) applied++
                }
            }
            busy += devices.sumOf { it.idle() }
        } while (moved > 0 || busy > 0 || relay.pending() > 0)
        return applied
    }

    private companion object {
        const val MAX_DELIVERY_ROUNDS = 200
    }
}

class Device(val network: GroupNetwork, val name: String, val userId: String, deviceId: Int) {
    private val clock = network.clock
    val db: AetherDatabase = inMemoryDatabase(clock)
    val address = ProtocolAddress(userId, deviceId)
    private val blobs = InMemorySecureBlobStore()
    val identity = PersistentIdentityStore(blobs, clock)
    val preKeys = PersistentPreKeyStore(blobs)
    val sessions = SessionManager(identity, preKeys, PersistentSessionStore(blobs), clock)
    val senderKeys = PersistentSenderKeyStore.inMemory()
    val crypto = GroupCryptoSession(senderKeys, sessions) { address }
    val ulids = UlidGenerator(clock)
    val hlc = HybridLogicalClock(clock)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Long-lived work [idle] does not wait for: debounced channel stats and live-location tracking. */
    private val parkedScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Waits for this device's background jobs; returns how many there were. */
    suspend fun idle(): Int = withTimeout(IDLE_TIMEOUT_MS) {
        var joined = 0
        while (true) {
            val running = scope.coroutineContext.job.children.toList()
            if (running.isEmpty()) break
            running.joinAll()
            joined += running.size
        }
        joined
    }
    val dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined)
    val tx = TestTransactions(db)
    val credentials = object : DeviceCredentials {
        override suspend fun userId(): Ulid = Ulid.parse(this@Device.userId)

        override suspend fun deviceId(): Int = address.deviceId

        override suspend fun sign(message: ByteArray): ByteArray = ByteArray(64)
    }

    /** Every frame this device sent (SKDMs and outbox envelopes). */
    val sentFrames = mutableListOf<ClientFrame>()
    private val transport: suspend (ClientFrame) -> ServerFrame = { frame ->
        sentFrames += frame
        if (frame.hasAck()) network.relay.acceptReceipt(address, frame.ack) else network.relay.accept(address, frame.send)
    }

    /** Devices the key server has nothing usable for. */
    val unreachable = mutableSetOf<DeviceAddress>()
    val storyDistributions = StoryDistributions(db.dbMetaDao(), ulids, clock)
    val distributor = SenderKeyDistributor(
        crypto = crypto,
        sessions = sessions,
        devices = db.deviceDao(),
        ledger = SenderKeyShareLedger(db.dbMetaDao(), clock),
        policy = StorySenderKeyPolicy(GroupSenderKeyPolicy(db.groupDao()), storyDistributions, db.groupDao(), db.userDao()),
        transport = { _, frame -> transport(frame) },
        ulids = ulids,
    )
    val outbox = OutboxProcessor(
        transaction = tx,
        outbox = db.outboxDao(),
        messages = db.messageDao(),
        hlc = hlc,
        sealer = SenderKeyFanOutSealer(
            SessionEnvelopeSealer(sessions, db.deviceDao(), credentials, testCompressor) { it in unreachable },
            distributor,
            credentials,
            testCompressor,
            unreachable = { it in unreachable },
        ),
        transport = { _, frame -> transport(frame) },
        clock = clock,
        dispatchers = dispatchers,
        onDeviceGone = { db.deviceDao().revoke(it.userId, it.deviceId, network.now()) },
    )
    val opener = SenderKeyEnvelopeOpener(SessionEnvelopeOpener(sessions, testCompressor), distributor, testCompressor)
    val avatarDir: File = Files.createTempDirectory("avatars").toFile()
    val avatars = GroupAvatarStore(avatarDir, dispatchers)
    val self = SelfUserId { userId }
    val events = GroupEventSender(outbox)
    val adminLogDir: File = Files.createTempDirectory("adminlog").toFile()
    val adminLog = GroupAdminLog(adminLogDir, db.dbMetaDao(), ulids, clock, dispatchers)
    val groups = GroupRepository(
        tx,
        db.groupDao(),
        db.chatDao(),
        db.userDao(),
        events,
        distributor,
        avatars,
        hlc,
        ulids,
        clock,
        self,
        scope,
        adminLog,
        db.communityDao(),
        db.messageDao(),
    )
    val communities = CommunityRepository(db.communityDao(), db.groupDao(), groups, ulids, clock, self)
    val invites = GroupInviteRepository(tx, db.groupDao(), db.userDao(), db.dbMetaDao(), groups, events, distributor, clock, self)
    val addressing = ChatAddressing(db.chatDao(), db.groupDao(), credentials)
    val dispatcher = MessageDispatcher(db.messageDao(), db.chatDao(), outbox, addressing, tx, hlc, clock, dispatchers)

    val timer = RecordingTimer()
    val scheduled = ScheduledSendScheduler(db.messageDao(), dispatcher, timer, clock, dispatchers, tx)
    val expirations = ExpirationScheduler(db.messageDao(), SecureFileShredder(db.attachmentDao(), dispatchers), timer, clock, dispatchers)

    val accountState = AccountStateSync(
        tx,
        hlc,
        outbox,
        db.chatDao(),
        ChatRefs(db.chatDao(), db.groupDao()),
        db.draftDao(),
        db.starDao(),
        db.folderDao(),
    )

    val operations = LocalOperations(tx, hlc, outbox, db.messageDao(), db.reactionDao(), db.pinDao(), db.chatDao()) { userId }

    /** The real chat send path (permissions, Slow Mode, mentions) on this device. */
    val messages = RoomMessageRepository(
        transaction = tx,
        messages = db.messageDao(),
        chats = db.chatDao(),
        reactions = db.reactionDao(),
        stars = db.starDao(),
        polls = db.pollDao(),
        checklists = db.checklistDao(),
        outbox = outbox,
        outboxRows = db.outboxDao(),
        operations = operations,
        hlc = hlc,
        addressing = addressing,
        dispatcher = dispatcher,
        scheduled = scheduled,
        accountState = accountState,
        receipts = db.readReceiptDao(),
        shredder = SecureFileShredder(db.attachmentDao(), dispatchers),
        clock = clock,
        dispatchers = dispatchers,
        guard = GroupPostingPolicy(db.groupDao(), db.messageDao(), self),
    )
    val channels = ChannelRepository(
        tx,
        db.channelDao(),
        db.groupDao(),
        db.userDao(),
        db.messageDao(),
        db.reactionDao(),
        db.dbMetaDao(),
        outbox,
        distributor,
        messages,
        groups,
        invites,
        ulids,
        clock,
        self,
        parkedScope,
        statsDebounceMillis = Long.MAX_VALUE,
    )
    val locationSource = FakeLocationSource()
    val networkProfile = MutableStateFlow(NetworkProfile.STANDARD_4G)
    val keeperStates = mutableListOf<Boolean>()
    val locations = LiveLocationRepository(
        messages = messages,
        messageDao = db.messageDao(),
        meta = db.dbMetaDao(),
        outbox = outbox,
        addressing = addressing,
        thumbnails = MapThumbnails(Files.createTempDirectory("maps").toFile(), dispatchers),
        source = locationSource,
        profile = networkProfile,
        batteryLow = MutableStateFlow(false),
        keeper = { keeperStates += it },
        clock = clock,
        scope = parkedScope,
    )
    val calendar = CalendarRepository(messages, db.chatDao(), db.dbMetaDao(), outbox, addressing, self, clock)

    /** Whether this user's read-receipt privacy rule lets story authors see their views. */
    var storyViewReceipts = true
    val storyDir: File = Files.createTempDirectory("stories").toFile()
    val stories = StoryRepository(
        transaction = tx,
        stories = db.storyDao(),
        users = db.userDao(),
        outbox = outbox,
        distributions = storyDistributions,
        audiences = StoryAudienceResolver(db.userDao(), db.storyDao()),
        transfer = network.media.asTransfer,
        privacy = { _, _ -> storyViewReceipts },
        files = StoryFiles(storyDir),
        ulids = ulids,
        clock = clock,
        self = self,
        dispatchers = dispatchers,
    )
    var extraHandlers: Set<GroupEventHandler> = emptySet()

    /** This account's "Add me to groups" setting. */
    var groupAdds = AudienceRule.Everyone
    val applier by lazy {
        GroupEventApplier(
            db.groupDao(),
            db.chatDao(),
            db.userDao(),
            db.communityDao(),
            avatars,
            distributor,
            hlc,
            self,
            scope,
            extraHandlers + AdminLogEventHandler(adminLog) + GroupInviteEventHandler(invites),
            db.messageDao(),
            GroupAddPolicy(
                db.userDao(),
                db.dbMetaDao(),
                { PrivacyPreferences(mapOf(PrivacySetting.GroupAdd to AudienceSetting(groupAdds))) },
                { address },
            ),
            events,
        )
    }
    val inbound by lazy {
        PowerFeaturesInboundApplier(
            ContentApplier(
                db.chatDao(),
                db.userDao(),
                db.messageDao(),
                CrdtOperationApplier(
                    db.messageDao(), db.reactionDao(), db.pollDao(), db.checklistDao(), hlc, db.pinDao(), db.chatDao(), db.groupDao(),
                ),
                polls = db.pollDao(),
            ) { userId },
            applier,
            listOf(
                StoryInterceptor(stories),
                ChannelEventInterceptor(channels),
                LiveLocationInterceptor(locations),
                CalendarRsvpInterceptor(calendar),
                GroupPostingInterceptor(db.groupDao()),
            ),
            listOf(EveryoneMentionFilter(db.groupDao())),
        )
    }

    /** Opening outcomes in arrival order (reason codes for failures), for assertions. */
    val opened = mutableListOf<Opened>()

    init {
        runBlocking { LocalKeyBootstrapper(identity, preKeys, clock).bootstrap(10) }
    }

    /** Opens a pairwise session to [peer] (as a fetched prekey bundle would) and confirms it with one round trip. */
    suspend fun connect(
        peer: ProtocolAddress,
        peerSessions: SessionManager,
        peerIdentity: PersistentIdentityStore,
        peerPreKeys: PersistentPreKeyStore,
    ) {
        if (sessions.hasSession(peer)) return
        sessions.processPreKeyBundle(peer, PreKeyBundleFactory(peerIdentity, peerPreKeys).create(peer.deviceId))
        peerSessions.decrypt(address, sessions.encrypt(peer, "hello".toByteArray()).serialize())
    }

    suspend fun receive(envelope: EncryptedMessage): Boolean {
        val result = opener.open(envelope)
        opened += result
        val items = when (result) {
            is Opened.Decrypted -> listOf(result)
            is Opened.Burst -> result.items
            is Opened.Failed -> return false
        }
        return tx { inbound.order(items).count { inbound.apply(it, network.now()) } } > 0
    }

    /** Queues a plain group text through the real outbox (Sender-Key sealed because it carries the group id). */
    suspend fun sendGroupText(groupId: Ulid, text: String): Ulid = sendGroupContent(
        groupId,
        content {
            this.text = text
            sentAt = clock.nowMillis()
        },
    )

    /** Queues arbitrary content as a group message, bypassing every local check (a modified client). */
    suspend fun sendGroupContent(groupId: Ulid, content: Content): Ulid {
        val entry = outbox.newOperation(
            kind = OutboxKind.MESSAGE,
            chatId = groupId,
            targetMessageId = null,
            recipients = groups.recipients(groupId),
            content = content.toByteArray(),
            groupId = groupId,
        )
        outbox.enqueue(entry)
        return entry.id
    }

    suspend fun cipher() = crypto.cipher()

    /** Reasons of envelopes that could not be used (an installed SKDM is a success, not a failure). */
    fun failures(): List<String> =
        opened.filterIsInstance<Opened.Failed>().map { it.reason }.filter { it != SenderKeyEnvelopeOpener.REASON_APPLIED }
}

/**
 * Stand-in for the tus media service plus the `:core:media` chunk cipher: objects are kept under random ULID ids and
 * keys; a download must present the right key and length. [online] = false makes every transfer fail like a 2G drop.
 */
class SimMediaServer {
    var online = true

    /** Runs while an upload is in flight. */
    var beforeUpload: (suspend () -> Unit)? = null
    private val objects = HashMap<String, Pair<ByteArray, ByteArray>>()
    private val ids = UlidGenerator(FakeClock())
    val uploads = mutableListOf<String>()

    /** Every object fetched, by media id (prefetch budgets are asserted on it). */
    val downloads = mutableListOf<String>()

    suspend fun upload(file: File): StoryMediaPointer {
        if (!online) throw java.io.IOException("offline")
        beforeUpload?.invoke()
        val bytes = file.readBytes()
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val id = ids.next().toString()
        objects[id] = key to bytes
        uploads += id
        return StoryMediaPointer(id, key, bytes.size.toLong(), java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    suspend fun download(pointer: StoryMediaPointer, target: File) {
        if (!online) throw java.io.IOException("offline")
        val (key, bytes) = objects[pointer.mediaId] ?: throw java.io.IOException("no such object")
        if (!key.contentEquals(pointer.mediaKey) || bytes.size.toLong() != pointer.sizeBytes) throw java.io.IOException("wrong key")
        downloads += pointer.mediaId
        target.writeBytes(bytes)
    }
}

private val SimMediaServer.asTransfer: StoryMediaTransfer
    get() = object : StoryMediaTransfer {
        override suspend fun upload(file: File) = this@asTransfer.upload(file)

        override suspend fun download(pointer: StoryMediaPointer, target: File) = this@asTransfer.download(pointer, target)
    }

/** Scripted positions: [current] answers one-shot requests, [emit] drives the continuous stream. */
class FakeLocationSource : LocationSource {
    var granted = true
    var current: LocationFix? = null
    val requested = mutableListOf<LocationCadence>()
    private val stream = MutableSharedFlow<LocationFix>(replay = 1)

    override fun hasPermission(): Boolean = granted

    override suspend fun current(): LocationFix? = current.takeIf { granted }

    override fun updates(cadence: LocationCadence): Flow<LocationFix> {
        requested += cadence
        return stream
    }

    suspend fun emit(fix: LocationFix) = stream.emit(fix)
}

/** How long a device's background group work may take before a test fails instead of hanging. */
private const val IDLE_TIMEOUT_MS = 60_000L
