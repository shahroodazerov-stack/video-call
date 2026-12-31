package com.aether.feature.calls.active

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.captions.CaptionStatus
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallTelemetry
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.feature.calls.screenshare.ScreenCaptureContract
import com.aether.feature.calls.screenshare.systemAudioShareSupported
import com.aether.feature.calls.testing.callState
import com.aether.feature.calls.testing.reduceMotion
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ActiveCallScreenUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun calmMotion() = reduceMotion()

    private val events = mutableListOf<String>()
    private val actions = ActiveCallActions(
        onToggleMute = { events += "mute" },
        onHangUp = { events += "hangUp" },
        onAnswer = { events += "answer:$it" },
        onDecline = { events += "decline" },
        onAcceptVideo = { events += "acceptVideo" },
        onDeclineVideo = { events += "declineVideo" },
        onNoiseMode = { events += "noise:$it" },
        onToggleCaptions = { events += "captions" },
        onInstallCaptionModel = { events += "install" },
        onShareScreen = { events += "share" },
        onStopSharing = { events += "stopShare" },
        onWatchTogether = { events += "watch" },
        onAddPerson = { events += "add" },
    )

    private fun show(
        model: CallScreenUiModel,
        captions: CaptionsUiModel = CaptionsUiModel(),
        inPip: Boolean = false,
        video: CallVideoSlots = CallVideoSlots(),
    ) {
        rule.setContent { AetherTheme { ActiveCallScreen(model, actions, captions = captions, inPip = inPip, video = video) } }
    }

    private fun openTools() = rule.onNodeWithTag(CallTestTags.MORE).performClick()

    @Test
    fun incomingVideoCallOffersVoiceVideoAndDecline() {
        show(CallScreenMapper.map(callState(CallPhase.RINGING_LOCAL, video = true, direction = CallDirectionKind.INCOMING), 0))
        rule.onNodeWithText("تماس تصویری ورودی").assertIsDisplayed()
        rule.onNodeWithTag(CallTestTags.ANSWER_VIDEO).performClick()
        rule.onNodeWithTag(CallTestTags.ANSWER).performClick()
        rule.onNodeWithTag(CallTestTags.DECLINE).performClick()
        assertEquals(listOf("answer:true", "answer:false", "decline"), events)
        rule.onNodeWithTag(CallTestTags.HANG_UP).assertDoesNotExist()
    }

    @Test
    fun escalationConsentAcceptsOrKeepsAudioOnly() {
        val request = com.aether.core.webrtc.session.VideoUpgradeRequest("Alex Rivera")
        show(CallScreenMapper.map(callState().copy(incomingVideoRequest = request), 0))
        rule.onNodeWithText("Alex Rivera می‌خواهد تصویر را روشن کند").assertIsDisplayed()
        rule.onNodeWithTag(CallTestTags.CONSENT_AUDIO_ONLY).performClick()
        rule.onNodeWithTag(CallTestTags.CONSENT_ACCEPT).performClick()
        assertEquals(listOf("declineVideo", "acceptVideo"), events)
    }

    @Test
    fun pendingEscalationShowsAWaitingPill() {
        show(CallScreenMapper.map(callState().copy(outgoingVideoRequestPending = true), 0))
        rule.onNodeWithText("در انتظار پذیرش تصویر توسط Alex Rivera…").assertIsDisplayed()
    }

    @Test
    fun noiseChipCyclesOnTapAndOpensTheModeSheetOnLongPress() {
        show(CallScreenMapper.map(callState(), 0, NoiseSuppressionMode.STANDARD))
        rule.onNodeWithTag(CallTestTags.NOISE).assertDoesNotExist()
        openTools()
        rule.onNodeWithTag(CallTestTags.NOISE).performClick()
        assertEquals(listOf("noise:VOICE_ISOLATION"), events)
        rule.onNodeWithTag(CallTestTags.NOISE).performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag(CallTestTags.noise(NoiseSuppressionMode.STUDIO_WIDE)).performClick()
        assertEquals("noise:STUDIO_WIDE", events.last())
    }

    @Test
    fun telemetryBadgeOpensCallStatistics() {
        val telemetry = CallTelemetry("opus", null, 84, 2.5f, 18, 20, relayed = true, signalBars = 3)
        show(CallScreenMapper.map(callState().copy(telemetry = telemetry), 0))
        rule.onNodeWithTag(CallTestTags.SIGNAL_BADGE).assertIsDisplayed()
        rule.onNodeWithText("38 کیلوبیت بر ثانیه").assertDoesNotExist()
        rule.onNodeWithTag(CallTestTags.SIGNAL_BADGE).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(CallTestTags.TELEMETRY).assertExists()
        rule.onNodeWithText("84 میلی‌ثانیه").assertExists()
        rule.onNodeWithText("18 کیلوبیت بر ثانیه").assertExists()
        rule.onNodeWithText("20 کیلوبیت بر ثانیه").assertExists()
        rule.onNodeWithText("بازپخش امن").assertExists()
    }

    @Test
    fun videoCallAutoHidesChromeAfterFourSecondsAndTogglesOnTap() {
        rule.mainClock.autoAdvance = false
        show(
            model = CallScreenMapper.map(callState(video = true), 0),
            video = CallVideoSlots(remote = { mod -> Box(mod.testTag("remote-video").fillMaxSize()) }),
        )
        rule.mainClock.advanceTimeBy(100L)
        rule.onNodeWithTag(CallTestTags.HANG_UP).assertIsDisplayed()
        rule.mainClock.advanceTimeBy(4_100L)
        rule.mainClock.advanceTimeBy(1_500L)
        rule.onNodeWithTag(CallTestTags.HANG_UP).assertDoesNotExist()
        rule.onNodeWithTag("remote-video").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100L)
        rule.waitForIdle()
        rule.onNodeWithTag(CallTestTags.HANG_UP).assertIsDisplayed()
    }

    @Test
    fun captionsOverlayShowsLinesAndModelDownload() {
        val running = CaptionsUiModel(CaptionStatus.RUNNING, persistentListOf("are we still on for friday"))
        show(CallScreenMapper.map(callState(), 0), running)
        rule.onNodeWithText("are we still on for friday").assertIsDisplayed()
    }

    @Test
    fun captionsNeedingAModelOfferTheDownload() {
        show(CallScreenMapper.map(callState(), 0), CaptionsUiModel(CaptionStatus.NEEDS_MODEL))
        rule.onNodeWithText("دریافت بسته گفتار").performClick()
        assertEquals(listOf("install"), events)
    }

    @Test
    fun screenSharingShowsTheStopPill() {
        show(CallScreenMapper.map(callState().copy(screenSharing = true), 0))
        rule.onNodeWithTag(CallTestTags.STOP_SHARING).performClick()
        assertEquals(listOf("stopShare"), events)
    }

    @Test
    fun aScreenThatCannotBeSharedSaysWhy() {
        show(CallScreenMapper.map(callState().copy(screenShareProblem = ScreenShareProblem.DECLINED), 0))
        rule.onNodeWithText("Alex Rivera نمایشگر شما را نپذیرفت").assertIsDisplayed()
        rule.onNodeWithTag(CallTestTags.STOP_SHARING).assertDoesNotExist()
    }

    @Test
    fun aPeerWhoWantsToShareAsksForTheScreenAndNotForTheCamera() {
        val request = com.aether.core.webrtc.session.VideoUpgradeRequest("Alex Rivera")
        show(CallScreenMapper.map(callState().copy(incomingVideoRequest = request, remoteScreenSharing = true), 0))
        rule.onNodeWithText("Alex Rivera می‌خواهد نمایشگر خود را به شما نشان دهد").assertIsDisplayed()
        rule.onNodeWithText("دوربین شما خاموش می‌ماند.").assertIsDisplayed()
        rule.onNodeWithTag(CallTestTags.CONSENT_ACCEPT).performClick()
        assertEquals(listOf("acceptVideo"), events)
    }

    @Test
    fun toolsAndControlsReachTheirActions() {
        show(CallScreenMapper.map(callState(), 0))
        openTools()
        rule.onNodeWithTag(CallTestTags.SHARE_SCREEN).performClick()
        rule.onNodeWithTag(CallTestTags.WATCH).performClick()
        rule.onNodeWithTag(CallTestTags.ADD).performClick()
        rule.onNodeWithTag(CallTestTags.CAPTIONS).performClick()
        rule.onNodeWithTag(CallTestTags.MUTE).performClick()
        rule.onNodeWithTag(CallTestTags.HANG_UP).performClick()
        assertEquals(listOf("share", "watch", "add", "captions", "mute", "hangUp"), events)
    }

    @Test
    fun weakSignalPillAppearsWhenTheFsmPausesVideo() {
        show(CallScreenMapper.map(callState(video = true).copy(videoPausedByNetwork = true), 0))
        rule.onNodeWithText("ارتباط ضعیف · اولویت با صدا").assertIsDisplayed()
    }

    @Test
    fun pictureInPictureKeepsOnlyTheMedia() {
        show(CallScreenMapper.map(callState(), 0), inPip = true)
        rule.onNodeWithTag(CallTestTags.HANG_UP).assertDoesNotExist()
        rule.onNodeWithText("Alex Rivera").assertExists()
    }

    @Test
    fun screenShareDialogOffersAudioOnlyWhereSupported() {
        var choice: Boolean? = null
        rule.setContent { AetherTheme { ScreenShareDialog(onDismiss = {}, onShare = { choice = it }, systemAudio = true) } }
        rule.onNodeWithText("اشتراک نمایشگر همراه با صدا").performClick()
        assertEquals(true, choice)
        assertTrue(systemAudioShareSupported(29))
        assertFalse(systemAudioShareSupported(28))
    }

    @Test
    fun captureContractReturnsTheConsentTokenOnlyWhenApproved() {
        val contract = ScreenCaptureContract()
        val data = Intent("consent")
        assertSame(data, contract.parseResult(Activity.RESULT_OK, data))
        assertNull(contract.parseResult(Activity.RESULT_CANCELED, data))
    }
}
