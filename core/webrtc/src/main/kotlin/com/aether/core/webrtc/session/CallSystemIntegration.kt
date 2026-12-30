package com.aether.core.webrtc.session

import android.telecom.DisconnectCause
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.notification.CallDeviceFeedback
import com.aether.core.webrtc.notification.CallForegroundController
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.notification.CallRinger
import com.aether.core.webrtc.notification.CallWaitingNotifier
import com.aether.core.webrtc.telecom.PhoneAccountRegistrar
import com.aether.core.webrtc.telecom.TelecomCallInfo
import com.aether.core.webrtc.telecom.TelecomCallPlacer
import com.aether.core.webrtc.telecom.TelecomCallRegistry
import com.aether.core.webrtc.telecom.endpoint
import javax.inject.Inject
import javax.inject.Singleton

/** OS-facing side effects of the call manager (Telecom, notification/FGS, ringer); faked in tests. */
interface CallSystemIntegration {
    fun reportIncoming(info: TelecomCallInfo): Boolean
    fun placeOutgoing(info: TelecomCallInfo): Boolean
    fun markActive(callId: String)
    fun markVideo(callId: String, video: Boolean)

    /** Tells Telecom where the call plays; it owns the route of its calls and would otherwise switch back to its own. */
    fun setAudioRoute(callId: String, route: AudioRoute)
    fun markDisconnected(callId: String, reason: CallEndReason)
    fun showNotification(model: CallNotificationModel)
    fun clearNotification(callId: String)
    fun showCallWaiting(model: CallNotificationModel)
    fun clearCallWaiting(callId: String)

    /** The tone a caller hears while the other phone rings. */
    fun setRingback(on: Boolean)
    fun setScreenOffAtEar(on: Boolean)
    fun playBusyTone()
    fun startRinging()
    fun stopRinging()

    /** Phase 155: waits until the call service may hold a MediaProjection (foreground type mediaProjection). */
    suspend fun awaitScreenCaptureForeground(): Boolean
}

/** Ending a call ends everything else that represents it on the device; called when a call log entry is due. */
fun interface CallLifecycleListener {
    fun onCallEnded(call: EndedCall)
}

/** Snapshot of a finished call handed to [CallLifecycleListener]s (history, analytics). */
data class EndedCall(
    val callId: String,
    val peer: CallPeer,
    val direction: CallDirectionKind,
    val video: Boolean,
    val reason: CallEndReason,
    val startedAtMillis: Long,
    val connectedAtMillis: Long?,
    val endedAtMillis: Long,
    val quality: CallQualitySummary,
    /** It asked into a group call. */
    val group: Boolean = false,
)

@Singleton
class AndroidCallSystemIntegration @Inject constructor(
    private val placer: TelecomCallPlacer,
    private val registry: TelecomCallRegistry,
    private val registrar: PhoneAccountRegistrar,
    private val foreground: CallForegroundController,
    private val ringer: CallRinger,
    private val callWaiting: CallWaitingNotifier,
    private val feedback: CallDeviceFeedback,
) : CallSystemIntegration {
    override fun reportIncoming(info: TelecomCallInfo): Boolean = registrar.ensureRegistered(LABEL) && placer.reportIncoming(info)

    override fun placeOutgoing(info: TelecomCallInfo): Boolean = registrar.ensureRegistered(LABEL) && placer.placeOutgoing(info)

    override fun markActive(callId: String) {
        registry.connection(callId)?.markActive()
    }

    override fun markVideo(callId: String, video: Boolean) {
        registry.connection(callId)?.setVideo(video)
    }

    override fun setAudioRoute(callId: String, route: AudioRoute) {
        registry.requestRoute(callId, route.endpoint)
    }

    override fun markDisconnected(callId: String, reason: CallEndReason) {
        val cause = when (reason) {
            CallEndReason.HANGUP_LOCAL, CallEndReason.CANCELLED, CallEndReason.MOVED -> DisconnectCause.LOCAL
            CallEndReason.HANGUP_REMOTE -> DisconnectCause.REMOTE
            CallEndReason.DECLINED -> DisconnectCause.REJECTED
            CallEndReason.BUSY -> DisconnectCause.BUSY
            CallEndReason.MISSED, CallEndReason.NO_ANSWER -> DisconnectCause.MISSED
            CallEndReason.ANSWERED_ELSEWHERE -> DisconnectCause.ANSWERED_ELSEWHERE
            CallEndReason.FAILED -> DisconnectCause.ERROR
        }
        registry.connection(callId)?.markDisconnected(cause)
    }

    override fun showNotification(model: CallNotificationModel) = foreground.show(model)

    override fun clearNotification(callId: String) = foreground.stop(callId)

    override fun showCallWaiting(model: CallNotificationModel) = callWaiting.show(model)

    override fun clearCallWaiting(callId: String) = callWaiting.clear(callId)

    override fun setRingback(on: Boolean) = feedback.setRingback(on)

    override fun setScreenOffAtEar(on: Boolean) = feedback.setScreenOffAtEar(on)

    override fun playBusyTone() = feedback.playBusy()

    override fun startRinging() = ringer.start()

    override fun stopRinging() = ringer.stop()

    override suspend fun awaitScreenCaptureForeground(): Boolean = foreground.awaitMediaProjectionType()

    private companion object {
        const val LABEL = "پیام‌رسان"
    }
}
