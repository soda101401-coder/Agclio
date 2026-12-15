package ai.antigem.ui.components

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AgclioMediaCoilTest {

    @Test
    fun parseImageDataUri_acceptsValidImageBase64Uris() {
        val rawBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val b64 = Base64.getEncoder().encodeToString(rawBytes)
        val parsed = parseImageDataUri("  DATA:IMAGE/PNG;base64,$b64  ")

        assertNotNull(parsed)
        assertEquals("image/png", parsed!!.mimeType)
        assertEquals(b64, parsed.base64Payload)
        assertArrayEquals(rawBytes, decodeBase64ImagePayload(parsed.base64Payload))
    }

    @Test
    fun parseImageDataUri_handlesSvgAndCharsetParams() {
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>"
        val b64 = Base64.getEncoder().encodeToString(svg.toByteArray(Charsets.UTF_8))
        val parsed = parseImageDataUri("data:image/svg+xml;charset=utf-8;base64,$b64")

        assertNotNull(parsed)
        assertEquals("image/svg+xml", parsed!!.mimeType)
        assertEquals(svg, String(decodeBase64ImagePayload(parsed.base64Payload), Charsets.UTF_8))
    }

    @Test
    fun parseImageDataUri_rejectsNonImageOrNonBase64() {
        assertNull(parseImageDataUri("https://example.com/photo.png"))
        assertNull(parseImageDataUri("data:text/plain;base64,SGVsbG8="))
        assertNull(parseImageDataUri("data:image/png,not-base64"))
        assertNull(parseImageDataUri("data:image/png;base64,   "))
        assertNull(parseImageDataUri("data:image/;base64,SGVsbG8="))
    }

    @Test
    fun decodeBase64ImagePayload_handlesLineWrappedMimeBase64() {
        val raw = "Agclio-Media-Payload".toByteArray(Charsets.UTF_8)
        val wrapped = Base64.getMimeEncoder(8, "\n".toByteArray(Charsets.UTF_8)).encodeToString(raw)
        assertArrayEquals(raw, decodeBase64ImagePayload(wrapped))
    }

    @Test
    fun animatedHeaderDetection_matchesGif87aAndGif89a() {
        assertTrue(isAnimatedImageHeader("GIF87a\u0001\u0000".toByteArray(Charsets.US_ASCII)))
        assertTrue(isAnimatedImageHeader("GIF89a\u0001\u0000".toByteArray(Charsets.US_ASCII)))
        assertFalse(isAnimatedImageHeader("GIF88a\u0001\u0000".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun animatedHeaderDetection_distinguishesAnimatedVsStaticWebp() {
        // VP8X with animation bit (0x02) set at byte 20
        val animatedVp8x = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(animatedVp8x, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(animatedVp8x, 8)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(animatedVp8x, 12)
        animatedVp8x[20] = 0x12.toByte() // Alpha (0x10) | Animation (0x02)
        assertTrue(isAnimatedImageHeader(animatedVp8x))

        // WebP containing an ANIM chunk
        val animChunkWebp = ByteArray(40)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(animChunkWebp, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(animChunkWebp, 8)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(animChunkWebp, 12)
        "ANIM".toByteArray(Charsets.US_ASCII).copyInto(animChunkWebp, 30)
        assertTrue(isAnimatedImageHeader(animChunkWebp))

        // Static VP8X with alpha bit only (0x10), no animation bit (0x02), no ANIM chunk
        val staticVp8x = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(staticVp8x, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(staticVp8x, 8)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(staticVp8x, 12)
        staticVp8x[20] = 0x10.toByte()
        assertFalse(isAnimatedImageHeader(staticVp8x))

        // Static VP8 lossy WebP
        val staticVp8 = ByteArray(24)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(staticVp8, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(staticVp8, 8)
        "VP8 ".toByteArray(Charsets.US_ASCII).copyInto(staticVp8, 12)
        assertFalse(isAnimatedImageHeader(staticVp8))
    }

    @Test
    fun animatedHeaderDetection_rejectsStaticPngAndJpeg() {
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertFalse(isAnimatedImageHeader(pngHeader))
        assertFalse(isAnimatedImageHeader(jpegHeader))
        assertEquals("image/png", detectImageMimeTypeFromHeader(pngHeader))
        assertEquals("image/jpeg", detectImageMimeTypeFromHeader(jpegHeader))
        assertEquals("image/svg+xml", detectImageMimeTypeFromHeader("<svg viewBox='0 0 10 10'/>".toByteArray()))
        assertEquals(".gif", extensionForImageMimeType("image/gif"))
        assertEquals(".svg", extensionForImageMimeType("image/svg+xml"))
    }
}
