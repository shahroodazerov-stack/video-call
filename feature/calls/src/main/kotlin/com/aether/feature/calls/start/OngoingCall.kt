package com.aether.feature.calls.start

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.feature.calls.active.ActiveCallRoute
import com.aether.feature.calls.active.OutgoingCall
import com.aether.feature.calls.di.CallsPlatformEntryPoint
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.group.GroupCallRoute
import com.aether.feature.calls.ui.OngoingCallBar
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take

/**
 * The screen of the call that is running, ringing or, with [outgoing], placed here. It may start as a 1:1 call and go on
 * as a group call: when ringing for one is answered, or when someone is added.
 */
@Composable
internal fun OngoingCallRoute(onFinished: () -> Unit, answerCallId: String? = null, outgoing: OutgoingCall? = null) {
    val groupCalls = rememberCallsPlatform().groupCalls()
    // Stays on screen after its end, to say so.
    val running = remember { groupCalls.state.filter { it?.isActive == true }.take(1) }
    val atStart = remember { groupCalls.state.value?.takeIf { it.isActive } }
    val group by running.collectAsStateWithLifecycle(atStart)
    val shown = group
    if (shown == null) {
        ActiveCallRoute(
            onFinished = { if (groupCalls.state.value?.isActive != true) onFinished() },
            outgoing = outgoing,
            answerCallId = answerCallId,
        )
    } else {
        // Already joined under this device's name.
        val target = remember(shown) { shown.room?.let { CallTarget.Group(it, shown.title, selfName = "") } } ?: return
        GroupCallRoute(target = target, video = shown.cameraOn, onFinished = onFinished)
    }
}

/** The way back to a call from every other screen of the app; draws nothing while there is no call to return to. */
@Composable
fun OngoingCallHost(onOpenCall: (callId: String) -> Unit, modifier: Modifier = Modifier) {
    val platform = rememberCallsPlatform()
    val banner by platform.ongoingCallBanner().banner.collectAsStateWithLifecycle(initialValue = null)
    val model = banner ?: return
    OngoingCallBar(
        model = model,
        onClick = { onOpenCall(model.callId) },
        modifier = modifier.statusBarsPadding().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun rememberCallsPlatform(): CallsPlatformEntryPoint {
    val context = LocalContext.current
    return remember(context) {
        EntryPointAccessors.fromApplication(context.applicationContext, CallsPlatformEntryPoint::class.java)
    }
}
