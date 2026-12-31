package com.aether.core.webrtc.testing

import com.aether.core.webrtc.degradation.AudioFirstDegradationFsm
import com.aether.core.webrtc.group.GroupVoice
import com.aether.core.webrtc.group.LinkPair
import com.aether.core.webrtc.group.LiveKitVoiceSender
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.sdp.OpusParameters
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.sdp.VoiceTuner
import com.aether.core.webrtc.stats.CallStatsSample
import com.aether.core.webrtc.stats.LinkMetricsTracker
import com.aether.core.webrtc.video.VideoCodecKind
import com.aether.core.webrtc.video.VideoContentKind
import com.aether.core.webrtc.video.VideoLadder
import com.aether.core.webrtc.video.VideoLayerPlanner
import com.aether.core.webrtc.video.fittedTo

/**
 * The app's own decisions for `tools/weaklink`: what `CallSessionController` does with each second's statistics,
 * with the real classes. Reads one line of numbers per phone and second, and answers with what to send from then on.
 */
private class Brain(private val profile: CallNetworkProfile, private val video: Boolean) {
    private val tracker = LinkMetricsTracker()
    private val fsm = AudioFirstDegradationFsm()
    private val voice = VoiceTuner(profile)
    private val ladder = VideoLadder()

    fun step(n: List<Long>): String {
        val metrics = tracker.update(
            CallStatsSample(
                timestampMs = n[0],
                availableOutgoingBitrateBps = n[1].takeIf { it >= 0 },
                roundTripTimeMs = n[2].takeIf { it >= 0 }?.toDouble(),
                remotePacketsLost = n[3],
                packetsSent = n[4],
                inboundPacketsLost = n[5],
                packetsReceived = n[6],
                audioBytesSent = n[7],
                videoBytesSent = n[8] - n[7],
            ),
        )
        val degraded = fsm.onMetrics(metrics)
        val showsPicture = video && degraded.videoAllowed
        if (video) voice.onProtect(degraded.protectAudio)
        voice.onMetrics(metrics, videoBps = if (showsPicture) SMALLEST_VIDEO_BPS else 0)
        metrics.effectiveUplinkBps?.let(ladder::onUplink)
        val opus = voice.plan.opus
        val layer = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, profile)
            .fittedTo(ladder.size, ladder.maxBitrateBps).layers.lastOrNull()
        return """{"level":"${voice.plan.level}","average":${opus.maxAverageBitrate},"playback":${opus.maxPlaybackRate},""" +
            """"ptime":${opus.ptimeMs},"red":${voice.plan.red},"max":${opus.maxAverageBitrate},"video":$showsPicture,""" +
            """"height":${layer?.height ?: 144},"fps":${layer?.maxFramerate ?: 7},"videoMax":${layer?.maxBitrateBps ?: 0}}"""
    }

    private companion object {
        const val SMALLEST_VIDEO_BPS = 28_000L
    }
}

/** What `LiveKitGroupCall` decides on the slow phone of `tools/weaklink/group.js`. */
private class GroupBrain(profile: CallNetworkProfile) {
    private val up = LinkMetricsTracker()
    private val down = LinkMetricsTracker()
    private val fsm = AudioFirstDegradationFsm()
    private val voice = GroupVoice(profile)

    fun step(n: List<Long>): String {
        val sent = up.update(
            CallStatsSample(
                timestampMs = n[0],
                availableOutgoingBitrateBps = n[1].takeIf { it >= 0 },
                roundTripTimeMs = n[2].takeIf { it >= 0 }?.toDouble(),
                remotePacketsLost = n[3],
                packetsSent = n[4],
            ),
        )
        val got = down.update(
            CallStatsSample(
                timestampMs = n[0],
                roundTripTimeMs = n[5].takeIf { it >= 0 }?.toDouble(),
                inboundPacketsLost = n[6],
                packetsReceived = n[7],
            ),
        )
        val camera = n[9] == 1L && voice.cameraFits && fsm.onMetrics(sent).videoAllowed
        if (n[10] >= 0) voice.onSpeed(LinkPair.Answer(upBps = n[10], downBps = n[11]))
        voice.onSecond(pictures = n[8].toInt(), others = n[12].toInt(), camera = n[9] == 1L)
        voice.onDownlink(got, pictures = n[8].toInt(), others = n[12].toInt())
        voice.onUplink(sent, videoBps = if (camera) GroupVoice.SMALLEST_PICTURE_BPS else 0)
        val opus = LiveKitVoiceSender.opusOf(voice.level(emptyList(), n[0]))
        val wanted = LiveKitVoiceSender.opusOf(voice.wanted)
        fun voiceOf(opus: OpusParameters) = """{"average":${opus.maxAverageBitrate},"playback":${opus.maxPlaybackRate},""" +
            """"ptime":${opus.ptimeMs},"max":${opus.maxAverageBitrate}}"""
        return """{"up":${voiceOf(opus)},"wanted":${voiceOf(wanted)},"small":${voice.smallest(emptyList(), n[0])},""" +
            """"only":${voice.message[1]},"alone":${voice.alone},"look":${voice.look},"ask":${voice.askForSpeed},""" +
            """"upBps":${voice.speeds.first},"downBps":${voice.speeds.second},""" +
            """"needy":${voice.wanted == VoiceLevel.FLOOR},"camera":$camera,"step":"${voice.pictures}",""" +
            """"tiles":${voice.pictures.tiles},"quality":${voice.pictures.quality.ordinal}}"""
    }
}

fun main(args: Array<String>) {
    if (args[0] == "group") {
        val brain = GroupBrain(CallNetworkProfile.valueOf(args[1]))
        generateSequence(::readLine).forEach { line ->
            kotlin.io.println(brain.step(line.split(' ').map { it.toLong() }))
            System.out.flush()
        }
        return
    }
    val brains = List(2) { Brain(CallNetworkProfile.valueOf(args[0]), args[1].toBoolean()) }
    generateSequence(::readLine).forEach { line ->
        val numbers = line.split(' ').map { it.toLong() }
        kotlin.io.println(brains[numbers[0].toInt()].step(numbers.drop(1)))
        System.out.flush()
    }
}
