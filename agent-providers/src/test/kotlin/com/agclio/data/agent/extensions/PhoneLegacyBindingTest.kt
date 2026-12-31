package com.agclio.data.agent.extensions

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.McpServerSpec
import com.agclio.domain.model.McpServerState
import com.agclio.domain.model.McpToolInfo
import kotlinx.coroutines.runBlocking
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



    @Test fun onlyTheOriginalCanonicalColdRegistrationMayRotateItsListenerAddress() {
        val canonical = "android_automation_mcp"
        val stale = buildJsonObject {
            put("serverUrl", "http://127.0.0.1:20818/android")
            putJsonObject("headers") { put("X-Device-Id", "fixture-device") }
        }
        assertTrue(canRotateCanonicalPhone(canonical, stale, expected))
        assertFalse(canRotateCanonicalPhone("custom", stale, expected))
        assertFalse(canRotateCanonicalPhone("agclio_android_auto_123456789abc", stale, expected))
        assertFalse(canRotateCanonicalPhone(canonical, JsonObject(stale + ("disabled" to JsonPrimitive(true))), expected))
        assertFalse(canRotateCanonicalPhone(canonical, JsonObject(stale + ("headers" to buildJsonObject {
            put("X-Device-Id", "other-device")
        })), expected))
    }

    @Test fun diskEntryDoesNotConfirmPhoneToolsInAnAlreadyRunningHub() = runBlocking {
        val name = "android_automation_mcp"
        val ready = McpServerState(name, McpServerSpec(name, serverUrl = expected.url),
            status = "MCP_SERVER_STATUS_READY", tools = listOf(McpToolInfo("android_get_ui_tree")))
        var reads = 0
        val reloads = mutableListOf<String>()
        assertTrue(confirmAgyBuiltinMcpTools(setOf(name), expected.url, { true },
            { if (++reads == 1) emptyList() else listOf(ready) }, { reloads += it }))
        assertEquals(listOf(name), reloads)
        assertEquals(2, reads)
    }

    @Test fun aReadyHubIsNotReloadedAndEmptyToolsNeverCountAsSuccess() = runBlocking {
        val name = "android_automation_mcp"
        val ready = McpServerState(name, McpServerSpec(name, serverUrl = expected.url),
            status = "MCP_SERVER_STATUS_READY", tools = listOf(McpToolInfo("android_get_ui_tree")))
        assertTrue(confirmAgyBuiltinMcpTools(setOf(name), expected.url, { true },
            { listOf(ready) }, { fail("ready native receipt must not reload") }))
        var reloads = 0
        assertFalse(confirmAgyBuiltinMcpTools(setOf(name), expected.url, { true },
            { listOf(ready.copy(tools = emptyList())) }, { ++reloads }))
        assertEquals(1, reloads)
    }

    @Test fun changedHubOwnerCannotRefreshOrReportAnEarlierReceipt() = runBlocking {
        var current = true
        val name = "android_automation_mcp"
        val ready = McpServerState(name, McpServerSpec(name, serverUrl = expected.url),
            status = "MCP_SERVER_STATUS_READY", tools = listOf(McpToolInfo("android_get_ui_tree")))
        assertFalse(confirmAgyBuiltinMcpTools(setOf(name), expected.url, { current },
            { current = false; listOf(ready) }, { fail("changed owner must never reload") }))
    }

    @Test fun retireOnlyScopedNativeProviderTargetsAndGenericAcp() {
        val agy = SharedMcpTarget("agy")
        val agyWorkspace = SharedMcpTarget("agy", "/workspace")
        val retired = listOf("codex", "claude", "dsh", "opencode", "acp").map { SharedMcpTarget(it) }
        assertEquals(retired, legacyPhoneRetirementTargets(listOf(agy, agyWorkspace) + retired + retired.first()))
        assertTrue(legacyPhoneRetirementTargets(listOf(agy, agyWorkspace)).isEmpty())
    }
}
