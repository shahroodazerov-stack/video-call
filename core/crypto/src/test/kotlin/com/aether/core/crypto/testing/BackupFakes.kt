package com.aether.core.crypto.testing

import com.aether.core.crypto.backup.BackupBlobStore
import com.aether.core.crypto.backup.BackupSnapshotSource
import com.aether.core.crypto.backup.MediaManifestEntry
import com.aether.core.crypto.backup.SnapshotStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Server-side object store double that records every byte the "server" ever receives. */
class InMemoryBackupBlobStore : BackupBlobStore {
    val objects = ConcurrentHashMap<String, ByteArray>()
    var puts = 0

    override suspend fun exists(name: String) = objects.containsKey(name)

    override suspend fun put(name: String, data: ByteArray) {
        puts++
        objects[name] = data.copyOf()
    }

    override suspend fun get(name: String): ByteArray = objects[name]?.copyOf() ?: throw IOException("missing object")

    override suspend fun list(prefix: String) = objects.keys.filter { it.startsWith(prefix) }.sorted()

    override suspend fun delete(name: String) {
        objects.remove(name)
    }
}

class FakeSnapshotSource(var streams: Map<String, ByteArray>, var media: List<MediaManifestEntry> = emptyList()) : BackupSnapshotSource {
    override suspend fun streams() = streams.map { (name, bytes) -> SnapshotStream(name) { ByteArrayInputStream(bytes) } }

    override suspend fun mediaManifest() = media
}
