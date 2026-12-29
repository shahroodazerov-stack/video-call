package com.aether.core.webrtc.ultralow

import com.aether.core.common.log.SafeLogger
import com.aether.core.network.stealth.CallMediaKind
import com.aether.core.network.stealth.CallMediaPacket
import com.aether.core.network.stealth.CallMediaWire
import com.aether.core.network.stealth.CallSetupPayload
import com.aether.core.network.stealth.RoiRequestPayload
import com.aether.core.network.stealth.StealthCallChannel
import com.aether.core.webrtc.e2ee.SFrameCipher
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Decoupled voice codec bridge so `:core:webrtc` never violates module boundaries by depending on
 * `:core:media`. Wired cleanly to `UltraLowVoiceEngine` in `:app` / `:feature:calls`.
 */
interface UltraLowVoiceBridge {
    val activeVoiceKind: CallMediaKind
    fun encodeSuperframe(pcm8k: ShortArray, lowBitrate: Boolean): Pair<ByteArray, Boolean>
    fun decodeSuperframe(kind: CallMediaKind, payload: ByteArray): ShortArray
}

/** One live scrolling caption entry produced by 320–700 b/s Semantic Speech. */
data class LiveSemanticCaption(
    val seq: Int,
    val fromRemote: Boolean,
    val language: SemanticLanguage,
    val text: String,
    val isFinal: Boolean,
    val timestampMs: Long,
)

/** Observable state of an active ultra-low-bandwidth stealth call. */
data class StealthCallState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val callIdHex: String = "",
    val ladder: BitrateLadderState = BitrateLadderFsm().state(),
    val peerPortraitBytes: ByteArray? = null,
    val latestFaceMotion: FaceMotionFrame = FaceMotionFrame.NEUTRAL,
    val latestSurroundingsFrame: SurroundingsFrame? = null,
    val latestRealitySnapshot: ByteArray? = null,
    val captions: List<LiveSemanticCaption> = emptyList(),
    val synthesizedTtsEnabled: Boolean = false,
    val constantCadenceCover: Boolean = false,
    val activeRoiRequest: RoiRequestPayload? = null,
    val sentFrames: Long = 0L,
    val receivedFrames: Long = 0L,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StealthCallState) return false
        return active == other.active &&
            connected == other.connected &&
            callIdHex == other.callIdHex &&
            ladder == other.ladder &&
            (peerPortraitBytes?.contentEquals(other.peerPortraitBytes) ?: (other.peerPortraitBytes == null)) &&
            latestFaceMotion == other.latestFaceMotion &&
            latestSurroundingsFrame == other.latestSurroundingsFrame &&
            (latestRealitySnapshot?.contentEquals(other.latestRealitySnapshot) ?: (other.latestRealitySnapshot == null)) &&
            captions == other.captions &&
            synthesizedTtsEnabled == other.synthesizedTtsEnabled &&
            constantCadenceCover == other.constantCadenceCover &&
            activeRoiRequest == other.activeRoiRequest &&
            sentFrames == other.sentFrames &&
            receivedFrames == other.receivedFrames
    }

    override fun hashCode(): Int {
        var r = active.hashCode()
        r = 31 * r + connected.hashCode()
        r = 31 * r + callIdHex.hashCode()
        r = 31 * r + ladder.hashCode()
        r = 31 * r + (peerPortraitBytes?.contentHashCode() ?: 0)
        r = 31 * r + latestFaceMotion.hashCode()
        r = 31 * r + (latestSurroundingsFrame?.hashCode() ?: 0)
        r = 31 * r + (latestRealitySnapshot?.contentHashCode() ?: 0)
        r = 31 * r + captions.hashCode()
        r = 31 * r + synthesizedTtsEnabled.hashCode()
        r = 31 * r + constantCadenceCover.hashCode()
        r = 31 * r + (activeRoiRequest?.hashCode() ?: 0)
        r = 31 * r + sentFrames.hashCode()
        r = 31 * r + receivedFrames.hashCode()
        return r
    }
}

/**
 * End-to-end encrypted (`SFrameCipher`, RFC 9605) ultra-low-bandwidth stealth call session running
 * over [`MuxKind::CallMedia`](StealthCallChannel) with 1-RTT `< 200 B` setup, automatic 5-gear
 * [BitrateLadderFsm] downshifting (`1 Mbps -> 320 b/s`), Face-Mesh Talking Head, Surroundings ROI,
 * and opt-in Persian/English Semantic Speech TTS.
 */
class StealthCallSession(
    private val contactId: String,
    private val channel: StealthCallChannel,
    private val voiceBridge: UltraLowVoiceBridge?,
    private val portraitVault: PortraitVault?,
    private val tts: OfflineSpeechSynthesizer? = null,
    private val onRemoteAudioPcm: (ShortArray) -> Unit = {},
    private val stealthMode: Boolean = true,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val rng: SecureRandom = SecureRandom(),
) {
    private val fsm = BitrateLadderFsm(stealthMode = stealthMode, initialNowMs = nowMs())
    private val sframe = SFrameCipher()
    private val faceCodec = FaceMeshCodec()
    private val seqCounter = AtomicInteger(0)

    private var callId: ByteArray = ByteArray(16)
    private var localKeyId: Long = CALLER_KEY_ID
    private var lastFrameMs: Long = 0L
    private var rxJob: Job? = null
    private var localPortraitBytes: ByteArray? = null

    private val _state = MutableStateFlow(StealthCallState(ladder = fsm.state()))
    val state: StateFlow<StealthCallState> = _state.asStateFlow()

    /**
     * Starts an outgoing 1-RTT stealth call (`< 200 B` offer), installing directional 32-byte SFrame
     * keys (`KID=1` caller TX, `KID=2` callee TX) and attaching the cached SHA-256 hash of our local
     * reference portrait (0 B if peer already has it).
     */
    suspend fun startOutgoing(
        scope: CoroutineScope,
        sframeKey32: ByteArray,
        sealedKeyBundle: ByteArray,
        localPortrait: ByteArray? = null,
        videoEnabled: Boolean = true,
        existingCallId: ByteArray? = null,
    ): ByteArray {
        callId = existingCallId?.copyOf(16) ?: ByteArray(16).also { rng.nextBytes(it) }
        localKeyId = CALLER_KEY_ID
        localPortraitBytes = localPortrait
        val portraitHash = localPortrait?.let { PortraitVault.sha256(it) }
        installDirectionalKeys(sframeKey32)
        faceCodec.reset()
        lastFrameMs = nowMs()

        val peerCachedPortrait = portraitVault?.load(contactId)
        _state.value = StealthCallState(
            active = true,
            connected = false,
            callIdHex = callId.joinToString("") { "%02x".format(it) },
            ladder = fsm.state(),
            peerPortraitBytes = peerCachedPortrait,
        )
        startReceiveLoop(scope)

        val setup = CallSetupPayload(
            flags = (if (videoEnabled) CallMediaWire.SETUP_FLAG_VIDEO else 0) or
                (if (stealthMode) CallMediaWire.SETUP_FLAG_STEALTH_ONLY else 0) or
                (if (_state.value.constantCadenceCover) CallMediaWire.SETUP_FLAG_CONSTANT_CADENCE else 0),
            codecCaps = DEFAULT_CODEC_CAPS,
            initialGear = fsm.state().gear.level,
            portraitSha256 = portraitHash,
            sealedKeyBundle = sealedKeyBundle,
        )
        sendRawPacket(
            kind = CallMediaKind.SETUP_OFFER,
            payload = setup.encode(),
            flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
            encryptWithSFrame = false,
        )
        return callId.copyOf()
    }

    /** Joins an incoming stealth call on [incomingCallId] with the Double-Ratchet-unwrapped [sframeKey32]. */
    suspend fun acceptIncoming(
        scope: CoroutineScope,
        incomingCallId: ByteArray,
        sframeKey32: ByteArray,
        localPortrait: ByteArray? = null,
    ) {
        require(incomingCallId.size == 16)
        callId = incomingCallId.copyOf()
        localKeyId = CALLEE_KEY_ID
        localPortraitBytes = localPortrait
        installDirectionalKeys(sframeKey32)
        faceCodec.reset()
        lastFrameMs = nowMs()

        _state.value = StealthCallState(
            active = true,
            connected = true,
            callIdHex = callId.joinToString("") { "%02x".format(it) },
            ladder = fsm.state(),
            peerPortraitBytes = portraitVault?.load(contactId),
        )
        startReceiveLoop(scope)

        val accept = CallSetupPayload(
            flags = CallMediaWire.SETUP_FLAG_VIDEO or (if (stealthMode) CallMediaWire.SETUP_FLAG_STEALTH_ONLY else 0),
            codecCaps = DEFAULT_CODEC_CAPS,
            initialGear = fsm.state().gear.level,
            portraitSha256 = localPortrait?.let { PortraitVault.sha256(it) },
            sealedKeyBundle = ByteArray(0),
        )
        sendRawPacket(
            kind = CallMediaKind.SETUP_ACCEPT,
            payload = accept.encode(),
            flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
            encryptWithSFrame = false,
        )
    }

    /** Feeds fresh link telemetry into the 5-gear [BitrateLadderFsm]. */
    fun updateLinkMetrics(sample: LadderLinkSample): BitrateLadderState {
        val next = fsm.onSample(sample)
        _state.update { it.copy(ladder = next) }
        return next
    }

    fun setVisualMode(mode: VisualCallMode) {
        val next = fsm.setVisualMode(mode)
        _state.update { it.copy(ladder = next) }
    }

    fun setSynthesizedTtsEnabled(enabled: Boolean) {
        _state.update { it.copy(synthesizedTtsEnabled = enabled) }
        if (!enabled) tts?.stop()
    }

    fun setConstantCadenceCover(enabled: Boolean) {
        val next = fsm.setConstantCadenceRequested(enabled)
        _state.update { it.copy(constantCadenceCover = enabled, ladder = next) }
    }

    /** Encodes and sends one `200–400 ms` voice superframe via SFrame over `MuxKind::CallMedia`. */
    suspend fun sendVoicePcm(pcm8k: ShortArray): Boolean {
        val st = _state.value
        if (!st.active) return false
        val bridge = voiceBridge ?: return false
        val lowBitrate = st.ladder.gear.level <= CallGear.G2_SUB2K_VOICE.level
        val (encoded, allSilent) = bridge.encodeSuperframe(pcm8k, lowBitrate)
        if (allSilent) {
            return if (st.ladder.constantCadenceActive) {
                sendRawPacket(
                    kind = CallMediaKind.COVER_PAD,
                    payload = ByteArray(32),
                    flags = CallMediaWire.FLAG_CONSTANT_COVER,
                    encryptWithSFrame = false,
                )
            } else {
                // DTX silence savings: 0 bytes transmitted!
                true
            }
        }
        return sendRawPacket(kind = bridge.activeVoiceKind, payload = encoded, flags = 0, encryptWithSFrame = true)
    }

    /** Sends a `320–700 b/s` Semantic Speech packet (offline Vosk Persian/English transcript + prosody). */
    suspend fun sendSemanticUtterance(
        text: String,
        language: SemanticLanguage = SemanticSpeechEngine.detectLanguage(text),
        prosody: SpeechProsody = SpeechProsody(),
        isFinal: Boolean = true,
        isUrgent: Boolean = false,
    ): Boolean {
        if (!_state.value.active || text.isBlank()) return false
        val seq = seqCounter.incrementAndGet() and 0xFFFF
        val pkt = SemanticSpeechPacket(
            utteranceSeq = seq,
            language = language,
            text = text,
            isFinal = isFinal,
            isQuestion = text.trimEnd().endsWith("?") || text.trimEnd().endsWith("؟"),
            isUrgent = isUrgent,
            prosody = prosody,
        )
        appendCaption(LiveSemanticCaption(seq, fromRemote = false, language, text, isFinal, nowMs()))
        return sendRawPacket(
            kind = CallMediaKind.SEMANTIC_SPEECH,
            payload = pkt.encode(),
            flags = 0,
            encryptWithSFrame = true,
        )
    }

    /** Sends one delta-coded Face-Mesh motion frame (`6–20 B`) encrypted with SFrame. */
    suspend fun sendFaceMotion(frame: FaceMotionFrame, forceKeyframe: Boolean = false): Boolean {
        if (!_state.value.active) return false
        val encoded = faceCodec.encode(frame, forceKeyframe)
        val flags = if (forceKeyframe) CallMediaWire.FLAG_KEYFRAME else 0
        return sendRawPacket(kind = CallMediaKind.FACE_MESH, payload = encoded, flags = flags, encryptWithSFrame = true)
    }

    /** Uploads our local reference portrait in encrypted `<= 384 B` chunks (skipped when peer has matching SHA-256). */
    suspend fun sendLocalPortraitChunks(portraitBytes: ByteArray): Boolean {
        if (!_state.value.active) return false
        localPortraitBytes = portraitBytes
        val vault = portraitVault
        val chunks = vault?.splitForTransfer(portraitBytes)
            ?: PortraitVault.sha256(portraitBytes).let { hash ->
                listOf(PortraitTransferChunk(hash, 0, 1, portraitBytes))
            }
        for (chunk in chunks) {
            val ok = sendRawPacket(
                kind = CallMediaKind.PORTRAIT_CHUNK,
                payload = chunk.encode(),
                flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
                encryptWithSFrame = true,
            )
            if (!ok) return false
        }
        return true
    }

    /** Sends one Rear/Surroundings micro-video frame or ROI patch (`4–25 kbps`). */
    suspend fun sendSurroundingsFrame(frame: SurroundingsFrame): Boolean {
        if (!_state.value.active) return false
        return sendRawPacket(
            kind = CallMediaKind.SURROUNDINGS_ROI,
            payload = frame.encode(),
            flags = if (frame.isRoiPatch) 0 else CallMediaWire.FLAG_KEYFRAME,
            encryptWithSFrame = true,
        )
    }

    /** Sends a 1-tap authentic camera snapshot verifying live reality during Face-Mesh or Semantic Speech mode. */
    suspend fun sendRealitySnapshot(jpegBytes: ByteArray): Boolean {
        if (!_state.value.active) return false
        val frame = SurroundingsFrame(
            isRoiPatch = false,
            isRealitySnapshot = true,
            normX = 0,
            normY = 0,
            normWidth = 255,
            normHeight = 255,
            codecId = SurroundingsFrame.CODEC_JPEG,
            seq = seqCounter.incrementAndGet() and 0xFFFF,
            imageBytes = jpegBytes,
        )
        return sendRawPacket(
            kind = CallMediaKind.REALITY_SNAPSHOT,
            payload = frame.encode(),
            flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
            encryptWithSFrame = true,
        )
    }

    /** Sends a 6-byte Tap-to-Sharpen Region-of-Interest request to the remote sender. */
    suspend fun requestTapToSharpen(tapX: Float, tapY: Float): Boolean {
        if (!_state.value.active) return false
        val roi = SurroundingsRoiCodec.buildTapToSharpenRequest(tapX, tapY)
        return sendRawPacket(
            kind = CallMediaKind.ROI_REQUEST,
            payload = roi.encode(),
            flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
            encryptWithSFrame = true,
        )
    }

    /** Ends the stealth call, notifies peers via `SETUP_HANGUP`, and wipes ephemeral SFrame keys. */
    suspend fun hangup(reason: Byte = 0) {
        if (_state.value.active) {
            runCatching {
                sendRawPacket(
                    kind = CallMediaKind.SETUP_HANGUP,
                    payload = byteArrayOf(reason),
                    flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
                    encryptWithSFrame = false,
                )
            }
        }
        rxJob?.cancel()
        rxJob = null
        tts?.stop()
        sframe.removeKey(CALLER_KEY_ID)
        sframe.removeKey(CALLEE_KEY_ID)
        _state.update { it.copy(active = false, connected = false) }
    }

    private fun startReceiveLoop(scope: CoroutineScope) {
        rxJob?.cancel()
        rxJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            channel.incomingPackets.collect { pkt ->
                if (!pkt.callId.contentEquals(callId)) return@collect
                handleIncomingPacket(pkt)
            }
        }
    }

    private fun handleIncomingPacket(pkt: CallMediaPacket) {
        _state.update { it.copy(receivedFrames = it.receivedFrames + 1) }
        when (pkt.mediaKind) {
            CallMediaKind.SETUP_ACCEPT -> _state.update { it.copy(connected = true) }
            CallMediaKind.SETUP_HANGUP -> {
                tts?.stop()
                _state.update { it.copy(active = false, connected = false) }
            }
            CallMediaKind.VOICE_CODEC2, CallMediaKind.VOICE_LPC10, CallMediaKind.VOICE_OPUS -> handleVoicePacket(pkt)
            CallMediaKind.SEMANTIC_SPEECH -> handleSemanticPacket(pkt)
            CallMediaKind.FACE_MESH,
            CallMediaKind.PORTRAIT_CHUNK,
            CallMediaKind.SURROUNDINGS_ROI,
            CallMediaKind.REALITY_SNAPSHOT,
            CallMediaKind.ROI_REQUEST,
            -> handleVisualPacket(pkt)
            CallMediaKind.SETUP_OFFER, CallMediaKind.GEAR_HINT, CallMediaKind.WALKIE_CHUNK, CallMediaKind.COVER_PAD -> Unit
        }
    }

    private fun handleVoicePacket(pkt: CallMediaPacket) {
        val plain = decryptMedia(pkt) ?: return
        val pcm = voiceBridge?.decodeSuperframe(pkt.mediaKind, plain) ?: return
        onRemoteAudioPcm(pcm)
    }

    private fun handleSemanticPacket(pkt: CallMediaPacket) {
        val plain = decryptMedia(pkt) ?: return
        val semantic = runCatching { SemanticSpeechPacket.decode(plain) }.getOrNull() ?: return
        appendCaption(
            LiveSemanticCaption(
                seq = semantic.utteranceSeq,
                fromRemote = true,
                language = semantic.language,
                text = semantic.text,
                isFinal = semantic.isFinal,
                timestampMs = nowMs(),
            ),
        )
        if (_state.value.synthesizedTtsEnabled && semantic.isFinal) {
            tts?.speak(semantic)
        }
        val visemes = SemanticSpeechEngine.textToVisemes(semantic.text, semantic.prosody)
        visemes.firstOrNull { it.jawOpen > 0.1f }?.let { cue ->
            _state.update { st ->
                st.copy(
                    latestFaceMotion = st.latestFaceMotion.copy(
                        timestampMs = nowMs(),
                        jawOpen = cue.jawOpen,
                        mouthFunnel = cue.mouthFunnel,
                        mouthSmileLeft = cue.mouthSmile,
                        mouthSmileRight = cue.mouthSmile,
                    ),
                )
            }
        }
    }

    private fun handleVisualPacket(pkt: CallMediaPacket) {
        val plain = decryptMedia(pkt) ?: return
        when (pkt.mediaKind) {
            CallMediaKind.FACE_MESH -> {
                val motion = runCatching { faceCodec.decode(plain, nowMs()) }.getOrNull()
                if (motion != null) _state.update { it.copy(latestFaceMotion = motion) }
            }
            CallMediaKind.PORTRAIT_CHUNK -> {
                val chunk = runCatching { PortraitTransferChunk.decode(plain) }.getOrNull() ?: return
                val assembled = portraitVault?.acceptChunk(contactId, chunk)
                    ?: if (chunk.totalChunks == 1) chunk.bytes else null
                if (assembled != null) _state.update { it.copy(peerPortraitBytes = assembled) }
            }
            CallMediaKind.SURROUNDINGS_ROI -> {
                val frame = runCatching { SurroundingsFrame.decode(plain) }.getOrNull()
                if (frame != null) _state.update { it.copy(latestSurroundingsFrame = frame) }
            }
            CallMediaKind.REALITY_SNAPSHOT -> {
                val frame = runCatching { SurroundingsFrame.decode(plain) }.getOrNull()
                if (frame != null) _state.update { it.copy(latestRealitySnapshot = frame.imageBytes) }
            }
            CallMediaKind.ROI_REQUEST -> {
                val roi = runCatching { RoiRequestPayload.decode(plain) }.getOrNull()
                if (roi != null) _state.update { it.copy(activeRoiRequest = roi) }
            }
            else -> Unit
        }
    }

    private suspend fun sendRawPacket(
        kind: CallMediaKind,
        payload: ByteArray,
        flags: Int,
        encryptWithSFrame: Boolean,
    ): Boolean {
        val now = nowMs()
        val delta = (now - lastFrameMs).coerceIn(0L, 65_535L).toInt()
        lastFrameMs = now
        val seq = seqCounter.incrementAndGet() and 0xFFFF
        val wirePayload = if (encryptWithSFrame) {
            sframe.encrypt(localKeyId, payload, aadFor(kind))
        } else {
            payload
        }
        val pkt = CallMediaPacket(
            flags = flags,
            callId = callId.copyOf(),
            roomSlot = 0,
            senderSlot = 0,
            mediaKind = kind,
            seq = seq,
            tsMsDelta = delta,
            payload = wirePayload,
        )
        val ok = channel.sendPacket(pkt)
        if (ok) _state.update { it.copy(sentFrames = it.sentFrames + 1) }
        return ok
    }

    private fun decryptMedia(pkt: CallMediaPacket): ByteArray? = runCatching {
        sframe.decrypt(pkt.payload, aadFor(pkt.mediaKind))
    }.onFailure { err ->
        SafeLogger.w(TAG) { "SFrame decrypt failed for ${pkt.mediaKind}: ${err.javaClass.simpleName}" }
    }.getOrNull()

    private fun installDirectionalKeys(masterKey32: ByteArray) {
        val callerKey = PortraitVault.sha256(masterKey32 + "aether-call-caller-v1".encodeToByteArray())
        val calleeKey = PortraitVault.sha256(masterKey32 + "aether-call-callee-v1".encodeToByteArray())
        sframe.addKey(CALLER_KEY_ID, callerKey)
        sframe.addKey(CALLEE_KEY_ID, calleeKey)
    }

    private fun aadFor(kind: CallMediaKind): ByteArray = callId + byteArrayOf(kind.code.toByte())

    private fun appendCaption(caption: LiveSemanticCaption) {
        _state.update { st ->
            val updated = (st.captions + caption).takeLast(MAX_CAPTIONS)
            st.copy(captions = updated)
        }
    }

    companion object {
        private const val TAG = "StealthCallSession"
        private const val CALLER_KEY_ID: Long = 1L
        private const val CALLEE_KEY_ID: Long = 2L
        private const val MAX_CAPTIONS: Int = 24
        private val DEFAULT_CODEC_CAPS: Int = CallMediaWire.CAP_OPUS or
            CallMediaWire.CAP_CODEC2_1300 or
            CallMediaWire.CAP_CODEC2_700C or
            CallMediaWire.CAP_CODEC2_450 or
            CallMediaWire.CAP_LPC10 or
            CallMediaWire.CAP_SEMANTIC_FA or
            CallMediaWire.CAP_SEMANTIC_EN or
            CallMediaWire.CAP_FACE_MESH or
            CallMediaWire.CAP_SURROUNDINGS_ROI
    }
}
