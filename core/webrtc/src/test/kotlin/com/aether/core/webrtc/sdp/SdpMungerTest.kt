package com.aether.core.webrtc.sdp

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.sdp.SdpMunger.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SdpMungerTest {
    private val munger = SdpMunger()
    private val twoG = VoiceLevel.FLOOR.opus

    private fun lines(sdp: String) = sdp.split("\r\n")
    private fun fmtp(sdp: String, pt: Int): Map<String, String> = lines(sdp).first { it.startsWith("a=fmtp:$pt ") }
        .substringAfter(' ').split(';').associate { it.substringBefore('=') to it.substringAfter('=') }
    private fun audioSection(sdp: String) = lines(sdp).dropWhile { !it.startsWith("m=audio") }.takeWhile { !it.startsWith("m=video") }

    @Test
    fun `2G offer gets 6 kbps FEC DTX VBR narrowband and 120 ms ptime`() {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER)
        val params = fmtp(out, 111)
        assertEquals("1", params["useinbandfec"])
        assertEquals("1", params["usedtx"])
        assertEquals("0", params["cbr"])
        assertEquals("6000", params["maxaveragebitrate"])
        assertEquals("8000", params["maxplaybackrate"])
        assertEquals("0", params["stereo"])
        assertEquals("10", params["minptime"], "existing parameters are preserved")
        assertTrue("a=ptime:120" in audioSection(out))
        assertTrue("a=maxptime:120" in audioSection(out))
    }

    @ParameterizedTest
    @EnumSource(CallNetworkProfile::class)
    fun `bitrate follows the network profile table`(profile: CallNetworkProfile) {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, VoiceLevel.best(profile).opus, Role.OFFER)
        val bitrate = fmtp(out, 111).getValue("maxaveragebitrate").toInt()
        val ptime = audioSection(out).first { it.startsWith("a=ptime:") }.substringAfter(':').toInt()
        val expected = when (profile) {
            CallNetworkProfile.OFFLINE, CallNetworkProfile.SURVIVAL_2G -> 6_000 to 120
            CallNetworkProfile.CONSTRAINED_3G -> 12_000 to 60
            CallNetworkProfile.STANDARD_4G -> 24_000 to 40
            CallNetworkProfile.UNLIMITED_WIFI -> 32_000 to 20
        }
        assertEquals(expected, bitrate to ptime)
    }

    @Test
    fun `existing RED is moved in front of opus and its fmtp normalised`() {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER, preferRed = true)
        assertEquals("m=audio 9 UDP/TLS/RTP/SAVPF 63 111 9 0 8 13 110 126", audioSection(out).first())
        assertEquals("111/111", lines(out).first { it.startsWith("a=fmtp:63 ") }.substringAfter(' '))
        assertEquals(1, lines(out).count { it.startsWith("a=rtpmap:63 ") }, "RED not duplicated")
    }

    @Test
    fun `RED is added to offers that lack it with a free payload type`() {
        val out = munger.munge(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP, twoG, Role.OFFER)
        val section = audioSection(out)
        assertEquals("m=audio 9 UDP/TLS/RTP/SAVPF 111 63 0 8", section.first())
        assertTrue("a=rtpmap:63 red/48000/2" in section)
        assertTrue("a=fmtp:63 111/111" in section)
        val rtpmap = section.indexOf("a=rtpmap:111 OPUS/48000/2")
        assertEquals("a=rtcp-fb:111 nack", section[rtpmap + 1])
        assertTrue(section[rtpmap + 2].startsWith("a=fmtp:111 "), "fmtp created with its codec")
        assertEquals(1, section.count { it.startsWith("a=ptime:") })
        assertTrue("a=ptime:120" in section)
    }

    @Test
    fun `lost voice is asked for again, and that is said once`() {
        val once = munger.mungeRemote(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP, VoicePlan(VoiceLevel.FLOOR))
        val twice = munger.mungeRemote(once, VoicePlan(VoiceLevel.FLOOR))
        assertEquals(1, audioSection(twice).count { it == "a=rtcp-fb:111 nack" })
        assertEquals(once, twice)
    }

    @Test
    fun `answers never introduce RED that the offer did not contain`() {
        val out = munger.munge(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP, twoG, Role.ANSWER)
        assertFalse(out.contains("red/48000"))
        assertEquals("m=audio 9 UDP/TLS/RTP/SAVPF 111 0 8", audioSection(out).first())
    }

    @Test
    fun `plain opus comes first unless told otherwise`() {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER)
        assertEquals("m=audio 9 UDP/TLS/RTP/SAVPF 111 63 9 0 8 13 110 126", audioSection(out).first())
    }

    @Test
    fun `free payload type skips ones already in use`() {
        val sdp = SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP.replace(" 0 111 8", " 0 111 8 63").replace(
            "a=ptime:20",
            "a=rtpmap:63 CN/16000\r\na=ptime:20",
        )
        val out = munger.munge(sdp, twoG, Role.OFFER)
        assertTrue(out.contains("a=rtpmap:62 red/48000/2"))
        assertTrue(out.contains("a=fmtp:62 111/111"))
    }

    @Test
    fun `munging is idempotent`() {
        val once = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER)
        val twice = munger.munge(once, twoG, Role.OFFER)
        assertEquals(once, twice)
    }

    @Test
    fun `non audio sections are untouched and line endings preserved`() {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER)
        val before = SdpFixtures.LIBWEBRTC_OFFER.substringAfter("m=video")
        assertEquals(before, out.substringAfter("m=video"))
        assertTrue(out.endsWith("\r\n"))
        assertFalse(out.replace("\r\n", "").contains('\n'))
    }

    @Test
    fun `LF-only input stays LF-only`() {
        val lf = SdpFixtures.LIBWEBRTC_OFFER.replace("\r\n", "\n")
        val out = munger.munge(lf, twoG, Role.OFFER)
        assertFalse(out.contains('\r'))
        assertTrue(out.contains("maxaveragebitrate=6000"))
    }

    @Test
    fun `video is left without a bandwidth cap on 2G`() {
        val munged = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER)
        assertFalse(lines(munged).any { it.startsWith("b=") })
    }

    @Test
    fun `sdp without audio is returned unchanged`() {
        val sdp = "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        assertEquals(sdp, munger.munge(sdp, twoG, Role.OFFER))
    }

    @Test
    fun `audio section without opus is untouched`() {
        val sdp = "v=0\r\ns=-\r\nm=audio 9 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\n"
        assertEquals(sdp, munger.munge(sdp, twoG, Role.OFFER))
    }

    @Test
    fun `stereo flag for wifi spatial calls`() {
        val stereo = VoiceLevel.FULL.opus.copy(stereo = true)
        val params = fmtp(munger.munge(SdpFixtures.LIBWEBRTC_OFFER, stereo, Role.OFFER), 111)
        assertEquals("1", params["stereo"])
        assertEquals("1", params["sprop-stereo"])
        assertEquals("48000", params["maxplaybackrate"])
    }

    @Test
    fun `opus parameter validation`() {
        assertThrows<IllegalArgumentException> { OpusParameters(5_000, 20, 60, 8_000) }
        assertThrows<IllegalArgumentException> { OpusParameters(6_000, 30, 60, 8_000) }
        assertThrows<IllegalArgumentException> { OpusParameters(6_000, 60, 20, 8_000) }
    }

    @Test
    fun `what the other side described is applied with our own level`() {
        val theirs = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, VoiceLevel.FULL.opus, Role.OFFER)
        val out = munger.mungeRemote(theirs, VoicePlan(VoiceLevel.FLOOR))
        assertEquals("6000", fmtp(out, 111)["maxaveragebitrate"])
        assertTrue("a=ptime:120" in audioSection(out))
        assertTrue(audioSection(out).first().contains("SAVPF 111 63 "))
        assertEquals(theirs.substringAfter("m=video"), out.substringAfter("m=video"))
    }

    @Test
    fun `we never send better voice than the other side asked for`() {
        val theirs = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, VoiceLevel.FLOOR.opus, Role.OFFER)
        val out = munger.mungeRemote(theirs, VoicePlan(VoiceLevel.FULL))
        assertEquals("6000", fmtp(out, 111)["maxaveragebitrate"])
        assertEquals("8000", fmtp(out, 111)["maxplaybackrate"])
        assertTrue("a=ptime:120" in audioSection(out))
    }

    @Test
    fun `redundancy is switched by the order of the codecs, and only if the other side has it`() {
        val red = VoicePlan(VoiceLevel.FLOOR, red = true)
        assertTrue(audioSection(munger.mungeRemote(SdpFixtures.LIBWEBRTC_OFFER, red)).first().contains("SAVPF 63 111 "))
        val without = munger.mungeRemote(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP, red)
        assertFalse(without.contains("red/48000"))
        assertTrue(audioSection(without).first().contains("SAVPF 111 "))
    }

    @Test
    fun `the codec a group server chose stays`() {
        val plain = munger.mungeAnswer(SdpFixtures.LIBWEBRTC_OFFER, twoG)
        assertTrue(audioSection(plain).first().contains("SAVPF 111 63 "))
        val red = munger.mungeAnswer(munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER, preferRed = true), twoG)
        assertTrue(audioSection(red).first().contains("SAVPF 63 111 "))
    }

    @Test
    fun `fixture parse sanity`() {
        assertNotNull(SdpFixtures.LIBWEBRTC_OFFER.lines().firstOrNull { it.startsWith("m=audio") })
        assertNull(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP.lines().firstOrNull { it.contains("red/") })
    }
}
