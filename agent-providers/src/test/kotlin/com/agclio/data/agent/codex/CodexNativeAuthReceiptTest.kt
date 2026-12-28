package com.agclio.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexNativeAuthReceiptTest {
    private fun obj(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun rawOwnerAndNativeFieldsArePreservedForVoiceBackgroundAndMemory() {
        val receipt = obj("""{"success":true,"runtimeId":"secondary","result":{"account":{"type":"chatgpt","accountId":"native-id","email":"user@example.test","planType":"plus"}}}""")
        val raw = nativeAuthReadResult(receipt, "secondary")
        assertEquals(receipt["result"], raw)
        assertEquals(CodexAccount("chatgpt", "user@example.test", "plus"), codexAccountOf(raw.jsonObject))
        assertTrue(runCatching { nativeAuthReadResult(receipt, "default") }.isFailure)
    }

    @Test
    fun signedOutIsNotFailureAndMissingReceiptsAreNotSuccess() {
        val signedOut = obj("""{"success":true,"runtimeId":"secondary","result":{"account":null,"requiresOpenaiAuth":true}}""")
        assertNull(codexAccountOf(nativeAuthReadResult(signedOut, "secondary").jsonObject))
        val nativeNull = obj("""{"success":true,"runtimeId":"secondary","result":null}""")
        assertEquals(JsonNull, nativeAuthReadResult(nativeNull, "secondary"))
        assertTrue(runCatching {
            nativeAuthReadResult(obj("""{"success":true,"runtimeId":"secondary"}"""), "secondary")
        }.isFailure)
    }
}
