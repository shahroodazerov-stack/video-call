package com.aether.app

import app.cash.turbine.test
import com.aether.app.calls.CallParticipants
import com.aether.app.net.EstimatorCallNetworkSignals
import com.aether.app.net.EstimatorMediaNetworkProfileSource
import com.aether.app.notifications.NotificationPolicy
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.toHex
import com.aether.core.database.model.MessageType
import com.aether.core.database.prefs.LockScreenPrivacy
import com.aether.core.media.network.MediaNetworkProfile
import com.aether.core.network.nqe.LinkSnapshot
import com.aether.core.network.nqe.LinkTransport
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.account.PasskeyCreationOptions
import com.aether.core.sync.account.WebAuthnJson
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IntegrationLogicTest {
    private val user = Ulid.parse("01HZX3J5Q9V6T8W2K4M7N1P0RS")

    @Test
    fun `call participant ids round-trip with account ids and match the gateway's LiveKit identity`() {
        val participant = CallParticipants.participantId(user.toString(), 3)
        assertEquals("${user.toBytes().toHex()}:3", participant)
        assertEquals(user.toString(), CallParticipants.userOf(participant!!))
        assertNull(CallParticipants.userOf("not-hex:1"))
        assertNull(CallParticipants.userOf("abcd:1"))
        assertNull(CallParticipants.participantId("garbage", 1))
    }

    @Test
    fun `muted chats stay silent unless the mention override applies`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val later = now.plusSeconds(3600)
        assertTrue(NotificationPolicy.shouldNotify(null, now, mentionOverride = false, addressesMe = false))
        assertFalse(NotificationPolicy.shouldNotify(later, now, mentionOverride = false, addressesMe = true))
        assertFalse(NotificationPolicy.shouldNotify(later, now, mentionOverride = true, addressesMe = false))
        assertTrue(NotificationPolicy.shouldNotify(later, now, mentionOverride = true, addressesMe = true))
        assertTrue(NotificationPolicy.shouldNotify(now.minusSeconds(1), now, mentionOverride = false, addressesMe = false), "expired mute")
    }

    @Test
    fun `lock screen privacy maps to notification detail and media gets placeholders`() {
        assertEquals(NotificationPolicy.Detail.NOTHING, NotificationPolicy.detail(LockScreenPrivacy.HideAllContent))
        assertEquals(NotificationPolicy.Detail.NAME_ONLY, NotificationPolicy.detail(LockScreenPrivacy.ShowNameOnly))
        assertEquals(NotificationPolicy.Placeholder.VOICE, NotificationPolicy.placeholderFor(MessageType.VOICE_NOTE))
        assertEquals(NotificationPolicy.Placeholder.PHOTO, NotificationPolicy.placeholderFor(MessageType.ALBUM))
        MessageType.entries.forEach { NotificationPolicy.placeholderFor(it) }
    }

    @Test
    fun `passkey creation options follow WebAuthn JSON and the attestation is parsed back`() {
        val options = PasskeyCreationOptions(byteArrayOf(1, 2, 3), "aether.local", user.toString(), user.toBytes())
        val json = Json.parseToJsonElement(WebAuthnJson.creationOptions(options)).jsonObject
        assertEquals("AQID", json["challenge"]!!.jsonPrimitive.content)
        assertEquals("aether.local", json["rp"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(listOf(-7, -8), json["pubKeyCredParams"]!!.jsonArray.map { it.jsonObject["alg"]!!.jsonPrimitive.int })
        assertEquals("required", json["authenticatorSelection"]!!.jsonObject["residentKey"]!!.jsonPrimitive.content)

        val b64 = Base64.getUrlEncoder().withoutPadding()
        val clientData = b64.encodeToString("{}".toByteArray())
        val attestationObject = b64.encodeToString(byteArrayOf(5))
        val response = """{"id":"x","rawId":"${b64.encodeToString(byteArrayOf(9, 9))}","type":"public-key",
            "response":{"clientDataJSON":"$clientData","attestationObject":"$attestationObject"}}"""
        val attestation = WebAuthnJson.attestation(response)
        assertArrayEquals(byteArrayOf(9, 9), attestation.credentialId)
        assertArrayEquals(byteArrayOf(5), attestation.attestationObject)
    }

    @Test
    fun `handovers fire only when a usable network replaces another, even across a gap`() = runTest {
        val wifi = link(1, LinkTransport.WIFI)
        val cell = link(2, LinkTransport.CELLULAR)
        val links = flowOf(LinkSnapshot.NONE, wifi, wifi.copy(downstreamKbps = 900), LinkSnapshot.NONE, cell, cell)
        EstimatorCallNetworkSignals.handoversOf(links) { 42L }.test {
            val handover = awaitItem()
            assertEquals("wifi", handover.fromTransport)
            assertEquals("cellular", handover.toTransport)
            assertEquals(42L, handover.atMonotonicMillis)
            awaitComplete()
        }
    }

    @Test
    fun `media network state carries metered and roaming facts`() {
        val cellular = link(1, LinkTransport.CELLULAR)
        val state = EstimatorMediaNetworkProfileSource.mediaState(NetworkProfile.STANDARD_4G, cellular, roaming = true)
        assertEquals(MediaNetworkProfile.STANDARD_4G, state.profile)
        assertTrue(state.isMetered)
        assertTrue(state.isRoaming)
        val unmetered = link(2, LinkTransport.WIFI, unmetered = true)
        val wifi = EstimatorMediaNetworkProfileSource.mediaState(NetworkProfile.UNLIMITED_WIFI, unmetered, roaming = false)
        assertFalse(wifi.isMetered)
    }

    @Test
    fun `start route follows the account record`() {
        assertEquals(StartRoute.Pending, StartupViewModel.routeFor(AccountState.Loading))
        assertEquals(StartRoute.Graph(AetherDestination.Onboarding), StartupViewModel.routeFor(AccountState.Unregistered))
        assertEquals(
            StartRoute.Graph(AetherDestination.Home),
            StartupViewModel.routeFor(AccountState.Registered(user, 1, isPrimary = true, displayName = "Ada", preKeysPublished = true)),
        )
        // Sign-up stopped before a name was saved; a linked device gets its name later.
        assertEquals(
            StartRoute.Graph(AetherDestination.RestoreBackup),
            StartupViewModel.routeFor(AccountState.Registered(user, 1, isPrimary = true, displayName = null, preKeysPublished = true)),
        )
        assertEquals(
            StartRoute.Graph(AetherDestination.Home),
            StartupViewModel.routeFor(AccountState.Registered(user, 2, isPrimary = false, displayName = null, preKeysPublished = true)),
        )
        assertEquals(StartRoute.SecureStorageUnavailable, StartupViewModel.routeFor(AccountState.Unavailable("keystore")))
    }

    @Test
    fun `registering during onboarding keeps the auth graph so profile setup can follow`() {
        val registered = AccountState.Registered(user, 1, isPrimary = true, displayName = null, preKeysPublished = false)
        val onboarding = StartRoute.Graph(AetherDestination.Onboarding)
        assertEquals(onboarding, StartupViewModel.next(onboarding, registered))
        val resumed = StartupViewModel.next(StartRoute.Pending, registered)
        assertEquals(StartRoute.Graph(AetherDestination.RestoreBackup), resumed)
        val named = AccountState.Registered(user, 1, isPrimary = true, displayName = "Ada", preKeysPublished = true)
        assertEquals(resumed, StartupViewModel.next(resumed, named))
        val home = StartRoute.Graph(AetherDestination.Home)
        assertEquals(onboarding, StartupViewModel.next(home, AccountState.Unregistered))
    }

    private fun link(id: Long, transport: LinkTransport, unmetered: Boolean = false) = LinkSnapshot(
        networkId = id,
        available = true,
        validated = true,
        notMetered = unmetered,
        transport = transport,
        downstreamKbps = 5_000,
        upstreamKbps = 1_000,
    )
}
