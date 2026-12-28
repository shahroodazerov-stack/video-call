package com.aether.app.e2e

import com.aether.core.media.transcription.VoskTranscriber
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SpeechServices {
    fun transcriber(): VoskTranscriber
}
