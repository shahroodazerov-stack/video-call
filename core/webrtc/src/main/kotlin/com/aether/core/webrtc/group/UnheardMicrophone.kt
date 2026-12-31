package com.aether.core.webrtc.group

import com.aether.core.webrtc.stats.StatsEntry

/**
 * Notices a microphone that the server of a group call does not listen to. LiveKit now and then takes a track and then
 * throws its packets away ("Incoming unhandled RTP ssrc"): nobody in the call is told about the track or hears it, and no
 * error reaches us. What does show is that a server that listens reports on what it receives within a second or two, and
 * this one never does. Publishing the microphone again helps.
 */
class UnheardMicrophone {
    private var ssrc: Long? = null
    private var sentBefore = 0L
    private var unheardChecks = 0
    private var patience = PATIENCE_CHECKS

    /** Call about once a second with the publisher's statistics. True when the microphone should be published again. */
    fun check(entries: Collection<StatsEntry>): Boolean {
        val sending = entries.filter { it.type == "outbound-rtp" && it.isAudio() }.maxByOrNull { it.long("packetsSent") ?: 0 }
        val current = sending?.long("ssrc") ?: return false
        val sent = sending.long("packetsSent") ?: 0
        if (current != ssrc) {
            ssrc = current
            sentBefore = 0
            unheardChecks = 0
        }
        if (entries.any { it.type == "remote-inbound-rtp" && it.isAudio() && it.long("ssrc") == current }) {
            unheardChecks = 0
            patience = PATIENCE_CHECKS
            return false
        }
        // Someone who is silent or muted sends next to nothing, and nothing is reported about that.
        if (sent - sentBefore >= SPEAKING_PACKETS) unheardChecks++
        sentBefore = sent
        if (unheardChecks < patience) return false
        unheardChecks = 0
        // On a link that loses the reports instead, publishing again does not help and must not go on and on.
        patience = (patience * 2).coerceAtMost(MAX_PATIENCE_CHECKS)
        return true
    }

    /** The connection is being made again: what was counted so far says nothing. */
    fun reset() {
        unheardChecks = 0
    }

    private fun StatsEntry.isAudio() = (string("kind") ?: string("mediaType")) == "audio"

    private companion object {
        const val PATIENCE_CHECKS = 5
        const val MAX_PATIENCE_CHECKS = 60
        const val SPEAKING_PACKETS = 5
    }
}
