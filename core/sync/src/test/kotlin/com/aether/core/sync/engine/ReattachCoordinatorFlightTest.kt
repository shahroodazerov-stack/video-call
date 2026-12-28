package com.aether.core.sync.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReattachCoordinatorFlightTest {
    @Test
    fun emptyQueueDoesNotDelayMailboxRecovery() = runTest {
        awaitOutboxProgress(MutableStateFlow(0))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun oneCompletedRowReleasesPagingWithoutWaitingForTheBacklog() = runTest {
        val depth = MutableStateFlow(21)
        launch {
            delay(700)
            depth.value = 20
        }
        awaitOutboxProgress(depth)
        assertEquals(700L, testScheduler.currentTime)
    }

    @Test
    fun stuckOutboxCannotStarveTheMailbox() = runTest {
        awaitOutboxProgress(MutableStateFlow(1))
        assertEquals(30_000L, testScheduler.currentTime)
    }
}
