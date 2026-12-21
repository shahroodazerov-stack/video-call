package com.aether.core.webrtc.captions

import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class VoskCaptionEngineTest {
    @Test
    fun `a host that cannot load the native engine reports captions unavailable instead of crashing`() = runTest {
        // The unit-test JVM has no libvosk for its platform, like a device whose pages the libraries do not fit.
        val engine = VoskCaptionEngine(Files.createTempDirectory("vosk").toFile())
        assertFalse(engine.start())
        assertFalse(engine.start())
        engine.stop()
    }
}
