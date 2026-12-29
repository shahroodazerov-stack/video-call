package com.aether.app.e2e

import android.net.ConnectivityManager
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aether.core.media.voice.LowRateVoice
import com.aether.feature.chat.conversation.playExperimentalNote
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineSpeechTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val output = File(context.filesDir, "speech-results.txt")

    @Test
    fun syntheticSamples(): Unit = runBlocking {
        check(network.activeNetwork == null)
        output.writeText("")
        check(LowRateVoice.available)
        val transcriber = EntryPointAccessors.fromApplication(context, SpeechServices::class.java).transcriber()
        check(transcriber.engineAvailable)
        try {
            for (language in listOf("en", "fa")) {
                check(transcriber.isReady(language))
                for (variant in listOf("quiet", "noise")) {
                    val key = "$language-$variant"
                    val file = File(context.filesDir, "$key.ogg")
                    check(file.length() > 0)
                    for (mode in LowRateVoice.Mode.values()) {
                        val start = SystemClock.elapsedRealtime()
                        val cpu = Process.getElapsedCpuTime()
                        val bytes = checkNotNull(LowRateVoice.encode(file, mode))
                        val samples = checkNotNull(LowRateVoice.decode(bytes))
                        check(samples.any { it.toInt() != 0 })
                        check(LowRateVoice.decode(bytes.copyOf(bytes.size - 1)) == null)
                        val wall = SystemClock.elapsedRealtime() - start
                        val cost = Process.getElapsedCpuTime() - cpu
                        val before = SystemClock.elapsedRealtime()
                        playExperimentalNote(context, samples)
                        val play = SystemClock.elapsedRealtime() - before
                        check(play >= samples.size / 8 - 500)
                        output.appendText("$key $mode bytes=${bytes.size} samples=${samples.size} cpuMs=$cost wallMs=$wall playMs=$play\n")
                    }
                    val start = SystemClock.elapsedRealtime()
                    val cpu = Process.getElapsedCpuTime()
                    val transcript = transcriber.transcribe(file, language)
                    val wall = SystemClock.elapsedRealtime() - start
                    val cost = Process.getElapsedCpuTime() - cpu
                    val reference = File(context.filesDir, "$language.txt").readText().trim().split(" ")
                    val hypothesis = transcript.text.split(" ").filter { it.isNotBlank() }
                    val edits = distance(reference, hypothesis)
                    check(network.activeNetwork == null)
                    output.appendText("$key ASR ref=${reference.size} words=${hypothesis.size} edits=$edits " +
                        "cpuMs=$cost wallMs=$wall pssKiB=${Debug.getPss()}\n")
                    if (variant == "quiet") check(hypothesis.isNotEmpty())
                }
            }
        } finally {
            transcriber.release()
        }
    }

    private fun distance(reference: List<String>, hypothesis: List<String>): Int {
        var row = IntArray(hypothesis.size + 1) { it }
        reference.forEachIndexed { i, word ->
            val previous = row
            row = IntArray(hypothesis.size + 1)
            row[0] = i + 1
            hypothesis.forEachIndexed { j, token ->
                val substitution = previous[j] + if (word == token) 0 else 1
                row[j + 1] = minOf(row[j] + 1, previous[j + 1] + 1, substitution)
            }
        }
        return row.last()
    }
}
