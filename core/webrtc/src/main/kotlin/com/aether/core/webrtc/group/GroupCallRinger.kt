package com.aether.core.webrtc.group

import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.proto.wire.CallSignal
import com.aether.core.webrtc.session.LocalCallIdentity
import com.aether.core.webrtc.signaling.CallSignalingTransport
import com.google.protobuf.ByteString
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

/**
 * Rings people into a call room. Each gets an offer of its own, so that the gateway wakes a sleeping phone, stops the
 * other devices of whoever answered and keeps the missed call, all as for a 1:1 call.
 */
class GroupCallRinger @Inject constructor(
    private val transport: CallSignalingTransport,
    private val identity: LocalCallIdentity,
    private val ids: UlidGenerator,
) {
    /** One person being rung. */
    class Ringing internal constructor(internal val callId: ByteArray, internal val userId: ByteArray)

    /** Returns who was reached; [room] fills in what the offer is for. */
    suspend fun ring(users: List<ByteArray>, video: Boolean, room: CallSignal.SdpOffer.Builder.() -> Unit): List<Ringing> =
        users.mapNotNull { user ->
            val ringing = Ringing(ids.next().toBytes(), user)
            ringing.takeIf { send(it) { setOffer(CallSignal.SdpOffer.newBuilder().setVideo(video).apply(room)) } }
        }

    /** Nobody is waiting in the call any more: whoever has not answered sees a missed call. */
    suspend fun cancel(ringing: List<Ringing>) = ringing.forEach {
        val reason = CallSignal.HangupDetail.newBuilder().setReason(CallSignal.HangupDetail.Reason.TIMEOUT)
        send(it) { setHangup(reason) }
    }

    private suspend fun send(to: Ringing, payload: CallSignal.Builder.() -> Unit): Boolean = try {
        transport.send(
            CallSignal.newBuilder()
                .setCallId(ByteString.copyFrom(to.callId))
                .setFromUser(ByteString.copyFrom(identity.userId))
                .setFromDevice(identity.deviceId)
                .setToUser(ByteString.copyFrom(to.userId))
                .apply(payload)
                .build(),
        )
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SafeLogger.w(TAG, e) { "a member could not be rung" }
        false
    }

    private companion object {
        const val TAG = "GroupCallRinger"
    }
}
