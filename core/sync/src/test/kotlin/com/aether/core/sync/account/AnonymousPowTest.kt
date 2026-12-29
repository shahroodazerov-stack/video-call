package com.aether.core.sync.account

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnonymousPowTest {
    @Test
    fun solvesAndVerifies14BitPowAndRejectsTamperedInputs() {
        val challenge = ByteArray(32) { (it * 7 + 1).toByte() }
        val authKey = ByteArray(32) { (it * 13 + 3).toByte() }

        val nonce = AnonymousPow.solve(challenge, authKey, difficultyBits = 14)
        assertTrue(AnonymousPow.verify(challenge, authKey, nonce, difficultyBits = 14))

        val tamperedKey = authKey.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertFalse(AnonymousPow.verify(challenge, tamperedKey, nonce, difficultyBits = 14))
        assertFalse(AnonymousPow.verify(ByteArray(16), authKey, nonce, difficultyBits = 14))
    }
}
