package com.aether.app.e2e

import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewSpeechTest {
    @Test
    fun prepareLocalDraft(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val language = InstrumentationRegistry.getArguments().getString("language")
        require(language == "en" || language == "fa")
        val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        check(network.activeNetwork == null)
        val transcriber = EntryPointAccessors.fromApplication(context, SpeechServices::class.java).transcriber()
        check(transcriber.engineAvailable && transcriber.isReady(checkNotNull(language)))
        val clip = File(context.filesDir, "$language-quiet.ogg")
        val result = try {
            transcriber.transcribe(clip, checkNotNull(language))
        } finally {
            transcriber.release()
        }
        check(result.text.isNotBlank() && network.activeNetwork == null)
        File(context.filesDir, "s320-localDraft").writeText(result.text)
        check(clip.delete())
    }
}
