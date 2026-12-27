package com.aether.core.sync.outbox

import com.aether.core.database.model.OutboxPriority
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame

/** Sends one frame on the lane matching the outbox priority and returns the relay's acknowledgement. */
fun interface OutboxTransport {
    suspend fun send(priority: OutboxPriority, frame: ClientFrame): ServerFrame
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
