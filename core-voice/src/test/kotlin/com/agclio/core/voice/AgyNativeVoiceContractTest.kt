package com.agclio.core.voice

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyNativeVoiceContractTest {
    @Test fun previewUsesSameHubOwnerWithoutCloudRequest() {
        val target = AgyVoiceTarget("http://127.0.0.1:24567", "native-cascade", headers = mapOf(
            "x-codeium-csrf-token" to "example-token"
        ))
        val request = AgyVoiceClient.buildVoicePreviewRequest(target, "Arlo")
        assertEquals("http://127.0.0.1:24567/voices/arlo_1.mp3", request.url.toString())
        assertEquals("example-token", request.header("x-codeium-csrf-token"))
        assertEquals(null, request.url.query)
    }

    @Test fun diagnosticsNeverEchoArbitraryProviderOutput() {
        val raw = "Authorization: Bearer private-token"
        val message = AgyVoiceClient.formatFailureMessage(
            AgyVoiceFailureReason.ACCESS_DENIED, raw, 403, locale = Locale.US
        )
        assertTrue(message.contains("HTTP 403"))
        assertTrue(message.contains("ACCESS_DENIED"))
        assertFalse(message.contains("private-token"))
        val unknown = AgyVoiceClient.formatFailureMessage(
            AgyVoiceFailureReason.OTHER, raw, 500, locale = Locale.US
        )
        assertTrue(unknown.contains("HTTP 500"))
        assertFalse(unknown.contains("private-token"))
    }
}
