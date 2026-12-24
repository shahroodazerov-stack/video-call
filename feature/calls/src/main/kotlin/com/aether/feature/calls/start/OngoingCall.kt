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
import com.aether.core.common.hexToBytes
import com.aether.feature.calls.active.ActiveCallRoute
import com.aether.feature.calls.di.CallsPlatformEntryPoint
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.group.GroupCallRoute
import com.aether.feature.calls.ui.OngoingCallBar
import dagger.hilt.android.EntryPointAccessors

/** The screen of the call that is already running (or ringing) under [callId]: a group's or a 1:1 one. */
@Composable
internal fun OngoingCallRoute(callId: String, answer: Boolean, onFinished: () -> Unit) {
    val platform = rememberCallsPlatform()
    val group = remember(callId) {
        platform.groupCalls().state.value?.takeIf { it.isActive && it.groupIdHex == callId }
    }
    if (group == null) {
        ActiveCallRoute(onFinished = onFinished, answer = answer)
    } else {
        // Already joined under this device's name.
        val target = remember(group) { CallTarget.Group(group.groupIdHex.hexToBytes(), group.title, selfName = "") }
        GroupCallRoute(target = target, video = group.cameraOn, onFinished = onFinished)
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
