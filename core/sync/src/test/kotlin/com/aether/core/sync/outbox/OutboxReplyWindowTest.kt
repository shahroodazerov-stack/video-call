package com.aether.core.sync.outbox

import com.aether.core.proto.wire.ServerFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OutboxReplyWindowTest {
    @Test
    fun oneWriteCanWaitForItsLateReplyAfterProgress() = runTest {
        var writes = 0
        val reply = ServerFrame.getDefaultInstance()
        val received = awaitDurableReply(90_000, { true }) {
            writes++
            delay(130_000)
            reply
        }
        assertEquals(reply, received)
        assertEquals(1, writes)
        assertEquals(130_000L, currentTime)
    }

    @Test
    fun noProgressAndAbsoluteLimitCancelTheSend() = runTest {
        var cancellations = 0
        suspend fun stalled(): ServerFrame = try {
            delay(400_000)
            ServerFrame.getDefaultInstance()
        } finally {
            cancellations++
        }
        assertNull(awaitDurableReply(90_000, { false }) { stalled() })
        assertEquals(90_000L, currentTime)
        assertNull(awaitDurableReply(180_000, { true }) { stalled() })
        assertEquals(360_000L, currentTime)
        assertEquals(2, cancellations)
    }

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
