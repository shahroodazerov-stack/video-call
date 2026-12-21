package com.aether.core.sync.chat

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.media.MediaRetention
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.ChecklistDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.OutboxDao
import com.aether.core.database.dao.PollDao
import com.aether.core.database.dao.ReactionDao
import com.aether.core.database.dao.StarDao
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ChecklistItemEntity
import com.aether.core.database.entity.ContactCardEntity
import com.aether.core.database.entity.MentionEntity
import com.aether.core.database.entity.MessageEditEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.MessageLocationEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.relation.MessageBundle
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.proto.wire.ChecklistOp
import com.aether.core.sync.crdt.CrdtOperationApplier
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.crdt.LocalOperations
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.selfsync.AccountStateSync
import java.io.File
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Offline-first message store for the conversation UI. Every read is a Room `Flow`/`PagingSource`; every write lands
 * in the database (and, for wire operations, the outbox) in one transaction before anything touches the network.
 */
interface MessageRepository {
    fun timeline(chatId: Ulid, initialPosition: Int? = null): Flow<PagingData<MessageWithRelations>>

    fun thread(chatId: Ulid, rootId: Ulid): Flow<PagingData<MessageWithRelations>>

    fun starred(): Flow<PagingData<MessageWithRelations>>

    fun sharedMedia(chatId: Ulid, types: List<MessageType>): Flow<PagingData<MessageWithRelations>>

    fun observeMessage(id: Ulid): Flow<MessageWithRelations?>

    fun observeScheduled(chatId: Ulid): Flow<List<MessageWithRelations>>

    fun observeEditHistory(id: Ulid): Flow<List<MessageEditEntity>>

    fun observeReactions(id: Ulid): Flow<List<ReactionEntity>>

    /** Thread root id → distinct repliers, most recent first (Phase 106). */
    fun observeThreadParticipants(chatId: Ulid): Flow<Map<Ulid, List<String>>>

    /** Zero-based index of [id] in timeline order (newest first). */
    suspend fun timelinePositionOf(id: Ulid): Int

    /** Number of timeline messages newer than [after] (position of the unread divider). */
    suspend fun countNewerThan(chatId: Ulid, after: Instant): Int

    suspend fun send(chatId: Ulid, content: OutgoingContent, options: SendOptions = SendOptions()): SendResult

    suspend fun react(chatId: Ulid, messageId: Ulid, emoji: String, remove: Boolean)

    suspend fun edit(chatId: Ulid, messageId: Ulid, newText: String): EditResult

    suspend fun revoke(chatId: Ulid, messageId: Ulid): Boolean

    suspend fun deleteForMe(ids: List<Ulid>)

    suspend fun setStarred(ids: List<Ulid>, starred: Boolean)

    /** Pins (≤5 per chat, oldest evicted) and returns evicted ids. */
    suspend fun pin(chatId: Ulid, messageId: Ulid): List<Ulid>

    suspend fun unpin(chatId: Ulid, messageId: Ulid)

    suspend fun forward(messageIds: List<Ulid>, targetChatIds: List<Ulid>, hideSender: Boolean): ForwardResult

    suspend fun vote(chatId: Ulid, pollId: Ulid, options: Set<Int>): Boolean

    suspend fun closePoll(pollId: Ulid)

    suspend fun addChecklistItem(chatId: Ulid, checklistId: Ulid, text: String): Ulid?

    suspend fun setChecklistItemChecked(chatId: Ulid, checklistId: Ulid, itemId: Ulid, checked: Boolean)

    suspend fun removeChecklistItem(chatId: Ulid, checklistId: Ulid, itemId: Ulid)

    /** Closes a view-once message: body/media rows wiped, decrypted files shredded. */
    suspend fun consumeViewOnce(id: Ulid)

    suspend fun reschedule(id: Ulid, at: Instant)

    suspend fun editScheduled(id: Ulid, text: String)

    suspend fun sendScheduledNow(id: Ulid)

    suspend fun retry(id: Ulid)
}

@Singleton
class RoomMessageRepository @Inject constructor(
    private val transaction: DatabaseTransactionRunner,
    private val messages: MessageDao,
    private val chats: ChatDao,
    private val reactions: ReactionDao,
    private val stars: StarDao,
    private val polls: PollDao,
    private val checklists: ChecklistDao,
    private val outbox: OutboxProcessor,
    private val outboxRows: OutboxDao,
    private val operations: LocalOperations,
    private val hlc: HybridLogicalClock,
    private val addressing: ChatAddressing,
    private val dispatcher: MessageDispatcher,
    private val scheduled: ScheduledSendScheduler,
    private val shredder: SecureFileShredder,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val accountState: AccountStateSync,
    /** Group permissions and Slow Mode (Phase 111); bound by the groups data module. */
    private val guard: OutgoingGuard = OutgoingGuard.ALLOW_ALL,
    /** Restarts uploads when a media message whose upload failed is retried; bound in `:app`. */
    private val uploads: AttachmentUploads = AttachmentUploads.NONE,
) : MessageRepository {
    private val pagingConfig = PagingConfig(
        pageSize = PAGE_SIZE,
        prefetchDistance = PREFETCH,
        initialLoadSize = INITIAL_LOAD,
        enablePlaceholders = false,
    )

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    override fun timeline(chatId: Ulid, initialPosition: Int?): Flow<PagingData<MessageWithRelations>> {
        val key = initialPosition?.let { (it - INITIAL_LOAD / 2).coerceAtLeast(0) }
        return Pager(pagingConfig, initialKey = key) { messages.pagingSource(chatId) }.flow
    }

    override fun thread(chatId: Ulid, rootId: Ulid): Flow<PagingData<MessageWithRelations>> =
        Pager(pagingConfig) { messages.threadPagingSource(chatId, rootId) }.flow

    override fun starred(): Flow<PagingData<MessageWithRelations>> = Pager(pagingConfig) { stars.starredPagingSource() }.flow

    override fun sharedMedia(chatId: Ulid, types: List<MessageType>): Flow<PagingData<MessageWithRelations>> =
        Pager(pagingConfig) { messages.mediaPagingSource(chatId, types) }.flow

    override fun observeMessage(id: Ulid): Flow<MessageWithRelations?> = messages.observe(id)

    override fun observeScheduled(chatId: Ulid): Flow<List<MessageWithRelations>> = messages.observeScheduled(chatId)

    override fun observeEditHistory(id: Ulid): Flow<List<MessageEditEntity>> = messages.observeEditHistory(id)

    override fun observeReactions(id: Ulid): Flow<List<ReactionEntity>> = reactions.observeForMessage(id)

    override fun observeThreadParticipants(chatId: Ulid): Flow<Map<Ulid, List<String>>> =
        messages.observeThreadParticipants(chatId).map { rows -> rows.groupBy({ it.rootId }, { it.userId }) }

    override suspend fun timelinePositionOf(id: Ulid): Int = withContext(dispatchers.io) { messages.timelinePositionOf(id) }

    override suspend fun countNewerThan(
        chatId: Ulid,
        after: Instant,
    ): Int = withContext(dispatchers.io) { messages.countNewerThan(chatId, after) }

    override suspend fun send(chatId: Ulid, content: OutgoingContent, options: SendOptions): SendResult = withContext(dispatchers.io) {
        val chat = requireNotNull(chats.get(chatId)) { "unknown chat" }
        val id = hlc.nextOperationId()
        val at = now()
        val self = addressing.selfUserId()
        val verdict = guard.check(chatId, content, at)
        val throttledUntil = (verdict as? OutgoingGuard.Verdict.Delayed)?.notBefore
        val scheduleAt = listOfNotNull(options.scheduleAt, throttledUntil).maxOrNull()?.takeIf { it.isAfter(at) }
        val denied = verdict is OutgoingGuard.Verdict.Denied
        val base = MessageEntity(
            id = id,
            chatId = chatId,
            senderUserId = self,
            isOutgoing = true,
            type = MessageType.TEXT,
            status = when {
                denied -> MessageStatus.FAILED
                scheduleAt != null -> MessageStatus.SCHEDULED
                else -> MessageStatus.QUEUED
            },
            timestamp = at,
            replyToMessageId = options.replyToMessageId,
            threadRootId = options.threadRootId,
            expireTimerSeconds = chat.disappearingTimerSeconds,
            isViewOnce = options.viewOnce,
            isSilent = options.silent,
            scheduledAt = scheduleAt,
            hlc = HybridLogicalClock.of(id),
        )
        val draft = compose(base, content, self, at)
        val replyTo = options.replyToMessageId?.let { messages.get(it) }
        val needsUpload = draft.bundle.attachments.filter { it.remoteId == null }
        val immediate = !denied && scheduleAt == null && needsUpload.isEmpty()
        val entry = if (immediate) dispatcher.entryFor(draft.bundle, replyTo, draft.poll) else null
        transaction {
            if (entry != null) messages.insertOutgoing(draft.bundle, entry) else messages.insertBundle(draft.bundle)
            if (scheduleAt == null && entry == null) messages.updateChatSummary(chatId, id, at)
            val poll = draft.poll
            if (draft.pollEntity != null && poll != null) polls.create(draft.pollEntity, poll.options)
            if (draft.checklist.isNotEmpty()) checklists.merge(draft.checklist)
        }
        if (entry != null) outbox.wake()
        if (denied) return@withContext SendResult(id, emptyList())
        if (draft.checklist.isNotEmpty()) queueChecklistItems(chatId, id, draft.checklist)
        if (scheduleAt != null) scheduled.rearm()
        SendResult(id, needsUpload.map { it.id })
    }

    private class Composed(
        val bundle: MessageBundle,
        val poll: OutgoingPoll? = null,
        val pollEntity: PollEntity? = null,
        val checklist: List<ChecklistItemEntity> = emptyList(),
    )

    private fun compose(base: MessageEntity, content: OutgoingContent, self: String, at: Instant): Composed = when (content) {
        is OutgoingContent.Text -> {
            val mentions = Mentions.forBody(content.text, content.mentions).map { MentionEntity(base.id, it.userId, it.start, it.length) }
            Composed(MessageBundle(base.copy(type = MessageType.TEXT, body = content.text.trim()), mentions = mentions))
        }
        is OutgoingContent.Media -> {
            val attachments = content.attachments.mapIndexed { index, prepared -> prepared.toEntity(base.id, index, at) }
            val message = base.copy(
                type = ChatContentCodec.messageTypeFor(attachments),
                body = content.caption?.trim()?.takeIf { it.isNotEmpty() },
            )
            Composed(MessageBundle(message, attachments = attachments))
        }
        is OutgoingContent.Location -> {
            val location = MessageLocationEntity(
                messageId = base.id,
                latitude = content.latitude,
                longitude = content.longitude,
                accuracyMeters = content.accuracyMeters,
                label = content.label,
                address = content.address,
                mapThumbnailPath = content.mapThumbnailPath,
                isLive = content.liveUntil != null,
                liveUntil = content.liveUntil,
                updatedAt = at,
            )
            val type = if (content.liveUntil != null) MessageType.LIVE_LOCATION else MessageType.LOCATION
            Composed(MessageBundle(base.copy(type = type, body = null), location = location))
        }
        is OutgoingContent.Contact -> {
            val card = ContactCardEntity(
                messageId = base.id,
                position = 0,
                displayName = content.displayName,
                vcard = VCard.build(content.displayName, content.phoneNumbers, content.emails, content.organization),
                aetherUserId = content.aetherUserId,
            )
            Composed(MessageBundle(base.copy(type = MessageType.CONTACT_CARD, body = null), contactCards = listOf(card)))
        }
        is OutgoingContent.Poll -> {
            val pollId = hlc.nextOperationId()
            val poll = OutgoingPoll(
                pollId = pollId,
                question = content.question.trim(),
                options = content.options.map { it.trim() },
                multipleChoice = content.multipleChoice && content.correctOptionIndex == null,
                anonymous = content.anonymous,
                correctOptionIndex = content.correctOptionIndex,
                explanation = content.explanation?.trim()?.takeIf { it.isNotEmpty() },
            )
            val entity = PollEntity(
                id = pollId,
                messageId = base.id,
                question = poll.question,
                isMultipleChoice = content.multipleChoice && content.correctOptionIndex == null,
                isAnonymous = content.anonymous,
                isQuiz = content.correctOptionIndex != null,
                correctOptionIndex = content.correctOptionIndex,
                explanation = content.explanation?.trim()?.takeIf { it.isNotEmpty() },
                createdAt = at,
            )
            Composed(MessageBundle(base.copy(type = MessageType.POLL, body = poll.question)), poll, entity)
        }
        is OutgoingContent.Event -> {
            val ics = com.aether.core.sync.share.Ics.build(content.event, at)
            Composed(MessageBundle(base.copy(type = MessageType.CALENDAR_EVENT, body = ics)))
        }
        is OutgoingContent.Checklist -> {
            val items = content.items.map { it.trim() }.filter { it.isNotEmpty() }.mapIndexed { index, text ->
                val wireId = index + 1
                ChecklistItemEntity(
                    id = CrdtOperationApplier.itemUlid(base.id, wireId),
                    messageId = base.id,
                    text = text,
                    textHlc = base.hlc,
                    position = CrdtOperationApplier.position(wireId),
                    positionHlc = base.hlc,
                    createdBy = self,
                    createdAt = at,
                )
            }
            Composed(MessageBundle(base.copy(type = MessageType.CHECKLIST, body = content.title.trim())), checklist = items)
        }
    }

    private fun PreparedAttachment.toEntity(messageId: Ulid, position: Int, at: Instant) = AttachmentEntity(
        id = hlc.nextOperationId(),
        messageId = messageId,
        position = position,
        kind = kind,
        mimeType = mimeType,
        fileName = fileName,
        sizeBytes = sizeBytes,
        width = width,
        height = height,
        durationMs = durationMs,
        pageCount = pageCount,
        thumbHash = thumbHash?.toImmutableBytes(),
        waveform = waveform?.toImmutableBytes(),
        localPath = localPath,
        microPreviewPath = microPreviewPath,
        transferState = TransferState.PENDING_UPLOAD,
        isHd = isHd,
        createdAt = at,
        updatedAt = at,
    )

    private suspend fun queueChecklistItems(chatId: Ulid, checklistId: Ulid, items: List<ChecklistItemEntity>) {
        val route = addressing.route(chatId)
        items.forEach { item ->
            val opId = hlc.nextOperationId()
            val body = ChatContentCodec.checklist(
                checklistId,
                ChecklistOp.Op.ADD_ITEM,
                wireItemId(item.id),
                item.text,
                HybridLogicalClock.of(opId),
            )
            outbox.enqueue(outbox.newOperation(
                OutboxKind.CHECKLIST_OP,
                chatId,
                checklistId,
                route.recipients,
                body,
                route.groupId,
                operationId = opId,
            ))
        }
    }

    override suspend fun react(chatId: Ulid, messageId: Ulid, emoji: String, remove: Boolean) {
        val route = addressing.route(chatId)
        operations.react(chatId, messageId, emoji, route.recipients, remove, route.groupId)
    }

    override suspend fun edit(chatId: Ulid, messageId: Ulid, newText: String): EditResult {
        val current = withContext(dispatchers.io) { messages.get(messageId) } ?: return EditResult.NOT_EDITABLE
        val text = newText.trim()
        if (!current.isOutgoing || current.isRevoked || current.body == null) return EditResult.NOT_EDITABLE
        if (!MessageRules.canEdit(isOutgoing = true, isRevoked = false, sentAt = current.timestamp, now = now(), hasText = true)) {
            return EditResult.WINDOW_EXPIRED
        }
        if (text.isEmpty() || text == current.body) return EditResult.UNCHANGED
        val route = addressing.route(chatId)
        return if (operations.edit(
                chatId,
                messageId,
                text,
                route.recipients,
                route.groupId,
            )) EditResult.APPLIED else EditResult.NOT_EDITABLE
    }

    override suspend fun revoke(chatId: Ulid, messageId: Ulid): Boolean {
        val files = withContext(dispatchers.io) { messages.getWithRelations(messageId) }
            ?.takeIf { it.message.isOutgoing }
            ?.attachments?.flatMap { listOfNotNull(it.localPath, it.microPreviewPath) }
            ?: return false
        val route = addressing.route(chatId)
        val revoked = operations.revoke(chatId, messageId, route.recipients, route.groupId)
        if (revoked) shredder.shred(files)
        return revoked
    }

    override suspend fun deleteForMe(ids: List<Ulid>) {
        val purge = withContext(dispatchers.io) {
            transaction {
                ids.forEach { outboxRows.cancel(it, OutboxKind.MESSAGE) }
                messages.deleteForMe(ids).also { accountState.queueDeleteForMe(ids) }
            }
        }
        shredder.shred(purge.localFiles)
        scheduled.rearm()
    }

    /** Stars follow the user to their other devices (Phase 166). */
    override suspend fun setStarred(ids: List<Ulid>, starred: Boolean) = withContext(dispatchers.io) {
        accountState.setStarred(ids, starred, now())
    }

    override suspend fun pin(chatId: Ulid, messageId: Ulid): List<Ulid> {
        val route = addressing.route(chatId)
        return operations.pin(chatId, messageId, route.recipients, route.groupId)
    }

    override suspend fun unpin(chatId: Ulid, messageId: Ulid) {
        val route = addressing.route(chatId)
        operations.unpin(chatId, messageId, route.recipients, route.groupId)
    }

    override suspend fun forward(messageIds: List<Ulid>, targetChatIds: List<Ulid>, hideSender: Boolean): ForwardResult {
        val originals = withContext(dispatchers.io) { messageIds.mapNotNull { messages.getWithRelations(it) } }
            .filter { !it.message.isRevoked && !it.message.isViewOnce }
            .sortedBy { it.message.timestamp }
        val created = mutableListOf<Ulid>()
        val uploads = mutableListOf<Ulid>()
        val self = addressing.selfUserId()
        targetChatIds.forEach { target ->
            val timer = withContext(dispatchers.io) { chats.get(target) }?.disappearingTimerSeconds
            originals.forEach { original ->
                val at = now()
                val id = hlc.nextOperationId()
                val message = original.message.copy(
                    localId = 0,
                    id = id,
                    chatId = target,
                    senderUserId = self,
                    senderDeviceId = null,
                    isOutgoing = true,
                    status = MessageStatus.QUEUED,
                    timestamp = at,
                    serverTimestamp = null,
                    receivedAt = null,
                    replyToMessageId = null,
                    threadRootId = null,
                    threadReplyCount = 0,
                    lastThreadReplyAt = null,
                    forwardCount = if (hideSender) 0 else original.message.forwardCount + 1,
                    editedAt = null,
                    editVersion = 0,
                    expireTimerSeconds = timer,
                    expiresAt = null,
                    isSilent = false,
                    scheduledAt = null,
                    viewCount = 0,
                    hlc = HybridLogicalClock.of(id),
                )
                val attachments = original.orderedAttachments.map { a ->
                    // An upload near the end of its server retention would reach the recipient already gone: send the
                    // local copy again instead (a fresh upload under a fresh key).
                    val reupload = a.remoteId != null && !MediaRetention.isReusable(a.remoteId, at.toEpochMilli()) &&
                        withContext(dispatchers.io) { a.localPath?.let { File(it).isFile } == true }
                    val remoteId = if (reupload) null else a.remoteId
                    a.copy(
                        id = hlc.nextOperationId(),
                        messageId = id,
                        remoteId = remoteId,
                        mediaKey = if (reupload) null else a.mediaKey,
                        transferState = if (remoteId != null) TransferState.UPLOADED else TransferState.PENDING_UPLOAD,
                        transferredBytes = 0,
                        createdAt = at,
                        updatedAt = at,
                    )
                }
                val bundle = MessageBundle(
                    message = message,
                    attachments = attachments,
                    location = original.location?.copy(messageId = id, isLive = false, liveUntil = null, updatedAt = at),
                    contactCards = original.contactCards.map { it.copy(messageId = id) },
                )
                val pending = attachments.filter { it.remoteId == null }
                val entry = if (pending.isEmpty()) dispatcher.entryFor(bundle, null, null) else null
                withContext(dispatchers.io) {
                    transaction {
                        if (entry != null) {
                            messages.insertOutgoing(bundle, entry)
                        } else {
                            messages.insertBundle(bundle)
                            messages.updateChatSummary(target, id, at)
                        }
                    }
                }
                created += id
                uploads += pending.map { it.id }
            }
        }
        outbox.wake()
        return ForwardResult(created, uploads)
    }

    override suspend fun vote(chatId: Ulid, pollId: Ulid, options: Set<Int>): Boolean {
        val opId = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(opId)
        val self = addressing.selfUserId()
        val route = addressing.route(chatId)
        val poll = withContext(dispatchers.io) { polls.get(pollId) } ?: return false
        if (poll.isQuiz) {
            // A quiz answer is final: the correct option is revealed right after voting.
            val voted = withContext(dispatchers.io) { messages.getWithRelations(poll.messageId) }?.poll?.choicesOf(self).orEmpty()
            if (voted.isNotEmpty() || options.size != 1) return false
        }
        val body = ChatContentCodec.vote(pollId, options)
        return withContext(dispatchers.io) {
            transaction {
                val applied = polls.castVote(
                    pollId,
                    self,
                    options,
                    Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp)),
                    stamp,
                    pending = true,
                )
                if (applied) {
                    outbox.enqueue(outbox.newOperation(
                        OutboxKind.POLL_VOTE,
                        chatId,
                        poll.messageId,
                        route.recipients,
                        body,
                        route.groupId,
                        operationId = opId,
                    ))
                }
                applied
            }
        }
    }

    override suspend fun closePoll(pollId: Ulid) {
        withContext(dispatchers.io) { polls.close(pollId, now()) }
    }

    override suspend fun addChecklistItem(chatId: Ulid, checklistId: Ulid, text: String): Ulid? {
        val trimmed = text.trim().takeIf { it.isNotEmpty() } ?: return null
        val checklist = withContext(dispatchers.io) { messages.get(checklistId) } ?: return null
        val opId = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(opId)
        val wireId = ChecklistIds.nextWireId(
            checklist.timestamp.toEpochMilli(),
            HybridLogicalClock.physicalMillis(stamp),
            addressing.selfUserId(),
        ) { candidate ->
            checklists.get(CrdtOperationApplier.itemUlid(checklistId, candidate)) != null
        }
        val item = ChecklistItemEntity(
            id = CrdtOperationApplier.itemUlid(checklistId, wireId),
            messageId = checklistId,
            text = trimmed,
            textHlc = stamp,
            position = CrdtOperationApplier.position(wireId),
            positionHlc = stamp,
            createdBy = addressing.selfUserId(),
            createdAt = now(),
        )
        applyChecklistOp(chatId, checklistId, item, ChecklistOp.Op.ADD_ITEM, wireId, trimmed, opId)
        return item.id
    }

    override suspend fun setChecklistItemChecked(chatId: Ulid, checklistId: Ulid, itemId: Ulid, checked: Boolean) {
        val current = withContext(dispatchers.io) { checklists.get(itemId) } ?: return
        val opId = hlc.nextOperationId()
        val stamp = HybridLogicalClock.of(opId)
        val update = current.copy(isChecked = checked, checkedBy = addressing.selfUserId(), checkedHlc = stamp)
        val op = if (checked) ChecklistOp.Op.CHECK else ChecklistOp.Op.UNCHECK
        applyChecklistOp(chatId, checklistId, update, op, wireItemId(itemId), "", opId)
    }

    override suspend fun removeChecklistItem(chatId: Ulid, checklistId: Ulid, itemId: Ulid) {
        val current = withContext(dispatchers.io) { checklists.get(itemId) } ?: return
        val opId = hlc.nextOperationId()
        val update = current.copy(isDeleted = true, deletedHlc = HybridLogicalClock.of(opId))
        applyChecklistOp(chatId, checklistId, update, ChecklistOp.Op.REMOVE_ITEM, wireItemId(itemId), "", opId)
    }

    private suspend fun applyChecklistOp(
        chatId: Ulid,
        checklistId: Ulid,
        item: ChecklistItemEntity,
        op: ChecklistOp.Op,
        wireId: Int,
        text: String,
        opId: Ulid,
    ) {
        val route = addressing.route(chatId)
        val body = ChatContentCodec.checklist(checklistId, op, wireId, text, HybridLogicalClock.of(opId))
        withContext(dispatchers.io) {
            transaction {
                checklists.merge(listOf(item))
                outbox.enqueue(outbox.newOperation(
                    OutboxKind.CHECKLIST_OP,
                    chatId,
                    checklistId,
                    route.recipients,
                    body,
                    route.groupId,
                    operationId = opId,
                ))
            }
        }
    }

    override suspend fun consumeViewOnce(id: Ulid) {
        val purge = withContext(dispatchers.io) { messages.consumeViewOnce(id, now()) }
        shredder.shred(purge.localFiles)
    }

    override suspend fun reschedule(id: Ulid, at: Instant) {
        require(at.isAfter(now())) { "schedule time must be in the future" }
        withContext(dispatchers.io) {
            val message = messages.get(id)?.takeIf { it.scheduledAt != null } ?: return@withContext
            messages.upsert(message.copy(scheduledAt = at))
        }
        scheduled.rearm()
    }

    override suspend fun editScheduled(id: Ulid, text: String) {
        val trimmed = text.trim().takeIf { it.isNotEmpty() } ?: return
        withContext(dispatchers.io) {
            val message = messages.get(id)?.takeIf { it.scheduledAt != null } ?: return@withContext
            messages.upsert(message.copy(body = trimmed))
        }
    }

    override suspend fun sendScheduledNow(id: Ulid) {
        scheduled.release(id)
    }

    override suspend fun retry(id: Ulid) {
        val failed = withContext(dispatchers.io) {
            messages.getWithRelations(id)?.takeIf { it.message.isOutgoing && it.message.status == MessageStatus.FAILED }
        } ?: return
        // Attachments that never reached the server upload again first; the message leaves once they are UPLOADED.
        failed.attachments.filter { it.remoteId == null }.map { it.id }.takeIf { it.isNotEmpty() }?.let { uploads.restart(it) }
        val requeued = withContext(dispatchers.io) {
            transaction {
                val message = messages.get(id)?.takeIf { it.isOutgoing && it.status == MessageStatus.FAILED } ?: return@transaction false
                messages.setStatus(message.id, MessageStatus.QUEUED)
                outboxRows.retryNow(id, now())
                true
            }
        }
        if (requeued) {
            dispatcher.dispatch(id)
            outbox.wake()
        }
    }

    /** The 32-bit wire id embedded in the last 4 bytes of a checklist item ULID. */
    private fun wireItemId(itemId: Ulid): Int {
        val bytes = itemId.toBytes()
        var value = 0
        for (i in Ulid.BYTES - Int.SIZE_BYTES until Ulid.BYTES) value = (value shl Byte.SIZE_BITS) or (bytes[i].toInt() and 0xFF)
        return value
    }

    private companion object {
        const val PAGE_SIZE = 40
        const val PREFETCH = 30
        const val INITIAL_LOAD = 80
    }
}

/**
 * Wire item ids for checklist items: creation-time ordered and collision-resistant across members. Ids are laid out as
 * `FIRST_RESERVED + tick * LANES + lane`: the tick (256 ms since the checklist) keeps items in creation order, and the
 * lane (derived from the author) keeps two members who add an item in the same tick from claiming the same id, which
 * would otherwise merge their items into one. Local collisions step to the author's next free slot in its lane.
 */
object ChecklistIds {
    private const val TICK_MILLIS = 256L
    private const val LANES = 16

    /** Ids 1..[FIRST_RESERVED] are the items created together with the checklist. */
    private const val FIRST_RESERVED = 1_000
    private const val MAX_TICKS = (Int.MAX_VALUE - FIRST_RESERVED) / LANES - 1

    suspend fun nextWireId(checklistCreatedAtMillis: Long, nowMillis: Long, author: String, exists: suspend (Int) -> Boolean): Int {
        val lane = Math.floorMod(author.hashCode(), LANES)
        var tick = ((nowMillis - checklistCreatedAtMillis).coerceAtLeast(0) / TICK_MILLIS % MAX_TICKS).toInt()
        var candidate = FIRST_RESERVED + 1 + tick * LANES + lane
        while (exists(candidate)) {
            tick = if (tick >= MAX_TICKS) 0 else tick + 1
            candidate = FIRST_RESERVED + 1 + tick * LANES + lane
        }
        return candidate
    }
}
