package com.aether.core.sync.recovery

import com.aether.core.sync.engine.BatchFollowUps
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.receipts.DeliveryReceipts
import java.time.Instant

/** Tells senders what arrived, and asks for what arrived unreadable. */
class InboundFollowUps(private val receipts: DeliveryReceipts, private val missing: MissingMessages) : BatchFollowUps {
    override suspend fun stored(items: List<Opened.Decrypted>) = receipts.confirm(items)

    override suspend fun unreadable(items: List<Opened.Failed>, at: Instant) = missing.request(items, at)
}
