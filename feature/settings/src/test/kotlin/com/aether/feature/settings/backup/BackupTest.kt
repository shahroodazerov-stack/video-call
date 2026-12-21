package com.aether.feature.settings.backup

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.backup.BackupBlobStore
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.BackupEngine
import com.aether.core.crypto.backup.BackupRestoreSink
import com.aether.core.crypto.backup.BackupRestorer
import com.aether.core.crypto.backup.BackupSnapshotSource
import com.aether.core.crypto.backup.KdfDescriptor
import com.aether.core.crypto.backup.MediaManifestEntry
import com.aether.core.crypto.backup.RecoveryKey
import com.aether.core.crypto.backup.RestoreInfo
import com.aether.core.crypto.backup.SnapshotStream
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.primitives.Argon2Params
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.database.prefs.BackupMethod
import com.aether.core.database.prefs.BackupPreferences
import com.aether.core.database.prefs.BackupPreferencesRepository
import com.aether.core.database.prefs.BackupRunStatus
import com.aether.core.database.prefs.BackupVerificationStatus
import com.aether.feature.settings.testing.TestStores
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Provider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private class MemoryBlobStore : BackupBlobStore {
    val blobs = ConcurrentHashMap<String, ByteArray>()
    override suspend fun exists(name: String) = blobs.containsKey(name)
    override suspend fun put(name: String, data: ByteArray) {
        blobs[name] = data.copyOf()
    }
    override suspend fun get(name: String): ByteArray = blobs[name]?.copyOf() ?: throw java.io.FileNotFoundException(name)
    override suspend fun list(prefix: String) = blobs.keys.filter { it.startsWith(prefix) }
    override suspend fun delete(name: String) {
        blobs.remove(name)
    }
}

private class RecordingScheduler : BackupScheduler {
    val applied = mutableListOf<BackupPreferences>()
    var runs = 0
    override fun apply(prefs: BackupPreferences) {
        applied += prefs
    }
    override fun runNow() {
        runs++
    }
}

class BackupTest {
    private val fastKdf = Argon2Params(iterations = 1, memoryKiB = 64)
    private val payload = ByteArray(200_000).also { CryptoRandom.secure.nextBytes(it) }
    private val source = object : BackupSnapshotSource {
        override suspend fun streams() = listOf(SnapshotStream("db") { ByteArrayInputStream(payload) })
        override suspend fun mediaManifest() = emptyList<MediaManifestEntry>()
    }

    private class Fixture(
        val coordinator: BackupCoordinator,
        val prefs: BackupPreferencesRepository,
        val blobs: MemoryBlobStore,
        val scheduler: RecordingScheduler,
        val vault: BackupCredentialVault,
    )

    private class CollectingSink : BackupRestoreSink {
        val data = java.io.ByteArrayOutputStream()
        var committed = false
        override suspend fun begin(info: RestoreInfo) = Unit
        override suspend fun writeChunk(stream: String, data: ByteArray) = this.data.write(data)
        override suspend fun endStream(stream: String, totalLength: Long) = Unit
        override suspend fun restoreMedia(entries: List<MediaManifestEntry>) = Unit
        override suspend fun commit() {
            committed = true
        }
        override suspend fun abort() = Unit
    }

    private val sink = CollectingSink()
    private var restoredHooks = 0

    private fun TestScope.fixture(blobs: MemoryBlobStore = MemoryBlobStore()): Fixture {
        val dispatchers = SingleAetherDispatchers(StandardTestDispatcher(testScheduler))
        val clock = FakeClock()
        val prefs = BackupPreferencesRepository(
            TestStores.store(backgroundScope, BackupPreferences.serializer(), BackupPreferences(), BackupPreferencesRepository.sanitize),
        )
        val scheduler = RecordingScheduler()
        val vault = BackupCredentialVault(InMemorySecureBlobStore())
        val coordinator = BackupCoordinator(
            vault = vault,
            preferences = prefs,
            engine = Provider { BackupEngine(blobs, source, clock, dispatchers) },
            restorer = Provider { BackupRestorer(blobs, dispatchers) },
            scheduler = scheduler,
            clock = clock,
            dispatchers = dispatchers,
            restoreSink = Provider { sink },
            onRestored = { restoredHooks++ },
            kdfParams = fastKdf,
        )
        return Fixture(coordinator, prefs, blobs, scheduler, vault)
    }

    @Test
    fun `recovery key backups are incremental, verifiable and detect tampering`() = runTest {
        val f = fixture()
        val key = RecoveryKey.generate()
        val formatted = key.formatted()
        f.coordinator.enableWithRecoveryKey(key)
        assertEquals(1, f.scheduler.runs)
        assertTrue(f.scheduler.applied.last().enabled)

        assertEquals(BackupOutcome.Succeeded, f.coordinator.runBackup())
        assertEquals(BackupOutcome.Succeeded, f.coordinator.runBackup())
        val prefs = f.prefs.preferences.first()
        assertEquals(2, prefs.lastSequence)
        assertEquals(BackupRunStatus.Succeeded, prefs.lastRunStatus)
        assertTrue(prefs.lastReusedChunks > 0, "second run must reuse unchanged chunks")

        assertEquals(BackupVerificationStatus.Healthy, f.coordinator.verify())
        assertTrue(f.coordinator.matchesStoredRecoveryKey(formatted.uppercase()))
        assertFalse(f.coordinator.matchesStoredRecoveryKey(RecoveryKey.generate().formatted()))
        assertFalse(f.coordinator.matchesStoredRecoveryKey("not a key"))

        val chunk = f.blobs.blobs.keys.first { it.startsWith("chunk/") }
        f.blobs.blobs[chunk] = f.blobs.blobs.getValue(chunk).also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        assertEquals(BackupVerificationStatus.Corrupt, f.coordinator.verify())
        assertEquals(BackupVerificationStatus.Corrupt, f.prefs.preferences.first().lastVerification)
    }

    @Test
    fun `passkey prf backups round trip and disabling forgets the credential`() = runTest {
        val f = fixture()
        val descriptor = f.coordinator.newDescriptor(KdfDescriptor.Type.PASSKEY_PRF)
        f.coordinator.enableWithPasskey(descriptor, PrfAssertion("cred-1", CryptoRandom.bytes(32)))
        assertEquals(BackupMethod.Passkey, f.prefs.preferences.first().method)
        assertEquals("cred-1", f.prefs.preferences.first().passkeyCredentialId)
        assertEquals(BackupOutcome.Succeeded, f.coordinator.runBackup())
        assertEquals(BackupVerificationStatus.Healthy, f.coordinator.verify())

        f.coordinator.disable()
        assertNull(f.vault.load())
        assertFalse(f.scheduler.applied.last().enabled)
        assertEquals(BackupOutcome.NotConfigured, f.coordinator.runBackup())
    }

    @Test
    fun `a new phone restores with the old key and goes on backing up under it`() = runTest {
        val old = fixture()
        assertNull(old.coordinator.findBackup())
        val key = RecoveryKey.generate()
        val typed = key.formatted()
        old.coordinator.enableWithRecoveryKey(key)
        old.coordinator.runBackup()

        val new = fixture(old.blobs)
        val descriptor = checkNotNull(new.coordinator.findBackup())
        assertEquals(
            RestoreOutcome.WrongKey,
            new.coordinator.restore(descriptor, BackupCredential.Recovery(RecoveryKey.generate())),
        )
        assertFalse(sink.committed)
        assertFalse(new.prefs.preferences.first().enabled)

        var last = 0L to 0L
        val outcome = new.coordinator.restore(descriptor, BackupCredential.Recovery(RecoveryKey.parse(typed))) { done, total ->
            last = done to total
        }
        assertEquals(RestoreOutcome.Restored, outcome)
        assertArrayEquals(payload, sink.data.toByteArray())
        assertTrue(sink.committed)
        assertEquals(payload.size.toLong() to payload.size.toLong(), last)
        assertEquals(1, restoredHooks)
        assertEquals(BackupMethod.RecoveryKey, new.prefs.preferences.first().method)
        assertTrue(new.coordinator.matchesStoredRecoveryKey(typed))

        assertEquals(BackupOutcome.Succeeded, new.coordinator.runBackup())
        val prefs = new.prefs.preferences.first()
        assertEquals(2, prefs.lastSequence)
        assertTrue(prefs.lastReusedChunks > 0, "the same key and salt recognise what is already uploaded")
    }

    @Test
    fun `a restore that breaks off changes nothing`() = runTest {
        val old = fixture()
        val key = RecoveryKey.generate()
        val typed = key.formatted()
        old.coordinator.enableWithRecoveryKey(key)
        old.coordinator.runBackup()
        old.blobs.blobs.keys.filter { it.startsWith("chunk/") }.forEach { old.blobs.blobs.remove(it) }
        val new = fixture(old.blobs)
        val descriptor = checkNotNull(new.coordinator.findBackup())
        assertEquals(RestoreOutcome.Unreachable, new.coordinator.restore(descriptor, BackupCredential.Recovery(RecoveryKey.parse(typed))))
        assertFalse(sink.committed)
        assertNull(new.vault.load())
        assertEquals(BackupActivity.Idle, new.coordinator.activity.first())
    }

    @Test
    fun `verifying before any backup exists reports unreachable storage`() = runTest {
        val f = fixture()
        f.coordinator.enableWithRecoveryKey(RecoveryKey.generate())
        assertEquals(BackupVerificationStatus.Unreachable, f.coordinator.verify())
    }

    @Test
    fun `vault round trips both credential kinds and rejects garbage`() = runTest {
        val store = InMemorySecureBlobStore()
        val vault = BackupCredentialVault(store)
        val key = RecoveryKey.generate()
        val expected = RecoveryKey.parse(key.formatted())
        val descriptor = KdfDescriptor(KdfDescriptor.Type.RECOVERY_KEY_ARGON2ID, ByteArray(16) { it.toByte() }, fastKdf)
        vault.save(descriptor, BackupCredential.Recovery(key))
        val loaded = checkNotNull(vault.load())
        assertEquals(expected, (loaded.credential as BackupCredential.Recovery).key)
        assertArrayEquals(descriptor.salt, loaded.descriptor.salt)

        val prf = CryptoRandom.bytes(32)
        vault.save(
            descriptor.let { KdfDescriptor(KdfDescriptor.Type.PASSKEY_PRF, it.salt, it.params) },
            BackupCredential.PasskeyPrf(prf.copyOf()),
        )
        assertArrayEquals(prf, (checkNotNull(vault.load()).credential as BackupCredential.PasskeyPrf).output)

        store.write("settings.backup.credential.v1", byteArrayOf(9, 9, 9))
        assertNull(vault.load())
    }

    @Test
    fun `prf request carries the salt-bound input and the response is parsed`() {
        val descriptor = KdfDescriptor(KdfDescriptor.Type.PASSKEY_PRF, ByteArray(16) { 7 }, fastKdf)
        val input = PasskeyPrfJson.prfInput(descriptor)
        val json = PasskeyPrfJson.requestJson("aether.example", ByteArray(32), input, allowCredentialId = "abc")
        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals("aether.example", root.getValue("rpId").jsonPrimitive.content)
        assertEquals("abc", root.getValue("allowCredentials").jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content)
        val first = root.getValue("extensions").jsonObject.getValue("prf").jsonObject.getValue("eval").jsonObject.getValue("first")
        assertArrayEquals(input, Base64.getUrlDecoder().decode(first.jsonPrimitive.content))

        val output = ByteArray(32) { 3 }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(output)
        val response = """{"id":"cred","type":"public-key","clientExtensionResults":{"prf":{"results":{"first":"$encoded"}}}}"""
        val assertion = PasskeyPrfJson.parseAssertion(response)
        assertEquals("cred", assertion.credentialId)
        assertArrayEquals(output, assertion.output)

        assertThrows<PrfUnsupportedException> { PasskeyPrfJson.parseAssertion("""{"id":"cred","clientExtensionResults":{}}""") }
        assertThrows<PrfUnsupportedException> {
            PasskeyPrfJson.parseAssertion("""{"id":"c","clientExtensionResults":{"prf":{"results":{"first":"AAAA"}}}}""")
        }
    }

    @Test
    fun `constraints follow the preferences`() {
        val spec = BackupConstraints.of(BackupPreferences(method = BackupMethod.RecoveryKey, wifiOnly = false, requireCharging = true))
        assertFalse(spec.unmeteredOnly)
        assertTrue(spec.requiresCharging)
        assertEquals(1, spec.periodDays)
    }
}
