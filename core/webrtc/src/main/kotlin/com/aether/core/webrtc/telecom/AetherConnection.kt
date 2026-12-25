package com.aether.core.webrtc.telecom

import android.net.Uri
import android.os.Build
import android.os.OutcomeReceiver
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import androidx.annotation.RequiresApi
import com.aether.core.common.log.SafeLogger

/**
 * Self-managed Telecom connection for one Aether call (Phase 147). Every callback is forwarded to
 * [TelecomCallEvents]; the media engine drives the connection state back through [markActive] / [markDisconnected].
 */
class AetherConnection internal constructor(
    val info: TelecomCallInfo,
    private val registry: TelecomCallRegistry,
) : Connection() {
    private val events: TelecomCallEvents? get() = registry.events

    /** The route the call wants and Telecom has not switched to yet; its reports of other routes are stale until then. */
    @Volatile
    private var wantedRoute: TelecomAudioEndpoint? = null

    @Volatile
    private var endpoints: List<CallEndpoint> = emptyList()

    @Volatile
    private var telecomMuted = false

    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        connectionCapabilities = CAPABILITY_HOLD or CAPABILITY_SUPPORT_HOLD or CAPABILITY_MUTE or
            (if (info.video) CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL or CAPABILITY_SUPPORTS_VT_REMOTE_BIDIRECTIONAL else 0)
        audioModeIsVoip = true
        videoState = if (info.video) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
        setAddress(Uri.fromParts(PhoneAccountRegistrar.URI_SCHEME, info.peerId, null), TelecomManager.PRESENTATION_ALLOWED)
        setCallerDisplayName(info.displayName, TelecomManager.PRESENTATION_ALLOWED)
        registry.attach(info.callId, this)
    }

    override fun onShowIncomingCallUi() {
        events?.onShowIncomingCallUi(info.callId)
    }

    override fun onAnswer(videoState: Int) {
        events?.onAnswer(info.callId, VideoProfile.isVideo(videoState) && info.video)
    }

    override fun onAnswer() = onAnswer(if (info.video) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY)

    override fun onReject() {
        events?.onReject(info.callId)
    }

    override fun onReject(rejectReason: Int) = onReject()

    override fun onDisconnect() {
        events?.onDisconnect(info.callId)
    }

    override fun onAbort() {
        events?.onDisconnect(info.callId)
    }

    override fun onHold() {
        setOnHold()
        events?.onHold(info.callId, held = true)
    }

    override fun onUnhold() {
        setActive()
        events?.onHold(info.callId, held = false)
    }

    override fun onSilence() {
        events?.onSilence(info.callId)
    }

    @Deprecated("Deprecated in API 34; onCallEndpointChanged/onMuteStateChanged are used there")
    override fun onCallAudioStateChanged(state: CallAudioState?) {
        if (state == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        onMuted(state.isMuted)
        requestWantedRoute()
        onRoute(routeOf(state.route))
    }

    /** Moves the call to [route] if Telecom offers it, now or as soon as it does. */
    fun requestRoute(route: TelecomAudioEndpoint) {
        wantedRoute = route
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) requestWantedEndpoint() else requestWantedRoute()
    }

    @Suppress("DEPRECATION")
    private fun requestWantedRoute() {
        val mask = when (wantedRoute) {
            TelecomAudioEndpoint.EARPIECE -> CallAudioState.ROUTE_EARPIECE
            TelecomAudioEndpoint.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            TelecomAudioEndpoint.WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
            TelecomAudioEndpoint.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            else -> return
        }
        // No audio state yet: tried again when Telecom reports the first one.
        val audio = callAudioState ?: return
        when {
            audio.route == mask -> Unit
            audio.supportedRouteMask and mask == 0 -> wantedRoute = null
            else -> setAudioRoute(mask)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun requestWantedEndpoint() {
        val wanted = wantedRoute ?: return
        if (endpoints.isEmpty()) return
        val endpoint = endpoints.firstOrNull { endpointOf(it) == wanted }
        if (endpoint == null) {
            wantedRoute = null
            return
        }
        requestCallEndpointChange(
            endpoint,
            Runnable::run,
            object : OutcomeReceiver<Void, CallEndpointException> {
                override fun onResult(result: Void?) = settled()

                override fun onError(error: CallEndpointException) {
                    SafeLogger.w(TAG, error) { "telecom kept its audio route" }
                    settled()
                }

                private fun settled() {
                    if (wantedRoute == wanted) wantedRoute = null
                }
            },
        )
    }

    private fun onRoute(route: TelecomAudioEndpoint) {
        val wanted = wantedRoute
        if (wanted != null && wanted != route) return
        wantedRoute = null
        events?.onAudioEndpoint(info.callId, route)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onAvailableCallEndpointsChanged(availableEndpoints: MutableList<CallEndpoint>) {
        endpoints = availableEndpoints
        requestWantedEndpoint()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) = onRoute(endpointOf(callEndpoint))

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun endpointOf(endpoint: CallEndpoint): TelecomAudioEndpoint = when (endpoint.endpointType) {
        CallEndpoint.TYPE_EARPIECE -> TelecomAudioEndpoint.EARPIECE
        CallEndpoint.TYPE_SPEAKER -> TelecomAudioEndpoint.SPEAKER
        CallEndpoint.TYPE_WIRED_HEADSET -> TelecomAudioEndpoint.WIRED_HEADSET
        CallEndpoint.TYPE_BLUETOOTH -> TelecomAudioEndpoint.BLUETOOTH
        CallEndpoint.TYPE_STREAMING -> TelecomAudioEndpoint.STREAMING
        else -> TelecomAudioEndpoint.UNKNOWN
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onMuteStateChanged(isMuted: Boolean) = onMuted(isMuted)

    /**
     * Telecom repeats its own mute state with every change of the audio and does not know of a mute made in the app. Only a
     * change of it is someone pressing a button; a repeated "not muted" must not open the microphone again.
     */
    private fun onMuted(muted: Boolean) {
        if (muted == telecomMuted) return
        telecomMuted = muted
        events?.onMuteRequested(info.callId, muted)
    }

    /** Media is flowing (outgoing answered, or incoming accepted). */
    fun markActive() {
        if (state != STATE_ACTIVE) setActive()
    }

    fun markDialing() = setDialing()

    fun markDisconnected(reason: Int) {
        if (state == STATE_DISCONNECTED) return
        setDisconnected(DisconnectCause(reason))
        destroy()
        registry.remove(info.callId)
        SafeLogger.i(TAG) { "telecom connection closed (cause=$reason)" }
    }

    fun setVideo(enabled: Boolean) {
        videoState = if (enabled) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
    }

    private fun routeOf(route: Int): TelecomAudioEndpoint = when (route) {
        CallAudioState.ROUTE_EARPIECE -> TelecomAudioEndpoint.EARPIECE
        CallAudioState.ROUTE_SPEAKER -> TelecomAudioEndpoint.SPEAKER
        CallAudioState.ROUTE_WIRED_HEADSET -> TelecomAudioEndpoint.WIRED_HEADSET
        CallAudioState.ROUTE_BLUETOOTH -> TelecomAudioEndpoint.BLUETOOTH
        else -> TelecomAudioEndpoint.UNKNOWN
    }

    private companion object {
        const val TAG = "AetherConnection"
    }
}
