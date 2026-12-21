package com.aether.core.common.media

import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MediaRetentionTest {
    @Test
    fun `uploads are reusable for 25 days after the server created them`() {
        val clock = FakeClock()
        val id = UlidGenerator(clock).next().toString()
        val created = clock.nowMillis()
        assertTrue(MediaRetention.isReusable(id, created))
        assertTrue(MediaRetention.isReusable(id, created + MediaRetention.REUSE_WINDOW_MILLIS - 1))
        assertFalse(MediaRetention.isReusable(id, created + MediaRetention.REUSE_WINDOW_MILLIS))
    }

    @Test
    fun `no id is never reusable and a non-ulid id is trusted`() {
        assertFalse(MediaRetention.isReusable(null, 0))
        assertTrue(MediaRetention.isReusable("legacy-object", Long.MAX_VALUE))
    }
}
