package com.aether.core.sync.outbox

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.model.OutboxPriority
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.network.stealth.BridgePool
import com.aether.core.network.transport.StealthConnector
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.ServerReceipt
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Sends one frame on the lane matching the outbox priority and returns the relay's acknowledgement. */
fun interface OutboxTransport {
    suspend fun send(priority: OutboxPriority, frame: ClientFrame): ServerFrame
}

/**
 * Holds peer unauthenticated delivery access keys (16..64 bytes) exchanged E2EE so 1:1
 * `UNIDENTIFIED_SENDER` envelopes can be submitted via `POST /v1/messages/sealed` with zero
 * `Authorization` header (hiding who-talks-to-whom from the origin gateway).
 */
class DeliveryKeyDirectory {
    private val peerKeys = ConcurrentHashMap<String, ByteArray>()

    fun putPeerKey(userId: Ulid, accessKey: ByteArray) {
        require(accessKey.size in MIN_KEY_BYTES..MAX_KEY_BYTES) { "delivery key must be 16..64 bytes" }
        peerKeys[userId.toString()] = accessKey.copyOf()
    }

    fun getPeerKey(userId: Ulid): ByteArray? = peerKeys[userId.toString()]?.copyOf()

    fun removePeerKey(userId: Ulid) {
        peerKeys.remove(userId.toString())
    }

    /** Uploads or rotates this device's own delivery access key on `PUT /v1/account/delivery-key`. */
    suspend fun publishOwnKey(http: AuthenticatedHttp, ownAccessKey: ByteArray): Boolean {
        require(ownAccessKey.size in MIN_KEY_BYTES..MAX_KEY_BYTES) { "delivery key must be 16..64 bytes" }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(ownAccessKey)
        val body = """{"delivery_key":"$encoded"}""".encodeToByteArray()
        val response = http.execute(
            HttpRequest(
                method = "PUT",
                url = http.url("v1/account/delivery-key"),
                body = body,
                contentType = AuthenticatedHttp.JSON,
            ),
        )
        return response.isSuccessful
    }

    private companion object {
        const val MIN_KEY_BYTES = 16
        const val MAX_KEY_BYTES = 64
    }
}

/** Routes outbox frames through the 4-lane scheduler (P1 coalescing on 2G, P3 yielding during calls). */
class SchedulerOutboxTransport(private val scheduler: PriorityFrameScheduler) : OutboxTransport {
    override suspend fun send(priority: OutboxPriority, frame: ClientFrame): ServerFrame = when (priority) {
        OutboxPriority.P0_CALL_SIGNALING -> scheduler.signal(frame)
        OutboxPriority.P1_TEXT_MESSAGES -> scheduler.send(frame)
        OutboxPriority.P2_RECEIPTS_AND_PRESENCE -> scheduler.sendReceipt(frame)
        OutboxPriority.P3_MEDIA_AND_BACKUP -> scheduler.sendBulk(frame)
    }
}

/**
 * Unauthenticated sealed-sender transport decorator: when Stealth Mode + unauthenticated sealed sender
 * are enabled and a peer's delivery access key is present in [deliveryKeys], 1:1 `UNIDENTIFIED_SENDER`
 * envelopes are submitted via [StealthConnector.sendUnauthenticatedSealed] (ZERO `Authorization` header)
 * instead of over the authenticated relay session.
 */
class StealthOutboxTransport(
    private val delegate: OutboxTransport,
    private val pool: BridgePool,
    private val stealth: StealthConnector,
    private val deliveryKeys: DeliveryKeyDirectory,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : OutboxTransport {
    override suspend fun send(priority: OutboxPriority, frame: ClientFrame): ServerFrame {
        if (pool.stealthEnabled && pool.unauthenticatedSealedSender && frame.hasSend()) {
            val msg = frame.send
            val eligible = msg.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER &&
                msg.fanoutRecipients.isEmpty &&
                msg.recipient.size() == Ulid.BYTES
            if (eligible) {
                val recipient = Ulid.fromBytes(msg.recipient.toByteArray())
                val accessKey = deliveryKeys.getPeerKey(recipient)
                if (accessKey != null) {
                    try {
                        val res = stealth.sendUnauthenticatedSealed(accessKey, msg.toByteArray())
                        if (res.accepted) {
                            return ServerFrame.newBuilder()
                                .setReceipt(
                                    ServerReceipt.newBuilder()
                                        .setMessageId(msg.id)
                                        .setServerTs(nowMillis())
                                        .setDeliveredDevices(1)
                                        .setQueuedDevices(1),
                                )
                                .build()
                        }
                        SafeLogger.w(TAG) { "unauthenticated sealed send returned ${res.status}; falling back to relay" }
                    } catch (e: IOException) {
                        SafeLogger.w(TAG, e) { "unauthenticated sealed send failed; falling back to relay" }
                    }
                }
            }
        }
        return delegate.send(priority, frame)
    }

    private companion object {
        const val TAG = "StealthOutbox"
    }
}
