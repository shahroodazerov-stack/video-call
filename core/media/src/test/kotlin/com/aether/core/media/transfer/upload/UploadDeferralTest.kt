package com.aether.core.media.transfer.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class UploadDeferralTest {
    private val deferred = MediaUploadException("queued", permanent = false, waitingBeforeTransfer = true)

    @Test
    fun resumesAsSoonAsLocalPolicyAllows() = runBlocking {
        val waits = mutableListOf<Long>()
        val value = withUploadDeferral(pause = { waits.add(it) }) {
            if (waits.size < 2) throw deferred
            "uploaded"
        }
        assertEquals("uploaded", value)
        assertEquals(listOf(30_000L, 30_000L), waits)
    }

    @Test
    fun boundedAndCancellable() {
        var pauses = 0
        assertThrows<MediaUploadException> {
            runBlocking { withUploadDeferral<Unit>(pause = { pauses++ }) { throw deferred } }
        }
        assertEquals(4, pauses)
        assertThrows<CancellationException> {
            runBlocking { withUploadDeferral<Unit>(pause = { throw CancellationException() }) { throw deferred } }
        }
    }

    @Test
    fun transferFailuresGoStraightToTheWorker() {
        for (permanent in listOf(true, false)) {
            assertThrows<MediaUploadException> {
                runBlocking {
                    withUploadDeferral<Unit>(pause = { error("network retry") }) {
                        throw MediaUploadException("transfer", permanent)
                    }
                }
            }
        }
    }
}
