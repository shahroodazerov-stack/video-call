package com.aether.core.webrtc.e2ee

import io.livekit.android.e2ee.E2EEManager
import io.livekit.android.room.participant.Participant
import io.mockk.mockk
import io.mockk.verify
import livekit.org.webrtc.FrameCryptor
import org.junit.jupiter.api.Test

/** Fails when a LiveKit update moves what [useSenderKeyIndex] reaches for. */
class LiveKitSenderKeyTest {
    @Test
    fun `only the tracks of this device move to the new key`() {
        val manager = E2EEManager(mockk(), mockk())
        val ours = mockk<FrameCryptor>(relaxed = true)
        val theirs = mockk<FrameCryptor>(relaxed = true)
        val field = E2EEManager::class.java.getDeclaredField("frameCryptors").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val cryptors = field.get(manager) as MutableMap<Pair<String, Participant.Identity>, FrameCryptor>
        cryptors["mic" to Participant.Identity("me")] = ours
        cryptors["mic2" to Participant.Identity("bob")] = theirs
        manager.useSenderKeyIndex("me", 3)
        verify(exactly = 1) { ours.setKeyIndex(3) }
        verify(exactly = 0) { theirs.setKeyIndex(any()) }

        manager.useSenderKeyIndex("me", 3)
        verify(exactly = 1) { ours.setKeyIndex(any()) }
        val screen = mockk<FrameCryptor>(relaxed = true)
        cryptors["screen" to Participant.Identity("me")] = screen
        manager.useSenderKeyIndex("me", 3)
        verify(exactly = 1) { screen.setKeyIndex(3) }
        manager.useSenderKeyIndex("me", 4)
        verify(exactly = 1) { ours.setKeyIndex(4) }
    }
}
