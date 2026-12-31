package com.aether.core.network.http

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Test

class PatientUploadsTest {
    private val chain = mockk<Interceptor.Chain>(relaxed = true) {
        every { readTimeoutMillis() } returns 45_000
        every { withReadTimeout(any(), any()) } returns this
    }

    private fun send(bytes: Int?) {
        val request = Request.Builder().url("https://chat.example/")
        if (bytes != null) request.patch(ByteArray(bytes).toRequestBody())
        every { chain.request() } returns request.build()
        PatientUploads.intercept(chain)
    }

    @Test
    fun `a chunk gets the time a very slow link needs for it`() {
        send(64 * 1024)
        verify { chain.withReadTimeout(45_000 + 131_000, TimeUnit.MILLISECONDS) }
    }

    @Test
    fun `a huge body does not wait forever`() {
        send(8 * 1024 * 1024)
        verify { chain.withReadTimeout(45_000 + 240_000, TimeUnit.MILLISECONDS) }
    }

    @Test
    fun `requests without a body keep the ordinary time`() {
        send(null)
        verify(exactly = 0) { chain.withReadTimeout(any(), any()) }
    }
}
