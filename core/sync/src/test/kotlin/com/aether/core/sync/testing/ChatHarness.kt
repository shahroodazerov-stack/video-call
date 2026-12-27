package com.aether.core.sync.testing

import androidx.work.OneTimeWorkRequest
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.database.AetherDatabase
import com.aether.core.database.prefs.JsonPreferencesStore
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.sync.chat.ChatAddressing
import com.aether.core.sync.chat.ExpirationScheduler
import com.aether.core.sync.chat.MessageDispatcher
import com.aether.core.sync.chat.OutgoingGuard
import com.aether.core.sync.chat.ResolvedChatPrivacy
import com.aether.core.sync.chat.RoomChatRepository
import com.aether.core.sync.chat.RoomMessageRepository
import com.aether.core.sync.chat.ScheduledSendScheduler
import com.aether.core.sync.chat.SecureFileShredder
import com.aether.core.sync.chat.WorkTimer
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.crdt.LocalOperations
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.PassThroughSealer
import com.aether.core.sync.selfsync.AccountStateSync
import com.aether.core.sync.selfsync.ChatRefs
import com.aether.core.sync.selfsync.SyncedBlockList
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Records every timer the chat schedulers arm (instead of WorkManager). */
class RecordingTimer : WorkTimer {
    val armed = mutableListOf<Pair<String, Long>>()

    override fun armAt(uniqueName: String, delayMillis: Long, request: (Long) -> OneTimeWorkRequest) {
        armed += uniqueName to delayMillis
    }
}

/** The real chat data layer (Room + outbox + CRDT + schedulers) on an in-memory database, without a network. */
class ChatHarness(
    val clock: FakeClock = FakeClock(),
    guard: (AetherDatabase) -> OutgoingGuard = { OutgoingGuard.ALLOW_ALL },
) : AutoCloseable {
    val fx = Fixtures(clock)
    val db: AetherDatabase = inMemoryDatabase(clock)
    val hlc = HybridLogicalClock(clock)
    val dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined)
    val timer = RecordingTimer()
    private val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefsDir: File = Files.createTempDirectory("chat-prefs").toFile()
    val privacyPreferences = PrivacyPreferencesRepository(
        JsonPreferencesStore.create(
            file = { File(prefsDir, "privacy.json") },
            serializer = PrivacyPreferences.serializer(),
            defaultValue = PrivacyPreferences(),
            scope = prefsScope,
            tag = "test",
            sanitize = PrivacyPreferences::sanitized,
        ),
    )
    private val credentials = object : DeviceCredentials {
        override suspend fun userId(): Ulid = Ulid.parse(Fixtures.SELF)

        override suspend fun deviceId(): Int = 1

        override suspend fun sign(message: ByteArray): ByteArray = ByteArray(0)
    }
    val transactions = TestTransactions(db)
    val outbox = OutboxProcessor(
        transactions, db.outboxDao(), db.messageDao(), hlc, PassThroughSealer(),
        { _, _ -> error("no network in chat tests") }, clock, dispatchers,
    )
    val addressing = ChatAddressing(db.chatDao(), db.groupDao(), credentials)
    val operations = LocalOperations(
        transactions, hlc, outbox, db.messageDao(), db.reactionDao(), db.pinDao(), db.chatDao(),
    ) { Fixtures.SELF }
    val dispatcher = MessageDispatcher(db.messageDao(), db.chatDao(), outbox, addressing, transactions, hlc, clock, dispatchers)
    val shredder = SecureFileShredder(db.attachmentDao(), dispatchers)
    val scheduled = ScheduledSendScheduler(db.messageDao(), dispatcher, timer, clock, dispatchers, transactions)
    val expirations = ExpirationScheduler(db.messageDao(), shredder, timer, clock, dispatchers)
    val privacy = ResolvedChatPrivacy(privacyPreferences)

    val accountState = AccountStateSync(
        transactions,
        hlc,
        outbox,
        db.chatDao(),
        ChatRefs(db.chatDao(), db.groupDao()),
        db.draftDao(),
        db.starDao(),
        db.folderDao(),
    )

    val blocks = SyncedBlockList(transactions, hlc, outbox, db.userDao(), db.dbMetaDao())

    /** Attachment ids whose upload a retry restarted (in order). */
    val restartedUploads = mutableListOf<Ulid>()

    val messages = RoomMessageRepository(
        transaction = transactions,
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
        shredder = shredder,
        clock = clock,
        dispatchers = dispatchers,
        accountState = accountState,
        receipts = db.readReceiptDao(),
        guard = guard(db),
        uploads = { ids -> synchronized(restartedUploads) { restartedUploads += ids } },
    )

    val chats = RoomChatRepository(
        chats = db.chatDao(),
        users = db.userDao(),
        groups = db.groupDao(),
        drafts = db.draftDao(),
        pins = db.pinDao(),
        messages = db.messageDao(),
        outbox = outbox,
        addressing = addressing,
        expirations = expirations,
        privacy = privacy,
        clock = clock,
        dispatchers = dispatchers,
        accountState = accountState,
        operations = operations,
        ulids = fx.ulids,
        blocks = blocks,
    )

    override fun close() {
        db.close()
        prefsScope.cancel()
        prefsDir.deleteRecursively()
    }
}

/** A local, already-decrypted image attachment of [messageId] stored at [path]. */
fun ChatHarness.attachmentFor(messageId: Ulid, path: String) = com.aether.core.database.entity.AttachmentEntity(
    id = fx.ulids.next(),
    messageId = messageId,
    kind = com.aether.core.database.model.AttachmentKind.IMAGE,
    mimeType = "image/webp",
    sizeBytes = File(path).length(),
    localPath = path,
    transferState = com.aether.core.database.model.TransferState.UPLOADED,
    remoteId = fx.ulids.next().toString(),
    createdAt = fx.now(),
    updatedAt = fx.now(),
)
