package com.aether.core.webrtc.e2ee

import com.aether.core.common.log.SafeLogger
import io.livekit.android.e2ee.E2EEManager
import io.livekit.android.room.participant.Participant
import java.util.Collections
import java.util.WeakHashMap
import livekit.org.webrtc.FrameCryptor

/**
 * Makes the tracks this device sends use the key at [keyIndex]. LiveKit leaves its senders at index 0 and offers no way
 * to move them, but our key changes with every member who joins or leaves: without this, whoever joins later is sent a
 * key that is never used and hears nothing. `consumer-rules.pro` keeps the field.
 *
 * LiveKit frees these objects on a thread of its own when a track or the room goes away, and one used at that moment
 * takes the whole app down. So each is touched once per key only, however often this is called, and the caller must not
 * ask for a room that is disconnected.
 */
internal fun E2EEManager.useSenderKeyIndex(participantId: String, keyIndex: Int) {
    try {
        (cryptorsField.get(this) as Map<*, *>).entries.toList().forEach { (trackAndOwner, cryptor) ->
            val owner = (trackAndOwner as Pair<*, *>).second as Participant.Identity
            if (owner.value == participantId) (cryptor as FrameCryptor).moveTo(keyIndex)
        }
    } catch (e: RuntimeException) {
        // LiveKit changes the map on its own threads; the next refresh of the call tries again.
        SafeLogger.w("LiveKitSenderKey", e) { "sender key index not applied" }
    }
}

private fun FrameCryptor.moveTo(keyIndex: Int) {
    if (movedTo[this] == keyIndex) return
    setKeyIndex(keyIndex)
    movedTo[this] = keyIndex
}

private val movedTo = Collections.synchronizedMap(WeakHashMap<FrameCryptor, Int>())

private val cryptorsField by lazy { E2EEManager::class.java.getDeclaredField("frameCryptors").apply { isAccessible = true } }
