package com.aether.core.webrtc.session

import android.telecom.DisconnectCause
import com.aether.core.webrtc.notification.CallForegroundController
import com.aether.core.webrtc.notification.CallNotificationKind
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.notification.CallRinger
import com.aether.core.webrtc.telecom.AetherConnection
import com.aether.core.webrtc.telecom.PhoneAccountRegistrar
import com.aether.core.webrtc.telecom.TelecomCallInfo
import com.aether.core.webrtc.telecom.TelecomCallPlacer
import com.aether.core.webrtc.telecom.TelecomCallRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AndroidCallSystemIntegrationTest {
    private val placer = mockk<TelecomCallPlacer>()
    private val connection = mockk<AetherConnection>(relaxed = true)
    private val registry = mockk<TelecomCallRegistry> {
        every { connection("c1") } returns connection
        every { connection("gone") } returns null
    }
    private val registrar = mockk<PhoneAccountRegistrar>()
    private val foreground = mockk<CallForegroundController>(relaxed = true)
    private val ringer = mockk<CallRinger>(relaxed = true)
    private val integration =
        AndroidCallSystemIntegration(placer, registry, registrar, foreground, ringer, mockk(relaxed = true), mockk(relaxed = true))
    private val info = TelecomCallInfo("c1", "peer", "Ada", video = true, incoming = true)

    @Test
    fun telecomCallsRequireARegisteredPhoneAccount() {
        every { registrar.ensureRegistered(any()) } returns false
        assertFalse(integration.reportIncoming(info))
        assertFalse(integration.placeOutgoing(info))
        verify(exactly = 0) { placer.reportIncoming(any()) }

        every { registrar.ensureRegistered(any()) } returns true
        every { placer.reportIncoming(info) } returns true
        every { placer.placeOutgoing(info) } returns true
        assertTrue(integration.reportIncoming(info))
        assertTrue(integration.placeOutgoing(info))
    }

    @Test
    fun endReasonsMapToTelecomDisconnectCauses() {
        val expected = mapOf(
            CallEndReason.HANGUP_LOCAL to DisconnectCause.LOCAL,
            CallEndReason.CANCELLED to DisconnectCause.LOCAL,
            CallEndReason.HANGUP_REMOTE to DisconnectCause.REMOTE,
            CallEndReason.DECLINED to DisconnectCause.REJECTED,
            CallEndReason.BUSY to DisconnectCause.BUSY,
            CallEndReason.MISSED to DisconnectCause.MISSED,
            CallEndReason.NO_ANSWER to DisconnectCause.MISSED,
            CallEndReason.ANSWERED_ELSEWHERE to DisconnectCause.ANSWERED_ELSEWHERE,
            CallEndReason.FAILED to DisconnectCause.ERROR,
        )
        expected.forEach { (reason, cause) ->
            integration.markDisconnected("c1", reason)
            verify { connection.markDisconnected(cause) }
        }
        integration.markDisconnected("gone", CallEndReason.FAILED)
    }

    @Test
    fun connectionStateAndDeviceSideEffectsAreDelegated() = runTest {
        integration.markActive("c1")
        integration.markVideo("c1", true)
        integration.markActive("gone")
        verify { connection.markActive() }
        verify { connection.setVideo(true) }

        val model = CallNotificationModel("c1", "Ada", CallNotificationKind.ONGOING, video = false)
        integration.showNotification(model)
        integration.clearNotification("c1")
        integration.startRinging()
        integration.stopRinging()
        coEvery { foreground.awaitMediaProjectionType(any()) } returns true
        assertTrue(integration.awaitScreenCaptureForeground())
        verify { foreground.show(model) }
        verify { foreground.stop("c1") }
        verify { ringer.start(null) }
        verify { ringer.stop() }
    }
}
