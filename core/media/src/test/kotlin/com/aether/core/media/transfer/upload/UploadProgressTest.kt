package com.aether.core.media.transfer.upload

import com.aether.core.media.transfer.MediaChunking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class UploadProgressTest {
    @Test
    fun onlyTheFinalChunkMayBeShort() {
        val size = MediaChunking.WIRE_CHUNK.toLong()
        val length = size + 73
        assertEquals(0, UploadProgress.completedChunks(0, length))
        assertEquals(1, UploadProgress.completedChunks(size, length))
        assertEquals(2, UploadProgress.completedChunks(length, length))
        assertEquals(1, UploadProgress.completedChunks(size, size))
        for (offset in listOf(-1L, 1L, size - 1, length - 1, length + 1, size * 2)) {
            val error = assertThrows<MediaUploadException> { UploadProgress.completedChunks(offset, length) }
            assertFalse(error.permanent)
        }
    }

    @Test
    fun sessionExpirationIsBoundedEvenWithInterveningBatches() {
        val progress = UploadProgress()
        repeat(5) {
            progress.restart()
            repeat(20) { index ->
                progress.attempt(index)
                progress.completedBatch()
            }
        }
        assertFalse(assertThrows<MediaUploadException> { progress.restart() }.permanent)
    }

    @Test
    fun rewindingDoesNotResetTheRetryBudget() {
        val progress = UploadProgress()
        progress.attempt(0)
        repeat(5) { progress.attempt(0) }
        progress.attempt(1)
        repeat(5) { progress.attempt(it % 2) }
        assertFalse(assertThrows<MediaUploadException> { progress.attempt(1) }.permanent)
    }
}
