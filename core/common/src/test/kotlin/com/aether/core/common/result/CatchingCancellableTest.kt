package com.aether.core.common.result

import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CatchingCancellableTest {
    @Test
    fun `values and failures are captured`() {
        assertEquals(3, runCatchingCancellable { 1 + 2 }.getOrNull())
        val failed = runCatchingCancellable<Int> { throw IOException("offline") }
        assertTrue(failed.exceptionOrNull() is IOException)
    }

    @Test
    fun `cancellation is rethrown`() {
        assertThrows<CancellationException> { runCatchingCancellable<Unit> { throw CancellationException("stop") } }
    }
}
