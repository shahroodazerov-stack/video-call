package com.aether.core.sync.calls

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.content
import com.aether.core.sync.outbox.OutboxProcessor
import com.google.protobuf.ByteString
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * A call media-key envelope received inside an end-to-end encrypted message (`Content.call_key`). By the time it is
 * here the Double Ratchet has authenticated [senderUser]/[senderDevice]; [envelope] is opaque to the sync layer.
 */
class ReceivedCallKey(val senderUser: String, val senderDevice: Int, val envelope: ByteArray) {
    override fun toString(): String = "ReceivedCallKey(device=$senderDevice, envelope=[REDACTED])"
}

/**
 * Hand-off point between the inbound pipeline and the calling engine: call keys are never stored as chat messages
 * (they would outlive the call); the applier delivers them here and the call layer collects [keys]. The last few are
 * replayed to a new collector: the caller's key usually arrives before the call that needs it exists on this device
 * (the offer and the key travel separately), and each call takes only the keys that carry its own id.
 */
class CallKeyInbox {
    private val _keys = MutableSharedFlow<ReceivedCallKey>(
        replay = REPLAY,
        extraBufferCapacity = BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val keys: SharedFlow<ReceivedCallKey> = _keys.asSharedFlow()

    fun deliver(key: ReceivedCallKey) {
        if (_keys.subscriptionCount.value == 0) SafeLogger.d(TAG) { "call key received while no call is listening" }
        _keys.tryEmit(key)
    }

    private companion object {
        const val BUFFER = 64
        const val REPLAY = 16
        const val TAG = "CallKeyInbox"
    }
}

/**
 * Sends call key envelopes through the outbox on the P0 lane: pairwise Double Ratchet encrypted per recipient device
 * (sessions are bootstrapped on demand), flagged URGENT (push wake) and SILENT (never a notification). Rows are
 * durable, so a key survives a reconnect mid-call; receivers drop envelopes for calls they are not in.
 */
class CallKeySender(private val outbox: OutboxProcessor, private val clock: Clock) {
    suspend fun send(recipientUsers: List<String>, envelope: ByteArray) {
        if (recipientUsers.isEmpty()) return
        val payload = content {
            callKey = ByteString.copyFrom(envelope)
            sentAt = clock.nowMillis()
        }.toByteArray()
        val entry = outbox.newOperation(
            kind = OutboxKind.CALL_SIGNAL,
            chatId = null,
            targetMessageId = null,
            recipients = recipientUsers.distinct(),
            content = payload,
            flags = EncryptedMessage.Flag.URGENT_VALUE or EncryptedMessage.Flag.SILENT_VALUE,
            priority = OutboxPriority.P0_CALL_SIGNALING,
        )
        outbox.enqueue(entry)
    }
}
