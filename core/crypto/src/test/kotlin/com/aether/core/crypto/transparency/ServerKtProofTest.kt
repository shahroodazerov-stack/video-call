package com.aether.core.crypto.transparency

import com.aether.core.common.hexToBytes
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.identity.IdentityKey
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Proofs served by the Rust gateway (`backend-rs/crates/auth/tests/flow.rs`, `print_kt_fixture`: log seed `[6; 32]`,
 * clock at 1 800 000 000 000 ms, one account whose agreement key is `[9; 32]`, then five more registrations) must
 * verify here: same leaf encoding, same head format, RFC 9162 paths.
 */
class ServerKtProofTest {
    private val user = "01MAA21EQ8KPHWC4JBFX6QM0J1"
    private val identity = IdentityKey("43046bfe4092b3e94994eada15dcc20d8aaa07b658fd3954eb8e0efb8bdca5de".hexToBytes(), ByteArray(32) { 9 })
    private val logKey = "8a875fff1eb38451577acd5afee405456568dd7c89e090863a0557bc7af49f17".hexToBytes()
    private val firstHead = SignedLogHead.deserialize(
        (
            "000000000000000100000000000000011bd90a17bd43a0c0b2c009d174d553865f8b3e8529d8f2122c2cc46f08ecf5d6000001a3185c5000" +
                "00000040a121cc962991010ebeb9b2410a1acffda26a63bdef74e094d756dd0ba855bb4a61e43f1df26ee0cb9dcfe354803772c827" +
                "0b609819d5c0067f8feadacb107d0d"
            ).hexToBytes(),
    )
    private val laterHead = SignedLogHead.deserialize(
        (
            "00000000000000060000000000000006df7501e70ca37b2af4d217a361f4fe7e233440d3ee88f803f618a3b5dbe44b02000001a3185c5000" +
                "00000040deaf57f77940071450e0aa668a680c0f60f268c1da1f20a89799d0dcfede9f8a9673057af480db552bce3d642ec4caca39" +
                "cf791bfb3acd4b9cf3f69aac040f03"
            ).hexToBytes(),
    )
    private val path = listOf(
        "6982ecc4efdc9ee231d30eddae9992fb0ea89662a966a699657862ae5e7cad34",
        "2365fac58c31e9643e1cf7e9402cea61c5cf458459c8493d7cb95ce2aaf5d2a0",
        "854bc19e3a068ba980e168347cfb846ff8e83ab4150c51b1ca9a6fa032115ab2",
    ).map { it.hexToBytes() }

    private fun verifier(state: KtStateStore = BlobKtStateStore.inMemory()) =
        KeyTransparencyVerifier(logKey, state, FakeClock(1_800_000_000_000))

    @Test
    fun `gateway proofs verify and extend the trusted head consistently`() = runTest {
        val state = BlobKtStateStore.inMemory()
        val v = verifier(state)
        assertEquals(KtVerification.Verified(1), v.verify(user, identity, IdentityKeyProof(firstHead, 0, emptyList(), emptyList())))
        assertEquals(KtVerification.Verified(6), v.verify(user, identity, IdentityKeyProof(laterHead, 0, path, path)))
        assertEquals(6, state.lastTrustedHead()!!.treeSize)
        assertEquals(
            KtVerification.Failed(KtVerification.Reason.ROLLBACK),
            v.verify(user, identity, IdentityKeyProof(firstHead, 0, emptyList(), emptyList())),
        )
    }

    @Test
    fun `a substituted key, a forged path or a foreign log key is caught`() = runTest {
        val other = IdentityKey(ByteArray(32) { 1 }, ByteArray(32) { 9 })
        assertEquals(
            KtVerification.Failed(KtVerification.Reason.NOT_INCLUDED),
            verifier().verify(user, other, IdentityKeyProof(laterHead, 0, path, emptyList())),
        )
        val v = verifier()
        v.verify(user, identity, IdentityKeyProof(firstHead, 0, emptyList(), emptyList()))
        val forged = path.mapIndexed { i, h -> if (i == 2) h.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() } else h }
        assertEquals(
            KtVerification.Failed(KtVerification.Reason.INCONSISTENT_LOG),
            v.verify(user, identity, IdentityKeyProof(laterHead, 0, path, forged)),
        )
        assertEquals(
            KtVerification.Failed(KtVerification.Reason.BAD_SIGNATURE),
            KeyTransparencyVerifier(ByteArray(32) { 2 }, BlobKtStateStore.inMemory(), FakeClock(1_800_000_000_000))
                .verify(user, identity, IdentityKeyProof(firstHead, 0, emptyList(), emptyList())),
        )
    }
}
