package com.agclio.crash

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TombstoneParserTest {

    @Test
    fun parsesSyntheticProtobufTombstoneAndBacktrace() {
        val frame = protoMessage {
            writeString(3, "libagclio_core.so")
            writeString(4, "rust_panic_handler")
            writeVarint(5, 0x42L)
            writeVarint(1, 0x1000L)
        }
        val thread = protoMessage {
            writeVarint(1, 1234L)
            writeString(2, "tokio-worker-1")
            writeBytes(4, frame)
        }
        val signal = protoMessage {
            writeVarint(1, 11L)
            writeString(2, "SIGSEGV")
            writeVarint(3, 1L)
            writeString(4, "SEGV_MAPERR")
            writeVarint(6, 0xdeadbeefL)
        }
        val threadEntry = protoMessage {
            writeVarint(1, 1234L)
            writeBytes(2, thread)
        }
        val tombstone = protoMessage {
            writeString(1, "Agclio/test/15")
            writeVarint(5, 9001L)
            writeVarint(6, 1234L)
            writeString(8, "com.agclio")
            writeBytes(10, signal)
            writeString(14, "assertion failed: len > 0")
            writeBytes(15, threadEntry)
        }

        val report = TombstoneParser.parse(tombstone)
        assertNotNull(report)
        val text = report!!
        assertTrue(text.contains("SIGSEGV"))
        assertTrue(text.contains("SEGV_MAPERR"))
        assertTrue(text.contains("0xdeadbeef"))
        assertTrue(text.contains("assertion failed: len > 0"))
        assertTrue(text.contains("libagclio_core.so"))
        assertTrue(text.contains("rust_panic_handler+0x42"))
    }

    @Test
    fun extractsPrintableHeadForPlainTextFallback() {
        val raw = "*** *** *** *** ***\nBuild fingerprint: 'test'\nBacktrace:\n  #00 pc 00001234 libfoo.so\n"
            .toByteArray(Charsets.UTF_8)
        assertNull(TombstoneParser.parse(raw))
        val fallback = TombstoneParser.extractPrintableHead(raw)
        assertNotNull(fallback)
        assertTrue(fallback!!.contains("Build fingerprint"))
        assertTrue(fallback.contains("libfoo.so"))
    }

    @Test
    fun handlesTruncatedProtobufWithoutThrowing() {
        val truncated = byteArrayOf(0x0a, 0x7f, 'a'.code.toByte(), 'b'.code.toByte())
        // Must not throw; returns null when no structured tombstone fields could be decoded.
        assertNull(TombstoneParser.parse(truncated))
    }

    private fun protoMessage(block: ProtoWriter.() -> Unit): ByteArray {
        val w = ProtoWriter()
        w.block()
        return w.toByteArray()
    }

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarint(field: Int, value: Long) {
            writeRawVarint(((field shl 3) or 0).toLong())
            writeRawVarint(value)
        }

        fun writeString(field: Int, value: String) = writeBytes(field, value.toByteArray(Charsets.UTF_8))

        fun writeBytes(field: Int, bytes: ByteArray) {
            writeRawVarint(((field shl 3) or 2).toLong())
            writeRawVarint(bytes.size.toLong())
            out.write(bytes)
        }

        private fun writeRawVarint(v: Long) {
            var x = v
            while ((x and 0x7fL.inv()) != 0L) {
                out.write(((x and 0x7fL) or 0x80L).toInt())
                x = x ushr 7
            }
            out.write((x and 0x7fL).toInt())
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
