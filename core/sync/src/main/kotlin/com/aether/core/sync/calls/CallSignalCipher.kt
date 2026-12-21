package com.aether.core.sync.calls

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.dao.DeviceDao
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.wire.CallSignal
import com.aether.core.sync.inbound.isBrokenSession
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.prekey.SessionBootstrapper
import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import java.io.IOException

/** No callee device could be reached over an end-to-end encrypted session, so nothing was sent. */
class CallSignalSealException(message: String) : IOException(message)

/**
 * End-to-end encryption of 1:1 call signalling. The gateway routes `CallSignal`s on their envelope (call id, users,
 * devices, payload kind) and never needs the SDP or ICE candidates, which reveal every local and public address of
 * both parties and the media fingerprints. Offers, answers, ICE restarts and trickled candidates are therefore sealed
 * with the pairwise Double Ratchet session of the target device: the plaintext is a `CallSignal` holding only the
 * call id and the cleartext variant, and the wire signal keeps that variant with nothing but `sealed` set.
 *
 * An offer addressed to every device of the callee (`to_device = 0`) becomes one sealed offer per device, since each
 * device has its own session; missing sessions are bootstrapped from published prekeys first. Ringing, hangups and
 * TURN requests carry no secrets and pass through, and so do the gateway's own signals (TURN credentials,
 * answered-elsewhere hangups).
 *
 * The receiving side authenticates the sender through the session ([open] decrypts with the device the gateway
 * stamped as sender) and checks that the inner call id and kind match the envelope, so a signal can be neither
 * redirected to another call nor turned into another kind. A content-bearing signal that is not sealed is dropped.
 */
class CallSignalCipher(
    private val sessions: SessionManager,
    private val devices: DeviceDao,
    private val bootstrapper: SessionBootstrapper,
    private val credentials: DeviceCredentials,
    /** Called with the sender and call id of a signal no session here can read, so that the next one can be. */
    private val onUnreadable: suspend (ProtocolAddress, Ulid) -> Unit = { _, _ -> },
) {
    /** The wire signals to send for [signal]: itself when it carries no secrets, else one sealed copy per device. */
    suspend fun seal(signal: CallSignal): List<CallSignal> {
        if (!signal.carriesContent()) return listOf(signal)
        require(signal.sealedBytes().isEmpty) { "signal is already sealed" }
        val callee = Ulid.fromBytes(signal.toUser.toByteArray()).toString()
        val targets = reachableDevices(callee, signal.toDevice)
        if (targets.isEmpty()) throw CallSignalSealException("no end-to-end session with any device of the callee")
        val plaintext = signal.toBuilder().clearFromUser().clearFromDevice().clearToUser().clearToDevice().build().toByteArray()
        return targets.map { device ->
            val ciphertext = sessions.encrypt(ProtocolAddress(callee, device), plaintext).serialize()
            signal.toBuilder().setToDevice(device).withSealedPayload(signal.payloadCase, ByteString.copyFrom(ciphertext)).build()
        }
    }

    /** The cleartext form of an incoming [signal], or null when it must be dropped (unsealed, forged or undecryptable). */
    suspend fun open(signal: CallSignal): CallSignal? {
        if (!signal.carriesContent()) return signal
        return try {
            signal.toBuilder().withPayloadOf(decryptInner(signal)).build()
        } catch (e: RejectedSignal) {
            SafeLogger.w(TAG) { "dropping ${signal.payloadCase} call signal: ${e.message}" }
            null
        }
    }

    private suspend fun decryptInner(signal: CallSignal): CallSignal {
        val sealed = signal.sealedBytes()
        reject(sealed.isEmpty, "unsealed")
        reject(signal.fromDevice !in 1..ProtocolAddress.MAX_DEVICE_ID, "bad sender device")
        reject(signal.fromUser.size() != Ulid.BYTES, "bad sender")
        val sender = ProtocolAddress(Ulid.fromBytes(signal.fromUser.toByteArray()).toString(), signal.fromDevice)
        val inner = try {
            CallSignal.parseFrom(sessions.decrypt(sender, sealed.toByteArray()))
        } catch (e: CryptoException) {
            val callId = signal.callId.takeIf { it.size() == Ulid.BYTES }?.let { Ulid.fromBytes(it.toByteArray()) }
            if (callId != null && e.isBrokenSession()) onUnreadable(sender, callId)
            throw RejectedSignal("decrypt ${e.javaClass.simpleName}", e)
        } catch (e: InvalidProtocolBufferException) {
            throw RejectedSignal("malformed plaintext", e)
        }
        reject(inner.callId != signal.callId || inner.payloadCase != signal.payloadCase, "envelope mismatch")
        reject(!inner.sealedBytes().isEmpty, "nested seal")
        return inner
    }

    private class RejectedSignal(reason: String, cause: Throwable? = null) : Exception(reason, cause)

    private fun reject(condition: Boolean, reason: String) {
        if (condition) throw RejectedSignal(reason)
    }

    private suspend fun reachableDevices(callee: String, toDevice: Int): List<Int> {
        val self = credentials.userId().toString()
        val selfDevice = credentials.deviceId()
        suspend fun directory() = devices.activeDevices(callee).map { it.deviceId }.filterNot { callee == self && it == selfDevice }
        val wanted = if (toDevice != 0) listOf(toDevice) else directory()
        val missing = wanted.filterNot { sessions.hasSession(ProtocolAddress(callee, it)) }.map { DeviceAddress(callee, it) }
            .ifEmpty { if (wanted.isEmpty()) listOf(DeviceAddress(callee, DeviceAddress.ALL_DEVICES)) else emptyList() }
        if (missing.isNotEmpty()) bootstrapper.establish(missing)
        val candidates = if (toDevice == 0 && wanted.isEmpty()) directory() else wanted
        val reachable = candidates.filter { it in 1..ProtocolAddress.MAX_DEVICE_ID && sessions.hasSession(ProtocolAddress(callee, it)) }
        if (reachable.size < candidates.size) {
            SafeLogger.w(TAG) { "${candidates.size - reachable.size} callee device(s) have no session and will not ring" }
        }
        return reachable
    }

    private companion object {
        const val TAG = "CallSignalCipher"
    }
}

private fun CallSignal.carriesContent(): Boolean = when (payloadCase) {
    CallSignal.PayloadCase.OFFER,
    CallSignal.PayloadCase.ANSWER,
    CallSignal.PayloadCase.ICE,
    CallSignal.PayloadCase.ICE_RESTART,
    -> true
    else -> false
}

private fun CallSignal.sealedBytes(): ByteString = when (payloadCase) {
    CallSignal.PayloadCase.OFFER -> offer.sealed
    CallSignal.PayloadCase.ANSWER -> answer.sealed
    CallSignal.PayloadCase.ICE -> ice.sealed
    CallSignal.PayloadCase.ICE_RESTART -> iceRestart.sealed
    else -> ByteString.EMPTY
}

private fun CallSignal.Builder.withSealedPayload(kind: CallSignal.PayloadCase, sealed: ByteString): CallSignal.Builder = when (kind) {
    CallSignal.PayloadCase.OFFER -> setOffer(CallSignal.SdpOffer.newBuilder().setSealed(sealed))
    CallSignal.PayloadCase.ANSWER -> setAnswer(CallSignal.SdpAnswer.newBuilder().setSealed(sealed))
    CallSignal.PayloadCase.ICE -> setIce(CallSignal.IceCandidates.newBuilder().setSealed(sealed))
    CallSignal.PayloadCase.ICE_RESTART -> setIceRestart(CallSignal.IceRestartOffer.newBuilder().setSealed(sealed))
    else -> error("$kind carries no content")
}

private fun CallSignal.Builder.withPayloadOf(inner: CallSignal): CallSignal.Builder = when (inner.payloadCase) {
    CallSignal.PayloadCase.OFFER -> setOffer(inner.offer)
    CallSignal.PayloadCase.ANSWER -> setAnswer(inner.answer)
    CallSignal.PayloadCase.ICE -> setIce(inner.ice)
    CallSignal.PayloadCase.ICE_RESTART -> setIceRestart(inner.iceRestart)
    else -> error("${inner.payloadCase} carries no content")
}
