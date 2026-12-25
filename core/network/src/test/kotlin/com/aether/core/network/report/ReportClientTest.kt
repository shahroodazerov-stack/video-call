package com.aether.core.network.report

import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReportClientTest {
    private val sent = mutableListOf<HttpRequest>()
    private val engine = object : AetherHttpClient {
        override val engine = HttpEngineKind.OKHTTP
        override suspend fun execute(request: HttpRequest): HttpResponse {
            sent += request
            return HttpResponse(201, emptyMap(), "{}".encodeToByteArray(), "h2", HttpEngineKind.OKHTTP)
        }
    }

    /** The gateway refuses unknown fields, so absent ones must be left out and names must match its contract. */
    @Test
    fun `a report has exactly the contract's fields`() = runTest {
        val client = ReportClient(AuthenticatedHttp({ engine }, NetworkConfig("https://gw.test/"), { "token" }))
        client.send(
            UserReport(
                id = "R1",
                reportedUser = "U1",
                reason = ReportReason.ChildSafety,
                context = ReportContext.Direct,
                messages = listOf(ReportedMessage("M1", 5, "text", "hi"), ReportedMessage("M2", 6, "image")),
            ),
        )
        assertEquals("https://gw.test/v1/reports", sent.single().url)
        assertEquals(
            """{"id":"R1","reported_user":"U1","reason":"child_safety","context":"direct","messages":[""" +
                """{"id":"M1","sent_at":5,"kind":"text","text":"hi"},{"id":"M2","sent_at":6,"kind":"image"}]}""",
            sent.single().body?.decodeToString(),
        )
    }
}
