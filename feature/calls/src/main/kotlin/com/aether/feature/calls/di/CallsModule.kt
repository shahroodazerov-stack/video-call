package com.aether.feature.calls.di

import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.group.GroupCallManager
import com.aether.core.webrtc.pip.CallPipController
import com.aether.core.webrtc.pip.OngoingCallBanner
import com.aether.feature.calls.engine.AudioManagerHeadphoneMonitor
import com.aether.feature.calls.engine.CallAudioFeatures
import com.aether.feature.calls.engine.CallHistorySource
import com.aether.feature.calls.engine.CallManagerEngine
import com.aether.feature.calls.engine.CallTargetResolver
import com.aether.feature.calls.engine.ControllerPushToTalkEngine
import com.aether.feature.calls.engine.EngineCallAudioFeatures
import com.aether.feature.calls.engine.GroupCallEngine
import com.aether.feature.calls.engine.HeadphoneMonitor
import com.aether.feature.calls.engine.LiveKitGroupCallEngine
import com.aether.feature.calls.engine.OneToOneCallEngine
import com.aether.feature.calls.engine.PushToTalkEngine
import com.aether.feature.calls.engine.RepositoryCallHistorySource
import com.aether.feature.calls.engine.RoomCallTargetResolver
import com.aether.feature.calls.ui.CallVideoRenderContext
import com.aether.feature.calls.ui.WebRtcVideoRenderContext
import com.aether.feature.calls.watch.ContentWatchMediaIds
import com.aether.feature.calls.watch.WatchMediaIds
import dagger.Binds
import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds the call screens' engine seams to the `:core:webrtc` implementations. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CallsModule {
    @Binds
    abstract fun oneToOne(impl: CallManagerEngine): OneToOneCallEngine

    @Binds
    abstract fun group(impl: LiveKitGroupCallEngine): GroupCallEngine

    @Binds
    abstract fun pushToTalk(impl: ControllerPushToTalkEngine): PushToTalkEngine

    @Binds
    abstract fun audioFeatures(impl: EngineCallAudioFeatures): CallAudioFeatures

    @Binds
    abstract fun history(impl: RepositoryCallHistorySource): CallHistorySource

    @Binds
    abstract fun targets(impl: RoomCallTargetResolver): CallTargetResolver

    @Binds
    abstract fun headphones(impl: AudioManagerHeadphoneMonitor): HeadphoneMonitor

    @Binds
    abstract fun renderContext(impl: WebRtcVideoRenderContext): CallVideoRenderContext

    @Binds
    abstract fun watchMediaIds(impl: ContentWatchMediaIds): WatchMediaIds
}

/** Activity-bound platform objects reached from composables (PiP params, EGL context for renderers, banner). */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface CallsPlatformEntryPoint {
    fun pipController(): CallPipController
    fun renderContext(): CallVideoRenderContext
    fun ongoingCallBanner(): OngoingCallBanner
    fun groupCalls(): GroupCallManager
    fun audioTaps(): CallAudioTaps
}
