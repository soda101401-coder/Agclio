package ai.antigem.data.automation.skydive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

class SkydiveVideoAndCredentialsTest {

    @Test
    fun captureSizeScalesTo540pEvenDimensions() {
        val (w, h) = SkydiveVideoEncoderFactory.captureSize(1080, 2400)
        assertEquals(540, w)
        assertEquals(1200, h)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)

        val (lw, lh) = SkydiveVideoEncoderFactory.captureSize(2400, 1080)
        assertEquals(1200, lw)
        assertEquals(540, lh)
    }

    @Test
    fun pictureClockAdvancesMonotonicallyWithRealElapsedTime() {
        var nowNs = 10_000_000L
        val clock = SkydivePictureClock(
            nowNs = { nowNs },
            waitNanos = { delta -> nowNs += delta },
            originNtpMs = 3_975_788_800_000L,
        )
        val (first, elapsed1) = clock.capture()
        val (second, elapsed2) = clock.capture()
        assertEquals(3_975_788_800_000L, first)
        assertEquals(0L, elapsed1)
        assertEquals(3_975_788_800_001L, second)
        assertEquals(1_000L, elapsed2)
    }

    @Test
    fun stimeV3PayloadMatchesExact42ByteWireFormat() {
        val ntpMs = 3_975_788_800_123L
        val elapsedUs = 987_654L
        val payload = SkydiveVideoEncoderFactory.buildStimePayload42(ntpMs, elapsedUs)
        assertEquals(42, payload.size)

        val expectedHeader = "0528768bb58b6d65473fa68d5354494d4503"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expectedHeader, payload.copyOfRange(0, 18))

        val buf = ByteBuffer.wrap(payload, 18, 24)
        assertEquals((ntpMs / 1000L).toInt(), buf.int)
        val expectedFraction = ((((ntpMs % 1000L) shl 32) + 999L) / 1000L).toInt()
        assertEquals(expectedFraction, buf.int)
        assertEquals(elapsedUs, buf.long)
        assertEquals(Long.MIN_VALUE, buf.long)
    }

    @Test
    fun stampsStimeV3SeiBeforeFirstCodedSliceWithEmulationPrevention() {
        // Fake Annex-B AU: SPS (0x67) + IDR slice (0x65)
        val rawAu = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x01,
        )
        val stamped = SkydiveVideoEncoderFactory.stampH264Frame(
            ByteBuffer.wrap(rawAu),
            ntpMs = 3_975_788_800_123L,
            elapsedUs = 987_654L,
        )
        assertNotNull(stamped)
        val bytes = ByteArray(stamped!!.remaining())
        stamped.get(bytes)
        // SPS must remain at offset 0, followed immediately by SEI NAL (0x00 0x00 0x00 0x01 0x06)
        assertEquals(0x67.toByte(), bytes[4])
        assertEquals(0x00.toByte(), bytes[8])
        assertEquals(0x00.toByte(), bytes[9])
        assertEquals(0x00.toByte(), bytes[10])
        assertEquals(0x01.toByte(), bytes[11])
        assertEquals(0x06.toByte(), bytes[12])
        // First two SEI payload bytes must be 0x05 (user_data_unregistered) and 0x28 (40 bytes)
        assertEquals(0x05.toByte(), bytes[13])
        assertEquals(0x28.toByte(), bytes[14])
        // Original IDR slice must still exist after SEI and trailing 0x80
        val sliceOffset = SkydiveVideoEncoderFactory.findFirstCodedSliceOffset(bytes)
        assertTrue(sliceOffset > 15)
        assertEquals(0x80.toByte(), bytes[sliceOffset - 1])
        assertEquals(0x65.toByte(), bytes[sliceOffset + 4])
    }

    @Test
    fun parsesNestedCodexAuthJsonAndExtractsJwtAccountId() {
        val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"none"}""".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"acct_test_123"}}""".toByteArray(),
        )
        val jwt = "$header.$payload.sig"
        val json = """{"tokens":{"access_token":"$jwt","refresh_token":"r1"}}"""

        val creds = SkydiveCredentials.parseAuthJson(json)
        assertNotNull(creds)
        assertEquals(jwt, creds!!.accessToken)
        assertEquals("acct_test_123", creds.accountId)
    }
}
