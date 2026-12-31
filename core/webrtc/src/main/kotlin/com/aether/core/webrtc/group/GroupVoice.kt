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
    private val up = VoiceTuner(profile, blind = true)
    private val down = VoiceTuner(profile, blind = true)
    private val budget = VideoBudget()
    private val offer = PictureOffer()
    private val scout = LinkScout()
    private val listeners = HashMap<String, Need>()
    private var watching = false
    private var uplinkBps: Long? = null

    private class Need(val level: VoiceLevel, val smallOnly: Boolean, val atMillis: Long)

    /** What the others should not exceed for our sake. */
    val wanted: VoiceLevel
        get() = when {
            budget.roomy -> VoiceLevel.CLEAR
            // The pictures come first in growing: they are what fills the link.
            watching -> VoiceLevel.FLOOR
            else -> minOf(down.plan.level, VoiceLevel.CLEAR)
        }

    /** What the others have to know: our [wanted], and whether to ask for no more than the small picture of us. */
    val message: ByteArray get() = byteArrayOf(wanted.ordinal.toByte(), if (offer.smallOnly) 1 else 0)

    /** Our camera sends its small picture and nothing larger. */
    val alone: Boolean get() = offer.smallOnly

    /** See [PictureOffer.look]. */
    val look: Boolean get() = offer.look

    /** Our uplink carries the small picture of our camera beside the voice. */
    var cameraFits = false
        private set
    private var secondsAsked = 0

    /** Another member is to be sent the packets of [LinkPair] now. */
    var askForSpeed = false
        private set

    /** See [VideoBudget.roomy]. */
    val roomy: Boolean get() = budget.roomy

    /** The pictures to ask for. */
    val pictures: VideoBudget.Step get() = budget.step

    fun onProfile(profile: CallNetworkProfile) {
        up.onProfile(profile)
        down.onProfile(profile)
    }

    /** The phone went from one network to another. */
    fun onNetwork() {
        budget.reset()
        offer.reset()
        scout.reset()
        secondsAsked = 0
    }

    /** [videoBps] is what the smallest picture needs, 0 while none is sent: then nothing feeds the estimate, and it is made up. */
    fun onUplink(metrics: LinkMetrics, videoBps: Long) {
        val estimate = metrics.effectiveUplinkBps?.takeIf { videoBps > 0 }
        offer.onUplink(estimate, scout.upBps)
        uplinkBps = estimate.takeUnless { offer.looking }
        up.onMetrics(if (uplinkBps != null) metrics else metrics.copy(availableOutgoingBps = null), videoBps)
    }

    /** Once a second. [others] is how many people there are to hear, and [camera] whether ours is wanted. */
    fun onSecond(pictures: Int, others: Int, camera: Boolean) {
        val up = scout.upBps
        secondsAsked = if (camera && others > 0) secondsAsked + 1 else 0
        cameraFits = when {
            up != null -> up >= CAMERA_BPS
            // It waits for a moment: on a link that is too slow for it the voice would be gone for as long as it takes to notice.
            secondsAsked in 1..SCOUTING -> cameraFits
            else -> camera || others == 0
        }
        val slow = pictures > 0 && budget.step < VideoBudget.Step.HIGH || camera && offer.smallOnly
        askForSpeed = slow && scout.tick(others)
    }

    /** [pictures] is how many there are to show, and [others] how many people there are to hear. */
    fun onDownlink(metrics: LinkMetrics, pictures: Int, others: Int) {
        budget.onDownlink(metrics, pictures, others.coerceAtMost(VOICES), scout.downBps, scout.busy)
        watching = pictures > 0 && budget.step > VideoBudget.Step.NONE
        // The server's estimate of our downlink stays with the server: delay and loss have to do.
        val seen = metrics.copy(availableOutgoingBps = null, uplinkLossFraction = metrics.downlinkLossFraction)
        down.onMetrics(seen, videoBps = if (watching) SMALLEST_PICTURE_BPS else 0)
    }

    val speeds: Pair<Long?, Long?> get() = scout.upBps to scout.downBps

    /** What [LinkPair] found out. */
    fun onSpeed(answer: LinkPair.Answer) = scout.onAnswer(answer.upBps, answer.downBps)

    /** A listener said what it can take; it says so again and again while that is little. */
    fun onNeed(participantId: String, payload: ByteArray, nowMillis: Long) {
        if (payload.size != MESSAGE_BYTES) return
        val level = VoiceLevel.entries.getOrNull(payload[0].toInt()) ?: return
        listeners[participantId] = Need(level, smallOnly = payload[1].toInt() == 1, nowMillis)
    }

    fun level(present: Collection<String>, nowMillis: Long): VoiceLevel {
        listeners.entries.removeAll { (id, need) -> id !in present || nowMillis - need.atMillis > NEED_LASTS_MS }
        return minOf(best, up.plan.level, listeners.values.minOfOrNull { it.level } ?: VoiceLevel.CLEAR)
    }

    /** Those who can send no more than their small picture. */
    fun sendingSmall(nowMillis: Long): Set<String> =
        listeners.filterValues { it.smallOnly && nowMillis - it.atMillis <= NEED_LASTS_MS }.keys

    /** Whether the small picture of our camera has to be the smallest there is. */
    fun smallest(present: Collection<String>, nowMillis: Long): Boolean = level(present, nowMillis) == VoiceLevel.FLOOR

    companion object {
        /** Data message of [message]: the ordinal of the [VoiceLevel] that the sender's downlink carries, and a flag. */
        const val TOPIC = "aether.voice"
        const val REPEAT_MS = 15_000L

        /** The [message] that need not be said. */
        val NO_LIMIT = listOf(VoiceLevel.CLEAR.ordinal.toByte(), 0)
        const val SMALLEST_PICTURE_BPS = 28_000L
        private const val MESSAGE_BYTES = 2
        private const val CAMERA_BPS = 38_000L
        private const val SCOUTING = 5

        /** So many people speak at once at most. */
        private const val VOICES = 3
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
