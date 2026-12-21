package com.aether.core.sync.discovery

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.discovery.DiscoveryOprf
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.UserEntity
import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import com.aether.core.sync.account.AccountRecord
import com.aether.core.sync.account.AccountStore
import com.aether.core.sync.account.HttpAccountApi
import com.aether.core.sync.testing.inMemoryDatabase
import java.math.BigInteger
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ContactDirectoryTest {
    /** The gateway's side: secret scalar k, registered tags per bucket, and a log of everything it received. */
    private class FakeGateway : DiscoveryApi {
        private val curve = CustomNamedCurves.getByName("secp256r1")
        private val k = BigInteger("6b2a4c0f1e9d8c7b6a5f4e3d2c1b0a99887766554433221100ffeeddccbbaa99", 16)
        private val registered = mutableListOf<DiscoveryEntry>()
        val received = mutableListOf<DiscoveryQuery>()
        var requests = 0

        fun evaluate(point: ByteArray): ByteArray = curve.curve.decodePoint(point).multiply(k).normalize().affineXCoord.encoded

        fun register(e164: String, userId: String) {
            val blinded = DiscoveryOprf.blind(e164)
            registered += DiscoveryEntry(blinded.bucket, blinded.tag(evaluate(blinded.point)), userId)
        }

        override suspend fun discover(queries: List<DiscoveryQuery>): DiscoveryReply {
            requests++
            received += queries
            val buckets = queries.map { it.bucket }.toSet()
            return DiscoveryReply(queries.map { evaluate(it.point) }, registered.filter { it.bucket in buckets })
        }
    }

    private val clock = FakeClock()
    private val db: AetherDatabase = inMemoryDatabase(clock)
    private val gateway = FakeGateway()
    private val selfId = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD")
    private val adaId = "01HZY3J5X0T3V9G6M2Q8R4C7KE"
    private val graceId = "01HZY3J5X0T3V9G6M2Q8R4C7KF"
    private val usernames = mutableMapOf("ada_l" to adaId, "me" to selfId.toString())
    private val http = object : AetherHttpClient {
        override val engine = HttpEngineKind.OKHTTP
        override suspend fun execute(request: HttpRequest): HttpResponse {
            val name = request.url.substringAfterLast('/')
            val owner = usernames[name]
            return if (owner == null) {
                HttpResponse(404, emptyMap(), """{"code":"not_found"}""".toByteArray(), "h2", HttpEngineKind.OKHTTP)
            } else {
                HttpResponse(200, emptyMap(), """{"user_id":"$owner","username":"$name"}""".toByteArray(), "h2", HttpEngineKind.OKHTTP)
            }
        }
    }
    private val config = NetworkConfig(apiBaseUrl = "https://api.aether.test")
    private val accountApi = HttpAccountApi({ http }, config, AuthenticatedHttp({ http }, config) { "tok" })
    private val account = AccountStore(InMemorySecureBlobStore())
    private val directory =
        ContactDirectory(gateway, accountApi, account, db.userDao(), clock, SingleAetherDispatchers(Dispatchers.Unconfined))

    init {
        runBlocking { account.save(AccountRecord(selfId, 1, true, "Me", ByteArray(32) { 1 }, 0L, true)) }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun addressBookMatchesBecomeLocalContactsWithoutUploadingNumbers() = runBlocking {
        gateway.register("+447400123456", adaId)
        gateway.register("+15551230000", graceId)
        val book = listOf(
            AddressBookEntry("+447400123456", "Ada (work)"),
            AddressBookEntry("+447400123456", "Ada duplicate"),
            AddressBookEntry("+33612345678", "Not on Aether"),
        )
        val result = directory.discover(book)
        assertEquals(DiscoveryResult(checked = 2, found = 1), result)

        val contacts = db.userDao().observeContacts().first()
        assertEquals(listOf(adaId), contacts.map { it.id })
        assertEquals("Ada (work)", contacts.single().displayName)
        assertEquals("+447400123456", contacts.single().phoneE164)

        // Only buckets and blinded points were sent: never a number, never the unblinded hash-to-curve point.
        assertEquals(2, gateway.received.size)
        gateway.received.forEach { query ->
            assertEquals(33, query.point.size)
            assertFalse(String(query.point, Charsets.ISO_8859_1).contains("447400"))
        }
        assertTrue(gateway.received.map { it.bucket }.containsAll(listOf(DiscoveryOprf.bucket("+447400123456"))))
    }

    @Test
    fun largeAddressBooksAreBatched() = runBlocking {
        val book = (0 until 1_201).map { AddressBookEntry("+1555%07d".format(it), "Person $it") }
        assertEquals(1_201, directory.discover(book).checked)
        assertEquals(3, gateway.requests)
    }

    @Test
    fun usernamesAndQrCodesAddContacts() = runBlocking {
        assertEquals(AddContactResult.Added(adaId), directory.addByUsername("@Ada_L"))
        val ada = db.userDao().get(adaId)!!
        assertEquals("ada_l", ada.username)
        assertEquals("@ada_l", ada.displayName)
        assertTrue(ada.isContact)

        assertEquals(AddContactResult.NotFound, directory.addByUsername("nobody"))
        assertEquals(AddContactResult.Self, directory.addByUsername("me"))

        assertEquals(AddContactResult.Added(graceId), directory.addByLink(ContactLink(graceId, null)))
        // A code whose username does not resolve to its account id is refused.
        assertEquals(AddContactResult.NotFound, directory.addByLink(ContactLink(graceId, "ada_l")))
        assertEquals(2, db.userDao().observeContacts().first().size)
    }

    @Test
    fun addingASenderReplacesTheirPlaceholderName() = runBlocking {
        val at = Instant.ofEpochMilli(clock.nowMillis())
        db.userDao().upsert(UserEntity(id = adaId, displayName = adaId, createdAt = at, updatedAt = at))
        directory.addByUsername("ada_l")
        assertEquals("@ada_l", db.userDao().get(adaId)!!.displayName)

        db.userDao().upsert(UserEntity(id = graceId, displayName = graceId, profileName = "Grace", createdAt = at, updatedAt = at))
        directory.addByLink(ContactLink(graceId, null))
        assertEquals("Grace", db.userDao().get(graceId)!!.displayName)
    }

    @Test
    fun aContactAddedWithoutAnyNameIsShownByItsId() = runBlocking {
        directory.addByLink(ContactLink(graceId, null))
        assertEquals(graceId, db.userDao().get(graceId)!!.displayName)
    }

    @Test
    fun theSelfLinkCarriesTheAccountIdAndUsername() = runBlocking {
        val link = directory.selfLink()!!
        assertEquals(selfId.toString(), link.userId)
        assertNull(link.username)
        assertEquals(link, ContactLink.parse(link.encode()))
    }
}
