package com.aether.core.webrtc.group

import com.aether.core.common.log.SafeLogger
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.sdp.OpusParameters
import com.aether.core.webrtc.sdp.SdpMunger
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.sdp.VoiceTuner
import com.aether.core.webrtc.sdp.applyVoice
import com.aether.core.webrtc.stats.LinkMetrics
import io.livekit.android.room.Room
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription

/**
 * How well this device may speak in a group call. The server passes voice on as it is, so whoever speaks has to suit the
 * slowest link among those who listen: every member says what its own downlink carries, and speaks no better than its
 * uplink and the slowest listener allow.
 */
internal class GroupVoice(profile: CallNetworkProfile, private val best: VoiceLevel = VoiceLevel.CLEAR) {
    private val up = VoiceTuner(profile)
    private val down = VoiceTuner(profile)
    private val listeners = HashMap<String, Need>()
    private var uplinkBps: Long? = null

    private class Need(val level: VoiceLevel, val atMillis: Long)

    /** What the others should not exceed for our sake. */
    val wanted: VoiceLevel get() = minOf(down.plan.level, VoiceLevel.CLEAR)

    fun onProfile(profile: CallNetworkProfile) {
        up.onProfile(profile)
        down.onProfile(profile)
    }

    fun onUplink(metrics: LinkMetrics, videoBps: Long) {
        uplinkBps = metrics.effectiveUplinkBps
        up.onMetrics(metrics, videoBps)
    }

    fun onDownlink(metrics: LinkMetrics) {
        // The server's estimate of our downlink stays with the server: delay and loss have to do. Until they show that it is
        // slow, we take it to be as fast as our uplink.
        val guess = uplinkBps?.takeIf { !down.full && it > down.plan.level.wireBps }
        down.onMetrics(metrics.copy(availableOutgoingBps = guess, uplinkLossFraction = metrics.downlinkLossFraction))
    }

    /** A listener said what it can take; it says so again and again while that is little. */
    fun onNeed(participantId: String, payload: ByteArray, nowMillis: Long) {
        val level = payload.singleOrNull()?.let { VoiceLevel.entries.getOrNull(it.toInt()) } ?: return
        listeners[participantId] = Need(level, nowMillis)
    }

    fun level(present: Collection<String>, nowMillis: Long): VoiceLevel {
        listeners.entries.removeAll { (id, need) -> id !in present || nowMillis - need.atMillis > NEED_LASTS_MS }
        return minOf(best, up.plan.level, listeners.values.minOfOrNull { it.level } ?: VoiceLevel.CLEAR)
    }

    /** The most video this device can take, seen from how its downlink does. */
    fun limit(profile: CallNetworkProfile): CallNetworkProfile = when (down.plan.level.takeIf { down.full }) {
        VoiceLevel.FLOOR -> minOf(profile, CallNetworkProfile.SURVIVAL_2G)
        VoiceLevel.LEAN -> minOf(profile, CallNetworkProfile.CONSTRAINED_3G)
        else -> profile
    }

    companion object {
        /** Data message with one byte: the ordinal of the [VoiceLevel] that the sender's downlink carries. */
        const val TOPIC = "aether.voice"
        const val REPEAT_MS = 15_000L
        private const val NEED_LASTS_MS = 50_000L
    }
}

/**
 * Changes how the voice sent to a LiveKit room is packed. Packet length is only read from the server's description, so the
 * one it gave last is applied again with ours in it, without telling the server: see `WebRtcPeerSession.applyVoice`.
 */
internal class LiveKitVoiceSender(private val munger: SdpMunger = SdpMunger()) {
    private var applied: Pair<VoiceLevel, String>? = null

    /** Cheap when nothing changed: LiveKit negotiates on its own, which undoes the change, so this is asked regularly. */
    fun apply(room: Room, level: VoiceLevel) = LiveKitPublisher.use(room) { pc ->
        val now = pc.remoteDescription?.description
        if (now != null && applied != level to now && pc.signalingState() == PeerConnection.SignalingState.STABLE) {
            try {
                retune(pc, now, level)
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "voice not retuned" }
                if (pc.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                    runCatching { await { pc.setLocalDescription(it, SessionDescription(SessionDescription.Type.ROLLBACK, "")) } }
                }
            }
            applied = level to pc.remoteDescription?.description.orEmpty()
        }
    }

    private fun retune(pc: PeerConnection, said: String, level: VoiceLevel) {
        val sender = pc.senders.firstOrNull { it.track()?.kind() == MediaStreamTrack.AUDIO_TRACK_KIND } ?: return
        val offer = checkNotNull(await { pc.createOffer(it, MediaConstraints()) })
        // A track of ours is waiting for LiveKit's own offer.
        if (sections(offer.description) != sections(said)) return
        await { pc.setLocalDescription(it, offer) }
        val answer = munger.mungeAnswer(said, opusOf(level))
        await { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        sender.applyVoice(opusOf(level))
        SafeLogger.i(TAG) { "group voice $level" }
    }

    private fun sections(sdp: String): Int = sdp.lineSequence().count { it.startsWith("m=") }

    private fun await(start: (SdpObserver) -> Unit): SessionDescription? {
        val done = CompletableFuture<SessionDescription?>()
        start(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                done.complete(sdp)
            }

            override fun onSetSuccess() {
                done.complete(null)
            }

            override fun onCreateFailure(error: String?) {
                done.completeExceptionally(IllegalStateException(error))
            }

            override fun onSetFailure(error: String?) {
                done.completeExceptionally(IllegalStateException(error))
            }
        })
        return done.get(STEP_MS, TimeUnit.MILLISECONDS)
    }

    companion object {
        private const val TAG = "GroupVoice"
        private const val STEP_MS = 2_000L

        /** Longer packets than between two phones: everyone in the room receives everyone's. */
        fun opusOf(level: VoiceLevel): OpusParameters =
            if (level > VoiceLevel.LEAN) level.opus.copy(ptimeMs = VoiceLevel.LEAN.opus.ptimeMs) else level.opus
    }
}
