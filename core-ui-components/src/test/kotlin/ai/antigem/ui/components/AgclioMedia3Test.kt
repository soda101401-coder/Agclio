package ai.antigem.ui.components

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AgclioMedia3Test {

    @Test
    fun isHlsSource_detectsM3u8WithQueryFragmentsAndCaseInsensitivity() {
        assertTrue(AgclioMedia3.isHlsSource("https://cdn.example.com/live/stream.m3u8"))
        assertTrue(AgclioMedia3.isHlsSource("https://cdn.example.com/live/STREAM.M3U8?token=abc&exp=123"))
        assertTrue(AgclioMedia3.isHlsSource("https://cdn.example.com/live/index.m3u8#t=10"))
        assertTrue(AgclioMedia3.isHlsSource("  /local/cache/playlist.m3u8?v=1#frag  "))

        assertFalse(AgclioMedia3.isHlsSource("https://cdn.example.com/video.mp4"))
        assertFalse(AgclioMedia3.isHlsSource("https://cdn.example.com/video.mp4?next=stream.m3u8"))
        assertFalse(AgclioMedia3.isHlsSource("https://cdn.example.com/video.mp4#stream.m3u8"))
        assertFalse(AgclioMedia3.isHlsSource(""))
    }

    @Test
    fun parseAudioDataUri_acceptsValidBase64AudioUris() {
        val raw = "ID3\u0003\u0000audio-bytes".toByteArray(Charsets.US_ASCII)
        val b64 = Base64.getEncoder().encodeToString(raw)
        val parsed = parseAudioDataUri("  DATA:AUDIO/MPEG;base64,$b64  ")

        assertNotNull(parsed)
        assertEquals("audio/mpeg", parsed!!.mimeType)
        assertEquals(b64, parsed.base64Payload)
        assertArrayEquals(raw, decodeBase64AudioPayload(parsed.base64Payload))
    }

    @Test
    fun parseAudioDataUri_handlesCodecsAndCharsetParameters() {
        val raw = "OggS-opus-payload".toByteArray(Charsets.US_ASCII)
        val wrapped = Base64.getMimeEncoder(8, "\n".toByteArray(Charsets.UTF_8)).encodeToString(raw)
        val parsed = parseAudioDataUri("data:audio/ogg;codecs=opus;base64,$wrapped")

        assertNotNull(parsed)
        assertEquals("audio/ogg", parsed!!.mimeType)
        assertArrayEquals(raw, decodeBase64AudioPayload(parsed.base64Payload))
    }

    @Test
    fun parseAudioDataUri_rejectsInvalidOrNonAudioUris() {
        assertNull(parseAudioDataUri("https://example.com/clip.mp3"))
        assertNull(parseAudioDataUri("data:image/png;base64,SGVsbG8="))
        assertNull(parseAudioDataUri("data:video/mp4;base64,SGVsbG8="))
        assertNull(parseAudioDataUri("data:audio/mpeg,not-base64"))
        assertNull(parseAudioDataUri("data:audio/mpeg;base64,   "))
        assertNull(parseAudioDataUri("data:audio/;base64,SGVsbG8="))
    }

    @Test
    fun detectAudioMimeTypeFromHeader_identifiesCommonFormats() {
        val wav = "RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.US_ASCII)
        val ogg = "OggS\u0000\u0002".toByteArray(Charsets.US_ASCII)
        val flac = "fLaC\u0000\u0000".toByteArray(Charsets.US_ASCII)
        val id3Mp3 = "ID3\u0004\u0000\u0000".toByteArray(Charsets.US_ASCII)
        val frameMp3 = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)
        val adtsAac = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50.toByte(), 0x80.toByte())
        val m4a = byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'M'.code.toByte(), '4'.code.toByte(), 'A'.code.toByte(), ' '.code.toByte())
        val amr = "#!AMR\n".toByteArray(Charsets.US_ASCII)

        assertEquals("audio/wav", detectAudioMimeTypeFromHeader(wav))
        assertEquals("audio/ogg", detectAudioMimeTypeFromHeader(ogg))
        assertEquals("audio/flac", detectAudioMimeTypeFromHeader(flac))
        assertEquals("audio/mpeg", detectAudioMimeTypeFromHeader(id3Mp3))
        assertEquals("audio/mpeg", detectAudioMimeTypeFromHeader(frameMp3))
        assertEquals("audio/aac", detectAudioMimeTypeFromHeader(adtsAac))
        assertEquals("audio/mp4", detectAudioMimeTypeFromHeader(m4a))
        assertEquals("audio/amr", detectAudioMimeTypeFromHeader(amr))
        assertNull(detectAudioMimeTypeFromHeader("plain-text".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun detectVideoMimeTypeFromHeader_identifiesCommonContainers() {
        val mp4 = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        val mov = byteArrayOf(0, 0, 0, 0x14, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'q'.code.toByte(), 't'.code.toByte(), ' '.code.toByte(), ' '.code.toByte())
        val threeGp = byteArrayOf(0, 0, 0, 0x14, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), '3'.code.toByte(), 'g'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte())
        val m4a = byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'M'.code.toByte(), '4'.code.toByte(), 'A'.code.toByte(), ' '.code.toByte())
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "xxxxwebm".toByteArray(Charsets.US_ASCII)
        val mkv = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "matroska".toByteArray(Charsets.US_ASCII)
        val avi = "RIFF\u0010\u0000\u0000\u0000AVI ".toByteArray(Charsets.US_ASCII)
        val flv = "FLV\u0001\u0005".toByteArray(Charsets.US_ASCII)
        val ts = ByteArray(190).apply {
            this[0] = 0x47
            this[188] = 0x47
        }

        assertEquals("video/mp4", detectVideoMimeTypeFromHeader(mp4))
        assertEquals("video/quicktime", detectVideoMimeTypeFromHeader(mov))
        assertEquals("video/3gpp", detectVideoMimeTypeFromHeader(threeGp))
        assertNull(detectVideoMimeTypeFromHeader(m4a))
        assertEquals("video/webm", detectVideoMimeTypeFromHeader(webm))
        assertEquals("video/x-matroska", detectVideoMimeTypeFromHeader(mkv))
        assertEquals("video/x-msvideo", detectVideoMimeTypeFromHeader(avi))
        assertEquals("video/x-flv", detectVideoMimeTypeFromHeader(flv))
        assertEquals("video/mp2t", detectVideoMimeTypeFromHeader(ts))
    }

    @Test
    fun extensionForMediaMimeType_mapsKnownAndFallbackTypes() {
        assertEquals(".mp3", extensionForMediaMimeType("audio/mpeg"))
        assertEquals(".m4a", extensionForMediaMimeType("audio/mp4"))
        assertEquals(".ogg", extensionForMediaMimeType("audio/ogg; codecs=opus"))
        assertEquals(".mp4", extensionForMediaMimeType("video/mp4"))
        assertEquals(".webm", extensionForMediaMimeType("video/webm"))
        assertEquals(".m3u8", extensionForMediaMimeType("application/vnd.apple.mpegurl"))
        assertEquals(".bin", extensionForMediaMimeType(null))
        assertEquals(".bin", extensionForMediaMimeType("application/octet-stream"))
    }
}
