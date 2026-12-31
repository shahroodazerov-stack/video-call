package com.aether.core.sync.account

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.device.DeviceLabel
import com.aether.core.crypto.device.DeviceListCertificate
import com.aether.core.crypto.device.DevicePlatformKind
import com.aether.core.crypto.device.ProvisionMessage
import com.aether.core.crypto.identity.IdentityKeyPair
import com.aether.core.crypto.identity.PersistentIdentityStore
import com.aether.core.crypto.identity.PersistentPreKeyStore
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.prekey.PreKeyServerApi
import com.aether.core.crypto.prekey.PreKeyUpload
import com.aether.core.crypto.prekey.ServerPreKeyStatus
import com.aether.core.database.AetherDatabase
import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import com.aether.core.sync.testing.inMemoryDatabase
import io.mockk.mockk
import java.io.IOException
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AccountManagerTest {
    private val clock = FakeClock()
    private val random = SecureRandom()
    private val db: AetherDatabase = inMemoryDatabase(clock)
    private val blobs = InMemorySecureBlobStore()
    private val store = AccountStore(blobs)
    private val identityStore = PersistentIdentityStore.inMemory(clock, random)
    private val preKeyStore = PersistentPreKeyStore.inMemory(random)
    private val requests = mutableListOf<HttpRequest>()
    private var deviceId = 1
    private var userId = USER
    private val failing = mutableSetOf<String>()

    private val http = object : AetherHttpClient {
        override val engine = HttpEngineKind.OKHTTP

        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            val path = request.url.removePrefix("https://api.aether.test/")
            if (failing.any { path.startsWith(it) }) throw IOException("offline")
            val body = when {
                path.endsWith("phone/start") -> """{"session_id":"s1","expires_in":600}"""
                path.endsWith("register/start") || path.endsWith("passkeys/start") ->
                    """{"challenge":"AQID","rp_id":"rp","user_id":"$userId","user_handle":"BAU="}"""
                path.endsWith("login/start") -> """{"challenge":"AQID","rp_id":"rp"}"""
                path.endsWith("/verify") || path.endsWith("/finish") || path.endsWith("devices/link") ->
                    """{"user_id":"$userId","device_id":$deviceId}"""
                path == "v1/devices" && request.method == "GET" ->
                    """{"devices":[{"device_id":1,"registration_id":7},{"device_id":2,"registration_id":8}]}"""
                else -> ""
            }
            return HttpResponse(if (body.isEmpty()) 204 else 200, emptyMap(), body.toByteArray(), "h2", HttpEngineKind.OKHTTP)
        }
    }

    private class FakePreKeyApi : PreKeyServerApi {
        val uploads = mutableListOf<PreKeyUpload>()
        var fail = false

        override suspend fun getPreKeyStatus() = ServerPreKeyStatus(0, 0, null)

        override suspend fun uploadPreKeys(upload: PreKeyUpload) {
            if (fail) throw IOException("upload failed")
            uploads += upload
        }
    }

    private val preKeyApi = FakePreKeyApi()
    private val config = NetworkConfig(apiBaseUrl = "https://api.aether.test")
    private val api = HttpAccountApi({ http }, config, AuthenticatedHttp({ http }, config) { "tok" })
    private var wipes = 0
    private val manager = AccountManager(
        store, api, identityStore, preKeyStore, preKeyApi, db.userDao(), clock,
        SingleAetherDispatchers(Dispatchers.Unconfined), random, { wipes++ },
    )

    @After
    fun tearDown() = db.close()

    private fun paths() = requests.map { it.method + " " + it.url.removePrefix("https://api.aether.test/") }

    @Test
    fun `phone registration persists the record, the self row and the initial prekeys`() = runBlocking {
        assertEquals(AccountState.Unregistered, manager.load())
        val verification = manager.requestOtp("+15550001111")
        assertEquals("s1", verification.sessionId)

        val state = manager.verifyOtp(verification, " 123456 ", displayName = "  Ada  ")
        assertEquals(Ulid.parse(USER), state.userId)
        assertEquals(1, state.deviceId)
        assertTrue(state.isPrimary)
        assertEquals("Ada", state.displayName)
        assertTrue(state.preKeysPublished)
        assertEquals(state, manager.state.value)
        assertTrue(manager.isRegistered.first())
        assertEquals("+15550001111", manager.phoneNumber())

        val verify = requests.single { it.url.endsWith("phone/verify") }
        assertTrue(verify.body!!.decodeToString().contains("\"code\":\"123456\""))

        val upload = preKeyApi.uploads.single()
        assertTrue(upload.oneTimePreKeys.isNotEmpty())
        assertTrue(upload.kyberPreKeys.isNotEmpty())
        assertEquals(identityStore.getIdentityKeyPair().publicKey, upload.identityKey)

        val self = db.userDao().get(USER)!!
        assertTrue(self.isSelf)
        assertTrue(self.identityVerified)
        assertEquals("Ada", self.displayName)

        val reloaded = AccountStore(blobs).load() as AccountState.Registered
        assertTrue(reloaded.preKeysPublished)
        assertTrue(manager.publishPreKeysIfNeeded())
        assertEquals(1, preKeyApi.uploads.size)
    }

    @Test
    fun `a failed prekey upload rolls back the keys and is retried later`() = runBlocking {
        preKeyApi.fail = true
        val state = manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1")
        assertFalse(state.preKeysPublished)
        assertTrue(preKeyStore.loadOneTimePreKeys().isEmpty())
        assertTrue(preKeyStore.loadKyberPreKeys().isEmpty())
        assertTrue(preKeyStore.loadSignedPreKeys().isEmpty())

        preKeyApi.fail = false
        assertTrue(manager.publishPreKeysIfNeeded())
        assertEquals(1, preKeyApi.uploads.size)
        assertTrue((manager.state.value as AccountState.Registered).preKeysPublished)
        assertTrue(preKeyStore.loadOneTimePreKeys().isNotEmpty())
    }

    @Test
    fun `publishing prekeys without an account is a no-op`() = runBlocking {
        assertFalse(manager.publishPreKeysIfNeeded())
        assertTrue(preKeyApi.uploads.isEmpty())
        assertNull(manager.phoneNumber())
    }

    @Test
    fun `a malformed account id from the server aborts registration`() = runBlocking {
        userId = "not-a-ulid"
        val error = assertThrows(IOException::class.java) {
            runBlocking { manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1") }
        }
        assertEquals("server returned a malformed account id", error.message)
        assertEquals(AccountState.Unregistered, manager.load())
        assertNull(db.userDao().get("not-a-ulid"))
    }

    @Test
    fun `passkey registration and recovery register through the passkey endpoints`() = runBlocking {
        val options = manager.beginPasskeyRegistration()
        assertEquals("rp", options.rpId)
        val created = manager.completePasskeyRegistration(options, PasskeyAttestation(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3)), "  ")
        assertNull(created.displayName)
        assertNull(manager.phoneNumber())

        deviceId = 2
        val assertionOptions = manager.beginPasskeyRecovery()
        val recovered = manager.completePasskeyRecovery(
            assertionOptions,
            PasskeyAssertion(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), byteArrayOf(4)),
            "Laptop",
        )
        assertEquals(2, recovered.deviceId)
        assertFalse(recovered.isPrimary)
        assertEquals("Laptop", db.userDao().get(USER)!!.displayName)
        assertEquals(
            listOf(
                "POST v1/auth/passkey/register/start",
                "POST v1/auth/passkey/register/finish",
                "POST v1/auth/passkey/login/start",
                "POST v1/auth/passkey/login/finish",
            ),
            paths(),
        )
    }

    @Test
    fun `passkey enrollment uses the authenticated account endpoints`() = runBlocking {
        val options = manager.beginPasskeyEnrollment()
        manager.completePasskeyEnrollment(options, PasskeyAttestation(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3)))
        assertEquals(listOf("POST v1/account/passkeys/start", "POST v1/account/passkeys/finish"), paths())
        assertTrue(requests.all { it.headers["Authorization"] == "Bearer tok" })
    }

    @Test
    fun `device management needs a registration and protects this device`() = runBlocking {
        assertThrows(NotRegisteredException::class.java) { runBlocking { manager.linkedDevices() } }
        assertThrows(NotRegisteredException::class.java) { runBlocking { manager.unlinkDevice(2) } }

        manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1")
        val devices = manager.linkedDevices()
        assertEquals(listOf(true, false), devices.map { it.isThisDevice })
        assertThrows(IllegalArgumentException::class.java) { runBlocking { manager.unlinkDevice(1) } }
        manager.unlinkDevice(2)
        assertEquals("DELETE v1/devices/2", paths().last())
    }

    @Test
    fun `updateDisplayName trims, truncates and rewrites the self row`() = runBlocking {
        manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1", displayName = "Ada")
        manager.updateDisplayName("  " + "x".repeat(80) + "  ")
        val expected = "x".repeat(64)
        assertEquals(expected, (manager.state.value as AccountState.Registered).displayName)
        assertEquals(expected, db.userDao().get(USER)!!.displayName)

        manager.updateDisplayName("   ")
        assertNull((manager.state.value as AccountState.Registered).displayName)
        assertEquals(expected, db.userDao().get(USER)!!.displayName)
    }

    @Test
    fun `signing out a primary withdraws push and keeps the identity`() = runBlocking {
        manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1")
        val identity = identityStore.getIdentityKeyPair().publicKey
        requests.clear()
        manager.signOut()
        assertEquals(listOf("DELETE v1/devices/self/push"), paths())
        assertEquals(AccountState.Unregistered, manager.state.value)
        assertFalse(manager.isRegistered.first())
        assertEquals(identity, identityStore.getIdentityKeyPair().publicKey)
        requests.clear()
        manager.signOut()
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `signing out a companion unlinks it even when push withdrawal fails`() = runBlocking {
        deviceId = 3
        manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1")
        failing += "v1/devices/self/push"
        requests.clear()
        manager.signOut()
        assertEquals(listOf("DELETE v1/devices/self/push", "DELETE v1/devices/3"), paths())
        assertEquals(AccountState.Unregistered, manager.state.value)
    }

    @Test
    fun `registering a companion adopts the primary's identity`() = runBlocking {
        deviceId = 2
        val identity = IdentityKeyPair.generate(random)
        val provision = ProvisionMessage(identity, USER, 2, ByteArray(32), byteArrayOf(9, 9), mockk<DeviceListCertificate>())
        val state = manager.registerCompanion(provision, DeviceLabel("Tablet", DevicePlatformKind.Android))
        assertEquals(2, state.deviceId)
        assertEquals(identity.publicKey, identityStore.getIdentityKeyPair().publicKey)
        val link = requests.single { it.url.endsWith("v1/devices/link") }.body!!.decodeToString()
        assertTrue(link.contains("\"code\":\"CQk=\""))
        assertTrue(link.contains("\"encrypted_name\":"))
    }

    @Test
    fun `a link code for another account signs the companion out again`() = runBlocking {
        deviceId = 2
        val identity = IdentityKeyPair.generate(random)
        val provision = ProvisionMessage(identity, OTHER, 2, ByteArray(32), byteArrayOf(1), mockk<DeviceListCertificate>())
        val error = assertThrows(IOException::class.java) {
            runBlocking { manager.registerCompanion(provision, DeviceLabel("Tablet", DevicePlatformKind.Android)) }
        }
        assertEquals("the link code belongs to a different account", error.message)
        assertEquals(AccountState.Unregistered, manager.state.value)
        assertTrue("DELETE v1/devices/2" in paths())
    }

    @Test
    fun `a linked device the server no longer knows erases itself`() = runBlocking {
        deviceId = 2
        manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1")

        store.onUnknownDevice()
        manager.eraseIfRemoved()

        assertNull(store.current())
        assertEquals(1, wipes)
    }

    @Test
    fun `the primary is never erased that way`() = runBlocking {
        manager.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1")

        store.onUnknownDevice()
        manager.eraseIfRemoved()

        assertTrue(store.current() != null)
        assertEquals(0, wipes)
    }

    @Test
    fun `registration errors from the gateway propagate unchanged`() = runBlocking {
        val failingHttp = object : AetherHttpClient {
            override val engine = HttpEngineKind.OKHTTP

            override suspend fun execute(request: HttpRequest) =
                HttpResponse(423, emptyMap(), """{"code":"registration_locked"}""".toByteArray(), "h2", HttpEngineKind.OKHTTP)
        }
        val lockedApi = HttpAccountApi({ failingHttp }, config, AuthenticatedHttp({ failingHttp }, config) { "tok" })
        val locked = AccountManager(
            store, lockedApi, identityStore, preKeyStore, preKeyApi, db.userDao(), clock,
            SingleAetherDispatchers(Dispatchers.Unconfined), random, {},
        )
        val error = assertThrows(ApiException::class.java) {
            runBlocking { locked.verifyOtp(PhoneVerification("s1", 60, "+1555"), "1", registrationLock = ByteArray(32)) }
        }
        assertEquals("registration_locked", error.errorCode)
        assertEquals(AccountState.Unregistered, store.load())
    }

    private companion object {
        const val USER = "01HZY3J5X0T3V9G6M2Q8R4C7KD"
        const val OTHER = "01HZY3J5X0T3V9G6M2Q8R4C7KE"
    }
}
