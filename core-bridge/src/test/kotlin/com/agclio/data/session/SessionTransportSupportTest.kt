package com.agclio.data.session

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy

class SessionTransportSupportTest {
    @Test
    fun profileHeaderMatchesClientConstants() {
        assertEquals("x-agclio-persistence-environment", AGCLIO_PROFILE_HEADER)
        assertEquals(AGCLIO_PROFILE_HEADER, AgclioSessionClient.PROFILE_HEADER)
        assertEquals(AGCLIO_PROFILE_HEADER, AgclioV2ServicesClient.PROFILE_HEADER)
    }

    @Test
    fun noProxyBuilderAppliesNoProxyAndExplicitTimeouts() {
        val client = noProxyHttpClientBuilder(
            connectTimeoutSeconds = 10,
            readTimeoutSeconds = 150,
            writeTimeoutSeconds = 20,
            retryOnConnectionFailure = false,
        ).build()
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertEquals(10_000, client.connectTimeoutMillis)
        assertEquals(150_000, client.readTimeoutMillis)
        assertEquals(20_000, client.writeTimeoutMillis)
        assertFalse(client.retryOnConnectionFailure)
    }

    @Test
    fun directCodexNativeAdmissionDoesNotDependOnReceiptJournal() {
        val confirmed = SessionRuntimeJson.parseToJsonElement(
            """{"success":true,"nativeAdmissionConfirmed":true,"receiptDurable":false,"result":{"turnId":"turn"}}"""
        ).jsonObject
        assertEquals(confirmed["result"], directSendResult(confirmed, ProviderId.CODEX))
        assertTrue(runCatching {
            directSendResult(JsonObject(confirmed - "nativeAdmissionConfirmed"), ProviderId.CODEX)
        }.exceptionOrNull() is SessionCommandFailure)
        assertTrue(runCatching { directSendResult(confirmed, ProviderId.CLAUDE) }
            .exceptionOrNull() is SessionCommandFailure)
    }

    @Test
    fun decodeBridgeErrorEnvelopeRecognizesWakeRequiredAndSleepingCode() {
        val byFlag = SessionRuntimeJson.parseToJsonElement(
            """{"success":false,"error":"sleeping","wakeRequired":true,"outcome":"rejected","errorCode":-32022}"""
        ).jsonObject
        val decodedFlag = decodeBridgeErrorEnvelope(byFlag, "fallback")
        assertEquals("sleeping", decodedFlag.message)
        assertEquals("rejected", decodedFlag.outcome)
        assertEquals(-32022, decodedFlag.numericCode)
        assertTrue(decodedFlag.wakeRequired)

        val byCode = SessionRuntimeJson.parseToJsonElement(
            """{"success":false,"code":"RUNTIME_SLEEPING","message":"host asleep"}"""
        ).jsonObject
        val decodedCode = decodeBridgeErrorEnvelope(byCode, "fallback", includeTopLevelMessage = true)
        assertEquals("host asleep", decodedCode.message)
        assertEquals("RUNTIME_SLEEPING", decodedCode.code)
        assertTrue(decodedCode.wakeRequired)
    }
}
