package com.aether.core.webrtc.sdp

/**
 * Pure-Kotlin SDP rewriter for the ultra-low-bitrate Opus pipeline (Phase 142).
 *
 * Operates on every `m=audio` section independently:
 *  - rewrites (or creates) the Opus `a=fmtp` line with `useinbandfec`, `usedtx`, `cbr`, `maxaveragebitrate`,
 *    `maxplaybackrate`, `stereo` / `sprop-stereo` while preserving unrelated parameters (e.g. `minptime`);
 *  - replaces `a=ptime` / `a=maxptime`;
 *  - completes the `a=fmtp:<red> <opus>/<opus>` line of RFC 2198 `audio/red` (redundancy of Opus frames), in offers adds
 *    RED when the local stack did not, and puts either RED or plain Opus first: a sender uses the first codec;
 *  - asks for `nack`, so that a lost packet of voice is sent again while there is still time to play it.
 * Video bandwidth is never capped here: the other phone would keep a `b=` line's limit for the rest of the call.
 *
 * Line endings of the input are preserved (`\r\n` per RFC 8866, `\n` tolerated).
 */
class SdpMunger {
    enum class Role { OFFER, ANSWER }

    fun munge(
        sdp: String,
        opus: OpusParameters,
        role: Role,
        preferRed: Boolean = false,
    ): String = rewrite(sdp) { rewriteAudio(it, opus, role, preferRed) }

    /**
     * Rewrites what the *other* side described, before it is applied here: that decides how this device sends its voice.
     * Never better than the other side asked for, and with redundancy only if it can take it.
     */
    fun mungeRemote(sdp: String, plan: VoicePlan): String = rewrite(sdp) { section ->
        val pt = findPayloadType(section, "opus")
        val asked = section.firstOrNull { it.startsWith("a=fmtp:$pt ") }?.let { parseFmtp(it.substringAfter(' ')) }.orEmpty()
        val ptime = section.firstOrNull { it.startsWith("a=ptime:") }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        val opus = plan.opus.copy(
            maxAverageBitrate = lower(plan.opus.maxAverageBitrate, asked["maxaveragebitrate"]),
            maxPlaybackRate = lower(plan.opus.maxPlaybackRate, asked["maxplaybackrate"]),
            ptimeMs = if (ptime in PTIMES) maxOf(plan.opus.ptimeMs, ptime) else plan.opus.ptimeMs,
        )
        rewriteAudio(section, opus, Role.ANSWER, plan.red)
    }

    /** The same for the answer of a LiveKit server, whose choice between RED and plain Opus has to stay. */
    fun mungeAnswer(sdp: String, opus: OpusParameters): String = rewrite(sdp) { section ->
        val red = findPayloadType(section, "red")
        rewriteAudio(section, opus, Role.ANSWER, preferRed = red != null && mLinePayloads(section).firstOrNull() == red)
    }

    private fun lower(ours: Int, theirs: String?): Int =
        minOf(ours, theirs?.toIntOrNull()?.takeIf { it >= OpusParameters.MIN_BITRATE } ?: ours)

    private fun rewrite(sdp: String, audio: (List<String>) -> List<String>): String {
        val eol = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val trailing = sdp.endsWith(eol)
        val lines = sdp.split(eol).let { if (trailing) it.dropLast(1) else it }
        val sections = splitSections(lines)
        val out = ArrayList<String>(lines.size + 8)
        sections.forEach { section ->
            val rewritten = when (section.kind) {
                "audio" -> audio(section.lines)
                else -> section.lines
            }
            out += rewritten
        }
        return out.joinToString(eol) + if (trailing) eol else ""
    }

    private class Section(val kind: String?, val lines: List<String>)

    private fun splitSections(lines: List<String>): List<Section> {
        val sections = ArrayList<Section>()
        var current = ArrayList<String>()
        var kind: String? = null
        lines.forEach { line ->
            if (line.startsWith("m=")) {
                sections += Section(kind, current)
                current = ArrayList()
                kind = line.substring(2).substringBefore(' ')
            }
            current += line
        }
        sections += Section(kind, current)
        return sections
    }

    private fun rewriteAudio(section: List<String>, opus: OpusParameters, role: Role, preferRed: Boolean): List<String> {
        val lines = section.toMutableList()
        val opusPt = findPayloadType(lines, "opus") ?: return lines
        upsertOpusFmtp(lines, opusPt, opus)
        val redPt = findPayloadType(lines, "red") ?: if (role == Role.OFFER) addRed(lines, opusPt) else null
        if (redPt != null) ensureRedFmtp(lines, redPt, opusPt)
        val nack = "a=rtcp-fb:$opusPt nack"
        if (nack !in lines) lines.add(rtpmapIndex(lines, opusPt) + 1, nack)
        reorderPayloads(lines, if (preferRed) listOfNotNull(redPt, opusPt) else listOfNotNull(opusPt, redPt))
        setAttribute(lines, "ptime", opus.ptimeMs.toString())
        setAttribute(lines, "maxptime", opus.maxPtimeMs.toString())
        return lines
    }

    private fun findPayloadType(lines: List<String>, codec: String): Int? {
        val regex = Regex("""^a=rtpmap:(\d+)\s+${Regex.escape(codec)}/48000(/\d+)?\s*$""", RegexOption.IGNORE_CASE)
        return lines.firstNotNullOfOrNull { regex.find(it)?.groupValues?.get(1)?.toInt() }
    }

    private fun upsertOpusFmtp(lines: MutableList<String>, pt: Int, opus: OpusParameters) {
        val prefix = "a=fmtp:$pt "
        val index = lines.indexOfFirst { it.startsWith(prefix) }
        val existing = if (index >= 0) parseFmtp(lines[index].removePrefix(prefix)) else linkedMapOf()
        existing["minptime"] = existing["minptime"] ?: "10"
        existing["useinbandfec"] = flag(opus.useInbandFec)
        existing["usedtx"] = flag(opus.useDtx)
        existing["cbr"] = flag(opus.cbr)
        existing["maxaveragebitrate"] = opus.maxAverageBitrate.toString()
        existing["maxplaybackrate"] = opus.maxPlaybackRate.toString()
        existing["stereo"] = flag(opus.stereo)
        existing["sprop-stereo"] = flag(opus.stereo)
        val line = prefix + existing.entries.joinToString(";") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
        if (index >= 0) {
            lines[index] = line
        } else {
            lines.add(rtpmapIndex(lines, pt) + 1, line)
        }
    }

    private fun parseFmtp(params: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        params.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
            val eq = entry.indexOf('=')
            if (eq < 0) map[entry.lowercase()] = "" else map[entry.substring(0, eq).trim().lowercase()] = entry.substring(eq + 1).trim()
        }
        return map
    }

    private fun addRed(lines: MutableList<String>, opusPt: Int): Int {
        val used = mLinePayloads(lines).toSet() + lines.mapNotNull { Regex("""^a=rtpmap:(\d+)""").find(it)?.groupValues?.get(1)?.toInt() }
        val candidate = (63 downTo 35).firstOrNull { it !in used } ?: (96..127).first { it !in used }
        val opusFmtp = lines.indexOfFirst { it.startsWith("a=fmtp:$opusPt ") }
        val insertAt = if (opusFmtp >= 0) opusFmtp + 1 else rtpmapIndex(lines, opusPt) + 1
        lines.add(insertAt, "a=rtpmap:$candidate red/48000/2")
        lines[0] = lines[0] + " " + candidate
        return candidate
    }

    private fun ensureRedFmtp(lines: MutableList<String>, redPt: Int, opusPt: Int) {
        val prefix = "a=fmtp:$redPt "
        val line = "$prefix$opusPt/$opusPt"
        val index = lines.indexOfFirst { it.startsWith(prefix) }
        if (index >= 0) lines[index] = line else lines.add(rtpmapIndex(lines, redPt) + 1, line)
    }

    private fun rtpmapIndex(lines: List<String>, pt: Int): Int = lines.indexOfFirst { it.startsWith("a=rtpmap:$pt ") }

    private fun mLinePayloads(lines: List<String>): List<Int> =
        lines[0].split(' ').drop(M_LINE_FIXED_FIELDS).mapNotNull { it.trim().toIntOrNull() }

    private fun reorderPayloads(lines: MutableList<String>, preferred: List<Int>) {
        val parts = lines[0].split(' ')
        if (parts.size <= M_LINE_FIXED_FIELDS) return
        val head = parts.take(M_LINE_FIXED_FIELDS)
        val payloads = parts.drop(M_LINE_FIXED_FIELDS)
        val preferredStrings = preferred.map { it.toString() }.filter { it in payloads }
        lines[0] = (head + preferredStrings + payloads.filterNot { it in preferredStrings }).joinToString(" ")
    }

    private fun setAttribute(lines: MutableList<String>, name: String, value: String) {
        val prefix = "a=$name:"
        val index = lines.indexOfFirst { it.startsWith(prefix) }
        if (index >= 0) {
            lines[index] = prefix + value
        } else {
            val lastFmtp = lines.indexOfLast { it.startsWith("a=fmtp:") || it.startsWith("a=rtpmap:") }
            lines.add(if (lastFmtp >= 0) lastFmtp + 1 else lines.size, prefix + value)
        }
    }

    private fun flag(value: Boolean) = if (value) "1" else "0"

    private companion object {
        /** `m=<media> <port> <proto>` precede the format list. */
        const val M_LINE_FIXED_FIELDS = 3
        val PTIMES = setOf(20, 40, 60, 120)
    }
}
