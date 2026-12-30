package com.aether.core.webrtc.session

import com.aether.core.common.navigation.CallLink

/**
 * Tiny in-call state messages exchanged over the 1:1 data channel (DTLS-protected end to end): 1-byte type +
 * 1-byte flag (or the call link, for [MoveTo]). Kept separate from signaling so mute/camera indicators update without a server round trip.
 */
sealed interface CallControlMessage {
    data class Muted(val muted: Boolean) : CallControlMessage
    data class CameraOn(val on: Boolean) : CallControlMessage
    data class Held(val held: Boolean) : CallControlMessage

    /** The sender's video shows its screen, not its camera. */
    data class Presenting(val on: Boolean) : CallControlMessage

    /** The call goes on in a room, because the sender adds someone. */
    data class MoveTo(val link: CallLink) : CallControlMessage

    fun encode(): ByteArray = when (this) {
        is Muted -> byteArrayOf(TYPE_MUTED, flag(muted))
        is CameraOn -> byteArrayOf(TYPE_CAMERA, flag(on))
        is Held -> byteArrayOf(TYPE_HELD, flag(held))
        is Presenting -> byteArrayOf(TYPE_PRESENTING, flag(on))
        is MoveTo -> byteArrayOf(TYPE_MOVE) + link.encoded().toByteArray()
    }

    companion object {
        private const val TYPE_MUTED: Byte = 1
        private const val TYPE_CAMERA: Byte = 2
        private const val TYPE_HELD: Byte = 3
        private const val TYPE_MOVE: Byte = 4
        private const val TYPE_PRESENTING: Byte = 5

        /** Returns `null` for unknown/garbled messages (forward compatible). */
        fun decode(bytes: ByteArray): CallControlMessage? {
            if (bytes.size > 2 && bytes[0] == TYPE_MOVE) return CallLink.parse(bytes.decodeToString(startIndex = 1))?.let(::MoveTo)
            if (bytes.size != 2) return null
            val on = bytes[1].toInt() != 0
            return when (bytes[0]) {
                TYPE_MUTED -> Muted(on)
                TYPE_CAMERA -> CameraOn(on)
                TYPE_HELD -> Held(on)
                TYPE_PRESENTING -> Presenting(on)
                else -> null
            }
        }

        private fun flag(value: Boolean): Byte = if (value) 1 else 0
    }
}
