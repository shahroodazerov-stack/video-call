package com.aether.core.webrtc.engine

/**
 * Builder for libwebrtc field-trial strings ("Name/Group/Name2/Group2/"). The order is stable so that the
 * same configuration always yields byte-identical strings (it is logged and compared in tests).
 */
class FieldTrials private constructor(private val trials: Map<String, String>) {
    fun with(name: String, group: String): FieldTrials {
        require(name.isNotBlank() && '/' !in name && '/' !in group) { "invalid field trial $name/$group" }
        return FieldTrials(trials + (name to group))
    }

    fun asString(): String = trials.entries.joinToString(separator = "") { "${it.key}/${it.value}/" }

    companion object {
        private const val ENABLED = "Enabled"

        fun empty(): FieldTrials = FieldTrials(linkedMapOf())

        /**
         * Aether defaults: RFC 2198 RED for Opus (survives 25–30 % loss), Opus DTX noise-pumping avoidance,
         * flexible FEC for video and the AV1/VP9 SVC encoder paths. Probing for more bandwidth is left to video: a voice
         * call has no use for it, and the padding cost more than the voice. Video may shrink to 10 kbps instead of 30, below
         * which it used to crowd out the voice on a 50 kbps link.
         */
        fun aetherDefaults(): FieldTrials = empty()
            .with("WebRTC-Audio-Red-For-Opus", ENABLED)
            .with("WebRTC-Audio-OpusAvoidNoisePumpingDuringDtx", ENABLED)
            .with("WebRTC-Audio-AlrProbing", "Disabled")
            .with("WebRTC-Video-MinVideoBitrate", "Enabled,br:10kbps")
            .with("WebRTC-FlexFEC-03-Advertised", ENABLED)
            .with("WebRTC-FlexFEC-03", ENABLED)
            .with("WebRTC-Video-QualityScaling", ENABLED)
    }
}
