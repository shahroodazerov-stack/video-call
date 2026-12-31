package com.aether.core.webrtc.ice

import com.aether.core.webrtc.net.CallNetworkProfile
import livekit.org.webrtc.PeerConnection

/**
 * `RTCConfiguration` for 1:1 calls: Unified Plan, max-bundle, required RTCP-mux, continual gathering (new candidates
 * appear as soon as a new network comes up, the basis of seamless handover) and ECDSA DTLS certificates.
 */
object RtcConfigurationFactory {
    fun create(servers: List<IceServerSpec>, profile: CallNetworkProfile, relayOnly: Boolean = false): PeerConnection.RTCConfiguration {
        val patient = profile == CallNetworkProfile.SURVIVAL_2G
        return PeerConnection.RTCConfiguration(native(servers)).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            keyType = PeerConnection.KeyType.ECDSA
            iceTransportsType = if (relayOnly) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
            iceCandidatePoolSize = if (profile == CallNetworkProfile.SURVIVAL_2G) 0 else 2
            enableCpuOveruseDetection = true
            pruneTurnPorts = true
            enableDscp = true
            enableImplicitRollback = true
            // Faster failure detection so a handover is noticed (and restarted) within ~1 s.
            iceConnectionReceivingTimeout = if (patient) PATIENT_RECEIVING_MS else RECEIVING_TIMEOUT_MS
            iceBackupCandidatePairPingInterval = if (patient) PATIENT_BACKUP_PING_MS else BACKUP_PING_MS
            iceUnwritableTimeMs = unwritableMs(patient)
            audioJitterBufferFastAccelerate = true
            audioJitterBufferMaxPackets = if (profile == CallNetworkProfile.SURVIVAL_2G) JITTER_2G else JITTER_DEFAULT
        }
    }

    /**
     * How long unanswered checks are put up with before the connection counts as lost: on a slow link an answer may take
     * seconds. This is one of the few settings that may change during a call.
     */
    fun unwritableMs(patient: Boolean): Int = if (patient) PATIENT_UNWRITABLE_MS else UNWRITABLE_MS

    fun native(servers: List<IceServerSpec>): List<PeerConnection.IceServer> = servers.map { spec ->
        PeerConnection.IceServer.builder(spec.urls).apply {
            spec.username?.let(::setUsername)
            spec.password?.let(::setPassword)
        }.createIceServer()
    }

    private const val RECEIVING_TIMEOUT_MS = 1_000
    private const val BACKUP_PING_MS = 2_000
    private const val UNWRITABLE_MS = 1_000
    private const val PATIENT_RECEIVING_MS = 6_000
    private const val PATIENT_BACKUP_PING_MS = 15_000
    private const val PATIENT_UNWRITABLE_MS = 8_000
    private const val JITTER_2G = 100
    private const val JITTER_DEFAULT = 50
}
