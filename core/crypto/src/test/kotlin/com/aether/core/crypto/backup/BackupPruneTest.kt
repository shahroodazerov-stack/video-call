package com.aether.core.crypto.backup

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.primitives.Argon2Params
import com.aether.core.crypto.testing.FakeSnapshotSource
import com.aether.core.crypto.testing.InMemoryBackupBlobStore
import com.aether.core.crypto.testing.RecordingRestoreSink
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BackupPruneTest {
    private val dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined)
    private val fastArgon = Argon2Params(iterations = 1, memoryKiB = 256, parallelism = 1)
    private val chunker = ContentDefinedChunker(minSize = 1024, avgSize = 4096, maxSize = 16 * 1024)
    private val store = InMemoryBackupBlobStore()
    private val clock = FakeClock()
    private val source = FakeSnapshotSource(mapOf("db" to Random(3).nextBytes(120_000)))
    private val recovery = BackupCredential.Recovery(RecoveryKey.generate())
    private val keys = BackupKeys.derive(recovery, BackupKeys.newDescriptor(KdfDescriptor.Type.RECOVERY_KEY_ARGON2ID, fastArgon))
    private val engine = BackupEngine(store, source, clock, dispatchers, chunker)

    /** Rewrites a third of the snapshot, so every generation has chunks of its own. */
    private fun mutate(seed: Int) {
        val db = source.streams.getValue("db").copyOf()
        Random(seed).nextBytes(40_000).copyInto(db, 40_000)
        source.streams = mapOf("db" to db)
    }

    private fun manifests() = store.objects.keys.filter { it.startsWith(BackupFormat.MANIFEST_PREFIX) }.toSet()

    private fun chunks() = store.objects.keys.filter { it.startsWith(BackupFormat.CHUNK_PREFIX) }.toSet()

    private fun referenced(vararg ids: String, with: BackupKeys = keys): Set<String> = ids.flatMap { id ->
        val manifest = BackupFormat.openOwnManifest(with, id.hexToId(), store.objects.getValue("manifest/$id"))!!
        manifest.streams.flatMap { s -> s.chunks.map { BackupFormat.chunkName(it.id) } }
    }.toSet()

    private fun String.hexToId() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `only the newest two generations and the chunks they use are kept`() = runTest {
        val results = (1L..5L).map { seq ->
            mutate(seq.toInt())
            clock.advanceBy(60_000)
            engine.createBackup(keys, seq)
        }
        assertEquals(listOf(0, 0, 1, 1, 1), results.map { it.retiredGenerations })
        assertTrue(results.drop(2).all { it.deletedChunks > 0 }, "rewritten chunks of a retired generation go")
        val (previous, latest) = results.takeLast(2).map { it.backupIdHex }
        assertEquals(setOf("manifest/$previous", "manifest/$latest"), manifests())
        assertEquals(referenced(previous, latest), chunks(), "no chunk outlives every generation that used it")

        // Both kept generations still restore completely.
        val restorer = BackupRestorer(store, dispatchers)
        for (id in listOf(previous, latest)) {
            val sink = RecordingRestoreSink()
            restorer.restore(recovery, sink, id)
            assertTrue(sink.didCommit)
        }
        val sink = RecordingRestoreSink()
        restorer.restore(recovery, sink)
        assertArrayEquals(source.streams.getValue("db"), sink.committed["db"])
    }

    @Test
    fun `orphaned uploads and other keys' generations are never deleted`() = runTest {
        val otherKeys = BackupKeys.derive(
            BackupCredential.Recovery(RecoveryKey.generate()),
            BackupKeys.newDescriptor(KdfDescriptor.Type.RECOVERY_KEY_ARGON2ID, fastArgon),
        )
        val foreign = engine.createBackup(otherKeys, 1)
        store.objects["chunk/" + "ab".repeat(32)] = byteArrayOf(1)
        store.objects["manifest/" + "cd".repeat(16)] = byteArrayOf(2, 3)
        store.objects["manifest/not-hex"] = byteArrayOf(4)
        repeat(4) {
            mutate(10 + it)
            engine.createBackup(keys, it + 1L)
        }
        assertTrue("manifest/${foreign.backupIdHex}" in manifests(), "a manifest under another key stays")
        assertTrue(referenced(foreign.backupIdHex, with = otherKeys).all { it in chunks() }, "and so do its chunks")
        assertTrue("chunk/" + "ab".repeat(32) in chunks(), "an unreferenced upload may belong to a backup in flight")
        assertTrue("manifest/" + "cd".repeat(16) in manifests())
        assertTrue("manifest/not-hex" in manifests())
        assertEquals(5, manifests().size)
    }

    @Test
    fun `a failing prune never fails the backup and is retried by the next one`() = runTest {
        var failing = true
        val flaky = object : BackupBlobStore by store {
            override suspend fun delete(name: String) {
                if (failing) throw IOException("offline")
                store.delete(name)
            }
        }
        val engine = BackupEngine(flaky, source, clock, dispatchers, chunker)
        repeat(4) {
            mutate(20 + it)
            assertEquals(0, engine.createBackup(keys, it + 1L).retiredGenerations)
        }
        assertEquals(4, manifests().size)
        failing = false
        mutate(30)
        val result = engine.createBackup(keys, 5)
        assertEquals(3, result.retiredGenerations)
        assertEquals(2, manifests().size)
        assertTrue(BackupFormat.manifestName(result.backupIdHex.hexToId()) in manifests())
    }

    @Test
    fun `the generation just written is kept even when another device wrote a higher sequence`() = runTest {
        val single = BackupEngine(store, source, clock, dispatchers, chunker, retainedGenerations = 1)
        mutate(40)
        val ahead = single.createBackup(keys, 100)
        mutate(41)
        val current = single.createBackup(keys, 7)
        assertEquals(setOf("manifest/${current.backupIdHex}"), manifests())
        assertEquals(1, current.retiredGenerations)
        assertTrue(ahead.backupIdHex != current.backupIdHex)
        assertThrows<IllegalArgumentException> { BackupEngine(store, source, clock, dispatchers, chunker, retainedGenerations = 0) }
    }

    /** A store that refuses puts past [quota] bytes in all, like the gateway's per-account backup quota. */
    private class QuotaStore(private val inner: InMemoryBackupBlobStore, private val quota: Int) : BackupBlobStore by inner {
        override suspend fun put(name: String, data: ByteArray) {
            val used = inner.objects.filterKeys { it != name }.values.sumOf { it.size }
            if (used + data.size > quota) throw BackupQuotaExceededException("full")
            inner.put(name, data)
        }
    }

    @Test
    fun `a full quota retires old generations instead of locking out the new one`() = runTest {
        val quoted = QuotaStore(store, quota = 300_000)
        val engine = BackupEngine(quoted, source, clock, dispatchers, chunker)
        val first = engine.createBackup(keys, 1)
        source.streams = mapOf("db" to Random(50).nextBytes(120_000))
        val second = engine.createBackup(keys, 2)
        // Two unrelated 120 kB generations fill most of the quota; a third cannot fit beside both.
        source.streams = mapOf("db" to Random(51).nextBytes(120_000))
        val third = engine.createBackup(keys, 3)
        assertEquals(setOf("manifest/${second.backupIdHex}", "manifest/${third.backupIdHex}"), manifests())
        assertTrue("manifest/${first.backupIdHex}" !in manifests())
        assertTrue(third.reusedChunks > 0, "chunks the refused attempt uploaded are reused")
        val sink = RecordingRestoreSink()
        BackupRestorer(store, dispatchers).restore(recovery, sink)
        assertArrayEquals(source.streams.getValue("db"), sink.committed["db"])

        // A generation that cannot fit even alone still fails, and nothing that restores is lost.
        source.streams = mapOf("db" to Random(52).nextBytes(400_000))
        assertThrows<BackupQuotaExceededException> { engine.createBackup(keys, 4) }
        assertTrue("manifest/${third.backupIdHex}" in manifests())
        val again = RecordingRestoreSink()
        BackupRestorer(store, dispatchers).restore(recovery, again, third.backupIdHex)
        assertTrue(again.didCommit)
    }
}
