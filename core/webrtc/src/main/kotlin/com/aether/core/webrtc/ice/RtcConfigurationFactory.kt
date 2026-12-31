package com.aether.core.webrtc.ice

import com.aether.core.webrtc.net.CallNetworkProfile
import livekit.org.webrtc.PeerConnection

/**
 * `RTCConfiguration` for 1:1 calls: Unified Plan, max-bundle, required RTCP-mux, continual gathering (new candidates
 * appear as soon as a new network comes up, the basis of seamless handover) and ECDSA DTLS certificates.
 */
object RtcConfigurationFactory {
    fun create(servers: List<IceServerSpec>, profile: CallNetworkProfile, relayOnly: Boolean = false): PeerConnection.RTCConfiguration {
        val iceServers = servers.map { spec ->
            PeerConnection.IceServer.builder(spec.urls).apply {
                spec.username?.let(::setUsername)
                spec.password?.let(::setPassword)
                if (spec.unverifiedTls) setTlsCertPolicy(PeerConnection.TlsCertPolicy.TLS_CERT_POLICY_INSECURE_NO_CHECK)
            }.createIceServer()
        }
        return PeerConnection.RTCConfiguration(iceServers).apply {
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
            iceConnectionReceivingTimeout = RECEIVING_TIMEOUT_MS
            iceBackupCandidatePairPingInterval = BACKUP_PING_MS
            iceUnwritableTimeMs = UNWRITABLE_MS
            audioJitterBufferFastAccelerate = true
            audioJitterBufferMaxPackets = if (profile == CallNetworkProfile.SURVIVAL_2G) JITTER_2G else JITTER_DEFAULT
        }
    }

    private const val RECEIVING_TIMEOUT_MS = 1_000
    private const val BACKUP_PING_MS = 2_000
    private const val UNWRITABLE_MS = 1_000
    private const val JITTER_2G = 100
    private const val JITTER_DEFAULT = 50
}
