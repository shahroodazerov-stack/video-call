package com.aether.core.sync.outbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class OutboxReplyWindowTest {
    @Test
    fun onlyRowsWithAnUnansweredAttemptReceiveMoreTime() {
        assertEquals(90_000L, retryReplyWindow(90_000L, null, 1))
        assertEquals(90_000L, retryReplyWindow(90_000L, OutboxErrors.IO, 2))
        assertEquals(90_000L, retryReplyWindow(90_000L, "RATE_LIMITED", 7))
        assertEquals(180_000L, retryReplyWindow(90_000L, OutboxErrors.TIMEOUT, 2))
        assertEquals(270_000L, retryReplyWindow(90_000L, OutboxErrors.TIMEOUT, Int.MAX_VALUE))
        assertEquals(270_000L, retryReplyWindow(120_000L, OutboxErrors.TIMEOUT, 3))
        assertEquals(Long.MAX_VALUE, retryReplyWindow(Long.MAX_VALUE, OutboxErrors.TIMEOUT, 3))
    }
}
