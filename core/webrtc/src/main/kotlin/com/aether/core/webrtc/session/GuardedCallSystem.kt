package com.aether.core.webrtc.session

import com.aether.core.common.log.SafeLogger
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.telecom.TelecomCallInfo
import kotlinx.coroutines.CancellationException

/**
 * Keeps OS refusals out of the call state machine. Telecom and the foreground-service rules throw on some devices and
 * in some app states (a background start the OS does not allow, a phone account that was disabled, a missing
 * permission); a throw inside the call manager's state collector would freeze the call's state and keep the finished
 * call as the active one. Each step is tried on its own: a refusal is logged, Telecom is treated as unavailable (the
 * manager then rings and tracks the call itself) and a screen-capture wait reports failure.
 */
internal class GuardedCallSystem(private val delegate: CallSystemIntegration) : CallSystemIntegration {
    override fun reportIncoming(info: TelecomCallInfo): Boolean = guarded("reportIncoming", false) { delegate.reportIncoming(info) }

    override fun placeOutgoing(info: TelecomCallInfo): Boolean = guarded("placeOutgoing", false) { delegate.placeOutgoing(info) }

    override fun markActive(callId: String) = guarded("markActive", Unit) { delegate.markActive(callId) }

    override fun markVideo(callId: String, video: Boolean) = guarded("markVideo", Unit) { delegate.markVideo(callId, video) }

    override fun setAudioRoute(callId: String, route: AudioRoute) =
        guarded("setAudioRoute", Unit) { delegate.setAudioRoute(callId, route) }

    override fun markDisconnected(callId: String, reason: CallEndReason) =
        guarded("markDisconnected", Unit) { delegate.markDisconnected(callId, reason) }

    override fun showNotification(model: CallNotificationModel) = guarded("showNotification", Unit) { delegate.showNotification(model) }

    override fun clearNotification(callId: String) = guarded("clearNotification", Unit) { delegate.clearNotification(callId) }

    override fun showCallWaiting(model: CallNotificationModel) = guarded("showCallWaiting", Unit) { delegate.showCallWaiting(model) }

    override fun clearCallWaiting(callId: String) = guarded("clearCallWaiting", Unit) { delegate.clearCallWaiting(callId) }

    override fun setRingback(on: Boolean) = guarded("setRingback", Unit) { delegate.setRingback(on) }

    override fun setScreenOffAtEar(on: Boolean) = guarded("setScreenOffAtEar", Unit) { delegate.setScreenOffAtEar(on) }

    override fun playBusyTone() = guarded("playBusyTone", Unit) { delegate.playBusyTone() }

    override fun startRinging() = guarded("startRinging", Unit) { delegate.startRinging() }

    override fun stopRinging() = guarded("stopRinging", Unit) { delegate.stopRinging() }

    override suspend fun awaitScreenCaptureForeground(): Boolean = try {
        delegate.awaitScreenCaptureForeground()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SafeLogger.w(TAG, e) { "awaitScreenCaptureForeground refused by the system" }
        false
    }

    private inline fun <T> guarded(step: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SafeLogger.w(TAG, e) { "$step refused by the system" }
        fallback
    }

    private companion object {
        const val TAG = "CallSystem"
    }
}
