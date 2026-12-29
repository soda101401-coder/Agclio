package com.agclio.data.agent.extensions

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PhoneLegacyBindingTest {
    private val expected = SharedMcpDefinition(
        "android_automation_mcp", url = "http://127.0.0.1:20817/android",
        headers = mapOf("X-Device-Id" to "fixture-device"),
    )

    @Test fun aNameIsNotAnActualPhoneBinding() {
        val unrelated = buildJsonObject { put("name", "android"); put("url", "https://example.invalid/api") }
        assertFalse(hasPhoneMcpBinding(unrelated))
        val wrongDevice = buildJsonObject {
            put("url", expected.url)
            putJsonObject("headers") { put("X-Device-Id", "different-device") }
        }
        assertFalse(hasPhoneMcpBinding(wrongDevice, expected))
    }

    @Test fun aRealMatchingLegacyTransportSurvivesAnyNativeName() {
        val native = buildJsonObject {
            put("serverUrl", expected.url)
            putJsonObject("headers") { put("x-device-id", "fixture-device") }
        }
        assertTrue(hasPhoneMcpBinding(native, expected))
        assertFalse(hasPhoneMcpBinding(JsonObject(native + ("enabled" to JsonPrimitive(false))), expected))
    }
}
