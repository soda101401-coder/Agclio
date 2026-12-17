package ai.antigem.ui.components

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ChatMediaDownloadFormatTest {
    @get:Rule val temp = TemporaryFolder()

    private val wave = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(38).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000)
        .putShort(2).putShort(16).put("data".toByteArray()).putInt(2).putShort(0).array()

    private val transportStream = ByteArray(188 * 3) { 0xff.toByte() }.apply {
        for (n in 0..2) {
            this[n * 188] = 0x47
            this[n * 188 + 1] = 0x1f
            this[n * 188 + 3] = (0x10 + n).toByte()
        }
    }

    @Test fun unstatedWavContainerRemainsWavForCachedAndDeclaredSources() {
        val file = temp.newFile().apply { writeBytes(wave) }
        assertEquals("wav" to "audio/wav", downloadMediaFormat(file, "recording", null, audio = true))
        assertEquals("wav" to "audio/wav", downloadMediaFormat(file, "recording", "Audio/X-Wav; rate=8000", audio = true))
        assertArrayEquals(wave, file.readBytes())
        val opaque = temp.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertEquals("wav" to "audio/wav", downloadMediaFormat(opaque, "recording", "Audio/Wave; rate=8000", audio = true))
    }

    @Test fun standaloneTransportStreamKeepsItsSuffixAndMime() {
        val file = temp.newFile().apply { writeBytes(transportStream) }
        assertEquals("ts" to "video/mp2t", downloadMediaFormat(file, "capture.TS?token=123", null, audio = false))
        assertEquals("ts" to "video/mp2t", downloadMediaFormat(file, "capture", null, audio = false))
        assertArrayEquals(transportStream, file.readBytes())
    }

    @Test fun unknownBytesAreNotLabeledAsAnMpeg4Container() {
        val file = temp.newFile().apply { writeText("unknown container") }
        assertEquals("bin" to "application/octet-stream", downloadMediaFormat(file, "audio", null, audio = true))
        assertEquals("bin" to "application/octet-stream", downloadMediaFormat(file, "video", "video/*", audio = false))
    }

    @Test fun playlistContentDoesNotBecomeADownloadEvenWithoutPlaylistSuffix() {
        val file = temp.newFile().apply { writeText("#EXTM3U\n#EXTINF:5,\nsegment.ts\n") }
        assertNull(downloadMediaFormat(file, "live", null, audio = false))
    }

    @Test fun existingExplicitMediaFormatsStayUnchanged() {
        val file = temp.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertEquals("webm" to "audio/webm", downloadMediaFormat(file, "message.webm", null, audio = true))
        assertEquals("amr" to "audio/amr", downloadMediaFormat(file, "message.amr", null, audio = true))
        assertEquals("m4v" to "video/x-m4v", downloadMediaFormat(file, "clip.m4v", null, audio = false))
        assertEquals("oga" to "audio/ogg", downloadMediaFormat(file, "note.oga", null, audio = true))
    }
}
