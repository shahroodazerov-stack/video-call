package com.aether.feature.calls.active

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallNote

/** Says why the screen is not shared, where the "Stop sharing" button would be. */
@Composable
internal fun ScreenShareNotice(problem: ScreenShareProblem, peerName: String, modifier: Modifier = Modifier) {
    val text = when (problem) {
        ScreenShareProblem.WEAK_NETWORK -> stringResource(R.string.call_share_weak_network)
        ScreenShareProblem.REFUSED -> stringResource(R.string.call_share_refused)
        ScreenShareProblem.DECLINED -> stringResource(R.string.call_share_declined, peerName)
    }
    Box(modifier) { StatusPill(text, SCREEN_SHARE_NOTICE_TAG) }
}

/** In place of a shared screen whose picture has not arrived, or that this phone's connection cannot carry. */
@Composable
internal fun ScreenShareWaiting(modifier: Modifier = Modifier) {
    Box(modifier.testTag(SCREEN_SHARE_WAITING_TAG), contentAlignment = Alignment.Center) {
        CallNote(stringResource(R.string.call_share_waiting))
    }
}

internal const val SCREEN_SHARE_NOTICE_TAG = "call-share-notice"
internal const val SCREEN_SHARE_WAITING_TAG = "call-share-waiting"
