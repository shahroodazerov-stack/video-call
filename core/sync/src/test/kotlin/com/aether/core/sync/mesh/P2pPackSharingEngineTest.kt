package com.aether.core.sync.mesh

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pPackSharingEngineTest {
    private class PipeTransport(private val deliver: suspend (ByteArray) -> Unit) : MeshTransport {
        override val events: Flow<MeshEvent> = emptyFlow()
        override suspend fun start() = Unit
        override suspend fun stop() = Unit
        override suspend fun send(endpointId: String, bytes: ByteArray): Boolean {
            deliver(bytes)
            return true
        }
    }

    @Test
    fun offlineP2pPackTransferVerifiesSha256AndInstallsAtomically() = runTest {
        val aliceDir = Files.createTempDirectory("aether-pack-alice").toFile()
        val bobDir = Files.createTempDirectory("aether-pack-bob").toFile()
        try {
            val packData = ByteArray(10_500) { (it * 31 + 7).toByte() }
            val packDigestHex = MessageDigest.getInstance("SHA-256")
                .digest(packData)
                .joinToString("") { "%02x".format(it) }
            val catalog = listOf(
                OfflineAiPackSpec(
                    id = "vosk-model-small-fa-0.42",
                    title = "Persian Offline ASR",
                    language = "fa",
                    kind = OfflinePackKind.ASR_SPEECH,
                    sha256Hex = packDigestHex,
                    expectedBytes = packData.size.toLong(),
                ),
            )
            File(aliceDir, "vosk-model-small-fa-0.42.pack").writeBytes(packData)

            lateinit var alice: P2pPackSharingEngine
            lateinit var bob: P2pPackSharingEngine
            alice = P2pPackSharingEngine(aliceDir, PipeTransport { bob.handleIncomingFrame("alice", it) }, catalog, chunkSize = 2048)
            bob = P2pPackSharingEngine(bobDir, PipeTransport { alice.handleIncomingFrame("bob", it) }, catalog, chunkSize = 2048)

            assertEquals(setOf("vosk-model-small-fa-0.42"), alice.installedPackIds())
            assertTrue(bob.installedPackIds().isEmpty())

            assertTrue(alice.offerInstalledPack("bob", "vosk-model-small-fa-0.42"))

            assertEquals(setOf("vosk-model-small-fa-0.42"), bob.installedPackIds())
            assertArrayEquals(packData, bob.installedFile("vosk-model-small-fa-0.42").readBytes())
            assertTrue(bob.transfers.value["vosk-model-small-fa-0.42"]?.verifiedInstalled == true)
        } finally {
            aliceDir.deleteRecursively()
            bobDir.deleteRecursively()
        }
    }

    @Test
    fun rejectsTamperedPackWhoseSha256ViolatesPinnedCatalog() = runTest {
        val bobDir = Files.createTempDirectory("aether-pack-tamper").toFile()
        try {
            val sentBack = mutableListOf<ByteArray>()
            val bob = P2pPackSharingEngine(bobDir, PipeTransport { sentBack += it }, OfflineAiPackCatalog.packs, chunkSize = 2048)
            val bogusHash = ByteArray(32) { 0xDE.toByte() }
            val offer = P2pPackSharingEngine.encodeOffer("vosk-model-small-fa-0.42", 4096L, 2, bogusHash)

            assertTrue(bob.handleIncomingFrame("attacker", offer))
            assertTrue(sentBack.isEmpty())
            assertFalse(bob.installedFile("vosk-model-small-fa-0.42").exists())
            assertNotNull(bob.transfers.value["vosk-model-small-fa-0.42"]?.error)
        } finally {
            bobDir.deleteRecursively()
        }
    }
}
