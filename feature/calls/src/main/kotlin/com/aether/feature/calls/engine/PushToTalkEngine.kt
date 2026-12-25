package com.aether.feature.calls.engine

import com.aether.core.webrtc.ptt.PttUiState
import com.aether.core.webrtc.ptt.PushToTalkController
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/** Walkie-talkie channel of Phase 158 as the PTT screen sees it; production is [ControllerPushToTalkEngine]. */
interface PushToTalkEngine {
    val state: StateFlow<PttUiState>
    fun join(room: PushToTalkRoom)
    fun press()
    fun release()
    fun leave()
}

class ControllerPushToTalkEngine @Inject constructor(private val controller: PushToTalkController) : PushToTalkEngine {
    override val state: StateFlow<PttUiState> = controller.state

    override fun join(room: PushToTalkRoom) {
        controller.join(room.id, room.members)
    }

    override fun press() {
        controller.press()
    }

    override fun release() {
        controller.release()
    }

    override fun leave() {
        controller.leave()
    }
}
