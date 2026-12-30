package com.agclio.data.agent.extensions

import com.agclio.domain.model.AgentKind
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

    @Test fun nativePhoneProvidersDoNotGetAnAppOwnedDiskFallback() {
        val enabled = AgentKind.entries.toSet()
        assertEquals(setOf(AgentKind.AGY), legacyAgyPhoneTargets(enabled, null, false))
        assertTrue(legacyAgyPhoneTargets(enabled, "agy", false).isEmpty())
        assertTrue(legacyAgyPhoneTargets(enabled, null, true).isEmpty())
        assertTrue(legacyAgyPhoneTargets(enabled - AgentKind.AGY, null, false).isEmpty())
    }

    @Test fun retireOnlyScopedNativeProviderTargetsAndGenericAcp() {
        val agy = SharedMcpTarget("agy")
        val agyWorkspace = SharedMcpTarget("agy", "/workspace")
        val retired = listOf("codex", "claude", "dsh", "opencode", "acp").map { SharedMcpTarget(it) }
        assertEquals(retired, legacyPhoneRetirementTargets(listOf(agy, agyWorkspace) + retired + retired.first()))
        assertTrue(legacyPhoneRetirementTargets(listOf(agy, agyWorkspace)).isEmpty())
    }
}
