package com.aether.core.webrtc.media

import android.Manifest
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.aether.core.webrtc.e2ee.CallKeyEnvelope
import com.aether.core.webrtc.e2ee.CallMediaKeyRing
import com.aether.core.webrtc.e2ee.IncomingCallKey
import com.aether.core.webrtc.engine.AudioProcessingConfig
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.engine.PeerConnectionFactoryProvider
import com.aether.core.webrtc.engine.PlaybackPcmListener
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.sdp.SdpInspector
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.sdp.VoicePlan
import com.aether.core.webrtc.session.PeerEvent
import com.aether.core.webrtc.session.PeerSessionConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.ExternalAudioProcessingFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A whole 1:1 call on the real libwebrtc: two phones' media sessions, end-to-end encrypted, over loopback. Each side
 * speaks a tone (written where the microphone's samples would be) and must hear the other's in what it plays. A
 * one-way call or a frame decrypted under the wrong participant plays silence and fails here.
 */
@RunWith(AndroidJUnit4::class)
class TwoWayCallTest {
    @get:Rule
    val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(Dispatchers.Default)
    private val phones = mutableListOf<Phone>()

    /** One phone: its own audio device, factory, keys and media session. [expectedPeer] is who it believes it calls. */
    private inner class Phone(val name: String, expectedPeer: String, polite: Boolean) {
        private val taps = CallAudioTaps()
        private val provider = PeerConnectionFactoryProvider(context, AudioProcessingConfig(), taps)
        val keys = CallMediaKeyRing(name)
        val ice = MutableStateFlow(IceLinkState.NEW)
        private val loudBlocks = AtomicInteger()
        val session: WebRtcPeerSession

        init {
            provider.audioProcessing.setCapturePostProcessing(Tone())
            taps.addPlaybackListener(PlaybackPcmListener { _, _, pcm -> if (peak(pcm) > AUDIBLE) loudBlocks.incrementAndGet() })
            keys.rotateLocal()
            session = WebRtcPeerSession(
                context,
                provider,
                PeerSessionConfig(emptyList(), CallNetworkProfile.STANDARD_4G, polite, name, expectedPeer, keys),
                AudioProcessingConfig(),
            )
            phones += this
        }

        fun connectTo(other: Phone) {
            scope.launch {
                session.events.collect { event ->
                    when (event) {
                        is PeerEvent.LocalCandidate -> other.session.addRemoteCandidate(event.candidate)
                        is PeerEvent.IceState -> ice.value = event.state
                        else -> Unit
                    }
                }
            }
            val mine = checkNotNull(keys.current(name))
            other.keys.acceptRemote(IncomingCallKey(name, CallKeyEnvelope(CALL, mine.keyIndex, mine.material)))
        }

        suspend fun hears(): Boolean = withTimeoutOrNull(HEAR_MS) {
            while (loudBlocks.get() < LOUD_BLOCKS) delay(POLL_MS)
        } != null

        fun close() {
            session.close()
            provider.release()
        }
    }

    /** 440 Hz at a quarter of full scale in place of the microphone (samples are floats in the 16-bit range). */
    private class Tone : ExternalAudioProcessingFactory.AudioProcessing {
        private var rate = 48_000
        private var n = 0L

        override fun initialize(sampleRateHz: Int, numChannels: Int) {
            rate = sampleRateHz
        }

        override fun reset(newRate: Int) {
            rate = newRate
        }

        override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
            val out = buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            repeat(minOf(numFrames, out.remaining())) { i -> out.put(i, (sin(2 * PI * 440 * n++ / rate) * 8_000).toFloat()) }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        phones.forEach { it.close() }
    }

    @Test
    fun bothSidesOfAnEncryptedCallHearEachOther(): Unit = runBlocking {
        // The caller rings every device of the callee (device 0) and learns from the answer that device 2 picked up.
        val caller = Phone("aa:1", expectedPeer = "bb:0", polite = false)
        val callee = Phone("bb:2", expectedPeer = "aa:1", polite = true)
        caller.connectTo(callee)
        callee.connectTo(caller)

        callee.session.setRemoteOffer(caller.session.createOffer(withVideo = false))
        val answer = callee.session.createAnswer(withVideo = false)
        assertTrue("the callee's answer must send its microphone", SdpInspector.authorSends(answer, "audio"))
        caller.session.bindParticipant("bb:2")
        caller.session.setRemoteAnswer(answer)

        listOf(caller, callee).forEach { phone ->
            val connected = withTimeoutOrNull(CONNECT_MS) { phone.ice.first { it == IceLinkState.CONNECTED } }
            assertEquals("${phone.name} never connected", IceLinkState.CONNECTED, connected)
        }
        assertTrue("the caller hears nothing", caller.hears())
        assertTrue("the callee hears nothing", callee.hears())
    }

    /** Hanging up while the voice is being retuned: what is left of that must not touch the connection any more. */
    @Test
    fun hangingUpWhileTheVoiceChanges(): Unit = runBlocking {
        val caller = Phone("aa:1", expectedPeer = "bb:2", polite = false)
        val callee = Phone("bb:2", expectedPeer = "aa:1", polite = true)
        callee.session.setRemoteOffer(caller.session.createOffer(withVideo = false))
        caller.session.setRemoteAnswer(callee.session.createAnswer(withVideo = false))

        // Cancelled before the first step, so it ends there however fast the native side is.
        var wentOn = false
        launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.cancel()
            caller.session.applyVoice(VoicePlan(VoiceLevel.CLEAR))
            wentOn = true
        }.join()
        assertFalse("went on after the call had ended", wentOn)
        phones -= caller
        caller.close()
    }

    private companion object {
        val CALL = ByteArray(16) { 7 }
        const val AUDIBLE = 1_500
        const val LOUD_BLOCKS = 50
        const val CONNECT_MS = 20_000L
        const val HEAR_MS = 20_000L
        const val POLL_MS = 100L

        fun peak(pcm: ByteArray): Int {
            val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var peak = 0
            while (samples.hasRemaining()) peak = maxOf(peak, abs(samples.get().toInt()))
            return peak
        }
    }
}
