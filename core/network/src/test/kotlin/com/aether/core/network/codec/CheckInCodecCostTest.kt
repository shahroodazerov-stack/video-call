package com.aether.core.network.codec

import com.aether.core.proto.wire.Content
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Synthetic evaluation only. No training, message store, device clock or user content. */
class CheckInCodecCostTest {
    private val samples = listOf(
        "english" to "Can’t call. I’m at gate 12!",
        "persian" to "الان نمی‌توانم حرف بزنم. لطفاً به مینا بگو کنار ایستگاه منتظرم.",
        "mixed" to "رسیدم 🙂 Gate B-14، ساعت ۸:۳۰. Please don’t wait outside.",
        "repeated" to "Wait for Sara at gate 15. ".repeat(4),
        "irregular" to Random(8721).let { random -> CharArray(128) { random.nextInt(33, 127).toChar() }.concatToString() },
    )

    @Test
    fun compareOriginalDictionaryWithRawFraming() {
        val dict = File("src/main/assets/zdict/chat_v1.zdict").readBytes()
        ZstdDictionaryCompressor({ version -> dict.takeIf { version == FrameHeader.DICT_CHAT_V1 } }).use { codec ->
            for ((kind, words) in samples) {
                val payload = Content.newBuilder().setText(words).setSentAt(1_760_000_000_000L).build().toByteArray()
                val raw = rawFrame(payload)
                val encoded = codec.encode(payload)
                assertTrue(encoded.size <= raw.size)
                for (frame in listOf(raw, encoded)) {
                    val decoded = codec.decode(frame)
                    assertArrayEquals(payload, decoded)
                    assertEquals(words, Content.parseFrom(decoded).text)
                }
                val plainCpu = measure { rawFrame(payload) }
                val policyCpu = measure { codec.encode(payload) }
                println("CODEC_COST $kind ${words.toByteArray().size} ${payload.size} ${raw.size} ${encoded.size} $plainCpu $policyCpu")
            }
        }
    }

    private fun rawFrame(data: ByteArray) = ByteArray(data.size + 1).also {
        it[0] = FrameHeader.of(FrameHeader.CODEC_RAW, 0)
        data.copyInto(it, destinationOffset = 1)
    }

    private fun measure(encode: () -> ByteArray): Long {
        val timer = ManagementFactory.getThreadMXBean()
        if (!timer.isCurrentThreadCpuTimeSupported || !timer.isThreadCpuTimeEnabled) return -1
        repeat(100) { sink = encode() }
        val windows = List(5) {
            val start = timer.currentThreadCpuTime
            repeat(1_000) { sink = encode() }
            (timer.currentThreadCpuTime - start) / 1_000
        }
        return windows.sorted()[2]
    }

    @Volatile
    private var sink = ByteArray(0)
}
