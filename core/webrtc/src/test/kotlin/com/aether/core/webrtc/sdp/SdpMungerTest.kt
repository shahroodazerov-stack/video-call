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
    private val twoG = OpusProfiles.forProfile(CallNetworkProfile.SURVIVAL_2G)

    private fun lines(sdp: String) = sdp.split("\r\n")
    private fun fmtp(sdp: String, pt: Int): Map<String, String> = lines(sdp).first { it.startsWith("a=fmtp:$pt ") }
        .substringAfter(' ').split(';').associate { it.substringBefore('=') to it.substringAfter('=') }
    private fun audioSection(sdp: String) = lines(sdp).dropWhile { !it.startsWith("m=audio") }.takeWhile { !it.startsWith("m=video") }

    @Test
    fun `2G offer gets 8 kbps FEC DTX VBR narrowband and 60 ms ptime`() {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER)
        val params = fmtp(out, 111)
        assertEquals("1", params["useinbandfec"])
        assertEquals("1", params["usedtx"])
        assertEquals("0", params["cbr"])
        assertEquals("8000", params["maxaveragebitrate"])
        assertEquals("8000", params["maxplaybackrate"])
        assertEquals("0", params["stereo"])
        assertEquals("10", params["minptime"], "existing parameters are preserved")
        assertTrue("a=ptime:60" in audioSection(out))
        assertTrue("a=maxptime:120" in audioSection(out))
    }

    @Test
    fun `degraded floor is 6 kbps`() {
        val degraded = OpusProfiles.forProfile(CallNetworkProfile.STANDARD_4G, degraded = true)
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, degraded, Role.OFFER)
        assertEquals("6000", fmtp(out, 111)["maxaveragebitrate"])
        assertTrue("a=ptime:60" in audioSection(out))
    }

    @ParameterizedTest
    @EnumSource(CallNetworkProfile::class)
    fun `bitrate follows the network profile table`(profile: CallNetworkProfile) {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, OpusProfiles.forProfile(profile), Role.OFFER)
        val bitrate = fmtp(out, 111).getValue("maxaveragebitrate").toInt()
        when (profile) {
            CallNetworkProfile.OFFLINE, CallNetworkProfile.SURVIVAL_2G -> assertTrue(bitrate in 6_000..8_000)
            CallNetworkProfile.CONSTRAINED_3G -> assertEquals(16_000, bitrate)
            CallNetworkProfile.STANDARD_4G, CallNetworkProfile.UNLIMITED_WIFI -> assertTrue(bitrate in 32_000..64_000)
        }
        val ptime = audioSection(out).first { it.startsWith("a=ptime:") }.substringAfter(':').toInt()
        assertEquals(if (profile <= CallNetworkProfile.SURVIVAL_2G) 60 else 20, ptime)
    }

    @Test
    fun `existing RED is moved in front of opus and its fmtp normalised`() {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER)
        assertEquals("m=audio 9 UDP/TLS/RTP/SAVPF 63 111 9 0 8 13 110 126", audioSection(out).first())
        assertEquals("111/111", lines(out).first { it.startsWith("a=fmtp:63 ") }.substringAfter(' '))
        assertEquals(1, lines(out).count { it.startsWith("a=rtpmap:63 ") }, "RED not duplicated")
    }

    @Test
    fun `RED is added to offers that lack it with a free payload type`() {
        val out = munger.munge(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP, twoG, Role.OFFER)
        val section = audioSection(out)
        assertEquals("m=audio 9 UDP/TLS/RTP/SAVPF 63 111 0 8", section.first())
        assertTrue("a=rtpmap:63 red/48000/2" in section)
        assertTrue("a=fmtp:63 111/111" in section)
        val rtpmap = section.indexOf("a=rtpmap:111 OPUS/48000/2")
        assertTrue(section[rtpmap + 1].startsWith("a=fmtp:111 "), "fmtp created right after rtpmap")
        assertEquals(1, section.count { it.startsWith("a=ptime:") })
        assertTrue("a=ptime:60" in section)
    }

    @Test
    fun `answers never introduce RED that the offer did not contain`() {
        val out = munger.munge(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP, twoG, Role.ANSWER)
        assertFalse(out.contains("red/48000"))
        assertEquals("m=audio 9 UDP/TLS/RTP/SAVPF 111 0 8", audioSection(out).first())
    }

    @Test
    fun `RED can be disabled`() {
        val out = munger.munge(SdpFixtures.LIBWEBRTC_OFFER, twoG, Role.OFFER, preferRed = false)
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
        assertTrue(out.contains("maxaveragebitrate=8000"))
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
        val stereo = OpusProfiles.forProfile(CallNetworkProfile.UNLIMITED_WIFI).copy(stereo = true)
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
    fun `sender plan budgets RED redundancy and favours audio`() {
        val plan = AudioEncodingPlan.of(twoG, CallNetworkProfile.SURVIVAL_2G, redEnabled = true)
        assertEquals(16_000, plan.maxBitrateBps)
        assertTrue(plan.adaptivePtime)
        assertTrue(plan.bitratePriority > 1.0)
        val wifiOpus = OpusProfiles.forProfile(CallNetworkProfile.UNLIMITED_WIFI)
        val wifi = AudioEncodingPlan.of(wifiOpus, CallNetworkProfile.UNLIMITED_WIFI, false)
        assertEquals(64_000, wifi.maxBitrateBps)
        assertFalse(wifi.adaptivePtime)
    }

    @Test
    fun `fixture parse sanity`() {
        assertNotNull(SdpFixtures.LIBWEBRTC_OFFER.lines().firstOrNull { it.startsWith("m=audio") })
        assertNull(SdpFixtures.OFFER_WITHOUT_RED_OR_FMTP.lines().firstOrNull { it.contains("red/") })
    }
}
