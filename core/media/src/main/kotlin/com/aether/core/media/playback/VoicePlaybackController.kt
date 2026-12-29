package com.aether.core.media.playback

import android.content.Context
import android.os.Looper
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.common.memory.MemoryTrimmable
import com.aether.core.designsystem.audio.PlaybackSpeed
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * App-wide voice-note player. One instance so starting a note anywhere stops the previous one, the mini-player keeps
 * playing while the user navigates, and the next note in the run auto-plays. Streams encrypted media through
 * [AetherMediaDataSource] (playback starts before the download finishes). The ear-to-phone gesture routes audio to the
 * earpiece via [ProximityAudioRouter].
 *
 * All methods must be called on the main thread (ExoPlayer is bound to the main looper).
 */
@OptIn(UnstableApi::class)
@Singleton
class VoicePlaybackController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dataSourceFactory: AetherMediaDataSource.Factory,
    dispatchers: AetherDispatchers,
) : MemoryTrimmable {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.main)
    private val _state = MutableStateFlow(VoicePlaybackState())
    val state: StateFlow<VoicePlaybackState> = _state.asStateFlow()

    private var player: ExoPlayer? = null
    private var ticker: Job? = null
    private val router by lazy { ProximityAudioRouter(context, ::onRoute) }

    init {
        MemoryTrimRegistry.register(this)
    }

    override fun onTrimMemory(level: MemoryTrimLevel) {
        scope.launch {
            if (level == MemoryTrimLevel.CRITICAL || !_state.value.isPlaying) {
                release()
            }
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) {
                startTicker()
            } else {
                ticker?.cancel()
                syncPosition()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _state.update { it.copy(isBuffering = playbackState == Player.STATE_BUFFERING) }
            if (playbackState == Player.STATE_READY) syncPosition()
            if (playbackState == Player.STATE_ENDED) onTrackEnded()
        }

        override fun onPlayerError(error: PlaybackException) {
            SafeLogger.w(TAG) { "voice playback failed: ${error.errorCodeName}" }
            _state.update { it.copy(isPlaying = false, error = true) }
            router.stop()
        }
    }

    /** Plays [startKey] and then the voice notes that follow it in [run]. Tapping the active note toggles pause. */
    @MainThread
    fun play(run: List<VoiceTrack>, startKey: String) {
        assertMain()
        if (_state.value.isCurrent(startKey)) {
            togglePlayPause()
            return
        }
        val queue = VoicePlaybackQueue.startingAt(run, startKey)
        _state.update { it.copy(queue = queue, positionMs = 0, durationMs = queue.current?.durationMs ?: 0, error = false) }
        load(checkNotNull(queue.current))
    }

    @MainThread
    fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) {
            p.pause()
            router.stop()
        } else {
            if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            router.start()
            p.play()
        }
    }

    @MainThread
    fun seekTo(fraction: Float) {
        val p = player ?: return
        val target = _state.value.seekTarget(fraction)
        p.seekTo(target)
        _state.update { it.copy(positionMs = target) }
    }

    @MainThread
    fun setSpeed(speed: PlaybackSpeed) {
        player?.setPlaybackSpeed(speed.factor)
        _state.update { it.copy(speed = speed) }
    }

    @MainThread
    fun skipNext() {
        val next = _state.value.queue.advance()
        if (next.current == null) stop() else switchTo(next)
    }

    @MainThread
    fun skipPrevious() {
        val q = _state.value.queue
        if (q.hasPrevious) switchTo(q.previous()) else seekTo(0f)
    }

    /** Removes queued notes that no longer exist (deleted / disappearing timer). */
    @MainThread
    fun retain(keys: Set<String>) {
        val before = _state.value.queue
        val after = before.retain(keys)
        when {
            after.current == null -> stop()
            after.current?.key != before.current?.key -> switchTo(after)
            else -> _state.update { it.copy(queue = after) }
        }
    }

    @MainThread
    fun stop() {
        ticker?.cancel()
        router.stop()
        player?.run {
            stop()
            clearMediaItems()
        }
        _state.update { VoicePlaybackState(speed = it.speed) }
    }

    /** Releases the decoder (e.g. on trim-memory); the next [play] recreates it. */
    @MainThread
    fun release() {
        stop()
        player?.removeListener(listener)
        player?.release()
        player = null
    }

    private fun switchTo(queue: VoicePlaybackQueue) {
        val track = checkNotNull(queue.current)
        _state.update { it.copy(queue = queue, positionMs = 0, durationMs = track.durationMs, error = false) }
        load(track)
    }

    private fun load(track: VoiceTrack) {
        val p = ensurePlayer()
        val source = ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(track.uri))
        p.setMediaSource(source)
        p.setPlaybackSpeed(_state.value.speed.factor)
        p.prepare()
        router.start()
        p.play()
    }

    private fun onTrackEnded() {
        if (_state.value.queue.hasNext) skipNext() else stop()
    }

    private fun onRoute(route: AudioRoute) {
        val p = player ?: return
        val usage = if (route == AudioRoute.EARPIECE) C.USAGE_VOICE_COMMUNICATION else C.USAGE_MEDIA
        val contentType = if (route == AudioRoute.EARPIECE) C.AUDIO_CONTENT_TYPE_SPEECH else C.AUDIO_CONTENT_TYPE_MUSIC
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(contentType).build(), route != AudioRoute.EARPIECE)
        _state.update { it.copy(route = route) }
    }

    private fun ensurePlayer(): ExoPlayer = player ?: ExoPlayer.Builder(context)
        .setLooper(Looper.getMainLooper())
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()
        .also {
            it.addListener(listener)
            player = it
        }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                syncPosition()
                delay(TICK_MS)
            }
        }
    }

    private fun syncPosition() {
        val p = player ?: return
        val duration = p.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        _state.update { it.copy(positionMs = p.currentPosition.coerceAtLeast(0), durationMs = duration ?: it.durationMs) }
    }

    private fun assertMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "VoicePlaybackController is main-thread only" }

    private companion object {
        const val TAG = "VoicePlayback"
        const val TICK_MS = 50L
    }
}
