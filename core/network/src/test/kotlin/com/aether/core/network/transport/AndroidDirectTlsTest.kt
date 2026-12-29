package com.aether.core.network.transport

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AndroidDirectTlsTest {
    @Test
    fun prefaceAndRefusal() {
        val bytes = ByteArrayOutputStream()
        val writer = DataOutputStream(bytes)
        var flushed = 0
        authorizeRelay(DataInputStream(byteArrayOf(0, -56).inputStream()), writer, "fixture") {
            flushed = bytes.size()
        }
        assertEquals(16, flushed)
        assertArrayEquals(byteArrayOf(0, 14) + "Bearer fixture".toByteArray(), bytes.toByteArray())
        assertThrows(TransportUnauthorizedException::class.java) {
            authorizeRelay(DataInputStream(byteArrayOf(1, -111).inputStream()), writer, "fixture")
        }
        assertThrows(IllegalArgumentException::class.java) {
            authorizeRelay(DataInputStream(byteArrayOf().inputStream()), writer, "bad\nvalue")
        }
    }

    @Test
    fun boundedPacingPreservesEveryByte() = runTest {
        val bytes = ByteArray(1647) { it.toByte() }
        val sink = ByteArrayOutputStream()
        val writer = DataOutputStream(sink)
        var samples = 0
        writeRelayFrame(writer, bytes) {
            samples++
            1
        }
        assertEquals(53, samples)
        assertArrayEquals(bytes, sink.toByteArray())
        sink.reset()
        writeRelayFrame(writer, bytes) {
            samples++
            -1
        }
        assertEquals(54, samples)
        assertArrayEquals(bytes, sink.toByteArray())
    }

    @Test
    fun exactFrameOrFailure() {
        fun read(vararg bytes: Byte) = readRelayFrame(DataInputStream(bytes.inputStream()))
        assertArrayEquals(byteArrayOf(7, 8), read(0, 0, 0, 2, 7, 8))
        assertThrows(EOFException::class.java) { read(0, 0, 0, 2, 7) }
        assertThrows(IOException::class.java) { read(0, 0, 0, 0) }
        assertThrows(IOException::class.java) { read(0, 4, 0, 1) }
        assertThrows(IOException::class.java) { read(-1, -1, -1, -1) }
    }
}
