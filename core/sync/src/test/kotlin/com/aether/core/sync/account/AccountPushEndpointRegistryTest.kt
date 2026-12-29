package com.aether.core.sync.account

import com.aether.core.common.id.Ulid
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import com.aether.core.sync.push.PushKind
import com.aether.core.sync.push.PushRegistration
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccountPushEndpointRegistryTest {
    private var status = 204
    private val requests = mutableListOf<HttpRequest>()
    private val http = object : AetherHttpClient {
        override val engine = HttpEngineKind.OKHTTP

        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            return HttpResponse(status, emptyMap(), ByteArray(0), "h2", HttpEngineKind.OKHTTP)
        }
    }
    private val config = NetworkConfig(apiBaseUrl = "https://api.aether.test")
    private val api = HttpAccountApi({ http }, config, AuthenticatedHttp({ http }, config) { "tok" })
    private val blobs = InMemorySecureBlobStore()
    private val store = AccountStore(blobs)
    private val registry = AccountPushEndpointRegistry(store, api)

    private suspend fun register() =
        store.save(AccountRecord(Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAV"), 1, true, null, ByteArray(32), 0, true))

    @Test
    fun `nothing is published before registration`() = runTest {
        registry.publish(PushRegistration(PushKind.FCM, "token"))
        registry.publish(null)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `registrations publish the wire kind and null withdraws`() = runTest {
        register()
        registry.publish(PushRegistration(PushKind.FCM, "fcm-token"))
        registry.publish(PushRegistration(PushKind.UNIFIED_PUSH, "https://ntfy.test/up1"))
        registry.publish(null)
        assertEquals(listOf("PUT", "PUT", "DELETE"), requests.map { it.method })
        assertTrue(requests.all { it.url == "https://api.aether.test/v1/devices/self/push" })
        assertEquals("""{"kind":"fcm","address":"fcm-token"}""", requests[0].body!!.decodeToString())
        assertEquals("""{"kind":"unifiedpush","address":"https://ntfy.test/up1"}""", requests[1].body!!.decodeToString())
    }
    @Test
    fun `only a successful withdrawal survives restart and a new registration resets it`() = runTest {
        register()
        status = 503
        assertTrue(runCatching { registry.publish(null) }.exceptionOrNull() is java.io.IOException)
        status = 204
        registry.publish(null)
        AccountPushEndpointRegistry(AccountStore(blobs), api).publish(null)
        status = 503
        assertTrue(runCatching { registry.publish(PushRegistration(PushKind.FCM, "token")) }.isFailure)
        status = 204
        registry.publish(null)
        register()
        registry.publish(null)
        assertEquals(listOf("DELETE", "DELETE", "PUT", "DELETE", "DELETE"), requests.map { it.method })
    }

    @Test
    fun `a version two record has no withdrawal confirmation`() = runTest {
        register()
        val encoded = checkNotNull(store.current()).copy(phoneE164 = "+12025550123").encode()
        val old = AccountRecord.decode(encoded.copyOf(encoded.size - 1).also { it[0] = 2 })
        assertEquals("+12025550123", old.phoneE164)
        assertEquals(false, old.pushWithdrawn)
    }
}
